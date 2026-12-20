package io.github.xsend.core;

import com.google.gson.JsonObject;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

final class DiscoveryService {
    interface AnnouncementListener {
        void onAnnouncement(String fingerprint, String name, String host, int port);
    }

    private static final long ANNOUNCE_INTERVAL_MS = 2000L;
    private final int port;
    private final String ownFingerprint;
    private final String name;
    private final int transferPort;
    private final AnnouncementListener listener;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private DatagramSocket receiver;
    private DatagramSocket sender;
    private ScheduledExecutorService scheduler;

    DiscoveryService(int port, String ownFingerprint, String name, int transferPort, AnnouncementListener listener) {
        this.port = port;
        this.ownFingerprint = ownFingerprint;
        this.name = name;
        this.transferPort = transferPort;
        this.listener = listener;
    }

    void start() throws XsendException {
        if (!running.compareAndSet(false, true)) return;
        try {
            receiver = new DatagramSocket(null);
            receiver.setReuseAddress(true);
            receiver.bind(new InetSocketAddress(port));
            receiver.setSoTimeout(500);
            sender = new DatagramSocket();
            sender.setBroadcast(true);
            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "xsend-discovery-timer");
                t.setDaemon(true);
                return t;
            });
            Thread receiveThread = new Thread(this::receiveLoop, "xsend-discovery-receiver");
            receiveThread.setDaemon(true);
            receiveThread.start();
            scheduler.scheduleWithFixedDelay(this::announceSafely, 0, ANNOUNCE_INTERVAL_MS, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            stop();
            throw new XsendException("network_error", "Could not start discovery on UDP " + port, e);
        }
    }

    void stop() {
        running.set(false);
        if (scheduler != null) scheduler.shutdownNow();
        if (receiver != null) receiver.close();
        if (sender != null) sender.close();
    }

    private void receiveLoop() {
        byte[] buffer = new byte[2048];
        while (running.get()) {
            try {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                receiver.receive(packet);
                if (packet.getLength() <= 0 || packet.getLength() > 1024) continue;
                String text = new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8);
                JsonObject json = Json.parseObject(text.getBytes(StandardCharsets.UTF_8));
                if (Json.integer(json, "v") != Protocol.VERSION) continue;
                String fingerprint = Json.string(json, "fingerprint");
                if (!fingerprint.matches("[0-9a-f]{64}") || fingerprint.equals(ownFingerprint)) continue;
                String peerName = sanitizeName(Json.string(json, "name"));
                int peerPort = Json.integer(json, "port");
                if (peerPort < 1 || peerPort > 65535) continue;
                InetAddress address = packet.getAddress();
                if (!(address instanceof Inet4Address)) continue;
                listener.onAnnouncement(fingerprint, peerName, address.getHostAddress(), peerPort);
            } catch (SocketTimeoutException ignored) {
                // Periodically wake to observe stop().
            } catch (Exception ignored) {
                // Malformed datagrams and transient socket errors are non-fatal.
            }
        }
    }

    private void announceSafely() {
        try {
            if (!running.get()) return;
            JsonObject json = new JsonObject();
            json.addProperty("v", Protocol.VERSION);
            json.addProperty("name", name);
            json.addProperty("fingerprint", ownFingerprint);
            json.addProperty("port", transferPort);
            byte[] payload = Json.bytes(json);
            for (InetAddress address : broadcastAddresses()) {
                DatagramPacket packet = new DatagramPacket(payload, payload.length, address, port);
                sender.send(packet);
            }
        } catch (Exception ignored) {
            // The next announcement or manual-IP fallback will retry.
        }
    }

    private List<InetAddress> broadcastAddresses() {
        Set<InetAddress> addresses = new LinkedHashSet<>();
        try {
            addresses.add(InetAddress.getByName("255.255.255.255"));
        } catch (Exception ignored) {}
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface network = interfaces.nextElement();
                if (!network.isUp() || network.isLoopback()) continue;
                for (InterfaceAddress interfaceAddress : network.getInterfaceAddresses()) {
                    InetAddress broadcast = interfaceAddress.getBroadcast();
                    if (broadcast instanceof Inet4Address) addresses.add(broadcast);
                }
            }
        } catch (Exception ignored) {}
        return new ArrayList<>(addresses);
    }

    private static String sanitizeName(String name) {
        if (name == null) return "Device";
        String cleaned = name.replaceAll("[\\p{Cntrl}]", "").trim();
        if (cleaned.isEmpty()) return "Device";
        return cleaned.length() > Protocol.MAX_NAME_LENGTH ? cleaned.substring(0, Protocol.MAX_NAME_LENGTH) : cleaned;
    }
}
