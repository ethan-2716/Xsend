package io.github.xsend.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

final class ProtocolClient {
    interface ProgressCallback {
        void onProgress(long transferredBytes, long totalBytes, String currentFile);
    }

    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 30_000;
    private final Identity identity;
    private final String deviceName;
    private final SSLContext sslContext;

    ProtocolClient(Identity identity, String deviceName) throws XsendException {
        this.identity = identity;
        this.deviceName = sanitizeName(deviceName);
        this.sslContext = TlsSupport.createContext(identity);
    }

    Peer probe(String host, int port) throws XsendException {
        try (SSLSocket socket = TlsSupport.connect(sslContext, host, port, CONNECT_TIMEOUT_MS, 10_000)) {
            String tlsFingerprint = TlsSupport.peerCertificateFingerprint(socket);
            FrameChannel channel = new FrameChannel(socket);
            JsonObject hello = new JsonObject();
            hello.addProperty("type", "hello");
            hello.addProperty("v", Protocol.VERSION);
            hello.addProperty("mode", "probe");
            channel.writeJson(hello);
            JsonObject info = readMessage(channel);
            String type = Json.string(info, "type");
            if (!"info".equals(type)) throw new XsendException("bad_message", "Expected info");
            if (Json.integer(info, "v") != Protocol.VERSION) throw new XsendException("protocol_version", "Protocol mismatch");
            String fingerprint = Json.string(info, "fingerprint");
            if (!fingerprint.equals(tlsFingerprint)) {
                throw new XsendException("peer_identity_changed", "Peer fingerprint does not match its certificate");
            }
            String name = sanitizeName(Json.optionalString(info, "name", "Device"));
            return new Peer(fingerprint, name, host, port, System.currentTimeMillis(), true);
        } catch (XsendException e) {
            throw e;
        } catch (IOException e) {
            throw new XsendException("network_error", "Probe failed", e);
        }
    }

    Peer pair(Peer target, Consumer<String> onSecurityCode) throws XsendException {
        if (target == null || target.getHost() == null || target.getPort() < 1) {
            throw new XsendException("bad_message", "Missing target");
        }
        try (SSLSocket socket = TlsSupport.connect(sslContext, target.getHost(), target.getPort(), CONNECT_TIMEOUT_MS, 30_000)) {
            String tlsFingerprint = TlsSupport.peerCertificateFingerprint(socket);
            if (!tlsFingerprint.equals(target.getFingerprint())) {
                throw new XsendException("peer_identity_changed", "Peer certificate changed; pair again");
            }
            X509Certificate serverCertificate = TlsSupport.peerCertificate(socket);
            FrameChannel channel = new FrameChannel(socket);
            String clientNonce = CryptoUtil.randomNonce();
            JsonObject hello = new JsonObject();
            hello.addProperty("type", "hello");
            hello.addProperty("v", Protocol.VERSION);
            hello.addProperty("mode", "pair");
            hello.addProperty("name", deviceName);
            hello.addProperty("cert", identity.getCertificateBase64());
            hello.addProperty("nonce", clientNonce);
            channel.writeJson(hello);

            JsonObject challenge = readMessage(channel);
            if (!"challenge".equals(Json.string(challenge, "type"))) {
                throw new XsendException("bad_message", "Expected challenge");
            }
            if (Json.integer(challenge, "v") != Protocol.VERSION) {
                throw new XsendException("protocol_version", "Protocol mismatch");
            }
            String serverFingerprint = Json.string(challenge, "fingerprint");
            if (!serverFingerprint.equals(tlsFingerprint)) {
                throw new XsendException("peer_identity_changed", "Challenge fingerprint does not match TLS certificate");
            }
            String serverName = sanitizeName(Json.optionalString(challenge, "name", target.getName()));
            String serverNonce = Json.string(challenge, "nonce");
            if (CryptoUtil.decodeBase64Url(serverNonce).length != 32) {
                throw new XsendException("bad_message", "Invalid server nonce");
            }
            String securityCode = CryptoUtil.securityCode(serverFingerprint, identity.getFingerprint(), serverNonce, clientNonce);
            if (onSecurityCode != null) onSecurityCode.accept(securityCode);
            byte[] signature = CryptoUtil.sign(identity.getPrivateKey(),
                    Transcripts.auth("pair", serverFingerprint, identity.getFingerprint(), serverNonce, clientNonce));
            JsonObject auth = new JsonObject();
            auth.addProperty("type", "auth");
            auth.addProperty("signature", Base64.getEncoder().encodeToString(signature));
            channel.writeJson(auth);

            JsonObject result = readMessage(channel);
            if (!"pair_result".equals(Json.string(result, "type")) || !Json.bool(result, "accepted", false)) {
                throw new XsendException("pair_rejected", "Pairing was not accepted");
            }
            byte[] acceptSignature = CryptoUtil.decodeBase64(Json.string(result, "signature"));
            if (!CryptoUtil.verify(serverCertificate.getPublicKey(),
                    Transcripts.pairAccept(serverFingerprint, identity.getFingerprint(), serverNonce, clientNonce),
                    acceptSignature)) {
                throw new XsendException("bad_auth", "Receiver pairing signature is invalid");
            }
            return new Peer(serverFingerprint, serverName, target.getHost(), target.getPort(),
                    System.currentTimeMillis(), target.isManual());
        } catch (XsendException e) {
            throw e;
        } catch (IOException e) {
            throw new XsendException("network_error", "Pairing connection failed", e);
        }
    }

    List<TransferModels.CompletedFile> send(Peer target, String transferId, List<SourceFile> files,
                                            ProgressCallback progress) throws XsendException {
        if (target == null || target.getHost() == null || target.getPort() < 1) {
            throw new XsendException("bad_message", "Missing target");
        }
        if (transferId == null || !transferId.matches(Protocol.ID_PATTERN)) {
            throw new XsendException("bad_message", "Invalid transfer id");
        }
        List<SendFile> sendFiles = validateSourceFiles(files);
        long totalBytes = 0L;
        for (SendFile file : sendFiles) totalBytes = safeAdd(totalBytes, file.source.getSize());

        try (SSLSocket socket = TlsSupport.connect(sslContext, target.getHost(), target.getPort(), CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS)) {
            String tlsFingerprint = TlsSupport.peerCertificateFingerprint(socket);
            if (!tlsFingerprint.equals(target.getFingerprint())) {
                throw new XsendException("peer_identity_changed", "Peer certificate changed; pair again");
            }
            FrameChannel channel = new FrameChannel(socket);
            String clientNonce = CryptoUtil.randomNonce();
            JsonObject hello = new JsonObject();
            hello.addProperty("type", "hello");
            hello.addProperty("v", Protocol.VERSION);
            hello.addProperty("mode", "trusted");
            hello.addProperty("name", deviceName);
            hello.addProperty("cert", identity.getCertificateBase64());
            hello.addProperty("nonce", clientNonce);
            channel.writeJson(hello);

            JsonObject challenge = readMessage(channel);
            if (!"challenge".equals(Json.string(challenge, "type"))) {
                throw new XsendException("bad_message", "Expected challenge");
            }
            String serverFingerprint = Json.string(challenge, "fingerprint");
            if (!serverFingerprint.equals(tlsFingerprint)) {
                throw new XsendException("peer_identity_changed", "Challenge fingerprint mismatch");
            }
            String serverNonce = Json.string(challenge, "nonce");
            if (CryptoUtil.decodeBase64Url(serverNonce).length != 32) {
                throw new XsendException("bad_message", "Invalid server nonce");
            }
            byte[] signature = CryptoUtil.sign(identity.getPrivateKey(),
                    Transcripts.auth("trusted", serverFingerprint, identity.getFingerprint(), serverNonce, clientNonce));
            JsonObject auth = new JsonObject();
            auth.addProperty("type", "auth");
            auth.addProperty("signature", Base64.getEncoder().encodeToString(signature));
            channel.writeJson(auth);
            JsonObject trusted = readMessage(channel);
            if (!"trusted_ok".equals(Json.string(trusted, "type"))) {
                throw new XsendException("bad_message", "Expected trusted_ok");
            }

            JsonObject offer = new JsonObject();
            offer.addProperty("type", "offer");
            offer.addProperty("transferId", transferId);
            JsonArray offerFiles = new JsonArray();
            for (SendFile file : sendFiles) {
                JsonObject item = new JsonObject();
                item.addProperty("id", file.id);
                item.addProperty("path", file.path);
                item.addProperty("size", file.source.getSize());
                offerFiles.add(item);
            }
            offer.add("files", offerFiles);
            channel.writeJson(offer);

            JsonObject accept = readMessage(channel);
            if (!"accept".equals(Json.string(accept, "type"))) {
                throw new XsendException("bad_message", "Expected accept");
            }
            Map<String, AcceptEntry> accepts = parseAccept(accept, sendFiles);
            long transferred = 0L;
            for (SendFile file : sendFiles) {
                AcceptEntry entry = accepts.get(file.id);
                if (entry == null) throw new XsendException("bad_message", "Missing accept entry");
                if (entry.done) transferred = safeAdd(transferred, file.source.getSize());
                else transferred = safeAdd(transferred, Math.min(entry.offset, file.source.getSize()));
            }
            long startedAt = System.currentTimeMillis();
            AtomicLong lastEmit = new AtomicLong(0L);
            emitProgress(progress, transferred, totalBytes, "", startedAt, lastEmit, true);
            List<TransferModels.CompletedFile> completed = new ArrayList<>();

            for (SendFile file : sendFiles) {
                AcceptEntry entry = accepts.get(file.id);
                if (entry.done) {
                    String path = entry.path == null ? file.path : entry.path;
                    completed.add(new TransferModels.CompletedFile(file.id, path, file.source.getSize()));
                    continue;
                }
                JsonObject begin = new JsonObject();
                begin.addProperty("type", "file_begin");
                begin.addProperty("id", file.id);
                channel.writeJson(begin);
                JsonObject ready = readMessage(channel);
                if (!"file_ready".equals(Json.string(ready, "type"))) {
                    throw new XsendException("bad_message", "Expected file_ready");
                }
                long offset = Json.longValue(ready, "offset");
                if (offset < 0 || offset > file.source.getSize()) {
                    throw new XsendException("bad_message", "Receiver returned an invalid resume offset");
                }
                if (offset != entry.offset) {
                    long previous = Math.min(entry.offset, file.source.getSize());
                    transferred = Math.max(0L, transferred - previous + offset);
                }
                emitProgress(progress, transferred, totalBytes, file.path, startedAt, lastEmit, true);

                String digestHex;
                long sent = offset;
                try (InputStream input = file.source.open()) {
                    MessageDigest digest = sha256();
                    byte[] buffer = new byte[Protocol.MAX_DATA_FRAME];
                    long skipped = 0L;
                    while (skipped < offset) {
                        int wanted = (int) Math.min(buffer.length, offset - skipped);
                        int read = input.read(buffer, 0, wanted);
                        if (read < 0) throw new XsendException("source_changed", "Source file became shorter");
                        digest.update(buffer, 0, read);
                        skipped += read;
                    }
                    while (sent < file.source.getSize()) {
                        int wanted = (int) Math.min(buffer.length, file.source.getSize() - sent);
                        int read = input.read(buffer, 0, wanted);
                        if (read < 0) throw new XsendException("source_changed", "Source file became shorter");
                        digest.update(buffer, 0, read);
                        channel.writeData(buffer, 0, read);
                        sent += read;
                        transferred += read;
                        emitProgress(progress, transferred, totalBytes, file.path, startedAt, lastEmit, false);
                    }
                    digestHex = CryptoUtil.hex(digest.digest());
                }
                JsonObject end = new JsonObject();
                end.addProperty("type", "file_end");
                end.addProperty("id", file.id);
                end.addProperty("sha256", digestHex);
                channel.writeJson(end);
                JsonObject result = readMessage(channel);
                if (!"file_result".equals(Json.string(result, "type"))) {
                    throw new XsendException("bad_message", "Expected file_result");
                }
                if (!Json.bool(result, "ok", false)) {
                    String error = Json.optionalString(result, "error", "file_failed");
                    throw new XsendException(error, "Receiver rejected file: " + file.path);
                }
                String finalPath = Json.optionalString(result, "path", file.path);
                completed.add(new TransferModels.CompletedFile(file.id, finalPath, file.source.getSize()));
                emitProgress(progress, transferred, totalBytes, file.path, startedAt, lastEmit, true);
            }

            JsonObject complete = new JsonObject();
            complete.addProperty("type", "complete");
            complete.addProperty("transferId", transferId);
            channel.writeJson(complete);
            JsonObject done = readMessage(channel);
            if (!"transfer_done".equals(Json.string(done, "type"))) {
                throw new XsendException("bad_message", "Expected transfer_done");
            }
            List<TransferModels.CompletedFile> authoritative = parseCompleted(done, completed);
            emitProgress(progress, totalBytes, totalBytes, "", startedAt, lastEmit, true);
            return authoritative;
        } catch (XsendException e) {
            throw e;
        } catch (EOFException e) {
            throw new XsendException("connection_closed", "Connection closed during transfer", e);
        } catch (IOException e) {
            throw new XsendException("network_error", "Transfer connection failed", e);
        }
    }

    private static List<SendFile> validateSourceFiles(List<SourceFile> files) throws XsendException {
        if (files == null || files.isEmpty()) throw new XsendException("no_files", "No files to send");
        if (files.size() > Protocol.MAX_FILES_PER_OFFER) throw new XsendException("bad_message", "Too many files");
        List<SendFile> result = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        Set<String> paths = new HashSet<>();
        for (SourceFile source : files) {
            if (source == null) throw new XsendException("bad_message", "Null source file");
            String id = source.getId();
            if (id == null || !id.matches(Protocol.ID_PATTERN)) throw new XsendException("bad_message", "Invalid file id");
            String path = PathSafety.normalizeRelativePath(source.getRelativePath());
            if (!ids.add(id)) throw new XsendException("bad_message", "Duplicate file id");
            if (!paths.add(path)) throw new XsendException("invalid_path", "Duplicate relative path");
            if (source.getSize() < 0) throw new XsendException("bad_message", "Negative file size");
            result.add(new SendFile(source, id, path));
        }
        return result;
    }

    private static Map<String, AcceptEntry> parseAccept(JsonObject accept, List<SendFile> files) throws XsendException {
        JsonElement element = accept.get("files");
        if (element == null || !element.isJsonArray()) throw new XsendException("bad_message", "Missing accept files");
        Map<String, AcceptEntry> result = new HashMap<>();
        for (JsonElement item : element.getAsJsonArray()) {
            if (!item.isJsonObject()) throw new XsendException("bad_message", "Invalid accept entry");
            JsonObject object = item.getAsJsonObject();
            String id = Json.string(object, "id");
            long offset = Json.longValue(object, "offset");
            boolean done = Json.bool(object, "done", false);
            String path = Json.optionalString(object, "path", null);
            if (offset < 0) throw new XsendException("bad_message", "Negative resume offset");
            result.put(id, new AcceptEntry(offset, done, path));
        }
        return result;
    }

    private static List<TransferModels.CompletedFile> parseCompleted(JsonObject done,
                                                                      List<TransferModels.CompletedFile> fallback) throws XsendException {
        JsonElement element = done.get("files");
        if (element == null || !element.isJsonArray()) return fallback;
        List<TransferModels.CompletedFile> result = new ArrayList<>();
        for (JsonElement item : element.getAsJsonArray()) {
            if (!item.isJsonObject()) continue;
            JsonObject object = item.getAsJsonObject();
            result.add(new TransferModels.CompletedFile(
                    Json.string(object, "id"), Json.string(object, "path"), Json.longValue(object, "size")));
        }
        return result.isEmpty() ? fallback : result;
    }

    private static JsonObject readMessage(FrameChannel channel) throws IOException, XsendException {
        JsonObject object = channel.readFrame().json();
        if ("error".equals(Json.string(object, "type"))) {
            String code = Json.optionalString(object, "code", "remote_error");
            String message = Json.optionalString(object, "message", "Remote device rejected the request");
            throw new XsendException(code, message);
        }
        return object;
    }

    private static MessageDigest sha256() throws XsendException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new XsendException("crypto_error", "SHA-256 is unavailable", e);
        }
    }

    private static void emitProgress(ProgressCallback callback, long transferred, long total, String file,
                                     long startedAt, AtomicLong lastEmit, boolean force) {
        if (callback == null) return;
        long now = System.currentTimeMillis();
        long last = lastEmit.get();
        if (!force && now - last < 200L) return;
        if (lastEmit.compareAndSet(last, now) || force) {
            callback.onProgress(transferred, total, file);
        }
    }

    private static long safeAdd(long a, long b) throws XsendException {
        if (b > 0 && a > Long.MAX_VALUE - b) throw new XsendException("bad_message", "Size overflow");
        return a + b;
    }

    private static String sanitizeName(String name) {
        if (name == null) return "Device";
        String cleaned = name.replaceAll("[\\p{Cntrl}]", "").trim();
        if (cleaned.isEmpty()) return "Device";
        return cleaned.length() > Protocol.MAX_NAME_LENGTH ? cleaned.substring(0, Protocol.MAX_NAME_LENGTH) : cleaned;
    }

    private static final class SendFile {
        final SourceFile source;
        final String id;
        final String path;
        SendFile(SourceFile source, String id, String path) {
            this.source = source;
            this.id = id;
            this.path = path;
        }
    }

    private static final class AcceptEntry {
        final long offset;
        final boolean done;
        final String path;
        AcceptEntry(long offset, boolean done, String path) {
            this.offset = offset;
            this.done = done;
            this.path = path;
        }
    }
}
