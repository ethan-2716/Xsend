package io.github.xsend.core.web;

import io.github.xsend.core.CryptoUtil;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class WebSessions {
    static final long ENTRY_TOKEN_TTL_MS = 120_000L;
    static final long PENDING_TTL_MS = 120_000L;
    static final long SESSION_IDLE_MS = 30L * 60_000L;
    static final long SESSION_MAX_MS = 2L * 60L * 60_000L;

    private final Runnable onChanged;
    private final Map<String, Pending> pending = new LinkedHashMap<>();
    private final Map<String, SessionRecord> sessionsByHash = new LinkedHashMap<>();
    private String entryToken;
    private long entryTokenExpiresAt;

    WebSessions(Runnable onChanged) {
        this.onChanged = onChanged;
    }

    synchronized String generateEntryToken() {
        entryToken = CryptoUtil.randomNonce();
        entryTokenExpiresAt = System.currentTimeMillis() + ENTRY_TOKEN_TTL_MS;
        pending.clear();
        notifyChanged();
        return entryToken;
    }

    synchronized void invalidateEntryToken() {
        entryToken = null;
        entryTokenExpiresAt = 0L;
        pending.clear();
        notifyChanged();
    }

    synchronized String getEntryToken() { return entryToken; }
    synchronized long getEntryTokenExpiresAt() { return entryTokenExpiresAt; }

    synchronized SessionTicket createRequest(String token, String clientNonce, String label) throws WebHttpException {
        long now = System.currentTimeMillis();
        if (entryToken == null || now > entryTokenExpiresAt || token == null
                || !MessageDigest.isEqual(entryToken.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8))) {
            throw new WebHttpException(403, "invalid_token", "Entry code is invalid or expired");
        }
        if (clientNonce == null || clientNonce.length() < 16 || clientNonce.length() > 128) {
            throw new WebHttpException(400, "bad_request", "Invalid client nonce");
        }
        // The entry code is single-use. A new one can be generated from the host UI.
        entryToken = null;
        entryTokenExpiresAt = 0L;

        String requestId = UUID.randomUUID().toString();
        String secret = CryptoUtil.randomNonce();
        String code = CryptoUtil.securityCode("web-session", requestId, clientNonce, secret);
        Pending request = new Pending(requestId, secret, code, sanitizeLabel(label), now);
        pending.put(requestId, request);
        notifyChanged();
        return new SessionTicket(requestId, secret, code, request.label);
    }

    synchronized PollResult poll(String requestId, String secret) {
        long now = System.currentTimeMillis();
        Pending request = requestId == null ? null : pending.get(requestId);
        if (request == null) return new PollResult("unknown", null);
        if (now - request.createdAtMillis > PENDING_TTL_MS) {
            pending.remove(requestId);
            notifyChanged();
            return new PollResult("expired", null);
        }
        if (secret == null || !constantTimeEquals(request.secret, secret)) {
            return new PollResult("unknown", null);
        }
        if (request.status == PendingStatus.PENDING) return new PollResult("pending", null);
        if (request.status == PendingStatus.DENIED) {
            pending.remove(requestId);
            notifyChanged();
            return new PollResult("denied", null);
        }
        // Approved: create the real browser session once and consume the pending request.
        pending.remove(requestId);
        String token = CryptoUtil.randomNonce();
        String id = UUID.randomUUID().toString();
        SessionRecord session = new SessionRecord(id, request.label, now, now, hash(token));
        sessionsByHash.put(session.tokenHash, session);
        notifyChanged();
        return new PollResult("approved", token);
    }

    synchronized boolean resolve(String requestId, boolean accepted) {
        Pending request = pending.get(requestId);
        if (request == null || request.status != PendingStatus.PENDING) return false;
        request.status = accepted ? PendingStatus.APPROVED : PendingStatus.DENIED;
        notifyChanged();
        return true;
    }

    synchronized SessionRecord authenticate(String token) {
        if (token == null || token.isEmpty()) return null;
        long now = System.currentTimeMillis();
        SessionRecord session = sessionsByHash.get(hash(token));
        if (session == null) return null;
        if (now - session.lastSeenMillis > SESSION_IDLE_MS || now - session.createdAtMillis > SESSION_MAX_MS) {
            sessionsByHash.remove(session.tokenHash);
            notifyChanged();
            return null;
        }
        session.lastSeenMillis = now;
        return session;
    }

    synchronized boolean revoke(String sessionId) {
        Iterator<Map.Entry<String, SessionRecord>> iterator = sessionsByHash.entrySet().iterator();
        while (iterator.hasNext()) {
            SessionRecord session = iterator.next().getValue();
            if (session.id.equals(sessionId)) {
                iterator.remove();
                notifyChanged();
                return true;
            }
        }
        return false;
    }

    synchronized List<String> revokeAll() {
        List<String> ids = new ArrayList<>();
        for (SessionRecord session : sessionsByHash.values()) ids.add(session.id);
        if (!sessionsByHash.isEmpty()) {
            sessionsByHash.clear();
            notifyChanged();
        }
        return ids;
    }

    synchronized void clearAll() {
        entryToken = null;
        entryTokenExpiresAt = 0L;
        pending.clear();
        sessionsByHash.clear();
        notifyChanged();
    }

    synchronized List<WebEntrySnapshot.PendingRequest> pendingSnapshot() {
        long now = System.currentTimeMillis();
        List<WebEntrySnapshot.PendingRequest> result = new ArrayList<>();
        Iterator<Map.Entry<String, Pending>> iterator = pending.entrySet().iterator();
        while (iterator.hasNext()) {
            Pending request = iterator.next().getValue();
            if (now - request.createdAtMillis > PENDING_TTL_MS) {
                iterator.remove();
                continue;
            }
            if (request.status == PendingStatus.PENDING) {
                result.add(new WebEntrySnapshot.PendingRequest(request.id, request.label, request.code, request.createdAtMillis));
            }
        }
        return result;
    }

    synchronized List<WebEntrySnapshot.Session> sessionSnapshot() {
        long now = System.currentTimeMillis();
        List<WebEntrySnapshot.Session> result = new ArrayList<>();
        Iterator<SessionRecord> iterator = sessionsByHash.values().iterator();
        while (iterator.hasNext()) {
            SessionRecord session = iterator.next();
            if (now - session.lastSeenMillis > SESSION_IDLE_MS || now - session.createdAtMillis > SESSION_MAX_MS) {
                iterator.remove();
                continue;
            }
            result.add(new WebEntrySnapshot.Session(session.id, session.label, session.createdAtMillis, session.lastSeenMillis));
        }
        return result;
    }

    private void notifyChanged() {
        if (onChanged != null) onChanged.run();
    }

    private static boolean constantTimeEquals(String first, String second) {
        return MessageDigest.isEqual(first.getBytes(StandardCharsets.UTF_8), second.getBytes(StandardCharsets.UTF_8));
    }

    private static String hash(String token) {
        return CryptoUtil.sha256Hex(token.getBytes(StandardCharsets.UTF_8));
    }

    private static String sanitizeLabel(String label) {
        if (label == null) return "Browser";
        String cleaned = label.replaceAll("[\\p{Cntrl}]", "").trim();
        if (cleaned.isEmpty()) return "Browser";
        return cleaned.length() > 80 ? cleaned.substring(0, 80) : cleaned;
    }

    private enum PendingStatus { PENDING, APPROVED, DENIED }

    private static final class Pending {
        final String id;
        final String secret;
        final String code;
        final String label;
        final long createdAtMillis;
        PendingStatus status = PendingStatus.PENDING;
        Pending(String id, String secret, String code, String label, long createdAtMillis) {
            this.id = id;
            this.secret = secret;
            this.code = code;
            this.label = label;
            this.createdAtMillis = createdAtMillis;
        }
    }

    static final class SessionRecord {
        final String id;
        final String label;
        final long createdAtMillis;
        long lastSeenMillis;
        final String tokenHash;
        SessionRecord(String id, String label, long createdAtMillis, long lastSeenMillis, String tokenHash) {
            this.id = id;
            this.label = label;
            this.createdAtMillis = createdAtMillis;
            this.lastSeenMillis = lastSeenMillis;
            this.tokenHash = tokenHash;
        }
    }

    static final class SessionTicket {
        final String requestId;
        final String secret;
        final String code;
        final String label;
        SessionTicket(String requestId, String secret, String code, String label) {
            this.requestId = requestId;
            this.secret = secret;
            this.code = code;
            this.label = label;
        }
    }

    static final class PollResult {
        final String status;
        final String sessionToken;
        PollResult(String status, String sessionToken) {
            this.status = status;
            this.sessionToken = sessionToken;
        }
    }
}
