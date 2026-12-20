package app.keelbridge;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

/**
 * DeviceIdentity -- stable per-device identity for the KEEL Bridge
 * multi-device network (v1.1, api_version 13). Lane D.
 *
 * Pure JVM logic: no Android imports, so it is unit-testable off-device
 * (see DeviceIdentityHarness). Android glue (SharedPreferences store,
 * NsdManager advertise, Build.MODEL) lives in DeviceIdentityNsd.java.
 *
 * Contract (CONTRACTS.md, multi-device):
 *   GET  /device      -> {device_id (stable UUID persisted), name, model,
 *                         api_version, capabilities:[...], emergency_stop,
 *                         lease_state}
 *   POST /device/name {name}   admin scope
 *   Discovery: mDNS/NSD advertise _keelbridge._tcp + SDK-side registry.
 *
 * NOTE -- path collision the coordinator must resolve: in api_version 12,
 * GET /device is already the device-ACTIONS endpoint (brightness, rotation,
 * dnd, flashlight, keep_awake_ms; PROTOCOL.md section 9, hands scope).
 * Recommended merge: GET /device with NO action parameters returns the
 * identity object below (read scope); with any action parameter it keeps
 * the v12 behavior (hands scope). That is additive and breaks no client.
 * POST /device/name is new and unambiguous.
 *
 * Security invariants:
 *  - device_id is an identifier, not a credential. It is safe to advertise
 *    over mDNS TXT and to return to any token scope.
 *  - Tokens NEVER go in the TXT record, the identity JSON, or the service
 *    name. Discovery tells a coordinator WHERE a bridge is and WHICH
 *    device it claims to be; pairing (owner copying a token) is still the
 *    only way to get authority over it.
 *  - The id is generated once and persisted. It survives app restarts and
 *    updates; it changes only if app data is cleared / app reinstalled
 *    (fresh store). Coordinators pin the id at enrollment and warn on
 *    mismatch (possible impostor at the same address, or a reinstall).
 */
public final class DeviceIdentity {

    /** mDNS/NSD service type advertised by the phone. */
    public static final String SERVICE_TYPE = "_keelbridge._tcp";

    /** api_version this identity shape belongs to. */
    public static final int API_VERSION = 13;

    static final String KEY_DEVICE_ID = "device_id";
    static final String KEY_DEVICE_NAME = "device_name";

    /** Owner-set display name limits. Names are shown in coordinator UIs
     *  and advertised over mDNS, so keep them short and printable. */
    public static final int MAX_NAME_LEN = 48;

    /**
     * Capability names from CONTRACTS.md (capability firewall). Advertised
     * in GET /device so a coordinator can show what a device could do
     * before routing; the phone still enforces profile/scope per request.
     * Lane A owns the firewall itself; this list must stay in sync.
     */
    public static final List<String> CAPABILITIES = Collections.unmodifiableList(Arrays.asList(
            "eyes.read", "eyes.screen",
            "hands.tap", "hands.type", "hands.swipe", "hands.launch",
            "messages.read", "messages.send",
            "files.read", "files.write", "files.delete",
            "browser.browse", "purchases.make", "account.change",
            "notifications.read", "autonomy.run", "elevated.use",
            "workflows.run", "device.admin"));

    // ------------------------------------------------------------ storage

    /** Minimal key/value persistence. Android impl: SharedPreferences
     *  (DeviceIdentityNsd.SharedPrefsStore). JVM impls below for tests. */
    public interface Store {
        String get(String key);            // null when absent
        void put(String key, String value);
    }

    /** UUID source, injectable so tests are deterministic. */
    public interface IdGenerator {
        String newId();
    }

    public static final IdGenerator RANDOM_UUID = new IdGenerator() {
        @Override public String newId() { return UUID.randomUUID().toString(); }
    };

    /** In-memory store (tests, previews). Not persistent. */
    public static final class MemoryStore implements Store {
        private final Map<String, String> map = new HashMap<String, String>();
        @Override public String get(String key) { return map.get(key); }
        @Override public void put(String key, String value) { map.put(key, value); }
    }

    /**
     * File-backed store (java.util.Properties). JVM-testable persistence
     * with the same semantics as the SharedPreferences store: values
     * survive process restarts. On Android prefer SharedPrefsStore
     * (app-private, atomic-ish); this exists for the harness and any
     * non-Android embedding.
     */
    public static final class FileStore implements Store {
        private final File file;
        private final Properties props = new Properties();

        public FileStore(File file) {
            this.file = file;
            if (file.isFile()) {
                FileInputStream in = null;
                try {
                    in = new FileInputStream(file);
                    props.load(in);
                } catch (IOException ignored) {
                    // Corrupt/unreadable store: start empty. device_id will
                    // be regenerated -- coordinators see an identity change
                    // and warn, which is the correct failure mode.
                } finally {
                    if (in != null) try { in.close(); } catch (IOException ignored) {}
                }
            }
        }

        @Override public synchronized String get(String key) {
            return props.getProperty(key);
        }

        @Override public synchronized void put(String key, String value) {
            props.setProperty(key, value);
            File parent = file.getAbsoluteFile().getParentFile();
            if (parent != null) parent.mkdirs();
            FileOutputStream out = null;
            try {
                out = new FileOutputStream(file);
                props.store(out, "keel-bridge device identity");
            } catch (IOException e) {
                throw new IllegalStateException("cannot persist device identity to " + file, e);
            } finally {
                if (out != null) try { out.close(); } catch (IOException ignored) {}
            }
        }
    }

    // ------------------------------------------------------------ identity

    private final Store store;
    private final IdGenerator idGenerator;
    private String cachedId;

    public DeviceIdentity(Store store) {
        this(store, RANDOM_UUID);
    }

    public DeviceIdentity(Store store, IdGenerator idGenerator) {
        if (store == null) throw new IllegalArgumentException("store == null");
        this.store = store;
        this.idGenerator = idGenerator == null ? RANDOM_UUID : idGenerator;
    }

    /**
     * The stable device UUID. Generated and persisted on first call;
     * returned verbatim thereafter. A persisted value that is not a
     * well-formed UUID (corruption, hand-edited prefs) is replaced --
     * a malformed id would poison coordinator registries forever.
     */
    public synchronized String deviceId() {
        if (cachedId != null) return cachedId;
        String existing = store.get(KEY_DEVICE_ID);
        if (isValidUuid(existing)) {
            cachedId = existing;
            return cachedId;
        }
        String fresh = idGenerator.newId();
        if (!isValidUuid(fresh)) {
            // A broken generator must not mint a broken identity.
            fresh = UUID.randomUUID().toString();
        }
        store.put(KEY_DEVICE_ID, fresh);
        cachedId = fresh;
        return cachedId;
    }

    public static boolean isValidUuid(String s) {
        if (s == null) return false;
        try {
            // UUID.fromString is lenient about some shapes; require the
            // canonical 36-char form coordinators will compare against.
            return s.length() == 36 && UUID.fromString(s).toString().equalsIgnoreCase(s);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * Owner-set display name, or {@code fallback} (typically the model)
     * when unset. Never returns null/empty if fallback is non-empty.
     */
    public String name(String fallback) {
        String n = store.get(KEY_DEVICE_NAME);
        if (n != null && !n.trim().isEmpty()) return n;
        return fallback == null ? "" : fallback;
    }

    /**
     * Set the display name (POST /device/name, admin scope -- scope check
     * is BridgeServer's job, not this class's). Returns the stored name.
     * Throws IllegalArgumentException on an unusable name so the endpoint
     * can answer 400 stage:"parse".
     */
    public String setName(String raw) {
        String clean = sanitizeName(raw);
        if (clean.isEmpty()) {
            throw new IllegalArgumentException("device name must not be empty");
        }
        store.put(KEY_DEVICE_NAME, clean);
        return clean;
    }

    /**
     * Trim, strip control characters (incl. newlines -- the name lands in
     * logs, notifications and mDNS), collapse runs of whitespace, cap at
     * MAX_NAME_LEN. Unicode letters are kept: owners name phones in every
     * language. Returns "" for null/blank input.
     */
    public static String sanitizeName(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        boolean lastWasSpace = true; // also trims leading space
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (Character.isISOControl(c)) continue;
            if (Character.isWhitespace(c)) {
                if (!lastWasSpace) sb.append(' ');
                lastWasSpace = true;
            } else {
                sb.append(c);
                lastWasSpace = false;
            }
        }
        String s = sb.toString().trim();
        if (s.length() > MAX_NAME_LEN) s = s.substring(0, MAX_NAME_LEN).trim();
        return s;
    }

    // ------------------------------------------------------------ payloads

    /**
     * GET /device response body (without the outer {"ok":true} merge --
     * BridgeServer adds ok). Built by hand so this class needs no
     * org.json on the JVM; on Android the coordinator may equally build a
     * JSONObject from the same fields.
     *
     * @param model          e.g. Build.MANUFACTURER + " " + Build.MODEL
     * @param emergencyStop  current emergency-stop flag (lane A)
     * @param leaseState     e.g. "off" / "on" / "expired" (autonomy lease)
     */
    public String identityJson(String model, boolean emergencyStop, String leaseState) {
        StringBuilder sb = new StringBuilder(512);
        sb.append('{');
        appendField(sb, "device_id", deviceId()); sb.append(',');
        appendField(sb, "name", name(model)); sb.append(',');
        appendField(sb, "model", model == null ? "" : model); sb.append(',');
        sb.append("\"api_version\":").append(API_VERSION).append(',');
        sb.append("\"capabilities\":[");
        for (int i = 0; i < CAPABILITIES.size(); i++) {
            if (i > 0) sb.append(',');
            appendString(sb, CAPABILITIES.get(i));
        }
        sb.append("],");
        sb.append("\"emergency_stop\":").append(emergencyStop).append(',');
        appendField(sb, "lease_state", leaseState == null ? "off" : leaseState);
        sb.append('}');
        return sb.toString();
    }

    /**
     * mDNS TXT record for the NSD advertisement. Keys are short (TXT
     * records are size-limited and every byte is broadcast on the LAN):
     *   id   = device_id (stable UUID)
     *   name = display name
     *   api  = api_version
     *   mdl  = model
     * NEVER add a token, scope, or lease detail here. Discovery is
     * unauthenticated by design; authority still comes from pairing.
     */
    public Map<String, String> txtRecord(String model) {
        Map<String, String> txt = new LinkedHashMap<String, String>();
        txt.put("id", deviceId());
        txt.put("name", name(model));
        txt.put("api", String.valueOf(API_VERSION));
        txt.put("mdl", model == null ? "" : model);
        return txt;
    }

    /**
     * NSD service instance name: human-recognizable in discovery UIs,
     * unique enough to tell two bridges apart before TXT resolution.
     * e.g. "KEEL Bridge (Pixel 8) a1b2c3". The short id suffix is the
     * first 6 hex chars of the UUID -- a label, not a credential.
     */
    public String serviceName(String model) {
        String base = "KEEL Bridge (" + name(model) + ")";
        String id = deviceId();
        String suffix = id.length() >= 6 ? id.substring(0, 6) : id;
        return sanitizeName(base + " " + suffix);
    }

    // ------------------------------------------------------------ JSON utils

    private static void appendField(StringBuilder sb, String key, String value) {
        appendString(sb, key);
        sb.append(':');
        appendString(sb, value == null ? "" : value);
    }

    /** Minimal, correct JSON string escaping. */
    static void appendString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':  sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        sb.append('"');
    }
}
