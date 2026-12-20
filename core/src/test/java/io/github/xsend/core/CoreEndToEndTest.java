package io.github.xsend.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoreEndToEndTest {
    @TempDir Path tempDir;

    @Test
    void pairThenSendMultipleFilesAndFolders() throws Exception {
        NodeFixture a = startNode("Alice");
        NodeFixture b = startNode("Bob");
        try {
            Peer peer = probe(a, b);
            pair(a, b, peer);

            Path source = tempDir.resolve("source");
            Path folder = Files.createDirectories(source.resolve("folder").resolve("sub"));
            byte[] binary = randomBytes(2_500_000);
            Files.write(folder.resolve("data.bin"), binary);
            Files.writeString(folder.resolve("note.txt"), "hello from xsend");
            Files.writeString(source.resolve("single.txt"), "single file");
            List<SourceFile> files = LocalFiles.fromPaths(List.of(source.resolve("folder"), source.resolve("single.txt")));
            assertEquals(3, files.size());

            List<TransferModels.CompletedFile> completed = a.node.sendFiles(
                    peer, XsendNode.newTransferId(), files);
            assertEquals(3, completed.size());
            assertArrayEquals(binary, Files.readAllBytes(b.receiveRoot.resolve("folder/sub/data.bin")));
            assertEquals("hello from xsend", Files.readString(b.receiveRoot.resolve("folder/sub/note.txt")));
            assertEquals("single file", Files.readString(b.receiveRoot.resolve("single.txt")));
            assertTrue(a.node.isTrusted(b.node.getFingerprint()));
            assertTrue(b.node.isTrusted(a.node.getFingerprint()));
            assertTrue(b.listener.progress.stream().anyMatch(p -> p.getStatus() == TransferModels.Status.COMPLETED));
        } finally {
            close(a, b);
        }
    }

    @Test
    void largeFileIsStreamedAndResumableAfterInterruption() throws Exception {
        NodeFixture a = startNode("Sender");
        NodeFixture b = startNode("Receiver");
        try {
            Peer peer = probe(a, b);
            pair(a, b, peer);

            Path source = tempDir.resolve("movie.mp4");
            byte[] data = randomBytes(8_000_000);
            Files.write(source, data);
            List<SourceFile> files = LocalFiles.fromPaths(List.of(source));
            SourceFile only = files.get(0);
            String transferId = XsendNode.newTransferId();

            Path partial = b.receiveRoot.resolve(".xsend/incoming")
                    .resolve(a.node.getShortId()).resolve(transferId).resolve(only.getId() + ".part");
            Files.createDirectories(partial.getParent());
            Files.write(partial, Arrays.copyOf(data, 400_000));

            List<TransferModels.CompletedFile> completed = a.node.sendFiles(peer, transferId, files);
            assertEquals(1, completed.size());
            assertArrayEquals(data, Files.readAllBytes(b.receiveRoot.resolve("movie.mp4")));
            assertFalse(Files.exists(partial));

            // A retry of the same task skips a completed file and never creates a duplicate.
            List<TransferModels.CompletedFile> retried = a.node.sendFiles(peer, transferId, files);
            assertEquals(1, retried.size());
            assertEquals(1, Files.list(b.receiveRoot).filter(Files::isRegularFile).count());
            assertTrue(b.listener.progress.stream().anyMatch(p -> p.getStatus() == TransferModels.Status.COMPLETED));
        } finally {
            close(a, b);
        }
    }

    @Test
    void tamperedPartialFileFailsChecksumAndIsDiscarded() throws Exception {
        NodeFixture a = startNode("Sender");
        NodeFixture b = startNode("Receiver");
        try {
            Peer peer = probe(a, b);
            pair(a, b, peer);

            Path source = tempDir.resolve("clip.bin");
            byte[] data = randomBytes(600_000);
            Files.write(source, data);
            List<SourceFile> files = LocalFiles.fromPaths(List.of(source));
            SourceFile only = files.get(0);
            String transferId = XsendNode.newTransferId();
            Path partial = b.receiveRoot.resolve(".xsend/incoming")
                    .resolve(a.node.getShortId()).resolve(transferId).resolve(only.getId() + ".part");
            Files.createDirectories(partial.getParent());
            Files.write(partial, new byte[100_000]);

            XsendException error = assertThrows(XsendException.class,
                    () -> a.node.sendFiles(peer, transferId, files));
            assertEquals("checksum_mismatch", error.getCode());
            assertFalse(Files.exists(b.receiveRoot.resolve("clip.bin")));
            assertFalse(Files.exists(partial));
        } finally {
            close(a, b);
        }
    }

    @Test
    void udpAnnouncementPopulatesPeerDirectory() throws Exception {
        int discoveryPort;
        try (java.net.DatagramSocket socket = new java.net.DatagramSocket(0)) {
            discoveryPort = socket.getLocalPort();
        }
        Path root = tempDir.resolve("discovery-node");
        XsendConfig config = new XsendConfig(root.resolve("data"), root.resolve("receive"), "Discovery");
        config.discoveryEnabled = true;
        config.discoveryPort = discoveryPort;
        config.transferPort = 0;
        NodeFixture receiver = new NodeFixture();
        receiver.node = new XsendNode(config);
        receiver.listener.node = receiver.node;
        receiver.node.start(receiver.listener);
        try {
            String fingerprint = "a".repeat(64);
            String json = "{\"v\":1,\"name\":\"Fake Phone\",\"fingerprint\":\"" + fingerprint + "\",\"port\":49322}";
            byte[] data = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            try (java.net.DatagramSocket sender = new java.net.DatagramSocket()) {
                sender.send(new java.net.DatagramPacket(data, data.length,
                        java.net.InetAddress.getByName("127.0.0.1"), discoveryPort));
            }
            Peer found = null;
            for (int i = 0; i < 50; i++) {
                for (Peer peer : receiver.node.getPeers()) {
                    if (fingerprint.equals(peer.getFingerprint())) found = peer;
                }
                if (found != null) break;
                Thread.sleep(40L);
            }
            assertNotNull(found, "UDP announcement was not processed");
            assertEquals("Fake Phone", found.getName());
            assertEquals("127.0.0.1", found.getHost());
            assertEquals(49322, found.getPort());
        } finally {
            close(receiver);
        }
    }

    @Test
    void automaticRetryReconnectsAndResumesTheSameTask() throws Exception {
        NodeFixture a = startNode("AliceRetry");
        int port;
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        Path sharedRoot = tempDir.resolve("restart-node");
        NodeFixture b = startNodeAt("Bob", port, sharedRoot);
        NodeFixture[] restarted = new NodeFixture[1];
        Thread starter = null;
        try {
            Peer peer = probe(a, b);
            pair(a, b, peer);
            Path source = tempDir.resolve("retry.bin");
            byte[] data = randomBytes(1_200_000);
            Files.write(source, data);
            List<SourceFile> files = LocalFiles.fromPaths(List.of(source));
            b.node.stop();
            starter = new Thread(() -> {
                try {
                    Thread.sleep(300L);
                    restarted[0] = startNodeAt("Bob", port, sharedRoot);
                } catch (Exception ignored) {
                }
            });
            starter.start();
            List<TransferModels.CompletedFile> completed = a.node.sendFiles(peer, XsendNode.newTransferId(), files);
            starter.join(5_000L);
            assertNotNull(restarted[0], "Receiver did not restart");
            assertEquals(1, completed.size());
            byte[] received = Files.readAllBytes(restarted[0].receiveRoot.resolve("retry.bin"));
            assertTrue(Arrays.equals(data, received));
        } finally {
            if (starter != null) starter.join(2_000L);
            close(a, b, restarted[0]);
        }
    }

    @Test
    void unknownDeviceCannotSendFiles() throws Exception {
        NodeFixture receiver = startNode("Receiver");
        NodeFixture intruder = startNode("Intruder");
        try {
            Peer peer = intruder.node.probeManual("127.0.0.1", receiver.node.getTransferPort());
            Path source = tempDir.resolve("secret.txt");
            Files.writeString(source, "do not deliver");
            List<SourceFile> files = LocalFiles.fromPaths(List.of(source));

            XsendException error = assertThrows(XsendException.class,
                    () -> intruder.node.sendFiles(peer, XsendNode.newTransferId(), files));
            assertEquals("untrusted", error.getCode());
            assertFalse(Files.exists(receiver.receiveRoot.resolve("secret.txt")));
            assertFalse(receiver.node.isTrusted(intruder.node.getFingerprint()));
            assertTrue(receiver.listener.requests.isEmpty());
        } finally {
            close(receiver, intruder);
        }
    }

    @Test
    void rejectedPairingStoresNothing() throws Exception {
        NodeFixture a = startNode("Alice");
        NodeFixture b = startNode("Bob");
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Peer peer = probe(a, b);
            CountDownLatch codeSeen = new CountDownLatch(1);
            AtomicReference<String> senderCode = new AtomicReference<>();
            Future<Peer> future = executor.submit(() -> a.node.pair(peer, code -> {
                senderCode.set(code);
                codeSeen.countDown();
            }));
            PairRequest request = b.listener.requests.poll(5, TimeUnit.SECONDS);
            assertNotNull(request);
            assertTrue(codeSeen.await(5, TimeUnit.SECONDS));
            assertEquals(senderCode.get(), request.code);
            assertTrue(b.node.resolvePairing(request.id, false));
            ExecutionException failure = assertThrows(ExecutionException.class, () -> future.get(10, TimeUnit.SECONDS));
            assertEquals("pair_rejected", ((XsendException) failure.getCause()).getCode());
            assertFalse(a.node.isTrusted(b.node.getFingerprint()));
            assertFalse(b.node.isTrusted(a.node.getFingerprint()));
        } finally {
            executor.shutdownNow();
            close(a, b);
        }
    }

    private NodeFixture startNode(String name) throws Exception {
        Path root = tempDir.resolve("node-" + name);
        return startNodeAt(name, 0, root);
    }

    private NodeFixture startNodeAt(String name, int port, Path root) throws Exception {
        XsendConfig config = new XsendConfig(root.resolve("data"), root.resolve("receive"), name);
        config.discoveryEnabled = false;
        config.transferPort = port;
        NodeFixture fixture = new NodeFixture();
        fixture.node = new XsendNode(config);
        fixture.listener.node = fixture.node;
        fixture.node.start(fixture.listener);
        fixture.receiveRoot = config.receiveDir;
        return fixture;
    }

    private Peer probe(NodeFixture from, NodeFixture to) throws Exception {
        return from.node.probeManual("127.0.0.1", to.node.getTransferPort());
    }

    private void pair(NodeFixture from, NodeFixture to, Peer peer) throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            CountDownLatch codeSeen = new CountDownLatch(1);
            AtomicReference<String> senderCode = new AtomicReference<>();
            Future<Peer> future = executor.submit(() -> from.node.pair(peer, code -> {
                senderCode.set(code);
                codeSeen.countDown();
            }));
            PairRequest request = to.listener.requests.poll(5, TimeUnit.SECONDS);
            assertNotNull(request, "Receiver did not receive a pairing request");
            assertTrue(codeSeen.await(5, TimeUnit.SECONDS));
            assertEquals(6, senderCode.get().length());
            assertEquals(senderCode.get(), request.code);
            assertTrue(to.node.resolvePairing(request.id, true));
            Peer paired = future.get(10, TimeUnit.SECONDS);
            assertEquals(to.node.getFingerprint(), paired.getFingerprint());
        } finally {
            executor.shutdownNow();
        }
    }

    private static void close(NodeFixture... fixtures) {
        for (NodeFixture fixture : fixtures) {
            if (fixture != null && fixture.node != null) fixture.node.stop();
        }
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        new Random(42L + length).nextBytes(bytes);
        return bytes;
    }

    private static final class NodeFixture {
        XsendNode node;
        RecordingListener listener = new RecordingListener();
        Path receiveRoot;
    }

    private static final class PairRequest {
        final String id;
        final String code;
        PairRequest(String id, String code) {
            this.id = id;
            this.code = code;
        }
    }

    private static final class RecordingListener implements XsendListener {
        final BlockingQueue<PairRequest> requests = new LinkedBlockingQueue<>();
        final List<TransferModels.TransferProgress> progress = new CopyOnWriteArrayList<>();
        volatile XsendNode node;

        @Override
        public void onPairingRequest(String requestId, Peer peer, String securityCode) {
            requests.add(new PairRequest(requestId, securityCode));
        }

        @Override
        public void onTransferChanged(TransferModels.TransferProgress update) {
            progress.add(update);
        }
    }
}

