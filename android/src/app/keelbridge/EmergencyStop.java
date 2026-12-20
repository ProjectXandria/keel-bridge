package app.keelbridge;

import java.io.File;
import java.util.Map;

/**
 * Emergency stop (KEEL Bridge v1.1, Lane A).
 *
 * Semantics, mirroring Autonomy/Elevated physical-toggle discipline:
 *   - Turning ON is always free: any token scope, in-app button,
 *     notification action. POST /emergency-stop {on:true}.
 *   - Clearing is PHYSICAL ONLY: the in-app toggle in MainActivity.
 *     An API clear attempt is refused 403
 *     stage:"emergency_stop_physical_clear" for every scope,
 *     including admin. There is deliberately no code path from a
 *     network request to clearPhysical(); the coordinator must only
 *     call it from the in-app toggle handler (see INTEGRATION.md).
 *   - Persisted in a flag file (app-private storage) so a service
 *     restart, app update, or phone reboot cannot silently clear it.
 *     EmergencyStopAndroid mirrors the flag into SharedPrefs; either
 *     source saying ON means ON (fail closed).
 *   - A corrupt/unparseable flag file reads as ON. If we cannot
 *     prove the stop is off, it is on.
 *   - While ON: hands/autonomy/workflow/file-write (and every other
 *     state-changing capability) refused 423 stage:"emergency_stop".
 *     Reads (ping/ui/blackbox/...) still allowed, and stop-class
 *     endpoints (stop autonomy/elevated, close owner compose, ack
 *     owner messages, deny a confirmation) stay reachable so the
 *     owner is never locked out of stopping things further.
 *
 * Pure Java logic, JVM-harness-testable. Android/SharedPrefs glue is
 * in EmergencyStopAndroid.java, clearly separated.
 *
 * Flag file format:
 *   {"on":true,"since_ms":123,"set_by":"api|in_app|notification",
 *    "reason":"..."}
 */
public class EmergencyStop {

    public static final String STAGE_ON = "emergency_stop";
    public static final String STAGE_PHYSICAL_CLEAR =
            "emergency_stop_physical_clear";
    public static final int HTTP_LOCKED = 423;
    public static final int HTTP_FORBIDDEN = 403;

    private final File file; // null = in-memory only (tests)
    private boolean on;
    private long sinceMs;
    private String setBy = "";
    private String reason = "";
    private boolean corruptFlag;

    public EmergencyStop(File file) {
        this.file = file;
        load();
    }

    public EmergencyStop() { this(null); }

    private void load() {
        String text = JsonLite.readFile(file);
        if (text == null) {
            on = false;
            return;
        }
        try {
            Map<String, Object> m = JsonLite.parseObject(text);
            on = JsonLite.bool(m, "on", false);
            sinceMs = JsonLite.lng(m, "since_ms", 0);
            String sb = JsonLite.str(m, "set_by");
            setBy = sb == null ? "" : sb;
            String r = JsonLite.str(m, "reason");
            reason = r == null ? "" : r;
        } catch (Exception e) {
            // Flag file exists but cannot be read as JSON: fail closed.
            on = true;
            corruptFlag = true;
            sinceMs = file != null ? file.lastModified() : 0;
            setBy = "corrupt_flag";
            reason = "emergency stop flag unreadable; treating as ON";
        }
    }

    public synchronized boolean isOn() { return on; }
    public synchronized long sinceMs() { return on ? sinceMs : 0; }
    public synchronized String setBy() { return setBy; }
    public synchronized boolean hadCorruptFlag() { return corruptFlag; }

    /**
     * Turn the stop ON. Always allowed, any caller. Idempotent:
     * re-stopping keeps the original since_ms (first stop wins, so
     * the owner sees how long it has really been stopped).
     * Returns true if this call transitioned OFF->ON.
     */
    public synchronized boolean turnOn(String source, String reasonIn) {
        return turnOn(source, reasonIn, System.currentTimeMillis());
    }

    public synchronized boolean turnOn(String source, String reasonIn,
            long nowMs) {
        if (on) return false;
        on = true;
        sinceMs = nowMs;
        setBy = sanitize(source, 32);
        reason = sanitize(reasonIn, 200);
        corruptFlag = false;
        persist();
        return true;
    }

    /**
     * API clear attempt: ALWAYS refused, whatever the scope. The
     * coordinator returns this body with HTTP 403. There is no
     * parameter that makes this succeed -- that is the point.
     */
    public synchronized String apiClearRefusalJson() {
        return "{\"ok\":false,\"stage\":\"" + STAGE_PHYSICAL_CLEAR + "\""
                + ",\"emergency_stop\":" + on
                + ",\"hint\":\"emergency stop can only be cleared with "
                + "the physical toggle in the KEEL Bridge app\"}";
    }

    /**
     * PHYSICAL CLEAR ONLY. Call exclusively from the in-app toggle
     * handler in MainActivity (owner's finger on the phone). Never
     * wire this to any network endpoint, workflow step, or SDK call.
     * Returns true if this call transitioned ON->OFF.
     */
    public synchronized boolean clearPhysical() {
        if (!on) return false;
        on = false;
        sinceMs = 0;
        setBy = "";
        reason = "";
        corruptFlag = false;
        persist();
        return true;
    }

    // ---------------- gating ----------------

    /** Capabilities refused while the stop is on. Reads pass. */
    public static boolean blocksCapability(String capability) {
        if (capability == null) return true; // unknown: fail closed
        switch (capability) {
            case "eyes.read":
            case "eyes.screen":
            case "messages.read":
            case "files.read":
            case "notifications.read":
                return false;
            default:
                // hands.*, messages.send, files.write/delete,
                // browser.browse, purchases.make, account.change,
                // autonomy.run, elevated.use, workflows.run,
                // device.admin, and anything unknown.
                return true;
        }
    }

    /**
     * Endpoint-level gate for the coordinator, usable before the
     * capability mapping is consulted. Read endpoints and stop-class
     * endpoints pass; everything else is refused while ON.
     */
    public static boolean blocksEndpoint(String path, String method) {
        if (path == null) return true;
        if (isStopClassEndpoint(path)) return false;
        if (isReadEndpoint(path, method)) return false;
        return true;
    }

    /** Endpoints that must stay reachable while stopped: they only
     *  stop things, report state, or carry owner communication. */
    public static boolean isStopClassEndpoint(String path) {
        if (path == null) return false;
        return path.equals("/emergency-stop")
                || path.equals("/autonomy/stop")
                || path.equals("/elevated/stop")
                || path.equals("/guard/pause")
                || path.equals("/guard/compose-close")
                || path.equals("/owner-messages/ack")
                || path.startsWith("/confirmations/");
        // Note: approving a confirmation while stopped is recorded
        // by the registry, but executing the approved action still
        // passes through this gate and is refused until physical
        // clear. Deny is always safe.
    }

    public static boolean isReadEndpoint(String path, String method) {
        if (path == null) return false;
        switch (path) {
            case "/ping": case "/roots": case "/list": case "/stat":
            case "/hash": case "/read": case "/search":
            case "/screen/info": case "/screen": case "/screen/stream":
            case "/telemetry": case "/scan": case "/ui":
            case "/semantic": case "/notifications": case "/inbox":
            case "/guard": case "/consent": case "/events":
            case "/diag": case "/sensors": case "/apps":
            case "/usage": case "/wifi": case "/pixel":
            case "/template": case "/device": case "/autonomy":
            case "/hands/info": case "/macro/list":
            case "/files/manifest": case "/geofence": case "/boot":
            case "/twin/info": case "/twin/stop":
            case "/owner-messages": case "/compute/info":
            case "/compute/job": case "/blackbox":
            case "/blackbox/export": case "/blackbox/playback":
            case "/blackbox/verify-key": case "/recovery":
            case "/profiles": case "/confirmations":
                return true;
            default:
                // Prefix reads for parameterized GET routes.
                if (path.startsWith("/tasks/") && "GET".equals(method)) {
                    return true;
                }
                if (path.startsWith("/workflows") && "GET".equals(method)) {
                    return true;
                }
                if (path.startsWith("/confirmations/") && "GET".equals(method)) {
                    return true;
                }
                return false;
        }
    }

    /** 423 refusal body for a blocked capability/endpoint. */
    public synchronized String refusalJson(String capabilityOrPath) {
        return "{\"ok\":false,\"stage\":\"" + STAGE_ON + "\""
                + ",\"emergency_stop\":true"
                + ",\"since_ms\":" + sinceMs
                + ",\"blocked\":" + JsonLite.quote(capabilityOrPath)
                + ",\"hint\":\"emergency stop is on; clear it with the "
                + "physical toggle in the KEEL Bridge app\"}";
    }

    public synchronized String stateJson() {
        return "{\"ok\":true,\"emergency_stop\":" + on
                + ",\"since_ms\":" + (on ? sinceMs : 0)
                + ",\"set_by\":" + JsonLite.quote(setBy)
                + ",\"reason\":" + JsonLite.quote(reason)
                + ",\"clear\":\"physical_toggle_only\"}";
    }

    private void persist() {
        if (file == null) return;
        String json = "{\"on\":" + on
                + ",\"since_ms\":" + sinceMs
                + ",\"set_by\":" + JsonLite.quote(setBy)
                + ",\"reason\":" + JsonLite.quote(reason) + "}";
        JsonLite.writeFileAtomic(file, json);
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
