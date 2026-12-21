package io.github.xsend.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import io.github.xsend.core.web.WebEntryServer;
import io.github.xsend.core.web.WebEntrySnapshot;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public final class XsendNode implements AutoCloseable {
    private final XsendConfig config;
    private final Identity identity;
    private final TrustStore trustStore;
    private final PeerDirectory peers = new PeerDirectory(8_000L);
    private XsendListener listener = new XsendListener() {};
    private ProtocolClient client;
    private ProtocolServer server;
    private DiscoveryService discovery;
    private WebEntryServer webEntry;
    private ScheduledExecutorService housekeeping;
    private volatile boolean running;

    public XsendNode(XsendConfig config) throws XsendException {
        if (config == null || config.dataDir == null || config.receiveDir == null) {
            throw new XsendException("bad_config", "dataDir and receiveDir are required");
        }
        this.config = config;
        if (config.deviceName == null || config.deviceName.trim().isEmpty()) config.deviceName = "Xsend Device";
        try {
            Files.createDirectories(config.dataDir);
            Files.createDirectories(config.receiveDir);
        } catch (IOException e) {
            throw new XsendException("io_error", "Could not create application directories", e);
        }
        this.identity = Identity.loadOrCreate(config.dataDir);
        this.trustStore = new TrustStore(config.dataDir.resolve("trusted-peers.json"));
        this.client = new ProtocolClient(identity, config.deviceName);
    }

    public synchronized void start(XsendListener listener) throws XsendException {
        if (running) return;
        this.listener = listener == null ? new XsendListener() {} : listener;
        try {
            server = new ProtocolServer(identity, trustStore, config.receiveDir, this.listener, config.transferPort);
            server.setAdvertisedName(config.deviceName);
            server.start();
            int actualPort = server.getPort();
            if (config.discoveryEnabled) {
                discovery = new DiscoveryService(config.discoveryPort, identity.getFingerprint(), config.deviceName,
                        actualPort, (fingerprint, name, host, port) -> {
                            long now = System.currentTimeMillis();
                            if (peers.upsertDiscovered(fingerprint, name, host, port, now)) notifyPeers();
                        });
                try {
                    discovery.start();
                } catch (XsendException discoveryFailure) {
                    // UDP discovery may be blocked or its port occupied. Keep the
                    // TLS server alive so the manual-IP path still works.
                    discovery = null;
                }
            }
            webEntry = new WebEntryServer(identity, config.deviceName, config.receiveDir, config.webEntryPort, () -> {
                XsendListener current = this.listener;
                if (current != null) {
                    try { current.onWebChanged(); } catch (RuntimeException ignored) {}
                }
            });
            housekeeping = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "xsend-housekeeping");
                t.setDaemon(true);
                return t;
            });
            housekeeping.scheduleWithFixedDelay(() -> {
                if (peers.expire(System.currentTimeMillis())) notifyPeers();
            }, 2, 2, TimeUnit.SECONDS);
            running = true;
            notifyPeers();
        } catch (XsendException e) {
            stopInternal();
            throw e;
        }
    }

    public synchronized void stop() {
        stopInternal();
    }

    private void stopInternal() {
        running = false;
        if (webEntry != null) webEntry.stop();
        if (discovery != null) discovery.stop();
        if (server != null) server.stop();
        if (housekeeping != null) housekeeping.shutdownNow();
        webEntry = null;
        discovery = null;
        server = null;
        housekeeping = null;
    }

    @Override
    public void close() {
        stop();
    }

    public Peer probeManual(String host, int port) throws XsendException {
        Peer peer = client.probe(host, port);
        if (peers.addManual(peer.getFingerprint(), peer.getName(), peer.getHost(), peer.getPort(), System.currentTimeMillis())) {
            notifyPeers();
        }
        return peer;
    }

    public Peer pair(Peer target, Consumer<String> onSecurityCode) throws XsendException {
        Peer result = client.pair(target, onSecurityCode);
        // The server persists its own side before appending pair_result. The sender
        // persists only after verifying the server's signature.
        trustStore.put(result.getFingerprint(), result.getName());
        listener.onTrustChanged();
        notifyPeers();
        return result;
    }

    public List<TransferModels.CompletedFile> sendFiles(Peer target, String transferId, List<SourceFile> files)
            throws XsendException {
        if (transferId == null || !transferId.matches(Protocol.ID_PATTERN)) {
            throw new XsendException("bad_message", "Invalid transfer id");
        }
        if (files == null || files.isEmpty()) {
            throw new XsendException("no_files", "No files to send");
        }
        long total = 0L;
        for (SourceFile file : files) {
            if (file == null || file.getSize() < 0 || total > Long.MAX_VALUE - file.getSize()) {
                throw new XsendException("bad_message", "Invalid total size");
            }
            total += file.getSize();
        }
        long startedAt = System.currentTimeMillis();
        long finalTotal = total;
        emit(new TransferModels.TransferProgress(transferId, target.getFingerprint(), target.getName(),
                TransferModels.Direction.SEND, TransferModels.Status.STARTING, finalTotal, 0L, "",
                "Connecting to " + target.getName(), java.util.Collections.emptyList(), startedAt, startedAt));
        int maxAttempts = 3;
        java.util.concurrent.atomic.AtomicLong lastTransferred = new java.util.concurrent.atomic.AtomicLong(0L);
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                List<TransferModels.CompletedFile> completed = client.send(target, transferId, files,
                        (transferred, totalBytes, currentFile) -> {
                            lastTransferred.set(transferred);
                            long now = System.currentTimeMillis();
                            emit(new TransferModels.TransferProgress(transferId, target.getFingerprint(), target.getName(),
                                    TransferModels.Direction.SEND, TransferModels.Status.RUNNING, totalBytes,
                                    transferred, currentFile, "Sending", java.util.Collections.emptyList(), startedAt, now));
                        });
                long now = System.currentTimeMillis();
                emit(new TransferModels.TransferProgress(transferId, target.getFingerprint(), target.getName(),
                        TransferModels.Direction.SEND, TransferModels.Status.COMPLETED, finalTotal, finalTotal, "",
                        "Transfer complete", completed, startedAt, now));
                return completed;
            } catch (XsendException e) {
                boolean retryable = isRetryable(e) && attempt < maxAttempts;
                if (retryable) {
                    long now = System.currentTimeMillis();
                    emit(new TransferModels.TransferProgress(transferId, target.getFingerprint(), target.getName(),
                            TransferModels.Direction.SEND, TransferModels.Status.RUNNING, finalTotal, lastTransferred.get(),
                            "", "Connection interrupted; resuming (" + attempt + "/" + maxAttempts + ")",
                            java.util.Collections.emptyList(), startedAt, now));
                    try {
                        Thread.sleep(600L * attempt);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new XsendException("cancelled", "Transfer was interrupted", interrupted);
                    }
                    continue;
                }
                long now = System.currentTimeMillis();
                TransferModels.Status status = "cancelled".equals(e.getCode())
                        ? TransferModels.Status.CANCELLED : TransferModels.Status.FAILED;
                emit(new TransferModels.TransferProgress(transferId, target.getFingerprint(), target.getName(),
                        TransferModels.Direction.SEND, status, finalTotal, lastTransferred.get(), "", e.getMessage(),
                        java.util.Collections.emptyList(), startedAt, now));
                throw e;
            }
        }
        throw new XsendException("network_error", "Transfer failed after retries");
    }

    private static boolean isRetryable(XsendException e) {
        return "network_error".equals(e.getCode()) || "connection_closed".equals(e.getCode());
    }

    public boolean resolvePairing(String requestId, boolean accepted) {
        return server != null && server.resolvePairing(requestId, accepted);
    }

    public List<Peer> getPeers() {
        return peers.snapshot();
    }

    public List<TrustedPeer> getTrustedPeers() {
        return trustStore.snapshot();
    }

    public boolean isTrusted(String fingerprint) {
        return trustStore.isTrusted(fingerprint);
    }

    public void forgetTrusted(String fingerprint) {
        trustStore.remove(fingerprint);
        listener.onTrustChanged();
        notifyPeers();
    }

    public void setWebEntryEnabled(boolean enabled) throws XsendException {
        if (webEntry == null) throw new XsendException("not_running", "Xsend node is not running");
        if (enabled == webEntry.isRunning()) return;
        if (enabled) webEntry.start();
        else webEntry.stop();
    }

    public WebEntrySnapshot getWebSnapshot() {
        if (webEntry != null) return webEntry.snapshot();
        return new WebEntrySnapshot(false, config.webEntryPort, null, 0L,
                java.util.Collections.emptyList(), java.util.Collections.emptyList(),
                java.util.Collections.emptyList(), java.util.Collections.emptyList(),
                java.util.Collections.emptyList());
    }

    public void regenerateWebEntryToken() {
        if (webEntry != null) webEntry.regenerateEntryToken();
    }

    public boolean resolveWebSession(String requestId, boolean accepted) {
        return webEntry != null && webEntry.resolveSession(requestId, accepted);
    }

    public boolean revokeWebSession(String sessionId) {
        return webEntry != null && webEntry.revokeSession(sessionId);
    }

    public void revokeAllWebSessions() {
        if (webEntry != null) webEntry.revokeAllSessions();
    }

    public void setWebShares(List<SourceFile> files) throws XsendException {
        if (webEntry == null) throw new XsendException("not_running", "Xsend node is not running");
        webEntry.setSharedFiles(files);
    }

    public void clearWebShares() {
        if (webEntry != null) webEntry.clearSharedFiles();
    }

    public String getFingerprint() { return identity.getFingerprint(); }
    public String getShortId() { return identity.shortId(); }
    public String getDeviceName() { return config.deviceName; }
    public int getTransferPort() { return server == null ? config.transferPort : server.getPort(); }
    public Path getReceiveRoot() { return config.receiveDir.toAbsolutePath().normalize(); }
    public static String newTransferId() { return UUID.randomUUID().toString(); }

    private void notifyPeers() {
        try {
            listener.onPeersChanged(peers.snapshot());
        } catch (RuntimeException ignored) {}
    }

    private void emit(TransferModels.TransferProgress progress) {
        try {
            listener.onTransferChanged(progress);
        } catch (RuntimeException ignored) {}
    }
}
