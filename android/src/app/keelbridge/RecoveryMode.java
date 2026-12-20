package app.keelbridge;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Recovery mode watchdog (KEEL Bridge v1.1, Lane B).
 *
 * Watches the mutating-action stream and auto-pauses when the agent is
 * demonstrably stuck or lost, instead of letting it tap forever:
 *
 *   repeated_action     >= 4 identical actions in 60s, same ui_hash
 *   no_ui_change        3 consecutive (not all identical) mutating actions
 *                       with zero ui_hash change -- varied inputs, dead UI.
 *                       The not-all-identical clause keeps this distinct
 *                       from repeated_action, which owns the same-action
 *                       loop at its own threshold.
 *   wrong_foreground    foreground package != task's expected package for
 *                       2 consecutive observations (debounce: one sample
 *                       can be a launch transition; two is lost)
 *   service_disconnect  accessibility service disconnected (immediate)
 *   app_crash           target package gone (immediate, glue-detected)
 *
 * Read-only actions (ui dump, semantic read, ping, screenshot) must be
 * observed with mutating=false: polling the UI is normal and never
 * counts toward stuck detectors. That exemption plus the thresholds is
 * the false-positive defense; normal varied work with a changing UI
 * never triggers (harness-proven).
 *
 * State machine: normal --trigger--> paused --owner resume--> normal.
 * While paused, observations are ignored (no re-trigger, `since` frozen).
 * Resume is owner-only and refused while the accessibility service is
 * still disconnected. On trigger the listener fires exactly once; glue
 * wires it to guard pause + autonomy hold + blackbox record + owner
 * notification (see INTEGRATION.md). This class itself touches no
 * Android APIs and sends nothing.
 *
 * GET /recovery body: {state, reason, since, last_safe, trigger_count}
 * where last_safe is the last observation before the trigger window --
 * the point a human (or a resumed task) should reason from.
 */
public class RecoveryMode {

    public static final String NORMAL = "normal";
    public static final String PAUSED = "paused";

    public static final String REPEATED_ACTION = "repeated_action";
    public static final String NO_UI_CHANGE = "no_ui_change";
    public static final String WRONG_FOREGROUND = "wrong_foreground";
    public static final String SERVICE_DISCONNECT = "service_disconnect";
    public static final String APP_CRASH = "app_crash";
    public static final String OWNER_PAUSE = "owner_pause";

    public static final int REPEAT_THRESHOLD = 4;
    public static final long REPEAT_WINDOW_MS = 60_000;
    public static final int NO_CHANGE_THRESHOLD = 3;
    public static final int WRONG_FG_THRESHOLD = 2;

    public interface Listener {
        /** Fired once per normal->paused transition. Glue: pause + notify. */
        void onAutoPause(String reason, long since, Observation lastSafe);
    }

    /** One observed action. uiHash is the screen-state hash AFTER it. */
    public static final class Observation {
        public final long ts;
        public final String action;            // e.g. "hands.tap" or "tap:500,800"
        public final String uiHash;
        public final String foregroundPackage;
        public final String expectedPackage;   // "" = no expectation
        public final boolean mutating;

        public Observation(long ts, String action, String uiHash,
                           String foregroundPackage, String expectedPackage,
                           boolean mutating) {
            this.ts = ts;
            this.action = action == null ? "" : action;
            this.uiHash = uiHash == null ? "" : uiHash;
            this.foregroundPackage = foregroundPackage == null ? "" : foregroundPackage;
            this.expectedPackage = expectedPackage == null ? "" : expectedPackage;
            this.mutating = mutating;
        }

        String toJson() {
            return new MiniJson.Obj().num("ts", ts).str("action", action)
                    .str("ui_hash", uiHash)
                    .str("foreground_package", foregroundPackage)
                    .str("expected_package", expectedPackage)
                    .bool("mutating", mutating).toString();
        }
    }

    private Listener listener;
    private String state = NORMAL;
    private String reason = "";
    private long since = 0;
    private Observation lastSafe = null;
    private int triggerCount = 0;
    private boolean serviceConnected = true;

    private final Deque<Observation> window = new ArrayDeque<>(); // mutating only
    private int wrongFgStreak = 0;
    private Observation lastObservation = null;

    public synchronized void setListener(Listener l) { listener = l; }
    public synchronized String state() { return state; }
    public synchronized boolean isPaused() { return PAUSED.equals(state); }
    public synchronized String reason() { return reason; }
    public synchronized long since() { return since; }
    public synchronized int triggerCount() { return triggerCount; }
    public synchronized Observation lastSafe() { return lastSafe; }
    public synchronized boolean serviceConnected() { return serviceConnected; }

    /**
     * Feeds one action. Returns the trigger reason if this observation
     * auto-paused, else null. Ignored entirely while paused.
     */
    public synchronized String observe(Observation o) {
        if (o == null || isPaused()) return null;
        Observation prev = lastObservation;
        lastObservation = o;

        // Wrong-foreground applies to any observation (even reads tell us
        // where we are), but only when the task declared an expectation.
        if (!o.expectedPackage.isEmpty() && !o.foregroundPackage.isEmpty()) {
            if (!o.expectedPackage.equals(o.foregroundPackage)) {
                if (++wrongFgStreak >= WRONG_FG_THRESHOLD)
                    return trigger(WRONG_FOREGROUND, o.ts, prev);
            } else wrongFgStreak = 0;
        }

        if (!o.mutating) return null; // reads never count as stuck

        window.addLast(o);
        while (!window.isEmpty() && o.ts - window.peekFirst().ts > REPEAT_WINDOW_MS)
            window.removeFirst();
        while (window.size() > 64) window.removeFirst();

        // repeated identical action + same ui_hash within the window
        int same = 0;
        for (Observation w : window)
            if (w.action.equals(o.action) && w.uiHash.equals(o.uiHash)
                    && !o.uiHash.isEmpty()) same++;
        if (same >= REPEAT_THRESHOLD)
            return trigger(REPEATED_ACTION, o.ts, firstDifferentBefore(o));

        // varied actions, UI never moved
        if (window.size() >= NO_CHANGE_THRESHOLD && !o.uiHash.isEmpty()) {
            Observation[] arr = window.toArray(new Observation[0]);
            boolean allSameUi = true, allSameAction = true;
            for (int i = arr.length - NO_CHANGE_THRESHOLD; i < arr.length; i++) {
                if (!arr[i].uiHash.equals(o.uiHash)) allSameUi = false;
                if (!arr[i].action.equals(o.action)) allSameAction = false;
            }
            if (allSameUi && !allSameAction)
                return trigger(NO_UI_CHANGE, o.ts,
                        arr.length > NO_CHANGE_THRESHOLD
                                ? arr[arr.length - NO_CHANGE_THRESHOLD - 1] : prev);
        }
        return null;
    }

    /** Accessibility service died: immediate pause, no debounce. */
    public synchronized String onServiceDisconnected(long ts) {
        serviceConnected = false;
        if (isPaused()) return null;
        return trigger(SERVICE_DISCONNECT, ts, lastObservation);
    }

    public synchronized void onServiceConnected() { serviceConnected = true; }

    /** Target package vanished (crash / force-stop / uninstall). */
    public synchronized String onAppCrash(long ts, String pkg) {
        if (isPaused()) return null;
        return trigger(APP_CRASH, ts, lastObservation);
    }

    /** Owner-initiated pause through the same state machine. */
    public synchronized String ownerPause(long ts) {
        if (isPaused()) return null;
        return trigger(OWNER_PAUSE, ts, lastObservation);
    }

    /**
     * Owner-only resume (in-app toggle, or admin POST /recovery/resume
     * after coordinator checks). Non-owner attempts and resume-while-
     * service-down refuse and leave state untouched. Success clears the
     * detector windows so pre-pause actions cannot instantly re-trigger.
     *
     * @return null on success, refusal stage otherwise
     *         ("not_paused" | "owner_required" | "service_disconnected")
     */
    public synchronized String resume(boolean ownerAuthorized) {
        if (!isPaused()) return "not_paused";
        if (!ownerAuthorized) return "owner_required";
        if (!serviceConnected) return "service_disconnected";
        state = NORMAL;
        reason = "";
        since = 0;
        window.clear();
        wrongFgStreak = 0;
        lastObservation = null;
        return null;
    }

    private String trigger(String why, long ts, Observation safe) {
        state = PAUSED;
        reason = why;
        since = ts;
        lastSafe = safe;
        triggerCount++;
        Listener l = listener;
        if (l != null) {
            try { l.onAutoPause(why, ts, safe); }
            catch (RuntimeException ignored) { /* glue failure must not unpause */ }
        }
        return why;
    }

    private Observation firstDifferentBefore(Observation o) {
        Observation safe = null;
        for (Observation w : window) {
            if (w == o) break;
            if (!w.action.equals(o.action) || !w.uiHash.equals(o.uiHash)) safe = w;
        }
        return safe;
    }

    /** GET /recovery body. */
    public synchronized String statusJson() {
        MiniJson.Obj o = new MiniJson.Obj()
                .bool("ok", true)
                .str("state", state)
                .str("reason", reason)
                .num("since", since)
                .num("trigger_count", triggerCount)
                .bool("service_connected", serviceConnected);
        if (lastSafe == null) o.nul("last_safe");
        else o.json("last_safe", lastSafe.toJson());
        return o.toString();
    }
}
