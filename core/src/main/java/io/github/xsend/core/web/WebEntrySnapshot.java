package io.github.xsend.core.web;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class WebEntrySnapshot {
    private final boolean enabled;
    private final int port;
    private final String entryToken;
    private final long entryTokenExpiresAtMillis;
    private final List<String> entryUrls;
    private final List<PendingRequest> pendingRequests;
    private final List<Session> sessions;
    private final List<Share> shares;
    private final List<Upload> uploads;

    public WebEntrySnapshot(boolean enabled, int port, String entryToken, long entryTokenExpiresAtMillis,
                            List<String> entryUrls, List<PendingRequest> pendingRequests,
                            List<Session> sessions, List<Share> shares, List<Upload> uploads) {
        this.enabled = enabled;
        this.port = port;
        this.entryToken = entryToken;
        this.entryTokenExpiresAtMillis = entryTokenExpiresAtMillis;
        this.entryUrls = Collections.unmodifiableList(new ArrayList<>(entryUrls));
        this.pendingRequests = Collections.unmodifiableList(new ArrayList<>(pendingRequests));
        this.sessions = Collections.unmodifiableList(new ArrayList<>(sessions));
        this.shares = Collections.unmodifiableList(new ArrayList<>(shares));
        this.uploads = Collections.unmodifiableList(new ArrayList<>(uploads));
    }

    public boolean isEnabled() { return enabled; }
    public int getPort() { return port; }
    public String getEntryToken() { return entryToken; }
    public long getEntryTokenExpiresAtMillis() { return entryTokenExpiresAtMillis; }
    public List<String> getEntryUrls() { return entryUrls; }
    public List<PendingRequest> getPendingRequests() { return pendingRequests; }
    public List<Session> getSessions() { return sessions; }
    public List<Share> getShares() { return shares; }
    public List<Upload> getUploads() { return uploads; }

    public static final class PendingRequest {
        private final String requestId;
        private final String label;
        private final String securityCode;
        private final long createdAtMillis;

        public PendingRequest(String requestId, String label, String securityCode, long createdAtMillis) {
            this.requestId = requestId;
            this.label = label;
            this.securityCode = securityCode;
            this.createdAtMillis = createdAtMillis;
        }
        public String getRequestId() { return requestId; }
        public String getLabel() { return label; }
        public String getSecurityCode() { return securityCode; }
        public long getCreatedAtMillis() { return createdAtMillis; }
    }

    public static final class Session {
        private final String id;
        private final String label;
        private final long createdAtMillis;
        private final long lastSeenMillis;
        public Session(String id, String label, long createdAtMillis, long lastSeenMillis) {
            this.id = id;
            this.label = label;
            this.createdAtMillis = createdAtMillis;
            this.lastSeenMillis = lastSeenMillis;
        }
        public String getId() { return id; }
        public String getLabel() { return label; }
        public long getCreatedAtMillis() { return createdAtMillis; }
        public long getLastSeenMillis() { return lastSeenMillis; }
    }

    public static final class Share {
        private final String id;
        private final String path;
        private final long size;
        public Share(String id, String path, long size) {
            this.id = id;
            this.path = path;
            this.size = size;
        }
        public String getId() { return id; }
        public String getPath() { return path; }
        public long getSize() { return size; }
    }

    public static final class Upload {
        private final String taskId;
        private final String fileId;
        private final String path;
        private final long size;
        private final long transferred;
        private final String status;
        private final String message;
        private final long updatedAtMillis;
        public Upload(String taskId, String fileId, String path, long size, long transferred,
                      String status, String message, long updatedAtMillis) {
            this.taskId = taskId;
            this.fileId = fileId;
            this.path = path;
            this.size = size;
            this.transferred = transferred;
            this.status = status;
            this.message = message;
            this.updatedAtMillis = updatedAtMillis;
        }
        public String getTaskId() { return taskId; }
        public String getFileId() { return fileId; }
        public String getPath() { return path; }
        public long getSize() { return size; }
        public long getTransferred() { return transferred; }
        public String getStatus() { return status; }
        public String getMessage() { return message; }
        public long getUpdatedAtMillis() { return updatedAtMillis; }
    }
}
