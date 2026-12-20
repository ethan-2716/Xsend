package io.github.xsend.core;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

final class PeerDirectory {
    private final Map<String, Peer> peers = new ConcurrentHashMap<>();
    private final long ttlMillis;

    PeerDirectory(long ttlMillis) {
        this.ttlMillis = ttlMillis;
    }

    boolean upsertDiscovered(String fingerprint, String name, String host, int port, long now) {
        Peer previous = peers.get(fingerprint);
        boolean manual = previous != null && previous.isManual();
        Peer next = new Peer(fingerprint, name, host, port, now, manual);
        boolean changed = previous == null || !previous.getName().equals(name) || !previous.getHost().equals(host)
                || previous.getPort() != port;
        peers.put(fingerprint, next);
        return changed;
    }

    boolean addManual(String fingerprint, String name, String host, int port, long now) {
        Peer previous = peers.get(fingerprint);
        Peer next = new Peer(fingerprint, name, host, port, now, true);
        boolean changed = previous == null || !previous.getName().equals(name) || !previous.getHost().equals(host)
                || previous.getPort() != port || !previous.isManual();
        peers.put(fingerprint, next);
        return changed;
    }

    boolean expire(long now) {
        boolean changed = false;
        Iterator<Map.Entry<String, Peer>> iterator = peers.entrySet().iterator();
        while (iterator.hasNext()) {
            Peer peer = iterator.next().getValue();
            if (!peer.isManual() && now - peer.getLastSeenMillis() > ttlMillis) {
                iterator.remove();
                changed = true;
            }
        }
        return changed;
    }

    List<Peer> snapshot() {
        List<Peer> result = new ArrayList<>(peers.values());
        result.sort(Comparator.comparing(Peer::getName, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(Peer::getFingerprint));
        return result;
    }
}
