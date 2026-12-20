package app.keelbridge;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Autonomy allowlist. The phone is the source of truth: the owner picks
 * apps in AllowlistActivity with three tiers per app -- Observe / Reply /
 * Execute-source. Reply or Execute-source implies Observe; unchecking
 * Observe clears the others. Public builds seed no apps. The owner may
 * also maintain a blocked-apps list; it starts empty and blocked apps are
 * removed from every autonomy tier. Client config may only narrow this
 * list, never widen it.
 */
public class Allowlist {

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("keelbridge", Context.MODE_PRIVATE);
    }

    private static void seedDefaults(Context ctx) {
        SharedPreferences p = prefs(ctx);
        if (p.getBoolean("allowlist_seeded", false)) return;
        // Public edition: seed nothing. The owner chooses every app.
        p.edit()
                .putStringSet("allow_observe", new HashSet<String>())
                .putStringSet("allow_reply", new HashSet<String>())
                .putStringSet("allow_execute", new HashSet<String>())
                .putStringSet("blocked_apps", new HashSet<String>())
                .putBoolean("allowlist_seeded", true)
                .apply();
    }

    public static Set<String> blocked(Context ctx) {
        seedDefaults(ctx);
        Set<String> s = prefs(ctx).getStringSet("blocked_apps", null);
        Set<String> out = new TreeSet<>();
        if (s != null) out.addAll(s);
        return out;
    }

    public static boolean isBlocked(Context ctx, String pkg) {
        return pkg != null && blocked(ctx).contains(pkg);
    }

    public static void setBlocked(Context ctx, String pkg, boolean on) {
        seedDefaults(ctx);
        Set<String> blocked = new HashSet<>(blocked(ctx));
        if (on) blocked.add(pkg); else blocked.remove(pkg);
        SharedPreferences.Editor e = prefs(ctx).edit()
                .putStringSet("blocked_apps", blocked);
        if (on) {
            Set<String> observe = new HashSet<>(get(ctx, "allow_observe"));
            Set<String> reply = new HashSet<>(get(ctx, "allow_reply"));
            Set<String> execute = new HashSet<>(get(ctx, "allow_execute"));
            observe.remove(pkg); reply.remove(pkg); execute.remove(pkg);
            e.putStringSet("allow_observe", observe)
             .putStringSet("allow_reply", reply)
             .putStringSet("allow_execute", execute);
        }
        e.apply();
    }

    private static Set<String> get(Context ctx, String key) {
        seedDefaults(ctx);
        Set<String> s = prefs(ctx).getStringSet(key, null);
        Set<String> out = new TreeSet<>();
        if (s != null) out.addAll(s);
        out.removeAll(blocked(ctx));
        return out;
    }

    public static Set<String> observe(Context ctx) {
        Set<String> out = get(ctx, "allow_observe");
        // Tier implication: reply/execute imply observe, even if
        // prefs somehow drifted.
        out.addAll(get(ctx, "allow_reply"));
        out.addAll(get(ctx, "allow_execute"));
        out.removeAll(blocked(ctx));
        return out;
    }

    public static Set<String> reply(Context ctx) {
        return get(ctx, "allow_reply");
    }

    public static Set<String> execute(Context ctx) {
        return get(ctx, "allow_execute");
    }

    /**
     * Set one tier for one app, enforcing tier implication.
     * tier: "observe" | "reply" | "execute". Blocked packages are
     * refused. Changes persist immediately; the runner picks them
     * up next poll (narrowing applies at once).
     */
    public static void setTier(Context ctx, String pkg, String tier, boolean on) {
        if (isBlocked(ctx, pkg)) return;
        seedDefaults(ctx);
        Set<String> observe = new HashSet<>(get(ctx, "allow_observe"));
        Set<String> reply = new HashSet<>(get(ctx, "allow_reply"));
        Set<String> execute = new HashSet<>(get(ctx, "allow_execute"));
        if ("observe".equals(tier)) {
            if (on) {
                observe.add(pkg);
            } else {
                observe.remove(pkg);
                reply.remove(pkg);
                execute.remove(pkg);
            }
        } else if ("reply".equals(tier)) {
            if (on) { reply.add(pkg); observe.add(pkg); }
            else reply.remove(pkg);
        } else if ("execute".equals(tier)) {
            if (on) { execute.add(pkg); observe.add(pkg); }
            else execute.remove(pkg);
        } else {
            return;
        }
        observe.removeAll(blocked(ctx));
        reply.removeAll(blocked(ctx));
        execute.removeAll(blocked(ctx));
        prefs(ctx).edit()
                .putStringSet("allow_observe", observe)
                .putStringSet("allow_reply", reply)
                .putStringSet("allow_execute", execute)
                .apply();
    }

    private static JSONArray sortedArray(Set<String> s) {
        List<String> list = new ArrayList<>(s);
        Collections.sort(list);
        JSONArray arr = new JSONArray();
        for (String p : list) arr.put(p);
        return arr;
    }

    public static JSONObject json(Context ctx) throws Exception {
        JSONObject o = new JSONObject();
        o.put("observe", sortedArray(observe(ctx)));
        o.put("reply", sortedArray(reply(ctx)));
        o.put("execute", sortedArray(execute(ctx)));
        o.put("blocked", sortedArray(blocked(ctx)));
        return o;
    }

    /** "Observing 2 apps, reply in 0, execute from 1" */
    public static String summary(Context ctx) {
        return "Observing " + observe(ctx).size() + " apps, reply in "
                + reply(ctx).size() + ", execute from "
                + execute(ctx).size() + ", blocked "
                + blocked(ctx).size();
    }
}
