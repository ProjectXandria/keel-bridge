package app.keelbridge;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * Lease countdown math + notification text (KEEL Bridge v1.1, Lane A).
 *
 * Contract: an ongoing notification updated each minute while the
 * autonomy lease runs, and GET /autonomy gains lease_seconds_remaining
 * and lease_expires_at. This class is the pure-Java half: remaining
 * calculation, formatting, urgency thresholds, tick scheduling, and
 * the JSON fields. The Android notification itself lives in
 * LeaseCountdownNotifier.java (glue, not JVM-compiled).
 *
 * Works for both leases (Autonomy and Elevated share the
 * expiry_ms pattern); the caller passes label/mode and expiry.
 *
 * Pure Java (java.time only), clock-injectable, JVM-testable.
 */
public class LeaseCountdown {

    public enum Urgency { NORMAL, WARNING, CRITICAL, EXPIRED }

    /** Warn the owner when this many seconds (or fewer) remain. */
    public static final long WARNING_SECONDS = 300;  // 5 min
    public static final long CRITICAL_SECONDS = 60;  // 1 min

    private LeaseCountdown() {}

    // ---------------- math ----------------

    public static long remainingMs(long expiryMs, long nowMs) {
        if (expiryMs <= 0) return 0;
        return Math.max(0, expiryMs - nowMs);
    }

    /** Whole seconds remaining, rounding UP so "1s left" never shows
     *  as 0 while the lease is still technically alive. */
    public static long remainingSeconds(long expiryMs, long nowMs) {
        long ms = remainingMs(expiryMs, nowMs);
        return (ms + 999) / 1000;
    }

    public static boolean isExpired(long expiryMs, long nowMs) {
        return expiryMs <= 0 || nowMs >= expiryMs;
    }

    /** 0..1 fraction of the lease left; 0 when unknown/expired. */
    public static double fractionRemaining(long startMs, long expiryMs,
            long nowMs) {
        if (expiryMs <= startMs) return 0.0;
        double f = (double) (expiryMs - nowMs) / (double) (expiryMs - startMs);
        if (f < 0.0) return 0.0;
        if (f > 1.0) return 1.0;
        return f;
    }

    public static Urgency urgency(long expiryMs, long nowMs) {
        if (isExpired(expiryMs, nowMs)) return Urgency.EXPIRED;
        long s = remainingSeconds(expiryMs, nowMs);
        if (s <= CRITICAL_SECONDS) return Urgency.CRITICAL;
        if (s <= WARNING_SECONDS) return Urgency.WARNING;
        return Urgency.NORMAL;
    }

    /** Milliseconds until the next minute boundary, for the
     *  once-a-minute notification updater. Always in (0, 60000]. */
    public static long nextTickDelayMs(long nowMs) {
        long intoMinute = Math.floorMod(nowMs, 60_000L);
        return intoMinute == 0 ? 60_000L : 60_000L - intoMinute;
    }

    // ---------------- formatting ----------------

    /** "2h 05m", "5m 03s", "42s", "expired". */
    public static String formatRemaining(long seconds) {
        if (seconds <= 0) return "expired";
        long h = seconds / 3600;
        long m = (seconds % 3600) / 60;
        long s = seconds % 60;
        if (h > 0) return h + "h " + String.format(Locale.US, "%02dm", m);
        if (m > 0) return m + "m " + String.format(Locale.US, "%02ds", s);
        return s + "s";
    }

    /** Clock time the lease ends, e.g. "14:32" (24h, given zone). */
    public static String expiryClock(long expiryMs, ZoneId zone) {
        if (expiryMs <= 0) return "";
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("HH:mm");
        return Instant.ofEpochMilli(expiryMs)
                .atZone(zone == null ? ZoneId.systemDefault() : zone)
                .format(fmt);
    }

    // ---------------- notification text ----------------

    /** e.g. "KEEL autonomy ON (reply)" */
    public static String notificationTitle(String label, String mode) {
        StringBuilder sb = new StringBuilder("KEEL ");
        sb.append(label == null || label.isEmpty() ? "autonomy" : label);
        sb.append(" ON");
        if (mode != null && !mode.isEmpty()) {
            sb.append(" (").append(mode).append(')');
        }
        return sb.toString();
    }

    /** e.g. "Lease ends in 1h 23m (at 14:32). Tap to manage." */
    public static String notificationText(long expiryMs, long nowMs,
            ZoneId zone) {
        if (isExpired(expiryMs, nowMs)) return "Lease expired.";
        long secs = remainingSeconds(expiryMs, nowMs);
        StringBuilder sb = new StringBuilder("Lease ends in ");
        sb.append(formatRemaining(secs));
        String clock = expiryClock(expiryMs, zone);
        if (!clock.isEmpty()) sb.append(" (at ").append(clock).append(')');
        sb.append(". Tap to manage.");
        if (urgency(expiryMs, nowMs) == Urgency.CRITICAL) {
            sb.append(" Ending now.");
        }
        return sb.toString();
    }

    // ---------------- /autonomy JSON fields ----------------

    /**
     * The contract fields as a JSON fragment (no surrounding braces)
     * for the coordinator to merge into Autonomy.stateJson /
     * Elevated.json:
     *   "lease_seconds_remaining":N,"lease_expires_at":MS,
     *   "lease_expires_at_iso":"...","lease_urgency":"normal|..."
     * lease_expires_at is epoch milliseconds (same unit as the
     * existing expiry_ms field); the ISO form is for humans/SDKs.
     * When the lease is off/expired: remaining 0, expires_at 0.
     */
    public static String jsonFields(boolean on, long expiryMs, long nowMs) {
        boolean live = on && !isExpired(expiryMs, nowMs);
        StringBuilder sb = new StringBuilder();
        sb.append("\"lease_seconds_remaining\":")
                .append(live ? remainingSeconds(expiryMs, nowMs) : 0);
        sb.append(",\"lease_expires_at\":").append(live ? expiryMs : 0);
        sb.append(",\"lease_expires_at_iso\":");
        if (live) {
            sb.append(JsonLite.quote(Instant.ofEpochMilli(expiryMs).toString()));
        } else {
            sb.append("null");
        }
        sb.append(",\"lease_urgency\":").append(JsonLite.quote(
                live ? urgency(expiryMs, nowMs).name().toLowerCase(Locale.US)
                     : "expired"));
        return sb.toString();
    }
}
