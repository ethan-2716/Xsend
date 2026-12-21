package io.github.xsend.core.web;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.xsend.core.CryptoUtil;
import io.github.xsend.core.PathSafety;
import io.github.xsend.core.XsendException;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class WebUploads {
    static final int MAX_FILES_PER_TASK = 5000;
    private static final Gson GSON = new Gson();
    private final Path receiveRoot;
    private final Runnable onChanged;
    private final Object lock = new Object();
    private final Map<String, Task> tasks = new LinkedHashMap<>();

    WebUploads(Path receiveRoot, Runnable onChanged) {
        this.receiveRoot = receiveRoot.toAbsolutePath().normalize();
        this.onChanged = onChanged;
    }

    List<BeginEntry> begin(String sessionId, String taskId, List<FileSpec> specs) throws WebHttpException {
        if (sessionId == null || taskId == null || specs == null || specs.isEmpty() || specs.size() > MAX_FILES_PER_TASK) {
            throw new WebHttpException(400, "bad_request", "Invalid upload task");
        }
        try {
            Files.createDirectories(receiveRoot);
            Path realRoot = receiveRoot.toRealPath();
            List<FileSpec> normalized = new ArrayList<>();
            Set<String> ids = new HashSet<>();
            Set<String> paths = new HashSet<>();
            for (FileSpec spec : specs) {
                if (spec == null || spec.id == null || !spec.id.matches("[A-Za-z0-9_-]{1,64}") || spec.size < 0) {
                    throw new WebHttpException(400, "bad_request", "Invalid upload file");
                }
                String path = PathSafety.normalizeRelativePath(spec.path);
                if (!ids.add(spec.id) || !paths.add(path)) {
                    throw new WebHttpException(400, "bad_request", "Duplicate upload file");
                }
                normalized.add(new FileSpec(spec.id, path, spec.size));
            }
            String signature = manifestSignature(normalized);
            Path incomingDir = realRoot.resolve(".xsend").resolve("web").resolve(sessionId).resolve(taskId).normalize();
            Path finalRoot = realRoot.resolve("Web").resolve(taskId).normalize();
            if (!incomingDir.startsWith(realRoot) || !finalRoot.startsWith(realRoot)) {
                throw new WebHttpException(400, "invalid_path", "Invalid upload path");
            }
            synchronized (lock) {
                String key = sessionId + ":" + taskId;
                Task task = tasks.get(key);
                if (task != null && !task.signature.equals(signature)) {
                    throw new WebHttpException(409, "task_mismatch", "Upload task ID was reused with a different manifest");
                }
                if (task == null) {
                    task = new Task(key, sessionId, taskId, signature, incomingDir, finalRoot);
                    tasks.put(key, task);
                }
                task.incomingDir = incomingDir;
                task.touchedAtMillis = System.currentTimeMillis();
                List<BeginEntry> result = new ArrayList<>();
                for (FileSpec spec : normalized) {
                    FileState state = task.files.get(spec.id);
                    if (state == null) {
                        state = inspectFile(incomingDir, realRoot, spec);
                        task.files.put(spec.id, state);
                    } else if (state.size != spec.size) {
                        throw new WebHttpException(409, "task_mismatch", "Upload file size changed");
                    }
                    result.add(new BeginEntry(state.id, state.offset, state.done, state.finalPath, state.size));
                }
                notifyChanged();
                return result;
            }
        } catch (WebHttpException e) {
            throw e;
        } catch (XsendException e) {
            throw new WebHttpException(400, e.getCode(), e.getMessage());
        } catch (IOException e) {
            throw new WebHttpException(500, "io_error", "Could not prepare upload directory");
        }
    }

    UploadResult upload(String sessionId, String taskId, String fileId, long offset, long contentLength,
                        InputStream body) throws WebHttpException {
        FileState state;
        Task task;
        synchronized (lock) {
            task = tasks.get(sessionId + ":" + taskId);
            if (task == null) throw new WebHttpException(404, "unknown_task", "Upload task not found");
            state = task.files.get(fileId);
            if (state == null) throw new WebHttpException(404, "unknown_file", "Upload file not found");
        }
        if (state.done) {
            throw new WebHttpException(409, "already_done", "File is already complete at " + state.finalPath);
        }
        if (contentLength < 0 || offset < 0 || offset > state.size) {
            throw new WebHttpException(400, "bad_request", "Invalid upload offset");
        }
        synchronized (lock) { task.touchedAtMillis = System.currentTimeMillis(); }
        return receive(state, task, offset, contentLength, body);
    }

    private UploadResult receive(FileState state, Task task, long offset, long contentLength, InputStream body)
            throws WebHttpException {
        Path part = state.part;
        try {
            Files.createDirectories(part.getParent());
            long current = Files.isRegularFile(part) ? Files.size(part) : 0L;
            if (current > state.size) {
                Files.deleteIfExists(part);
                current = 0L;
            }
            if (offset != current) {
                state.offset = current;
                state.transferred = current;
                state.updatedAtMillis = System.currentTimeMillis();
                notifyChanged();
                throw new WebHttpException(409, "offset_mismatch", Long.toString(current));
            }
            long remaining = state.size - offset;
            if (contentLength != remaining) {
                throw new WebHttpException(400, "content_length_mismatch", "Expected " + remaining + " bytes");
            }
            MessageDigest digest;
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new WebHttpException(500, "crypto_error", "SHA-256 is unavailable");
            }
            seedDigest(part, offset, digest);
            state.status = "RECEIVING";
            state.message = "";
            state.offset = offset;
            state.transferred = offset;
            state.updatedAtMillis = System.currentTimeMillis();
            notifyChanged();

            byte[] buffer = new byte[64 * 1024];
            long readTotal = 0L;
            long lastNotify = System.currentTimeMillis();
            try (FileOutputStream output = new FileOutputStream(part.toFile(), true)) {
                while (readTotal < remaining) {
                    int wanted = (int) Math.min(buffer.length, remaining - readTotal);
                    if (task.cancelled) throw new IOException("Upload session revoked");
                    int read = body.read(buffer, 0, wanted);
                    if (read < 0) {
                        state.status = "INTERRUPTED";
                        state.message = "Upload connection closed";
                        state.transferred = offset + readTotal;
                        state.offset = offset + readTotal;
                        state.updatedAtMillis = System.currentTimeMillis();
                        notifyChanged();
                        throw new IOException("Upload ended before Content-Length");
                    }
                    output.write(buffer, 0, read);
                    digest.update(buffer, 0, read);
                    readTotal += read;
                    long now = System.currentTimeMillis();
                    if (now - lastNotify > 250L) {
                        state.transferred = offset + readTotal;
                        state.offset = offset + readTotal;
                        state.updatedAtMillis = now;
                        lastNotify = now;
                        notifyChanged();
                    }
                }
            }
            if (task.cancelled) throw new WebHttpException(403, "session_revoked", "Upload session was revoked");
            if (Files.size(part) != state.size) {
                throw new IOException("Uploaded size does not match manifest");
            }
            String sha256 = CryptoUtil.hex(digest.digest());
            Path destination = PathSafety.uniqueDestination(task.finalRoot, state.path);
            Files.createDirectories(destination.getParent());
            try {
                Files.move(part, destination, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailure) {
                Files.move(part, destination);
            }
            // Use the real root for marker paths so checks remain stable on Windows short paths.
            Path realRoot = receiveRoot.toRealPath();
            String relative = PathSafety.toRelativePortablePath(realRoot, destination);
            writeDoneMarker(task.incomingDir, state.id, state.size, relative);
            state.done = true;
            state.finalPath = relative;
            state.offset = state.size;
            state.transferred = state.size;
            state.status = "DONE";
            state.message = "";
            state.updatedAtMillis = System.currentTimeMillis();
            notifyChanged();
            return new UploadResult(state.id, relative, state.size, sha256);
        } catch (WebHttpException e) {
            throw e;
        } catch (XsendException e) {
            state.status = "FAILED";
            state.message = e.getMessage();
            state.updatedAtMillis = System.currentTimeMillis();
            notifyChanged();
            throw new WebHttpException(500, "io_error", e.getMessage());
        } catch (IOException e) {
            if (!"INTERRUPTED".equals(state.status)) {
                state.status = "FAILED";
                state.message = "Upload failed";
                state.offset = safeFileSize(part);
                state.transferred = state.offset;
                state.updatedAtMillis = System.currentTimeMillis();
                notifyChanged();
            }
            throw new WebHttpException(400, "upload_interrupted", "Upload did not complete");
        }
    }

    List<WebEntrySnapshot.Upload> snapshot() {
        return snapshot(null);
    }

    List<WebEntrySnapshot.Upload> snapshot(String sessionId) {
        List<WebEntrySnapshot.Upload> result = new ArrayList<>();
        synchronized (lock) {
            for (Task task : tasks.values()) {
                if (sessionId != null && !task.sessionId.equals(sessionId)) continue;
                for (FileState state : task.files.values()) {
                    result.add(new WebEntrySnapshot.Upload(task.taskId, state.id, state.path, state.size,
                            state.transferred, state.status, state.message, state.updatedAtMillis));
                }
            }
        }
        return result;
    }

    void clearSession(String sessionId) {
        if (sessionId == null) return;
        synchronized (lock) {
            for (Task task : tasks.values()) {
                if (task.sessionId.equals(sessionId)) task.cancelled = true;
            }
            tasks.entrySet().removeIf(entry -> entry.getValue().sessionId.equals(sessionId));
        }
        Path sessionDir = receiveRoot.resolve(".xsend").resolve("web").resolve(sessionId).normalize();
        if (sessionDir.startsWith(receiveRoot)) deleteQuietly(sessionDir);
        notifyChanged();
    }

    void clearAll() {
        List<String> sessions = new ArrayList<>();
        synchronized (lock) {
            for (Task task : tasks.values()) {
                task.cancelled = true;
                sessions.add(task.sessionId);
            }
            tasks.clear();
        }
        for (String session : new HashSet<>(sessions)) clearSession(session);
    }

    private FileState inspectFile(Path incomingDir, Path realRoot, FileSpec spec) throws IOException {
        FileState state = new FileState(spec.id, spec.path, spec.size);
        state.part = incomingDir.resolve(spec.id + ".part");
        state.marker = incomingDir.resolve(spec.id + ".done");
        String donePath = readDoneMarker(state.marker, spec.size);
        if (donePath != null) {
            try {
                Path target = PathSafety.resolveUnderRoot(realRoot, donePath);
                if (Files.isRegularFile(target) && Files.size(target) == spec.size) {
                    state.done = true;
                    state.finalPath = donePath;
                    state.offset = spec.size;
                    state.transferred = spec.size;
                    state.status = "DONE";
                    return state;
                }
            } catch (Exception ignored) {}
        }
        Files.createDirectories(incomingDir);
        long current = Files.isRegularFile(state.part) ? Files.size(state.part) : 0L;
        if (current > spec.size) {
            Files.deleteIfExists(state.part);
            current = 0L;
        }
        state.offset = current;
        state.transferred = current;
        state.status = current > 0 ? "READY" : "NEW";
        state.updatedAtMillis = System.currentTimeMillis();
        return state;
    }

    private String readDoneMarker(Path marker, long expectedSize) {
        if (!Files.isRegularFile(marker)) return null;
        try {
            JsonObject object = JsonParser.parseString(new String(Files.readAllBytes(marker), StandardCharsets.UTF_8)).getAsJsonObject();
            long size = object.get("size").getAsLong();
            String path = PathSafety.normalizeRelativePath(object.get("path").getAsString());
            return size == expectedSize ? path : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static void writeDoneMarker(Path incomingDir, String id, long size, String relativePath) throws IOException {
        Files.createDirectories(incomingDir);
        JsonObject object = new JsonObject();
        object.addProperty("id", id);
        object.addProperty("size", size);
        object.addProperty("path", relativePath);
        Path marker = incomingDir.resolve(id + ".done");
        Path tmp = incomingDir.resolve(id + ".done.tmp");
        Files.write(tmp, GSON.toJson(object).getBytes(StandardCharsets.UTF_8));
        try {
            Files.move(tmp, marker, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(tmp, marker, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void seedDigest(Path part, long offset, MessageDigest digest) throws IOException {
        if (offset <= 0 || !Files.isRegularFile(part)) return;
        long remaining = offset;
        try (InputStream input = Files.newInputStream(part)) {
            byte[] buffer = new byte[64 * 1024];
            while (remaining > 0) {
                int read = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (read < 0) throw new IOException("Partial file is shorter than offset");
                digest.update(buffer, 0, read);
                remaining -= read;
            }
        }
    }

    private static String manifestSignature(List<FileSpec> specs) {
        StringBuilder builder = new StringBuilder();
        for (FileSpec spec : specs) {
            builder.append(spec.id).append('\0').append(spec.path).append('\0').append(spec.size).append('\n');
        }
        return CryptoUtil.sha256Hex(builder.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static long safeFileSize(Path path) {
        try { return Files.isRegularFile(path) ? Files.size(path) : 0L; }
        catch (IOException e) { return 0L; }
    }

    private static void deleteQuietly(Path directory) {
        if (!Files.exists(directory)) return;
        try (java.util.stream.Stream<Path> stream = Files.walk(directory)) {
            stream.sorted(Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    private void notifyChanged() {
        if (onChanged != null) onChanged.run();
    }

    static final class FileSpec {
        final String id;
        final String path;
        final long size;
        FileSpec(String id, String path, long size) {
            this.id = id;
            this.path = path;
            this.size = size;
        }
    }

    static final class BeginEntry {
        final String id;
        final long offset;
        final boolean done;
        final String path;
        final long size;
        BeginEntry(String id, long offset, boolean done, String path, long size) {
            this.id = id;
            this.offset = offset;
            this.done = done;
            this.path = path;
            this.size = size;
        }
    }

    static final class UploadResult {
        final String id;
        final String path;
        final long size;
        final String sha256;
        UploadResult(String id, String path, long size, String sha256) {
            this.id = id;
            this.path = path;
            this.size = size;
            this.sha256 = sha256;
        }
    }

    private static final class Task {
        final String key;
        final String sessionId;
        final String taskId;
        final String signature;
        final Path finalRoot;
        Path incomingDir;
        long touchedAtMillis;
        volatile boolean cancelled;
        final Map<String, FileState> files = new LinkedHashMap<>();
        Task(String key, String sessionId, String taskId, String signature, Path incomingDir, Path finalRoot) {
            this.key = key;
            this.sessionId = sessionId;
            this.taskId = taskId;
            this.signature = signature;
            this.incomingDir = incomingDir;
            this.finalRoot = finalRoot;
        }
    }

    private static final class FileState {
        final String id;
        final String path;
        final long size;
        Path part;
        Path marker;
        volatile long offset;
        volatile long transferred;
        volatile long updatedAtMillis;
        volatile boolean done;
        volatile String finalPath;
        volatile String status = "NEW";
        volatile String message = "";
        FileState(String id, String path, long size) {
            this.id = id;
            this.path = path;
            this.size = size;
        }
    }
}
