package io.github.xsend.core.web;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.xsend.core.Identity;
import io.github.xsend.core.PathSafety;
import io.github.xsend.core.Protocol;
import io.github.xsend.core.SourceFile;
import io.github.xsend.core.TlsSupport;
import io.github.xsend.core.XsendException;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

public final class WebEntryServer {
    private static final Gson GSON = new Gson();
    private static final int MAX_LINE = 8192;
    private static final int MAX_HEADER_BYTES = 64 * 1024;
    private static final int MAX_JSON_BODY = 1024 * 1024;
    private static final String COOKIE_NAME = "xsend_web";
    private static final String CSP = "default-src 'self'; script-src 'self'; style-src 'self'; connect-src 'self'; img-src 'self' data:; base-uri 'none'; frame-ancestors 'none'";

    private final Identity identity;
    private final String hostName;
    private final int requestedPort;
    private final Runnable onChanged;
    private final SSLContext sslContext;
    private final WebSessions sessions;
    private final WebUploads uploads;
    private final WebShares shares = new WebShares();
    private final Map<String, byte[]> assets = new HashMap<>();
    private volatile SSLServerSocket serverSocket;
    private volatile Thread acceptThread;
    private ExecutorService workers;
    private volatile boolean running;

    public WebEntryServer(Identity identity, String hostName, java.nio.file.Path receiveRoot,
                          int requestedPort, Runnable onChanged) throws XsendException {
        this.identity = identity;
        this.hostName = hostName == null || hostName.trim().isEmpty() ? "Xsend Device" : hostName.trim();
        this.requestedPort = requestedPort;
        this.onChanged = onChanged;
        this.sslContext = TlsSupport.createContext(identity);
        this.sessions = new WebSessions(this::changed);
        this.uploads = new WebUploads(receiveRoot, this::changed);
    }

    private void loadAssets() throws XsendException {
        if (!assets.isEmpty()) return;
        Map<String, byte[]> loaded = new HashMap<>();
        loaded.put("index.html", loadAsset("index.html"));
        loaded.put("app.js", loadAsset("app.js"));
        loaded.put("style.css", loadAsset("style.css"));
        assets.putAll(loaded);
    }

    public synchronized void start() throws XsendException {
        if (running) return;
        try {
            loadAssets();
            serverSocket = TlsSupport.createServerSocket(sslContext, requestedPort);
            running = true;
            AtomicInteger counter = new AtomicInteger();
            workers = Executors.newCachedThreadPool(r -> {
                Thread thread = new Thread(r, "xsend-web-" + counter.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            });
            sessions.generateEntryToken();
            acceptThread = new Thread(this::acceptLoop, "xsend-web-accept");
            acceptThread.setDaemon(true);
            acceptThread.start();
            changed();
        } catch (XsendException e) {
            running = false;
            if (serverSocket != null) {
                try { serverSocket.close(); } catch (IOException ignored) {}
                serverSocket = null;
            }
            throw e;
        }
    }

    public synchronized void stop() {
        if (!running && serverSocket == null) return;
        running = false;
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (IOException ignored) {}
            serverSocket = null;
        }
        if (workers != null) {
            workers.shutdownNow();
            workers = null;
        }
        sessions.clearAll();
        uploads.clearAll();
        shares.clear();
        changed();
    }

    public boolean isRunning() { return running; }

    public int getPort() {
        SSLServerSocket socket = serverSocket;
        return socket == null ? requestedPort : socket.getLocalPort();
    }

    public void regenerateEntryToken() {
        if (!running) return;
        sessions.generateEntryToken();
    }

    public boolean resolveSession(String requestId, boolean accepted) {
        return running && sessions.resolve(requestId, accepted);
    }

    public boolean revokeSession(String sessionId) {
        if (!running) return false;
        boolean removed = sessions.revoke(sessionId);
        if (removed) uploads.clearSession(sessionId);
        return removed;
    }

    public void revokeAllSessions() {
        if (!running) return;
        for (String id : sessions.revokeAll()) uploads.clearSession(id);
    }

    public void setSharedFiles(List<SourceFile> files) throws XsendException {
        shares.replace(files);
        changed();
    }

    public void clearSharedFiles() {
        shares.clear();
        changed();
    }

    public WebEntrySnapshot snapshot() {
        boolean enabled = running;
        int port = getPort();
        String token = enabled ? sessions.getEntryToken() : null;
        long expires = enabled ? sessions.getEntryTokenExpiresAt() : 0L;
        List<String> urls = enabled && token != null ? buildEntryUrls(port, token) : Collections.<String>emptyList();
        return new WebEntrySnapshot(enabled, port, token, expires, urls,
                enabled ? sessions.pendingSnapshot() : Collections.emptyList(),
                enabled ? sessions.sessionSnapshot() : Collections.emptyList(),
                enabled ? shares.snapshot() : Collections.emptyList(),
                enabled ? uploads.snapshot() : Collections.emptyList());
    }

    private void acceptLoop() {
        while (running) {
            try {
                SSLSocket socket = (SSLSocket) serverSocket.accept();
                if (!running) {
                    try { socket.close(); } catch (IOException ignored) {}
                    break;
                }
                workers.execute(() -> handle(socket));
            } catch (IOException e) {
                if (!running) break;
            } catch (RuntimeException ignored) {}
        }
    }

    private void changed() {
        if (onChanged != null) {
            try { onChanged.run(); } catch (RuntimeException ignored) {}
        }
    }

    private void handle(SSLSocket socket) {
        Request request = null;
        BufferedOutputStream output = null;
        try {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(15_000);
            socket.startHandshake();
            socket.setSoTimeout(60_000);
            BufferedInputStream input = new BufferedInputStream(socket.getInputStream(), 64 * 1024);
            output = new BufferedOutputStream(socket.getOutputStream(), 64 * 1024);
            request = readRequest(input);
            if (request == null) return;
            if (("POST".equals(request.method) || "PUT".equals(request.method))
                    && !"1".equals(request.headers.get("x-xsend-web"))) {
                writeResponse(output, request.method, errorResponse(403, "csrf", "Missing X-Xsend-Web header"));
                return;
            }
            if ("100-continue".equalsIgnoreCase(request.headers.get("expect"))) {
                output.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                output.flush();
            }
            Response response = route(request, input);
            writeResponse(output, request.method, response);
        } catch (WebHttpException e) {
            try {
                if (output != null) writeResponse(output, request == null ? "GET" : request.method,
                        errorResponse(e.getStatus(), e.getCode(), e.getMessage()));
            } catch (IOException ignored) {}
        } catch (EOFException e) {
            // Browser closed the connection.
        } catch (IOException e) {
            // Broken pipe during upload/download is expected when the browser cancels.
        } catch (Exception e) {
            try {
                if (output != null) writeResponse(output, "GET", errorResponse(500, "internal_error", "Internal server error"));
            } catch (IOException ignored) {}
        } finally {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private Response route(Request request, InputStream body) throws WebHttpException, IOException {
        String path = request.path;
        if ("GET".equals(request.method) || "HEAD".equals(request.method)) {
            if ("/".equals(path)) return assetResponse("index.html", "text/html; charset=utf-8");
            if ("/app.js".equals(path)) return assetResponse("app.js", "application/javascript; charset=utf-8");
            if ("/style.css".equals(path)) return assetResponse("style.css", "text/css; charset=utf-8");
        }
        if (path.startsWith("/api/")) return routeApi(request, body);
        throw new WebHttpException(404, "not_found", "Not found");
    }

    private Response routeApi(Request request, InputStream body) throws WebHttpException, IOException {
        String path = request.path;
        if ("/api/session/request".equals(path)) {
            if (!"POST".equals(request.method)) throw new WebHttpException(405, "method_not_allowed", "POST required");
            JsonObject json = readJsonBody(request, body, 16 * 1024);
            String token = jsonString(json, "token");
            String clientNonce = jsonString(json, "clientNonce");
            WebSessions.SessionTicket ticket = sessions.createRequest(token, clientNonce, browserLabel(request.headers.get("user-agent")));
            JsonObject result = new JsonObject();
            result.addProperty("requestId", ticket.requestId);
            result.addProperty("secret", ticket.secret);
            result.addProperty("code", ticket.code);
            result.addProperty("hostName", hostName);
            return jsonResponse(200, result);
        }
        if ("/api/session/poll".equals(path)) {
            if (!"POST".equals(request.method)) throw new WebHttpException(405, "method_not_allowed", "POST required");
            JsonObject json = readJsonBody(request, body, 16 * 1024);
            WebSessions.PollResult result = sessions.poll(jsonString(json, "requestId"), jsonString(json, "secret"));
            JsonObject responseJson = new JsonObject();
            responseJson.addProperty("status", result.status);
            switch (result.status) {
                case "pending":
                    return jsonResponse(200, responseJson);
                case "approved": {
                    Response approved = jsonResponse(200, responseJson);
                    approved.headers.put("Set-Cookie", cookieHeader(result.sessionToken, 7200));
                    return approved;
                }
                case "expired":
                    throw new WebHttpException(410, "request_expired", "Connection request expired");
                case "denied":
                    throw new WebHttpException(403, "request_denied", "Host rejected the browser");
                default:
                    throw new WebHttpException(403, "invalid_request", "Invalid or expired connection request");
            }
        }

        WebSessions.SessionRecord session = authenticate(request);
        if (session == null) {
            Response unauthorized = errorResponse(401, "unauthorized", "Browser session is not authenticated");
            unauthorized.headers.put("Set-Cookie", cookieHeader("", 0));
            return unauthorized;
        }
        if ("/api/state".equals(path)) {
            if (!"GET".equals(request.method)) throw new WebHttpException(405, "method_not_allowed", "GET required");
            return jsonResponse(200, stateJson(session));
        }
        if ("/api/session/logout".equals(path)) {
            if (!"POST".equals(request.method)) throw new WebHttpException(405, "method_not_allowed", "POST required");
            sessions.revoke(session.id);
            uploads.clearSession(session.id);
            Response response = jsonResponse(200, new JsonObject());
            response.headers.put("Set-Cookie", cookieHeader("", 0));
            return response;
        }
        if ("/api/upload/begin".equals(path)) return handleUploadBegin(request, body, session);
        if (path.startsWith("/api/upload/file/")) return handleUploadFile(request, body, session);
        if (path.startsWith("/api/download/")) return handleDownload(request, session);
        throw new WebHttpException(404, "not_found", "Not found");
    }

    private Response handleUploadBegin(Request request, InputStream body, WebSessions.SessionRecord session)
            throws IOException, WebHttpException {
        if (!"POST".equals(request.method)) throw new WebHttpException(405, "method_not_allowed", "POST required");
        JsonObject json = readJsonBody(request, body, MAX_JSON_BODY);
        String taskId = jsonString(json, "taskId");
        if (!taskId.matches(Protocol.ID_PATTERN)) throw new WebHttpException(400, "bad_request", "Invalid task id");
        JsonElement filesElement = json.get("files");
        if (filesElement == null || !filesElement.isJsonArray()) throw new WebHttpException(400, "bad_request", "Missing files");
        JsonArray array = filesElement.getAsJsonArray();
        if (array.size() < 1 || array.size() > WebUploads.MAX_FILES_PER_TASK) {
            throw new WebHttpException(400, "bad_request", "Invalid file count");
        }
        List<WebUploads.FileSpec> specs = new ArrayList<>();
        for (JsonElement element : array) {
            if (!element.isJsonObject()) throw new WebHttpException(400, "bad_request", "Invalid file entry");
            JsonObject file = element.getAsJsonObject();
            String id = jsonString(file, "id");
            String filePath = jsonString(file, "path");
            long size = jsonLong(file, "size");
            if (!id.matches(Protocol.ID_PATTERN)) throw new WebHttpException(400, "bad_request", "Invalid file id");
            try {
                filePath = PathSafety.normalizeRelativePath(filePath);
            } catch (XsendException e) {
                throw new WebHttpException(400, e.getCode(), e.getMessage());
            }
            specs.add(new WebUploads.FileSpec(id, filePath, size));
        }
        List<WebUploads.BeginEntry> accepted = uploads.begin(session.id, taskId, specs);
        JsonArray responseFiles = new JsonArray();
        for (WebUploads.BeginEntry entry : accepted) {
            JsonObject item = new JsonObject();
            item.addProperty("id", entry.id);
            item.addProperty("offset", entry.offset);
            item.addProperty("done", entry.done);
            item.addProperty("size", entry.size);
            if (entry.path != null) item.addProperty("path", entry.path);
            responseFiles.add(item);
        }
        JsonObject response = new JsonObject();
        response.add("files", responseFiles);
        return jsonResponse(200, response);
    }

    private Response handleUploadFile(Request request, InputStream body, WebSessions.SessionRecord session)
            throws IOException, WebHttpException {
        if (!"PUT".equals(request.method)) throw new WebHttpException(405, "method_not_allowed", "PUT required");
        String[] parts = request.path.substring("/api/upload/file/".length()).split("/", -1);
        if (parts.length != 2 || !parts[0].matches(Protocol.ID_PATTERN) || !parts[1].matches(Protocol.ID_PATTERN)) {
            throw new WebHttpException(400, "bad_request", "Invalid upload path");
        }
        long offset;
        try {
            offset = Long.parseLong(request.query.getOrDefault("offset", "0"));
        } catch (NumberFormatException e) {
            throw new WebHttpException(400, "bad_request", "Invalid upload offset");
        }
        if (request.contentLength < 0) throw new WebHttpException(411, "length_required", "Content-Length is required");
        WebUploads.UploadResult result = uploads.upload(session.id, parts[0], parts[1], offset, request.contentLength, body);
        JsonObject response = new JsonObject();
        response.addProperty("ok", true);
        response.addProperty("id", result.id);
        response.addProperty("path", result.path);
        response.addProperty("size", result.size);
        response.addProperty("sha256", result.sha256);
        return jsonResponse(200, response);
    }

    private Response handleDownload(Request request, WebSessions.SessionRecord session) throws WebHttpException {
        if (!"GET".equals(request.method) && !"HEAD".equals(request.method)) {
            throw new WebHttpException(405, "method_not_allowed", "GET required");
        }
        String shareId = request.path.substring("/api/download/".length());
        if (shareId.isEmpty() || shareId.contains("/")) throw new WebHttpException(404, "not_found", "Shared file not found");
        WebShares.Entry share = shares.get(shareId);
        if (share == null) throw new WebHttpException(404, "not_found", "Shared file not found");
        return downloadResponse(request, share);
    }

    private JsonObject stateJson(WebSessions.SessionRecord session) {
        JsonObject root = new JsonObject();
        JsonObject host = new JsonObject();
        host.addProperty("name", hostName);
        host.addProperty("fingerprintShort", identity.shortId());
        root.add("host", host);
        JsonArray shared = new JsonArray();
        for (WebEntrySnapshot.Share item : shares.snapshot()) {
            JsonObject object = new JsonObject();
            object.addProperty("id", item.getId());
            object.addProperty("path", item.getPath());
            object.addProperty("size", item.getSize());
            shared.add(object);
        }
        root.add("shared", shared);
        JsonArray uploadsArray = new JsonArray();
        for (WebEntrySnapshot.Upload item : uploads.snapshot(session.id)) {
            JsonObject object = new JsonObject();
            object.addProperty("taskId", item.getTaskId());
            object.addProperty("fileId", item.getFileId());
            object.addProperty("path", item.getPath());
            object.addProperty("size", item.getSize());
            object.addProperty("transferred", item.getTransferred());
            object.addProperty("status", item.getStatus());
            object.addProperty("message", item.getMessage());
            uploadsArray.add(object);
        }
        root.add("uploads", uploadsArray);
        JsonObject sessionObject = new JsonObject();
        sessionObject.addProperty("id", session.id);
        sessionObject.addProperty("label", session.label);
        sessionObject.addProperty("expiresAt", session.createdAtMillis + WebSessions.SESSION_MAX_MS);
        root.add("session", sessionObject);
        return root;
    }

    private WebSessions.SessionRecord authenticate(Request request) {
        String cookie = request.headers.get("cookie");
        if (cookie == null) return null;
        // Accept both RFC 6265 "name=value" cookies sent by browsers and the
        // RFC 2965 "$Version=1, name=\"value\"" form used by some JVM clients.
        int marker = cookie.indexOf(COOKIE_NAME + "=");
        if (marker < 0) return null;
        String value = cookie.substring(marker + COOKIE_NAME.length() + 1).trim();
        if (value.startsWith("\"")) value = value.substring(1);
        int end = value.length();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == ';' || c == ',' || c == '"' || Character.isWhitespace(c)) { end = i; break; }
        }
        if (end <= 0) return null;
        return sessions.authenticate(value.substring(0, end));
    }

    private Response assetResponse(String name, String contentType) throws WebHttpException {
        byte[] bytes = assets.get(name);
        if (bytes == null) throw new WebHttpException(404, "not_found", "Not found");
        return Response.bytes(200, contentType, bytes);
    }

    private Response downloadResponse(Request request, WebShares.Entry share) throws WebHttpException {
        long size = share.size;
        long start = 0L;
        long end = size - 1L;
        boolean partial = false;
        String range = request.headers.get("range");
        if (range != null && !range.trim().isEmpty()) {
            if (size <= 0) throw rangeNotSatisfiable(size);
            String value = range.trim();
            if (!value.regionMatches(true, 0, "bytes=", 0, 6) || value.contains(",")) throw rangeNotSatisfiable(size);
            String spec = value.substring(6).trim();
            int dash = spec.indexOf('-');
            if (dash < 0) throw rangeNotSatisfiable(size);
            try {
                if (dash == 0) {
                    long suffix = Long.parseLong(spec.substring(1));
                    if (suffix <= 0) throw rangeNotSatisfiable(size);
                    start = Math.max(0L, size - suffix);
                    end = size - 1L;
                } else {
                    start = Long.parseLong(spec.substring(0, dash));
                    String endText = spec.substring(dash + 1).trim();
                    end = endText.isEmpty() ? size - 1L : Long.parseLong(endText);
                    if (end >= size) end = size - 1L;
                }
            } catch (NumberFormatException e) {
                throw rangeNotSatisfiable(size);
            }
            if (start < 0 || start >= size || end < start) throw rangeNotSatisfiable(size);
            partial = true;
        }
        final long rangeStart = start;
        final long rangeEnd = end;
        final long length = size == 0 ? 0L : rangeEnd - rangeStart + 1L;
        Response response = Response.stream(partial ? 206 : 200, length, "application/octet-stream", output -> {
            if (length == 0L) return;
            try (InputStream input = share.source.open()) {
                skipFully(input, rangeStart);
                copyExactly(input, output, length);
            }
        });
        String fileName = share.path.substring(share.path.lastIndexOf('/') + 1);
        String safeFallback = fileName.replaceAll("[^A-Za-z0-9._ -]", "_");
        if (safeFallback.isEmpty()) safeFallback = "download";
        String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20");
        response.headers.put("Content-Disposition", "attachment; filename=\"" + safeFallback + "\"; filename*=UTF-8''" + encoded);
        response.headers.put("Accept-Ranges", "bytes");
        if (partial) {
            response.headers.put("Content-Range", "bytes " + rangeStart + "-" + rangeEnd + "/" + size);
        }
        return response;
    }

    private static WebHttpException rangeNotSatisfiable(long size) {
        return new WebHttpException(416, "range_not_satisfiable", "Requested range is not satisfiable");
    }

    private static void skipFully(InputStream input, long bytes) throws IOException {
        long remaining = bytes;
        byte[] buffer = new byte[64 * 1024];
        while (remaining > 0) {
            int read = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (read < 0) throw new EOFException("Shared file ended before range start");
            remaining -= read;
        }
    }

    private static void copyExactly(InputStream input, OutputStream output, long bytes) throws IOException {
        long remaining = bytes;
        byte[] buffer = new byte[64 * 1024];
        while (remaining > 0) {
            int read = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (read < 0) throw new EOFException("Shared file ended unexpectedly");
            output.write(buffer, 0, read);
            remaining -= read;
        }
    }

    private static Response errorResponse(int status, String code, String message) {
        JsonObject object = new JsonObject();
        object.addProperty("error", code);
        object.addProperty("message", message == null ? "" : message);
        return jsonResponse(status, object);
    }

    private static Response jsonResponse(int status, JsonObject object) {
        return Response.bytes(status, "application/json; charset=utf-8", GSON.toJson(object).getBytes(StandardCharsets.UTF_8));
    }

    private void writeResponse(OutputStream output, String method, Response response) throws IOException {
        StringBuilder builder = new StringBuilder();
        builder.append("HTTP/1.1 ").append(response.status).append(' ').append(reason(response.status)).append("\r\n");
        if (!response.headers.containsKey("Content-Type")) response.headers.put("Content-Type", "application/octet-stream");
        response.headers.put("Content-Length", Long.toString(response.contentLength));
        response.headers.put("Connection", "close");
        response.headers.put("Cache-Control", "no-store");
        response.headers.put("X-Content-Type-Options", "nosniff");
        response.headers.put("Referrer-Policy", "no-referrer");
        response.headers.put("X-Frame-Options", "DENY");
        response.headers.put("Content-Security-Policy", CSP);
        for (Map.Entry<String, String> header : response.headers.entrySet()) {
            builder.append(header.getKey()).append(": ").append(header.getValue()).append("\r\n");
        }
        builder.append("\r\n");
        output.write(builder.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (!"HEAD".equals(method)) {
            if (response.body != null) output.write(response.body);
            else if (response.writer != null) response.writer.writeTo(output);
        }
        output.flush();
    }

    private static String reason(int status) {
        switch (status) {
            case 200: return "OK";
            case 206: return "Partial Content";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 409: return "Conflict";
            case 410: return "Gone";
            case 411: return "Length Required";
            case 413: return "Payload Too Large";
            case 416: return "Range Not Satisfiable";
            case 431: return "Request Header Fields Too Large";
            default: return "Internal Server Error";
        }
    }

    private static Request readRequest(InputStream input) throws IOException, WebHttpException {
        String requestLine = readLine(input, MAX_LINE);
        if (requestLine == null || requestLine.isEmpty()) return null;
        String[] parts = requestLine.split(" ", 3);
        if (parts.length != 3 || !parts[2].startsWith("HTTP/")) {
            throw new WebHttpException(400, "bad_request", "Invalid HTTP request");
        }
        Request request = new Request();
        request.method = parts[0].toUpperCase(Locale.ROOT);
        String target = parts[1];
        if (target.startsWith("http://") || target.startsWith("https://")) {
            try { target = URI.create(target).getRawPath(); }
            catch (Exception e) { throw new WebHttpException(400, "bad_request", "Invalid URL"); }
        }
        int question = target.indexOf('?');
        request.path = question >= 0 ? target.substring(0, question) : target;
        request.query = parseQuery(question >= 0 ? target.substring(question + 1) : "");
        int headerBytes = requestLine.length();
        while (true) {
            String line = readLine(input, MAX_LINE);
            if (line == null) throw new EOFException("Connection closed while reading headers");
            if (line.isEmpty()) break;
            headerBytes += line.length() + 2;
            if (headerBytes > MAX_HEADER_BYTES) throw new WebHttpException(431, "headers_too_large", "Request headers are too large");
            int colon = line.indexOf(':');
            if (colon <= 0) throw new WebHttpException(400, "bad_request", "Invalid HTTP header");
            String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            if (request.headers.containsKey(name)) request.headers.put(name, request.headers.get(name) + ", " + value);
            else request.headers.put(name, value);
        }
        String length = request.headers.get("content-length");
        if (length != null) {
            try { request.contentLength = Long.parseLong(length); }
            catch (NumberFormatException e) { throw new WebHttpException(400, "bad_request", "Invalid Content-Length"); }
            if (request.contentLength < 0) throw new WebHttpException(400, "bad_request", "Invalid Content-Length");
        }
        return request;
    }

    private static String readLine(InputStream input, int max) throws IOException, WebHttpException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(128);
        while (true) {
            int value = input.read();
            if (value < 0) {
                if (buffer.size() == 0) return null;
                throw new EOFException("Unexpected end of stream");
            }
            if (value == '\n') {
                byte[] bytes = buffer.toByteArray();
                int length = bytes.length;
                if (length > 0 && bytes[length - 1] == '\r') length--;
                return new String(bytes, 0, length, StandardCharsets.UTF_8);
            }
            if (buffer.size() >= max) throw new WebHttpException(400, "bad_request", "HTTP line too long");
            buffer.write(value);
        }
    }

    private static JsonObject readJsonBody(Request request, InputStream input, int maxBytes) throws IOException, WebHttpException {
        if (request.contentLength < 0 || request.contentLength > maxBytes) {
            throw new WebHttpException(request.contentLength < 0 ? 411 : 413,
                    request.contentLength < 0 ? "length_required" : "payload_too_large", "Invalid request body size");
        }
        byte[] bytes = readExactly(input, (int) request.contentLength);
        try {
            JsonElement element = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
            if (!element.isJsonObject()) throw new WebHttpException(400, "bad_request", "Expected JSON object");
            return element.getAsJsonObject();
        } catch (WebHttpException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new WebHttpException(400, "bad_request", "Invalid JSON body");
        }
    }

    private static byte[] readExactly(InputStream input, int length) throws IOException {
        byte[] result = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = input.read(result, offset, length - offset);
            if (read < 0) throw new EOFException("Unexpected end of request body");
            offset += read;
        }
        return result;
    }

    private static String jsonString(JsonObject object, String key) throws WebHttpException {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new WebHttpException(400, "bad_request", "Missing string field: " + key);
        }
        return value.getAsString();
    }

    private static long jsonLong(JsonObject object, String key) throws WebHttpException {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new WebHttpException(400, "bad_request", "Missing number field: " + key);
        }
        try { return value.getAsLong(); }
        catch (RuntimeException e) { throw new WebHttpException(400, "bad_request", "Invalid number field: " + key); }
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> result = new HashMap<>();
        if (query == null || query.isEmpty()) return result;
        for (String pair : query.split("&")) {
            int equals = pair.indexOf('=');
            String key = equals >= 0 ? pair.substring(0, equals) : pair;
            String value = equals >= 0 ? pair.substring(equals + 1) : "";
            try {
                result.put(URLDecoder.decode(key, StandardCharsets.UTF_8), URLDecoder.decode(value, StandardCharsets.UTF_8));
            } catch (IllegalArgumentException ignored) {}
        }
        return result;
    }

    private static String browserLabel(String userAgent) {
        if (userAgent == null || userAgent.isEmpty()) return "Browser";
        String browser = userAgent.contains("Edg/") ? "Edge"
                : userAgent.contains("Firefox/") ? "Firefox"
                : userAgent.contains("Chrome/") ? "Chrome"
                : userAgent.contains("Safari/") ? "Safari" : "Browser";
        String os = userAgent.contains("Android") ? "Android"
                : userAgent.contains("Windows") ? "Windows"
                : userAgent.contains("iPhone") || userAgent.contains("iPad") ? "iOS"
                : userAgent.contains("Macintosh") ? "macOS" : "";
        String label = os.isEmpty() ? browser : browser + " on " + os;
        return label.length() > 60 ? label.substring(0, 60) : label;
    }

    private static String cookieHeader(String token, int maxAgeSeconds) {
        return COOKIE_NAME + "=" + (token == null ? "" : token) + "; Path=/; HttpOnly; Secure; SameSite=Strict; Max-Age=" + maxAgeSeconds;
    }

    private List<String> buildEntryUrls(int port, String token) {
        List<InetAddress> addresses = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface network = interfaces.nextElement();
                if (!network.isUp() || network.isLoopback()) continue;
                Enumeration<InetAddress> all = network.getInetAddresses();
                while (all.hasMoreElements()) {
                    InetAddress address = all.nextElement();
                    if (address instanceof Inet4Address && !address.isLoopbackAddress() && !address.isLinkLocalAddress()) {
                        if (!addresses.contains(address)) addresses.add(address);
                    }
                }
            }
        } catch (Exception ignored) {}
        addresses.sort(Comparator.comparingInt((InetAddress a) -> a.isSiteLocalAddress() ? 0 : 1)
                .thenComparing(InetAddress::getHostAddress));
        if (addresses.isEmpty()) {
            try { addresses.add(InetAddress.getByName("127.0.0.1")); } catch (Exception ignored) {}
        }
        List<String> urls = new ArrayList<>();
        for (InetAddress address : addresses) {
            String host = address.getHostAddress();
            if (host.contains("%")) host = host.substring(0, host.indexOf('%'));
            urls.add("https://" + host + ":" + port + "/#t=" + token);
        }
        return urls;
    }

    private byte[] loadAsset(String name) throws XsendException {
        try (InputStream input = WebEntryServer.class.getResourceAsStream("/web/" + name)) {
            if (input == null) throw new XsendException("web_asset_missing", "Missing embedded web asset: " + name);
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) >= 0) output.write(buffer, 0, read);
            return output.toByteArray();
        } catch (IOException e) {
            throw new XsendException("web_asset_error", "Could not read embedded web asset: " + name, e);
        }
    }

    private static final class Request {
        String method;
        String path;
        Map<String, String> query = new HashMap<>();
        Map<String, String> headers = new LinkedHashMap<>();
        long contentLength = -1L;
    }

    private interface BodyWriter {
        void writeTo(OutputStream output) throws IOException;
    }

    private static final class Response {
        final int status;
        final Map<String, String> headers = new LinkedHashMap<>();
        final byte[] body;
        final long contentLength;
        final BodyWriter writer;

        private Response(int status, byte[] body, long contentLength, BodyWriter writer) {
            this.status = status;
            this.body = body;
            this.contentLength = contentLength;
            this.writer = writer;
        }

        static Response bytes(int status, String contentType, byte[] body) {
            Response response = new Response(status, body, body.length, null);
            response.headers.put("Content-Type", contentType);
            return response;
        }

        static Response stream(int status, long length, String contentType, BodyWriter writer) {
            Response response = new Response(status, null, length, writer);
            response.headers.put("Content-Type", contentType);
            return response;
        }
    }
}
