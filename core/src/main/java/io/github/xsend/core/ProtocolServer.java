package io.github.xsend.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

final class ProtocolServer {
    private final Identity identity;
    private final TrustStore trustStore;
    private final Path receiveRoot;
    private final XsendListener listener;
    private final int requestedPort;
    private final SSLContext sslContext;
    private final ExecutorService workers;
    private final Map<String, CompletableFuture<Boolean>> pendingPairings = new ConcurrentHashMap<>();
    private volatile SSLServerSocket serverSocket;
    private volatile Thread acceptThread;
    private volatile boolean running;

    ProtocolServer(Identity identity, TrustStore trustStore, Path receiveRoot,
                   XsendListener listener, int requestedPort) throws XsendException {
        this.identity = identity;
        this.trustStore = trustStore;
        this.receiveRoot = receiveRoot.toAbsolutePath().normalize();
        this.listener = listener;
        this.requestedPort = requestedPort;
        this.sslContext = TlsSupport.createContext(identity);
        AtomicInteger counter = new AtomicInteger();
        this.workers = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "xsend-server-worker-" + counter.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    void start() throws XsendException {
        if (running) return;
        try {
            Files.createDirectories(receiveRoot);
        } catch (IOException e) {
            throw new XsendException("io_error", "Could not create receive directory", e);
        }
        serverSocket = TlsSupport.createServerSocket(sslContext, requestedPort);
        running = true;
        acceptThread = new Thread(this::acceptLoop, "xsend-server-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    void stop() {
        running = false;
        SSLServerSocket socket = serverSocket;
        if (socket != null) {
            try { socket.close(); } catch (IOException ignored) {}
        }
        for (CompletableFuture<Boolean> future : pendingPairings.values()) {
            future.complete(false);
        }
        pendingPairings.clear();
        workers.shutdownNow();
    }

    int getPort() {
        SSLServerSocket socket = serverSocket;
        return socket == null ? requestedPort : socket.getLocalPort();
    }

    boolean resolvePairing(String requestId, boolean accepted) {
        CompletableFuture<Boolean> future = pendingPairings.get(requestId);
        return future != null && future.complete(accepted);
    }

    private void acceptLoop() {
        while (running) {
            try {
                SSLSocket socket = (SSLSocket) serverSocket.accept();
                if (!running) {
                    try { socket.close(); } catch (IOException ignored) {}
                    break;
                }
                workers.execute(() -> handleClient(socket));
            } catch (IOException e) {
                if (running) {
                    // A transient accept error should not kill the listener.
                    continue;
                }
            }
        }
    }

    private void handleClient(SSLSocket socket) {
        FrameChannel channel = null;
        ReceiveSession session = null;
        try {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(15_000);
            socket.startHandshake();
            channel = new FrameChannel(socket);

            JsonObject hello = readJson(channel, "hello");
            if (Json.integer(hello, "v") != Protocol.VERSION) {
                throw new XsendException("protocol_version", "Unsupported protocol version");
            }
            String mode = Json.string(hello, "mode");
            if ("probe".equals(mode)) {
                JsonObject info = new JsonObject();
                info.addProperty("type", "info");
                info.addProperty("v", Protocol.VERSION);
                info.addProperty("name", identityName());
                info.addProperty("fingerprint", identity.getFingerprint());
                channel.writeJson(info);
                return;
            }
            if (!"pair".equals(mode) && !"trusted".equals(mode)) {
                throw new XsendException("bad_message", "Unsupported hello mode");
            }

            String clientCertText = Json.string(hello, "cert");
            byte[] clientCertDer = CryptoUtil.decodeBase64(clientCertText);
            X509Certificate clientCertificate = parseCertificate(clientCertDer);
            String clientFingerprint = CryptoUtil.sha256Hex(clientCertificate.getEncoded());
            String clientName = sanitizeName(Json.optionalString(hello, "name", "Device"));
            String clientNonce = Json.string(hello, "nonce");
            if (CryptoUtil.decodeBase64Url(clientNonce).length != 32) {
                throw new XsendException("bad_message", "Invalid client nonce");
            }

            String serverNonce = CryptoUtil.randomNonce();
            JsonObject challenge = new JsonObject();
            challenge.addProperty("type", "challenge");
            challenge.addProperty("v", Protocol.VERSION);
            challenge.addProperty("name", identityName());
            challenge.addProperty("fingerprint", identity.getFingerprint());
            challenge.addProperty("nonce", serverNonce);
            channel.writeJson(challenge);

            JsonObject auth = readJson(channel, "auth");
            byte[] signature = CryptoUtil.decodeBase64(Json.string(auth, "signature"));
            byte[] signed = Transcripts.auth(mode, identity.getFingerprint(), clientFingerprint, serverNonce, clientNonce);
            if (!CryptoUtil.verify(clientCertificate.getPublicKey(), signed, signature)) {
                throw new XsendException("bad_auth", "Device signature is invalid");
            }

            if ("trusted".equals(mode)) {
                if (!trustStore.isTrusted(clientFingerprint)) {
                    throw new XsendException("untrusted", "Device is not paired");
                }
                JsonObject ok = new JsonObject();
                ok.addProperty("type", "trusted_ok");
                channel.writeJson(ok);
                socket.setSoTimeout(60_000);
                session = new ReceiveSession(channel, clientFingerprint, clientName);
                handleTransferLoop(session);
                return;
            }

            // Pairing: show the same six-digit code on both screens. The server waits
            // for its local user without holding a UI thread.
            String securityCode = CryptoUtil.securityCode(identity.getFingerprint(), clientFingerprint,
                    serverNonce, clientNonce);
            String requestId = UUID.randomUUID().toString();
            CompletableFuture<Boolean> decision = new CompletableFuture<>();
            pendingPairings.put(requestId, decision);
            Peer remote = new Peer(clientFingerprint, clientName,
                    socket.getInetAddress() == null ? "" : socket.getInetAddress().getHostAddress(),
                    socket.getPort(), System.currentTimeMillis(), false);
            listener.onPairingRequest(requestId, remote, securityCode);
            boolean accepted;
            try {
                accepted = decision.get(Protocol.PAIRING_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                throw new XsendException("pair_timeout", "Pairing was not confirmed in time");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new XsendException("cancelled", "Pairing was interrupted");
            } finally {
                pendingPairings.remove(requestId);
            }
            if (!accepted) {
                throw new XsendException("pair_rejected", "Pairing was rejected");
            }
            trustStore.put(clientFingerprint, clientName);
            listener.onTrustChanged();
            byte[] acceptSignature = CryptoUtil.sign(identity.getPrivateKey(),
                    Transcripts.pairAccept(identity.getFingerprint(), clientFingerprint, serverNonce, clientNonce));
            JsonObject result = new JsonObject();
            result.addProperty("type", "pair_result");
            result.addProperty("accepted", true);
            result.addProperty("signature", java.util.Base64.getEncoder().encodeToString(acceptSignature));
            channel.writeJson(result);
        } catch (XsendException e) {
            if (channel != null) sendError(channel, e.getCode(), e.getMessage());
            if (session != null) session.fail(e.getMessage());
        } catch (SocketTimeoutException e) {
            if (session != null) session.fail("Connection timed out");
        } catch (EOFException e) {
            if (session != null) session.fail("Connection closed");
        } catch (Exception e) {
            if (channel != null) sendError(channel, "io_error", "Connection failed");
            if (session != null) session.fail("Connection failed");
        } finally {
            if (session != null) session.closeActive();
            if (channel != null) channel.close();
            else {
                try { socket.close(); } catch (IOException ignored) {}
            }
        }
    }

    private void handleTransferLoop(ReceiveSession session) throws IOException, XsendException {
        FrameChannel.Frame frame = session.channel.readFrame();
        JsonObject offer = frame.json();
        if (!"offer".equals(Json.string(offer, "type"))) {
            throw new XsendException("bad_message", "Expected offer");
        }
        String transferId = Json.string(offer, "transferId");
        if (!transferId.matches(Protocol.ID_PATTERN)) {
            throw new XsendException("bad_message", "Invalid transfer id");
        }
        session.transferId = transferId;
        JsonElement filesElement = offer.get("files");
        if (filesElement == null || !filesElement.isJsonArray()) {
            throw new XsendException("bad_message", "Missing files array");
        }
        JsonArray filesArray = filesElement.getAsJsonArray();
        if (filesArray.size() < 1 || filesArray.size() > Protocol.MAX_FILES_PER_OFFER) {
            throw new XsendException("bad_message", "Invalid file count");
        }

        List<ReceiveFileState> states = new ArrayList<>();
        Map<String, ReceiveFileState> byId = new LinkedHashMap<>();
        Set<String> uniquePaths = new HashSet<>();
        for (JsonElement element : filesArray) {
            if (!element.isJsonObject()) throw new XsendException("bad_message", "Invalid file entry");
            JsonObject file = element.getAsJsonObject();
            String id = Json.string(file, "id");
            if (!id.matches(Protocol.ID_PATTERN) || byId.containsKey(id)) {
                throw new XsendException("bad_message", "Invalid or duplicate file id");
            }
            String path = PathSafety.normalizeRelativePath(Json.string(file, "path"));
            long size = Json.longValue(file, "size");
            if (size < 0) throw new XsendException("bad_message", "Negative file size");
            if (!uniquePaths.add(path)) throw new XsendException("invalid_path", "Duplicate path in offer");
            ReceiveFileState state = new ReceiveFileState(id, path, size);
            states.add(state);
            byId.put(id, state);
        }

        Path root = receiveRoot.toAbsolutePath().normalize();
        Files.createDirectories(root);
        root = root.toRealPath();
        String peerPart = session.clientFingerprint.substring(0, 12);
        Path incomingDir = root.resolve(".xsend").resolve("incoming").resolve(peerPart).resolve(transferId).normalize();
        if (!incomingDir.startsWith(root)) throw new XsendException("invalid_path", "Invalid incoming directory");
        Files.createDirectories(incomingDir);

        long totalBytes = 0L;
        long initialTransferred = 0L;
        JsonArray acceptFiles = new JsonArray();
        for (ReceiveFileState state : states) {
            totalBytes = safeAdd(totalBytes, state.size);
            DoneMarker done = readDoneMarker(incomingDir, state.id, root);
            if (done != null && done.size == state.size) {
                state.done = true;
                state.finalRelativePath = done.path;
                acceptFiles.add(acceptEntry(state, 0L, true));
                initialTransferred = safeAdd(initialTransferred, state.size);
                continue;
            }
            Path part = incomingDir.resolve(state.id + ".part");
            long offset = Files.isRegularFile(part) ? Files.size(part) : 0L;
            if (offset > state.size) {
                Files.deleteIfExists(part);
                offset = 0L;
            }
            state.part = part;
            state.offset = offset;
            acceptFiles.add(acceptEntry(state, offset, false));
            initialTransferred = safeAdd(initialTransferred, offset);
        }
        JsonObject accept = new JsonObject();
        accept.addProperty("type", "accept");
        accept.add("files", acceptFiles);
        session.channel.writeJson(accept);
        session.totalBytes = totalBytes;
        session.transferredBytes = initialTransferred;
        session.emitProgress(TransferModels.Status.RUNNING, "", "Receiving", false);

        while (true) {
            FrameChannel.Frame next = session.channel.readFrame();
            if (next.kind == Protocol.KIND_DATA) {
                ReceiveFileState active = session.active;
                if (active == null) throw new XsendException("bad_message", "Unexpected data frame");
                int length = next.payload.length;
                if (active.written + length > active.size) {
                    throw new XsendException("bad_message", "File data exceeds declared size");
                }
                session.activeOutput.write(next.payload);
                active.digest.update(next.payload);
                active.written += length;
                session.transferredBytes = safeAdd(session.transferredBytes, length);
                session.emitProgress(TransferModels.Status.RUNNING, active.path, "Receiving " + active.path, false);
                continue;
            }
            JsonObject message = next.json();
            String type = Json.string(message, "type");
            if ("file_begin".equals(type)) {
                if (session.active != null) throw new XsendException("bad_message", "A file is already active");
                String id = Json.string(message, "id");
                ReceiveFileState state = byId.get(id);
                if (state == null) throw new XsendException("bad_message", "Unknown file id");
                if (state.done) throw new XsendException("bad_message", "File is already complete");
                FileOutputStream output = openPartForAppend(state, session);
                state.activeForSession = session;
                session.active = state;
                session.activeOutput = output;
                session.activeDigest = state.digest;
                JsonObject ready = new JsonObject();
                ready.addProperty("type", "file_ready");
                ready.addProperty("id", id);
                ready.addProperty("offset", state.activeOffset);
                session.channel.writeJson(ready);
                session.emitProgress(TransferModels.Status.RUNNING, state.path, "Receiving " + state.path, true);
                continue;
            }
            if ("file_end".equals(type)) {
                ReceiveFileState active = session.active;
                if (active == null) throw new XsendException("bad_message", "No active file");
                String id = Json.string(message, "id");
                if (!active.id.equals(id)) throw new XsendException("bad_message", "File id mismatch");
                String expected = Json.string(message, "sha256").toLowerCase(java.util.Locale.ROOT);
                closeQuietly(session.activeOutput);
                session.activeOutput = null;
                session.active = null;
                long received = active.activeOffset + active.written;
                String actual = CryptoUtil.hex(session.activeDigest.digest());
                boolean ok = received == active.size && actual.equals(expected);
                JsonObject result = new JsonObject();
                result.addProperty("type", "file_result");
                result.addProperty("id", active.id);
                result.addProperty("ok", ok);
                if (!ok) {
                    Files.deleteIfExists(active.part);
                    active.offset = 0L;
                    result.addProperty("error", "checksum_mismatch");
                } else {
                    try {
                        Path destination = commitPart(root, incomingDir, active);
                        String relative = PathSafety.toRelativePortablePath(root, destination);
                        active.done = true;
                        active.finalRelativePath = relative;
                        result.addProperty("path", relative);
                        result.addProperty("size", active.size);
                        session.completed.put(active.id, new TransferModels.CompletedFile(active.id, relative, active.size));
                    } catch (XsendException e) {
                        Files.deleteIfExists(active.part);
                        result.addProperty("ok", false);
                        result.addProperty("error", e.getCode());
                    }
                }
                session.channel.writeJson(result);
                session.emitProgress(TransferModels.Status.RUNNING, active.path, ok ? "Saved " + active.path : "Failed " + active.path, true);
                if (!ok) {
                    // Continue with the next file; the sender will see ok=false and stop.
                }
                continue;
            }
            if ("complete".equals(type)) {
                JsonArray completed = new JsonArray();
                for (ReceiveFileState state : states) {
                    if (!state.done) throw new XsendException("bad_message", "Transfer completed before all files");
                    JsonObject item = new JsonObject();
                    item.addProperty("id", state.id);
                    item.addProperty("path", state.finalRelativePath);
                    item.addProperty("size", state.size);
                    completed.add(item);
                }
                JsonObject done = new JsonObject();
                done.addProperty("type", "transfer_done");
                done.addProperty("transferId", transferId);
                done.add("files", completed);
                session.channel.writeJson(done);
                session.emitProgress(TransferModels.Status.COMPLETED, "", "Transfer complete", true);
                return;
            }
            throw new XsendException("bad_message", "Unexpected message: " + type);
        }
    }

    private FileOutputStream openPartForAppend(ReceiveFileState state, ReceiveSession session) throws IOException, XsendException {
        long existing = Files.isRegularFile(state.part) ? Files.size(state.part) : 0L;
        if (existing > state.size) {
            Files.deleteIfExists(state.part);
            existing = 0L;
        }
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new XsendException("crypto_error", "SHA-256 is unavailable", e);
        }
        if (existing > 0) {
            try (InputStream input = Files.newInputStream(state.part)) {
                byte[] buffer = new byte[64 * 1024];
                while (true) {
                    int read = input.read(buffer);
                    if (read < 0) break;
                    digest.update(buffer, 0, read);
                }
            }
        }
        state.digest = digest;
        state.activeOffset = existing;
        state.written = 0L;
        state.offset = existing;
        return new FileOutputStream(state.part.toFile(), true);
    }

    private Path commitPart(Path root, Path incomingDir, ReceiveFileState state) throws XsendException {
        for (int attempt = 0; attempt < 10; attempt++) {
            Path destination = PathSafety.uniqueDestination(root, state.path);
            try {
                Files.createDirectories(destination.getParent());
                try {
                    Files.move(state.part, destination, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicFailure) {
                    Files.move(state.part, destination);
                }
                String relative = PathSafety.toRelativePortablePath(root, destination);
                JsonObject marker = new JsonObject();
                marker.addProperty("id", state.id);
                marker.addProperty("size", state.size);
                marker.addProperty("path", relative);
                Path markerFile = incomingDir.resolve(state.id + ".done");
                Path tmp = markerFile.resolveSibling(markerFile.getFileName().toString() + ".tmp");
                Files.write(tmp, Json.bytes(marker));
                try {
                    Files.move(tmp, markerFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException e) {
                    Files.move(tmp, markerFile, StandardCopyOption.REPLACE_EXISTING);
                }
                return destination;
            } catch (FileAlreadyExistsException e) {
                // Another item claimed the name; try the next unique suffix.
            } catch (IOException e) {
                throw new XsendException("io_error", "Could not save received file", e);
            }
        }
        throw new XsendException("io_error", "Could not commit received file");
    }

    private JsonObject acceptEntry(ReceiveFileState state, long offset, boolean done) {
        JsonObject item = new JsonObject();
        item.addProperty("id", state.id);
        item.addProperty("offset", offset);
        item.addProperty("done", done);
        if (done) item.addProperty("path", state.finalRelativePath);
        return item;
    }

    private DoneMarker readDoneMarker(Path incomingDir, String id, Path root) {
        Path markerFile = incomingDir.resolve(id + ".done");
        if (!Files.isRegularFile(markerFile)) return null;
        try {
            JsonObject marker = Json.parseObject(Files.readAllBytes(markerFile));
            long size = Json.longValue(marker, "size");
            String path = PathSafety.normalizeRelativePath(Json.string(marker, "path"));
            Path target = PathSafety.resolveUnderRoot(root, path);
            if (Files.isRegularFile(target) && Files.size(target) == size) {
                return new DoneMarker(size, path);
            }
        } catch (Exception ignored) {
            // A missing, moved, or malformed target means the file is received again.
        }
        return null;
    }

    private JsonObject readJson(FrameChannel channel, String expectedType) throws IOException, XsendException {
        JsonObject message = channel.readFrame().json();
        String type = Json.string(message, "type");
        if (!expectedType.equals(type)) {
            throw new XsendException("bad_message", "Expected " + expectedType + " but got " + type);
        }
        return message;
    }

    private void sendError(FrameChannel channel, String code, String message) {
        try {
            JsonObject error = new JsonObject();
            error.addProperty("type", "error");
            error.addProperty("code", code == null ? "error" : code);
            error.addProperty("message", message == null ? "" : message);
            channel.writeJson(error);
        } catch (Exception ignored) {}
    }

    private String identityName() {
        return listenerName;
    }

    private String listenerName = "Xsend Device";

    void setAdvertisedName(String name) {
        this.listenerName = sanitizeName(name);
    }

    private static X509Certificate parseCertificate(byte[] der) throws XsendException {
        try {
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            return (X509Certificate) factory.generateCertificate(new ByteArrayInputStream(der));
        } catch (Exception e) {
            throw new XsendException("bad_auth", "Invalid device certificate", e);
        }
    }

    private static String sanitizeName(String name) {
        if (name == null) return "Device";
        String cleaned = name.replaceAll("[\\p{Cntrl}]", "").trim();
        if (cleaned.isEmpty()) return "Device";
        return cleaned.length() > Protocol.MAX_NAME_LENGTH ? cleaned.substring(0, Protocol.MAX_NAME_LENGTH) : cleaned;
    }

    private static long safeAdd(long a, long b) throws XsendException {
        if (b > 0 && a > Long.MAX_VALUE - b) throw new XsendException("bad_message", "Size overflow");
        return a + b;
    }

    private static void closeQuietly(OutputStream output) {
        if (output != null) {
            try { output.close(); } catch (IOException ignored) {}
        }
    }

    private static final class DoneMarker {
        final long size;
        final String path;
        DoneMarker(long size, String path) {
            this.size = size;
            this.path = path;
        }
    }

    private static final class ReceiveFileState {
        final String id;
        final String path;
        final long size;
        Path part;
        long offset;
        long activeOffset;
        long written;
        boolean done;
        String finalRelativePath;
        MessageDigest digest;
        ReceiveSession activeForSession;

        ReceiveFileState(String id, String path, long size) {
            this.id = id;
            this.path = path;
            this.size = size;
        }
    }

    private final class ReceiveSession {
        final FrameChannel channel;
        final String clientFingerprint;
        final String clientName;
        final long startedAtMillis = System.currentTimeMillis();
        final Map<String, TransferModels.CompletedFile> completed = new HashMap<>();
        long totalBytes;
        long transferredBytes;
        long lastEmitMillis;
        String transferId = "";
        ReceiveFileState active;
        FileOutputStream activeOutput;
        MessageDigest activeDigest;
        boolean terminal;

        ReceiveSession(FrameChannel channel, String clientFingerprint, String clientName) {
            this.channel = channel;
            this.clientFingerprint = clientFingerprint;
            this.clientName = clientName;
        }

        void emitProgress(TransferModels.Status status, String currentFile, String message, boolean force) {
            long now = System.currentTimeMillis();
            if (!force && now - lastEmitMillis < 200L) return;
            lastEmitMillis = now;
            if (status == TransferModels.Status.COMPLETED || status == TransferModels.Status.FAILED) terminal = true;
            listener.onTransferChanged(new TransferModels.TransferProgress(
                    transferId, clientFingerprint, clientName, TransferModels.Direction.RECEIVE,
                    status, totalBytes, transferredBytes, currentFile, message,
                    new ArrayList<>(completed.values()), startedAtMillis, now));
        }

        void fail(String message) {
            if (terminal) return;
            emitProgress(TransferModels.Status.FAILED, active == null ? "" : active.path, message == null ? "Transfer failed" : message, true);
        }

        void closeActive() {
            closeQuietly(activeOutput);
            activeOutput = null;
            active = null;
        }
    }
}
