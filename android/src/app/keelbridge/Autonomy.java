package app.keelbridge;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

/**
 * Autonomy switch (v0.8.0, custom lease v0.8.1). Default OFF. Only
 * the physical toggle in MainActivity can turn it ON; the network API
 * can read state and STOP it, never start it. A lease (default 2h,
 * presets 30m/2h/8h or custom 5m-24h) auto-expires: expiry is
 * checked on every read, so a forgotten ON cannot run forever.
 * Modes are tiers: monitor (watch/log/draft) < reply (send in
 * allowlisted threads) < execute (scoped reversible tasks). The
 * allowlist lives on the phone (Allowlist, v0.9.0 picker) and is
 * reported in stateJson; client config may only narrow it. This
 * class enforces switch + lease + tier ceiling on the phone.
 */
public class Autonomy {
    public static final String MODE_MONITOR = "monitor";
    public static final String MODE_REPLY = "reply";
    public static final String MODE_EXECUTE = "execute";
    public static final int DEFAULT_LEASE_MIN = 120;
    public static final int MIN_LEASE_MIN = 5;
    public static final int MAX_LEASE_MIN = 1440; // 24h hard cap

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("keelbridge", Context.MODE_PRIVATE);
    }

    public static int clampLease(int minutes) {
        return Math.max(MIN_LEASE_MIN, Math.min(MAX_LEASE_MIN, minutes));
    }

    public static int leaseMinutes(Context ctx) {
        return clampLease(prefs(ctx).getInt("autonomy_lease_min", DEFAULT_LEASE_MIN));
    }

    /** True when the current lease came from the custom timer. */
    public static boolean leaseIsCustom(Context ctx) {
        return prefs(ctx).getBoolean("autonomy_lease_custom", false);
    }

    /** Last custom value entered, remembered across preset switches. */
    public static int customLeaseMinutes(Context ctx) {
        return clampLease(prefs(ctx).getInt("autonomy_lease_custom_min", DEFAULT_LEASE_MIN));
    }

    public static void setLeaseMinutes(Context ctx, int minutes) {
        prefs(ctx).edit()
                .putInt("autonomy_lease_min", clampLease(minutes))
                .putBoolean("autonomy_lease_custom", false)
                .apply();
    }

    public static void setCustomLeaseMinutes(Context ctx, int minutes) {
        int m = clampLease(minutes);
        prefs(ctx).edit()
                .putInt("autonomy_lease_min", m)
                .putInt("autonomy_lease_custom_min", m)
                .putBoolean("autonomy_lease_custom", true)
                .apply();
    }

    /** "30 min", "2h", "8h", "90 min", "3h 15m" style label. */
    public static String leaseLabel(int minutes) {
        if (minutes < 60) return minutes + " min";
        if (minutes % 60 == 0) return (minutes / 60) + "h";
        return (minutes / 60) + "h " + (minutes % 60) + "m";
    }

    public static String mode(Context ctx) {
        return prefs(ctx).getString("autonomy_mode", MODE_MONITOR);
    }

    public static void setMode(Context ctx, String mode) {
        prefs(ctx).edit().putString("autonomy_mode", mode).apply();
    }

    /** Physical toggle ON: starts a fresh lease from now. */
    public static void turnOn(Context ctx) {
        long expiry = System.currentTimeMillis() + leaseMinutes(ctx) * 60000L;
        prefs(ctx).edit()
                .putBoolean("autonomy_on", true)
                .putLong("autonomy_expiry_ms", expiry)
                .apply();
    }

    /** Kill switch: toggle, notification action, or network stop. */
    public static void turnOff(Context ctx) {
        prefs(ctx).edit()
                .putBoolean("autonomy_on", false)
                .putLong("autonomy_expiry_ms", 0)
                .apply();
    }

    public static long expiryMs(Context ctx) {
        return prefs(ctx).getLong("autonomy_expiry_ms", 0);
    }

    /** True only while ON and inside the lease. Expired = OFF. */
    /** Geofence removed 2026-12-14 on owner's word: autonomy runs
     *  wherever the phone is. Kept as a stub so old prefs/endpoints
     *  can never strand a lease. */
    public static boolean geofenceOk(Context ctx) { return true; }

    public static boolean active(Context ctx) {
        if (!prefs(ctx).getBoolean("autonomy_on", false)) return false;
        if (System.currentTimeMillis() > expiryMs(ctx)) {
            turnOff(ctx);
            return false;
        }
        return true;
    }

    public static int tier(String mode) {
        if (MODE_EXECUTE.equals(mode)) return 3;
        if (MODE_REPLY.equals(mode)) return 2;
        return 1;
    }

    public static JSONObject stateJson(Context ctx) throws Exception {
        JSONObject o = new JSONObject();
        boolean on = active(ctx);
        o.put("ok", true);
        o.put("autonomy_on", on);
        o.put("mode", mode(ctx));
        o.put("tier", tier(mode(ctx)));
        o.put("lease_minutes", leaseMinutes(ctx));
        o.put("lease_custom", leaseIsCustom(ctx));
        o.put("expiry_ms", on ? expiryMs(ctx) : 0);
        o.put("remaining_s", on
                ? Math.max(0, (expiryMs(ctx) - System.currentTimeMillis()) / 1000) : 0);
        o.put("allowlist", Allowlist.json(ctx));
        o.put("allowlist_summary", Allowlist.summary(ctx));
        o.put("elevated", Elevated.json(ctx));
        return o;
    }

    public static String summary(Context ctx) {
        if (!active(ctx)) return "OFF";
        long mins = Math.max(0, (expiryMs(ctx) - System.currentTimeMillis()) / 60000);
        return "ON (" + mode(ctx) + ", " + mins + "m left)";
    }
}
