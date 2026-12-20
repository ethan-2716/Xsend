package io.github.xsend.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IdentityTest {
    @TempDir Path tempDir;

    @Test
    void identityIsStableAcrossLoads() throws Exception {
        Identity first = Identity.loadOrCreate(tempDir);
        byte[] data = "probe".getBytes(StandardCharsets.UTF_8);
        assertTrue(CryptoUtil.verify(first.getPublicKey(), data, CryptoUtil.sign(first.getPrivateKey(), data)));

        Identity second = Identity.loadOrCreate(tempDir);
        assertEquals(first.getFingerprint(), second.getFingerprint());
        assertEquals(64, first.getFingerprint().length());
        assertEquals(first.getCertificateBase64(), second.getCertificateBase64());
    }

    @Test
    void independentDevicesHaveDifferentFingerprints() throws Exception {
        Identity first = Identity.loadOrCreate(tempDir.resolve("a"));
        Identity second = Identity.loadOrCreate(tempDir.resolve("b"));
        assertNotEquals(first.getFingerprint(), second.getFingerprint());
    }
}
