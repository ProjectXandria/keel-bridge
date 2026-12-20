package app.keelbridge;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Capability firewall (KEEL Bridge v1.1, Lane A).
 *
 * A profile is {name, allow:[caps], deny:[caps]}. DENY WINS over
 * allow, always, including wildcard entries ("hands.*" matches every
 * hands.* capability). The built-in default profile "full" allows
 * every known capability (back-compat with pre-v1.1 clients that send
 * no session/profile headers). Every custom profile is
 * DENY-BY-DEFAULT: a capability not explicitly allowed is refused.
 * An unknown capability name is refused under every profile,
 * including "full" -- a typo'd or future capability must fail closed,
 * never inherit full access.
 *
 * Sessions: a session id (X-Keel-Session header) is bound to a
 * profile via POST /sessions (coordinator wires that admin-scope
 * only; see INTEGRATION.md). A per-request X-Keel-Profile header may
 * only NARROW: the effective check must pass the bound profile AND
 * the header profile, so a session bound to "observer" cannot widen
 * itself by claiming "full" in a header. Binding to (or claiming) a
 * profile that does not exist yields a deny-all sentinel, never a
 * silent fallback to "full" -- a restart or a deleted profile must
 * not widen access.
 *
 * Pure Java, file-backed JSON persistence (profiles + session
 * bindings survive restart), JVM-harness-testable. Thread-safe:
 * BridgeServer handles requests on a pool.
 *
 * On-disk format:
 *   {"version":1,
 *    "profiles":[{"name":"...","allow":[...],"deny":[...]}],
 *    "sessions":{"<session-id>":"<profile-name>"}}
 * Built-in profiles are never written to disk and cannot be
 * overwritten or deleted through this API.
 */
public class CapabilityFirewall {

    /** Every capability name in the v1.1 contract, in contract order. */
    public static final String[] ALL_CAPABILITIES = {
        "eyes.read", "eyes.screen",
        "hands.tap", "hands.type", "hands.swipe", "hands.launch",
        "messages.read", "messages.send",
        "files.read", "files.write", "files.delete",
        "browser.browse",
        "purchases.make", "account.change",
        "notifications.read",
        "autonomy.run", "elevated.use", "workflows.run",
        "device.admin"
    };

    public static final String PROFILE_FULL = "full";
    public static final String PROFILE_OBSERVER = "observer";
    public static final String PROFILE_EDITOR = "editor";

    private static final Set<String> KNOWN = new LinkedHashSet<>();
    static {
        Collections.addAll(KNOWN, ALL_CAPABILITIES);
    }

    public static boolean isKnownCapability(String cap) {
        return cap != null && KNOWN.contains(cap);
    }

    /** True for an exact cap or a "prefix.*" wildcard over known caps. */
    public static boolean isValidEntry(String entry) {
        if (entry == null) return false;
        if (KNOWN.contains(entry)) return true;
        if (entry.endsWith(".*")) {
            String prefix = entry.substring(0, entry.length() - 1); // keeps dot
            for (String cap : ALL_CAPABILITIES) {
                if (cap.startsWith(prefix)) return true;
            }
        }
        return false;
    }

    private static boolean entryMatches(String entry, String cap) {
        if (entry.equals(cap)) return true;
        if (entry.endsWith(".*")) {
            return cap.startsWith(entry.substring(0, entry.length() - 1));
        }
        return false;
    }

    // ---------------- profile ----------------

    public static final class Profile {
        public final String name;
        public final Set<String> allow;
        public final Set<String> deny;
        /** full only: capabilities not listed are allowed. */
        public final boolean allowByDefault;
        public final boolean builtin;

        Profile(String name, Set<String> allow, Set<String> deny,
                boolean allowByDefault, boolean builtin) {
            this.name = name;
            this.allow = Collections.unmodifiableSet(new TreeSet<>(allow));
            this.deny = Collections.unmodifiableSet(new TreeSet<>(deny));
            this.allowByDefault = allowByDefault;
            this.builtin = builtin;
        }

        /** Deny wins; then allow; then the profile default. */
        public boolean allows(String cap) {
            if (!isKnownCapability(cap)) return false;
            for (String d : deny) if (entryMatches(d, cap)) return false;
            for (String a : allow) if (entryMatches(a, cap)) return true;
            return allowByDefault;
        }

        boolean explicitlyDenied(String cap) {
            for (String d : deny) if (entryMatches(d, cap)) return true;
            return false;
        }
    }

    private static Profile builtinFull() {
        Set<String> all = new TreeSet<>();
        Collections.addAll(all, ALL_CAPABILITIES);
        return new Profile(PROFILE_FULL, all, new TreeSet<>(), true, true);
    }

    private static Profile builtinObserver() {
        // Read-not-send: see everything, change nothing.
        Set<String> allow = new TreeSet<>();
        Collections.addAll(allow,
                "eyes.read", "eyes.screen", "messages.read",
                "files.read", "notifications.read");
        return new Profile(PROFILE_OBSERVER, allow, new TreeSet<>(),
                false, true);
    }

    private static Profile builtinEditor() {
        // Edit-not-delete: read and write files, never delete/send/buy.
        Set<String> allow = new TreeSet<>();
        Collections.addAll(allow,
                "eyes.read", "eyes.screen", "files.read", "files.write");
        Set<String> deny = new TreeSet<>();
        Collections.addAll(deny, "files.delete", "messages.send",
                "purchases.make", "account.change", "device.admin");
        return new Profile(PROFILE_EDITOR, allow, deny, false, true);
    }

    // ---------------- decision ----------------

    public static final class Decision {
        public final boolean allowed;
        public final String capability;
        /** Effective profile that decided (the denying one, if denied). */
        public final String profile;
        /** allowed | denied_explicit | denied_default |
         *  unknown_capability | unknown_profile */
        public final String reason;
        public final String hint;

        Decision(boolean allowed, String capability, String profile,
                 String reason, String hint) {
            this.allowed = allowed;
            this.capability = capability;
            this.profile = profile;
            this.reason = reason;
            this.hint = hint;
        }

        /** Contract denial body: 403 {ok:false, stage, capability, profile, hint}. */
        public String denialJson() {
            return "{\"ok\":false,\"stage\":\"capability_denied\""
                    + ",\"capability\":" + JsonLite.quote(capability)
                    + ",\"profile\":" + JsonLite.quote(profile)
                    + ",\"reason\":" + JsonLite.quote(reason)
                    + ",\"hint\":" + JsonLite.quote(hint) + "}";
        }
    }

    public enum PutResult {
        OK, RESERVED_NAME, BAD_NAME, UNKNOWN_CAPABILITY, LIMIT_REACHED
    }

    // ---------------- state ----------------

    private final File file; // null = in-memory only
    private final Map<String, Profile> builtins = new LinkedHashMap<>();
    private final Map<String, Profile> custom = new LinkedHashMap<>();
    private final Map<String, String> sessions = new LinkedHashMap<>();
    /** -1 = unlimited. Coordinator sets 1 on the free tier. */
    private int maxCustomProfiles = -1;
    private boolean loadError = false;
    /** Per-session firewall is OPT-IN, OFF by default (owner decision 2026-12-16):
     *  off = current settings govern exactly as pre-v1.1. */
    private boolean enabled = false;

    public CapabilityFirewall(File file) {
        this.file = file;
        builtins.put(PROFILE_FULL, builtinFull());
        builtins.put(PROFILE_OBSERVER, builtinObserver());
        builtins.put(PROFILE_EDITOR, builtinEditor());
        load();
    }

    /** In-memory firewall (tests, ephemeral use). */
    public CapabilityFirewall() { this(null); }

    public synchronized void setMaxCustomProfiles(int max) {
        this.maxCustomProfiles = max;
    }

    /** True if the persisted file existed but could not be parsed.
     *  Custom profiles/sessions are then empty; built-ins still work
     *  and any bound-session name resolves deny-all (fail closed). */
    public synchronized boolean hadLoadError() { return loadError; }

    public synchronized boolean enabled() { return enabled; }

    public synchronized void setEnabled(boolean on) {
        enabled = on;
        persist();
    }

    // ---------------- profile CRUD ----------------

    public synchronized PutResult putProfile(String name,
            Set<String> allow, Set<String> deny) {
        if (!validName(name)) return PutResult.BAD_NAME;
        if (builtins.containsKey(name)) return PutResult.RESERVED_NAME;
        Set<String> a = allow == null ? new TreeSet<>() : new TreeSet<>(allow);
        Set<String> d = deny == null ? new TreeSet<>() : new TreeSet<>(deny);
        for (String e : a) if (!isValidEntry(e)) return PutResult.UNKNOWN_CAPABILITY;
        for (String e : d) if (!isValidEntry(e)) return PutResult.UNKNOWN_CAPABILITY;
        if (!custom.containsKey(name) && maxCustomProfiles >= 0
                && custom.size() >= maxCustomProfiles) {
            return PutResult.LIMIT_REACHED;
        }
        custom.put(name, new Profile(name, a, d, false, false));
        persist();
        return PutResult.OK;
    }

    /** Delete a custom profile. Sessions bound to it keep the binding
     *  name and resolve deny-all until rebound -- deleting a profile
     *  must never widen a live session to "full". */
    public synchronized boolean deleteProfile(String name) {
        if (name == null || builtins.containsKey(name)) return false;
        boolean removed = custom.remove(name) != null;
        if (removed) persist();
        return removed;
    }

    public synchronized Profile profile(String name) {
        if (name == null) return null;
        Profile p = builtins.get(name);
        return p != null ? p : custom.get(name);
    }

    public synchronized List<String> profileNames() {
        List<String> out = new ArrayList<>(builtins.keySet());
        out.addAll(custom.keySet());
        return out;
    }

    public synchronized int customProfileCount() { return custom.size(); }

    private static boolean validName(String name) {
        if (name == null || name.isEmpty() || name.length() > 64) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!ok) return false;
        }
        return true;
    }

    // ---------------- sessions ----------------

    /**
     * Bind a session to a profile. The binding is recorded even if
     * the profile does not exist (checks then deny-all); the return
     * value says whether the profile exists so the coordinator can
     * answer 404/400 while still failing closed. Returns false and
     * records nothing for a malformed session id.
     */
    public synchronized boolean bindSession(String sessionId, String profileName) {
        if (!validSessionId(sessionId) || profileName == null) return false;
        sessions.put(sessionId, profileName);
        persist();
        return profile(profileName) != null;
    }

    public synchronized boolean unbindSession(String sessionId) {
        if (sessionId == null) return false;
        boolean removed = sessions.remove(sessionId) != null;
        if (removed) persist();
        return removed;
    }

    /** Bound profile name for a session, or null if unbound. */
    public synchronized String boundProfile(String sessionId) {
        return sessionId == null ? null : sessions.get(sessionId);
    }

    private static boolean validSessionId(String id) {
        if (id == null || id.isEmpty() || id.length() > 128) return false;
        for (int i = 0; i < id.length(); i++) {
            if (id.charAt(i) < 0x21 || id.charAt(i) == 0x7f) return false;
        }
        return true;
    }

    // ---------------- checks ----------------

    /**
     * Effective check for one request. Resolution:
     *   bound = session binding, else "full" (back-compat default)
     *   headerProfile, when present, must ALSO allow (narrow-only)
     * Unknown profile names deny everything.
     */
    public synchronized Decision check(String sessionId,
            String headerProfile, String capability) {
        if (!enabled) {
            // Optional layer off: identical to pre-v1.1 behavior.
            return new Decision(true, capability, PROFILE_FULL,
                    "firewall_off", "");
        }
        String boundName = boundProfile(sessionId);
        if (boundName == null) boundName = PROFILE_FULL;
        Decision d = checkProfile(boundName, capability);
        if (!d.allowed) return d;
        if (headerProfile != null && !headerProfile.isEmpty()
                && !headerProfile.equals(boundName)) {
            Decision h = checkProfile(headerProfile, capability);
            if (!h.allowed) return h;
        }
        return d;
    }

    public synchronized Decision checkProfile(String profileName,
            String capability) {
        if (!isKnownCapability(capability)) {
            return new Decision(false, capability,
                    profileName == null ? "" : profileName,
                    "unknown_capability",
                    "unknown capability; refusing (fail closed)");
        }
        Profile p = profile(profileName);
        if (p == null) {
            return new Decision(false, capability,
                    profileName == null ? "" : profileName,
                    "unknown_profile",
                    "profile does not exist; refusing (fail closed). "
                            + "Create it or bind the session to an existing profile.");
        }
        if (p.allows(capability)) {
            return new Decision(true, capability, p.name, "allowed", "");
        }
        if (p.explicitlyDenied(capability)) {
            return new Decision(false, capability, p.name, "denied_explicit",
                    "profile '" + p.name + "' explicitly denies "
                            + capability + " (deny wins)");
        }
        return new Decision(false, capability, p.name, "denied_default",
                "profile '" + p.name + "' does not allow " + capability
                        + " (custom profiles are deny-by-default)");
    }

    // ---------------- JSON views ----------------

    public synchronized String profilesJson() {
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"profiles\":[");
        boolean first = true;
        List<Profile> all = new ArrayList<>(builtins.values());
        all.addAll(custom.values());
        for (Profile p : all) {
            if (!first) sb.append(',');
            first = false;
            sb.append(profileJson(p));
        }
        sb.append("],\"capabilities\":[");
        for (int i = 0; i < ALL_CAPABILITIES.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(JsonLite.quote(ALL_CAPABILITIES[i]));
        }
        sb.append("],\"enabled\":").append(enabled)
          .append(",\"optional\":true")
          .append(",\"default_profile\":\"full\"")
          .append(",\"default_note\":\"off = current settings govern\"}");
        return sb.toString();
    }

    private static String profileJson(Profile p) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"name\":").append(JsonLite.quote(p.name));
        sb.append(",\"builtin\":").append(p.builtin);
        sb.append(",\"allow_by_default\":").append(p.allowByDefault);
        sb.append(",\"allow\":[");
        boolean first = true;
        for (String a : p.allow) {
            if (!first) sb.append(',');
            first = false;
            sb.append(JsonLite.quote(a));
        }
        sb.append("],\"deny\":[");
        first = true;
        for (String d : p.deny) {
            if (!first) sb.append(',');
            first = false;
            sb.append(JsonLite.quote(d));
        }
        return sb.append("]}").toString();
    }

    // ---------------- persistence ----------------

    private void load() {
        String text = JsonLite.readFile(file);
        if (text == null) return;
        try {
            Map<String, Object> root = JsonLite.parseObject(text);
            Object en = root.get("enabled");
            enabled = en instanceof Boolean && (Boolean) en;
            List<Object> profiles = JsonLite.list(root, "profiles");
            if (profiles != null) {
                for (Object o : profiles) {
                    if (!(o instanceof Map)) continue;
                    @SuppressWarnings("unchecked")
                    Map<String, Object> pm = (Map<String, Object>) o;
                    String name = JsonLite.str(pm, "name");
                    if (!validName(name) || builtins.containsKey(name)) continue;
                    Set<String> allow = stringSet(JsonLite.list(pm, "allow"));
                    Set<String> deny = stringSet(JsonLite.list(pm, "deny"));
                    // Drop entries that are not valid caps/wildcards:
                    // a hand-edited file must not invent capabilities.
                    allow.removeIf(e -> !isValidEntry(e));
                    deny.removeIf(e -> !isValidEntry(e));
                    custom.put(name, new Profile(name, allow, deny,
                            false, false));
                }
            }
            Map<String, Object> sess = JsonLite.obj(root, "sessions");
            if (sess != null) {
                for (Map.Entry<String, Object> e : sess.entrySet()) {
                    if (validSessionId(e.getKey())
                            && e.getValue() instanceof String) {
                        sessions.put(e.getKey(), (String) e.getValue());
                    }
                }
            }
        } catch (Exception e) {
            loadError = true;
            custom.clear();
            sessions.clear();
        }
    }

    private static Set<String> stringSet(List<Object> list) {
        Set<String> out = new TreeSet<>();
        if (list != null) {
            for (Object o : list) if (o instanceof String) out.add((String) o);
        }
        return out;
    }

    private void persist() {
        if (file == null) return;
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", 1);
        root.put("enabled", enabled);
        List<Object> profiles = new ArrayList<>();
        for (Profile p : custom.values()) {
            Map<String, Object> pm = new LinkedHashMap<>();
            pm.put("name", p.name);
            pm.put("allow", new ArrayList<>(p.allow));
            pm.put("deny", new ArrayList<>(p.deny));
            profiles.add(pm);
        }
        root.put("profiles", profiles);
        root.put("sessions", new LinkedHashMap<>(sessions));
        JsonLite.writeFileAtomic(file, JsonLite.write(root));
    }
}
