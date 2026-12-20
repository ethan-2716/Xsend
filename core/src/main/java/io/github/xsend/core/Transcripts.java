package io.github.xsend.core;

import java.nio.charset.StandardCharsets;

final class Transcripts {
    private Transcripts() {}

    static byte[] auth(String mode, String serverFingerprint, String clientFingerprint,
                       String serverNonce, String clientNonce) {
        return ("Xsend/v1/auth\n" + mode + "\n" + serverFingerprint + "\n" + clientFingerprint
                + "\n" + serverNonce + "\n" + clientNonce).getBytes(StandardCharsets.UTF_8);
    }

    static byte[] pairAccept(String serverFingerprint, String clientFingerprint,
                             String serverNonce, String clientNonce) {
        return ("Xsend/v1/pair-accept\n" + serverFingerprint + "\n" + clientFingerprint
                + "\n" + serverNonce + "\n" + clientNonce).getBytes(StandardCharsets.UTF_8);
    }
}
