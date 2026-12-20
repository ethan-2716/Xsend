package io.github.xsend.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class TransferModels {
    private TransferModels() {}

    public enum Direction { SEND, RECEIVE }
    public enum Status { STARTING, RUNNING, COMPLETED, FAILED, CANCELLED }

    public static final class CompletedFile {
        private final String id;
        private final String path;
        private final long size;

        public CompletedFile(String id, String path, long size) {
            this.id = id;
            this.path = path;
            this.size = size;
        }

        public String getId() { return id; }
        public String getPath() { return path; }
        public long getSize() { return size; }
    }

    public static final class TransferProgress {
        private final String transferId;
        private final String peerFingerprint;
        private final String peerName;
        private final Direction direction;
        private final Status status;
        private final long totalBytes;
        private final long transferredBytes;
        private final String currentFile;
        private final String message;
        private final List<CompletedFile> completedFiles;
        private final long startedAtMillis;
        private final long updatedAtMillis;

        public TransferProgress(String transferId, String peerFingerprint, String peerName,
                                Direction direction, Status status, long totalBytes,
                                long transferredBytes, String currentFile, String message,
                                List<CompletedFile> completedFiles, long startedAtMillis,
                                long updatedAtMillis) {
            this.transferId = transferId;
            this.peerFingerprint = peerFingerprint;
            this.peerName = peerName;
            this.direction = direction;
            this.status = status;
            this.totalBytes = totalBytes;
            this.transferredBytes = transferredBytes;
            this.currentFile = currentFile;
            this.message = message;
            this.completedFiles = completedFiles == null
                    ? Collections.<CompletedFile>emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(completedFiles));
            this.startedAtMillis = startedAtMillis;
            this.updatedAtMillis = updatedAtMillis;
        }

        public String getTransferId() { return transferId; }
        public String getPeerFingerprint() { return peerFingerprint; }
        public String getPeerName() { return peerName; }
        public Direction getDirection() { return direction; }
        public Status getStatus() { return status; }
        public long getTotalBytes() { return totalBytes; }
        public long getTransferredBytes() { return transferredBytes; }
        public String getCurrentFile() { return currentFile; }
        public String getMessage() { return message; }
        public List<CompletedFile> getCompletedFiles() { return completedFiles; }
        public long getStartedAtMillis() { return startedAtMillis; }
        public long getUpdatedAtMillis() { return updatedAtMillis; }

        public long getRemainingBytes() {
            return Math.max(0L, totalBytes - transferredBytes);
        }
    }
}
