package io.github.xsend.core;

import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class TrustStore {
    private static final Type TYPE = new TypeToken<LinkedHashMap<String, TrustedPeer>>() {}.getType();
    private final Path file;
    private final Map<String, TrustedPeer> peers = new LinkedHashMap<>();

    public TrustStore(Path file) {
        this.file = file;
        load();
    }

    private synchronized void load() {
        try {
            if (!Files.isRegularFile(file)) return;
            String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            Map<String, TrustedPeer> loaded = Json.GSON.fromJson(text, TYPE);
            if (loaded != null) {
                peers.clear();
                for (Map.Entry<String, TrustedPeer> entry : loaded.entrySet()) {
                    TrustedPeer peer = entry.getValue();
                    if (peer != null && peer.fingerprint != null && peer.fingerprint.equals(entry.getKey())) {
                        peers.put(entry.getKey(), peer);
                    }
                }
            }
        } catch (Exception ignored) {
            // A corrupt trust file is treated as empty; peers must pair again.
        }
    }

    public synchronized boolean isTrusted(String fingerprint) {
        return fingerprint != null && peers.containsKey(fingerprint);
    }

    public synchronized TrustedPeer get(String fingerprint) {
        return fingerprint == null ? null : peers.get(fingerprint);
    }

    public synchronized void put(String fingerprint, String name) {
        peers.put(fingerprint, new TrustedPeer(fingerprint, sanitizeName(name), System.currentTimeMillis()));
        save();
    }

    public synchronized void remove(String fingerprint) {
        if (peers.remove(fingerprint) != null) save();
    }

    public synchronized List<TrustedPeer> snapshot() {
        return new ArrayList<>(peers.values());
    }

    private void save() {
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            Path tmp = file.resolveSibling(file.getFileName().toString() + ".tmp");
            Files.write(tmp, Json.GSON.toJson(peers, TYPE).getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Could not save trust store", e);
        }
    }

    private static String sanitizeName(String name) {
        if (name == null) return "Device";
        String cleaned = name.replaceAll("[\\p{Cntrl}]", "").trim();
        if (cleaned.isEmpty()) return "Device";
        return cleaned.length() > Protocol.MAX_NAME_LENGTH ? cleaned.substring(0, Protocol.MAX_NAME_LENGTH) : cleaned;
    }
}
