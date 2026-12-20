package io.github.xsend.core;

public final class TrustedPeer {
    public String fingerprint;
    public String name;
    public long pairedAtMillis;

    public TrustedPeer() {}

    public TrustedPeer(String fingerprint, String name, long pairedAtMillis) {
        this.fingerprint = fingerprint;
        this.name = name;
        this.pairedAtMillis = pairedAtMillis;
    }
}
