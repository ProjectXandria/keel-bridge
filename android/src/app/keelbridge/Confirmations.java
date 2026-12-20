package app.keelbridge;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pending-confirmation registry (KEEL Bridge v1.1, Lane A).
 *
 * When TransactionGuard returns confirm, the endpoint answers
 * 409 {stage:"confirmation_required", confirmation_id, category,
 * summary} and registers the pending action here. The owner decides
 * via the existing ConsentCard / owner-messages flow or
 * POST /confirmations/{id} {decision:approve|deny} -- owner-side
 * only (admin scope / in-app; coordinator enforces, see
 * INTEGRATION.md). The requesting agent can poll status but can
 * never answer its own confirmation, same rule as ConsentCard.
 *
 * Safety properties:
 *   - Ids are unguessable (SecureRandom), so a confirmation cannot
 *     be fabricated or enumerated by the requester.
 *   - Expiry is denial: a pending confirmation past its TTL is
 *     expired forever, decide() on it fails, consume fails.
 *   - Approval is ONE-SHOT: consumeApproved() succeeds exactly once
 *     and only for the exact session+endpoint+capability the owner
 *     approved. A mismatched consume is refused without burning the
 *     approval (probing must not destroy a legit pending action);
 *     a replayed consume after success is refused.
 *   - Duplicate pending requests for the same
 *     session+endpoint+capability return the existing pending
 *     confirmation instead of spamming the owner with cards.
 *   - Pending count is capped; create() returns null at the cap and
 *     the coordinator refuses the action (fail closed) rather than
 *     queueing unbounded owner prompts.
 *   - Summaries are truncated/sanitized and must never contain
 *     typed text or message contents -- pass the TransactionGuard
 *     summary (keyword/endpoint/package level only).
 *
 * In-memory by design: if the app restarts, pending confirmations
 * vanish and the actions they gated simply never execute (fail
 * closed). The client re-requests and the owner is asked again.
 *
 * Pure Java, clock-injectable for the harness, thread-safe.
 */
public class Confirmations {

    public static final long DEFAULT_TTL_MS = 120_000;   // 2 min
    public static final long MIN_TTL_MS = 5_000;
    public static final long MAX_TTL_MS = 600_000;       // 10 min, ConsentCard cap
    public static final int MAX_PENDING = 32;
    /** Decided records kept for status polling before pruning. */
    public static final int MAX_RETAINED = 128;

    public static final String PENDING = "pending";
    public static final String APPROVED = "approved";
    public static final String DENIED = "denied";
    public static final String EXPIRED = "expired";
    public static final String CONSUMED = "consumed";

    public static final class Confirmation {
        public final String id;
        public final String category;
        public final String summary;
        public final String session;
        public final String endpoint;
        public final String capability;
        public final long createdMs;
        public final long expiresMs;
        private String status = PENDING;
        private long decidedMs = 0;
        private String decidedBy = "";

        Confirmation(String id, String category, String summary,
                String session, String endpoint, String capability,
                long createdMs, long expiresMs) {
            this.id = id;
            this.category = category;
            this.summary = summary;
            this.session = session;
            this.endpoint = endpoint;
            this.capability = capability;
            this.createdMs = createdMs;
            this.expiresMs = expiresMs;
        }

        public String status() { return status; }
        public long decidedMs() { return decidedMs; }
        public String decidedBy() { return decidedBy; }
        public boolean isPending() { return PENDING.equals(status); }

        public String toJson() {
            return "{\"ok\":true"
                    + ",\"confirmation_id\":" + JsonLite.quote(id)
                    + ",\"status\":" + JsonLite.quote(status)
                    + ",\"category\":" + JsonLite.quote(category)
                    + ",\"summary\":" + JsonLite.quote(summary)
                    + ",\"session\":" + JsonLite.quote(session)
                    + ",\"endpoint\":" + JsonLite.quote(endpoint)
                    + ",\"capability\":" + JsonLite.quote(capability)
                    + ",\"created_ms\":" + createdMs
                    + ",\"expires_ms\":" + expiresMs
                    + ",\"decided_ms\":" + decidedMs
                    + ",\"decided_by\":" + JsonLite.quote(decidedBy)
                    + "}";
        }

        /** Contract 409 body returned to the requesting endpoint. */
        public String requiredJson() {
            return "{\"ok\":false,\"stage\":\"confirmation_required\""
                    + ",\"confirmation_id\":" + JsonLite.quote(id)
                    + ",\"category\":" + JsonLite.quote(category)
                    + ",\"summary\":" + JsonLite.quote(summary)
                    + ",\"expires_ms\":" + expiresMs
                    + ",\"hint\":\"owner approval required; poll "
                    + "GET /confirmations/{id}, then retry the action "
                    + "with the confirmation_id\"}";
        }
    }

    public enum DecideResult {
        APPROVED, DENIED, NOT_FOUND, ALREADY_DECIDED, EXPIRED
    }

    public enum ConsumeResult {
        OK, NOT_FOUND, NOT_APPROVED, EXPIRED, MISMATCH, ALREADY_CONSUMED
    }

    private final Map<String, Confirmation> byId = new LinkedHashMap<>();
    private final SecureRandom random = new SecureRandom();

    public static long clampTtl(long ttlMs) {
        if (ttlMs <= 0) return DEFAULT_TTL_MS;
        return Math.max(MIN_TTL_MS, Math.min(MAX_TTL_MS, ttlMs));
    }

    /**
     * Register a pending confirmation, or return the existing
     * pending one for the same session+endpoint+capability.
     * Returns null when the pending cap is reached (fail closed).
     */
    public synchronized Confirmation create(String category, String summary,
            String session, String endpoint, String capability,
            long ttlMs, long nowMs) {
        sweep(nowMs);
        for (Confirmation c : byId.values()) {
            if (c.isPending()
                    && eq(c.session, session)
                    && eq(c.endpoint, endpoint)
                    && eq(c.capability, capability)) {
                return c;
            }
        }
        if (pendingCount() >= MAX_PENDING) return null;
        Confirmation c = new Confirmation(newId(),
                sanitize(category, 32), sanitize(summary, 200),
                session == null ? "" : session,
                endpoint == null ? "" : endpoint,
                capability == null ? "" : capability,
                nowMs, nowMs + clampTtl(ttlMs));
        byId.put(c.id, c);
        prune();
        return c;
    }

    public Confirmation create(String category, String summary,
            String session, String endpoint, String capability) {
        return create(category, summary, session, endpoint, capability,
                DEFAULT_TTL_MS, System.currentTimeMillis());
    }

    /** Owner decision. decidedBy: "in_app" | "admin_api" | "consent_card". */
    public synchronized DecideResult decide(String id, boolean approve,
            String decidedBy, long nowMs) {
        Confirmation c = byId.get(id);
        if (c == null) return DecideResult.NOT_FOUND;
        expireIfNeeded(c, nowMs);
        if (EXPIRED.equals(c.status)) return DecideResult.EXPIRED;
        if (!c.isPending()) return DecideResult.ALREADY_DECIDED;
        c.status = approve ? APPROVED : DENIED;
        c.decidedMs = nowMs;
        c.decidedBy = sanitize(decidedBy, 32);
        return approve ? DecideResult.APPROVED : DecideResult.DENIED;
    }

    /**
     * One-shot execution claim. Succeeds only if the confirmation is
     * approved, unexpired, and matches the retried action exactly.
     * Approval also expires: an owner "yes" from 9 minutes ago does
     * not authorize executing now.
     */
    public synchronized ConsumeResult consumeApproved(String id,
            String session, String endpoint, String capability,
            long nowMs) {
        Confirmation c = byId.get(id);
        if (c == null) return ConsumeResult.NOT_FOUND;
        if (CONSUMED.equals(c.status)) return ConsumeResult.ALREADY_CONSUMED;
        if (EXPIRED.equals(c.status)) return ConsumeResult.EXPIRED;
        if (nowMs > c.expiresMs && (c.isPending() || APPROVED.equals(c.status))) {
            if (c.isPending()) c.status = EXPIRED;
            return ConsumeResult.EXPIRED;
        }
        if (!APPROVED.equals(c.status)) return ConsumeResult.NOT_APPROVED;
        if (!eq(c.session, session) || !eq(c.endpoint, endpoint)
                || !eq(c.capability, capability)) {
            return ConsumeResult.MISMATCH; // do not burn the approval
        }
        c.status = CONSUMED;
        return ConsumeResult.OK;
    }

    /** Status lookup with lazy expiry. Null if unknown id. */
    public synchronized Confirmation get(String id, long nowMs) {
        Confirmation c = byId.get(id);
        if (c != null) expireIfNeeded(c, nowMs);
        return c;
    }

    public synchronized List<Confirmation> pending(long nowMs) {
        sweep(nowMs);
        List<Confirmation> out = new ArrayList<>();
        for (Confirmation c : byId.values()) {
            if (c.isPending()) out.add(c);
        }
        return out;
    }

    public synchronized int pendingCount() {
        int n = 0;
        for (Confirmation c : byId.values()) if (c.isPending()) n++;
        return n;
    }

    /** Expire every overdue pending confirmation. Returns count. */
    public synchronized int sweep(long nowMs) {
        int n = 0;
        for (Confirmation c : byId.values()) {
            if (expireIfNeeded(c, nowMs)) n++;
        }
        return n;
    }

    private boolean expireIfNeeded(Confirmation c, long nowMs) {
        if (c.isPending() && nowMs > c.expiresMs) {
            c.status = EXPIRED;
            c.decidedMs = nowMs;
            c.decidedBy = "timeout";
            return true;
        }
        return false;
    }

    private void prune() {
        // Keep all pending; drop oldest decided beyond the cap.
        while (byId.size() > MAX_RETAINED) {
            String drop = null;
            for (Confirmation c : byId.values()) {
                if (!c.isPending()) { drop = c.id; break; }
            }
            if (drop == null) return;
            byId.remove(drop);
        }
    }

    private String newId() {
        byte[] b = new byte[9];
        String id;
        do {
            random.nextBytes(b);
            StringBuilder sb = new StringBuilder("cfm_");
            for (byte v : b) sb.append(String.format("%02x", v & 0xff));
            id = sb.toString();
        } while (byId.containsKey(id));
        return id;
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b == null ? "" : b);
    }

    private static String sanitize(String s, int max) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && sb.length() < max; i++) {
            char c = s.charAt(i);
            if (c >= 0x20 && c != 0x7f) sb.append(c);
        }
        return sb.toString().trim();
    }
}
