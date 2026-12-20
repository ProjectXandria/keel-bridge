package app.keelbridge;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONObject;

/** Elevated-risk switch (v0.9.1). Separate from routine autonomy:
 * default OFF, physical toggle only can turn ON, API read/stop only,
 * short lease default 30m max 2h, per-category opt-in all default OFF.
 * Owner-blocked apps remain blocked even when elevated. */
public class Elevated {
    public static final String[] CATEGORIES = {
        "account_changes", "account_creation_assist", "public_posting",
        "purchases_payments", "deletes", "permission_security_dialogs"
    };
    public static final String[] LABELS = {
        "Account changes (existing accounts you own)",
        "Account creation assistance (non-credential fields; you do identity/password)",
        "Public posting",
        "Purchases/payments (prepare to checkout; per-purchase approval still required)",
        "Deletes (only items explicitly named in task)",
        "Permission/security dialogs (only dialogs named in task)"
    };
    public static final int DEFAULT_LEASE_MIN = 30;
    public static final int MIN_LEASE_MIN = 5;
    public static final int MAX_LEASE_MIN = 120;

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("keelbridge", Context.MODE_PRIVATE);
    }
    public static int clampLease(int m) { return Math.max(MIN_LEASE_MIN, Math.min(MAX_LEASE_MIN, m)); }
    public static int leaseMinutes(Context c) { return clampLease(prefs(c).getInt("elevated_lease_min", DEFAULT_LEASE_MIN)); }
    public static boolean leaseIsCustom(Context c) { return prefs(c).getBoolean("elevated_lease_custom", false); }
    public static int customLeaseMinutes(Context c) { return clampLease(prefs(c).getInt("elevated_lease_custom_min", DEFAULT_LEASE_MIN)); }
    public static void setLeaseMinutes(Context c, int m) {
        prefs(c).edit().putInt("elevated_lease_min", clampLease(m)).putBoolean("elevated_lease_custom", false).apply();
    }
    public static void setCustomLeaseMinutes(Context c, int m) {
        int v = clampLease(m);
        prefs(c).edit().putInt("elevated_lease_min", v).putInt("elevated_lease_custom_min", v)
            .putBoolean("elevated_lease_custom", true).apply();
    }
    public static boolean isCategory(String s) {
        if (s == null) return false;
        for (String c : CATEGORIES) if (c.equals(s)) return true;
        return false;
    }
    public static boolean categoryEnabled(Context c, String cat) {
        return isCategory(cat) && prefs(c).getBoolean("elevated_cat_" + cat, false);
    }
    public static void setCategory(Context c, String cat, boolean on) {
        if (isCategory(cat)) prefs(c).edit().putBoolean("elevated_cat_" + cat, on).apply();
    }
    public static void turnOn(Context c) {
        long expiry = System.currentTimeMillis() + leaseMinutes(c) * 60000L;
        prefs(c).edit().putBoolean("elevated_on", true).putLong("elevated_expiry_ms", expiry).apply();
    }
    public static void turnOff(Context c) {
        prefs(c).edit().putBoolean("elevated_on", false).putLong("elevated_expiry_ms", 0).apply();
    }
    public static long expiryMs(Context c) { return prefs(c).getLong("elevated_expiry_ms", 0); }
    public static boolean active(Context c) {
        if (!prefs(c).getBoolean("elevated_on", false)) return false;
        if (System.currentTimeMillis() > expiryMs(c)) { turnOff(c); return false; }
        return true;
    }
    /** Category usable only while elevated switch ON in lease and ticked. */
    public static boolean allowed(Context c, String cat) { return active(c) && categoryEnabled(c, cat); }
    public static JSONObject json(Context c) throws Exception {
        JSONObject o = new JSONObject();
        boolean on = active(c);
        o.put("on", on);
        o.put("lease_minutes", leaseMinutes(c));
        o.put("lease_custom", leaseIsCustom(c));
        o.put("lease_expiry", on ? expiryMs(c) : 0);
        o.put("expiry_ms", on ? expiryMs(c) : 0);
        o.put("remaining_s", on ? Math.max(0, (expiryMs(c) - System.currentTimeMillis()) / 1000) : 0);
        JSONObject cats = new JSONObject();
        for (String cat : CATEGORIES) cats.put(cat, categoryEnabled(c, cat));
        o.put("categories", cats);
        o.put("blocked_apps", Allowlist.json(c).optJSONArray("blocked"));
        return o;
    }
    public static String summary(Context c) {
        if (!active(c)) return "OFF";
        long mins = Math.max(0, (expiryMs(c) - System.currentTimeMillis()) / 60000);
        int n = 0; for (String cat : CATEGORIES) if (categoryEnabled(c, cat)) n++;
        return "ON (" + n + " categories, " + mins + "m left)";
    }
}
