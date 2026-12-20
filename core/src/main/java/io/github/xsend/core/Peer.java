package io.github.xsend.core;

public final class Peer {
    private final String fingerprint;
    private final String name;
    private final String host;
    private final int port;
    private final long lastSeenMillis;
    private final boolean manual;

    public Peer(String fingerprint, String name, String host, int port, long lastSeenMillis, boolean manual) {
        this.fingerprint = fingerprint;
        this.name = name;
        this.host = host;
        this.port = port;
        this.lastSeenMillis = lastSeenMillis;
        this.manual = manual;
    }

    public String getFingerprint() { return fingerprint; }
    public String getName() { return name; }
    public String getHost() { return host; }
    public int getPort() { return port; }
    public long getLastSeenMillis() { return lastSeenMillis; }
    public boolean isManual() { return manual; }

    public String shortId() {
        return fingerprint.length() <= 12 ? fingerprint : fingerprint.substring(0, 12);
    }
}
