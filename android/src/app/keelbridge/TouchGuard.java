package app.keelbridge;

import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.text.InputType;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Touch guard (v0.9.7, owner-control design): while KEEL is driving,
 * a transparent full-screen shield eats the owner's touches so a stray
 * thumb cannot fight the hands. A floating pill is the one hole in the
 * shield:
 *   tap pill        GUARDING -> PAUSED (owner takes control; hands
 *                   endpoints refuse gestures) / PAUSED -> GUARDING
 *   drag pill       move it out of the way
 *   long-press pill guard OFF entirely (windows removed)
 * Sovereignty rules, same shape as autonomy/elevated:
 *   - Your agent may ARM the guard (session start) and DISARM it while
 *     guarding (session done) over the API.
 *   - Once the owner PAUSES, the API can change nothing: resume and
 *     disarm are physical-tap only. Pause means pause.
 *   - Deadman: 5 minutes with no agent hands action auto-pauses, so a
 *     crashed session never leaves a dead screen. State is in-memory
 *     only; a service restart always comes up unguarded (fail-open
 *     for the owner).
 * KEEL's own gestures: the shield flips FLAG_NOT_TOUCHABLE for the
 * duration of each dispatched gesture (refcounted; a twin session
 * holds it open), then re-arms. The pill window stays touchable the
 * whole time, so Pause works even mid-gesture.
 * Overlay type is TYPE_ACCESSIBILITY_OVERLAY: only an accessibility
 * service can add it, no SYSTEM_ALERT_WINDOW grant needed.
 */
public class TouchGuard {
    public static final int OFF = 0;
    public static final int GUARDING = 1;
    public static final int PAUSED = 2;
    private static final long DEADMAN_MS = 5 * 60 * 1000L;
    private static final long PASS_SETTLE_MS = 45;

    private static TouchGuard instance;

    private final Context ctx;
    private final WindowManager wm;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile int state = OFF;
    private volatile long lastKeelActionMs = 0;
    private volatile long armedMs = 0;
    private volatile int blockedTouches = 0;
    private volatile int passthroughs = 0;
    private volatile String lastBlocked = "";
    private volatile String lastError = "";
    private int passDepth = 0; // guarded by this
    private View shield;
    private TextView pill;
    private TextView ptt; // push-to-talk button riding beside the pill
    private WindowManager.LayoutParams pttLp;
    private TextView kb; // keyboard button: owner texts KEEL mid-session
    private WindowManager.LayoutParams kbLp;
    private View composeView; // owner compose overlay, null when closed
    private EditText composeEdit;
    private volatile boolean composeOpen = false;
    private BroadcastReceiver composeScreenOff; // closes compose on lock
    private volatile long lastRefusalNoteMs = 0;
    private static volatile OwnerMessages ownerMsgs;
    private android.media.MediaRecorder pttRecorder;
    private java.io.File pttFile;
    private long pttStartMs = 0;
    private WindowManager.LayoutParams shieldLp;
    private WindowManager.LayoutParams pillLp;
    private boolean windowsUp = false;
    private long lastBuzzMs = 0;
    private Runnable onPause; // e.g. stop twin session
    private volatile java.util.Set<String> armPackages = java.util.Collections.emptySet();
    private volatile String foreground = "";

    private TouchGuard(Context ctx) {
        this.ctx = ctx;
        this.wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
    }

    public static synchronized TouchGuard attach(Context ctx) {
        if (instance == null) instance = new TouchGuard(ctx);
        ownerMessages(ctx);
        return instance;
    }

    public static TouchGuard get() { return instance; }

    /** Owner message queue, lazily loaded from app files. Static so
     *  the API can serve /owner-messages even with hands off. */
    public static OwnerMessages ownerMessages(Context ctx) {
        OwnerMessages m = ownerMsgs;
        if (m == null) {
            synchronized (TouchGuard.class) {
                if (ownerMsgs == null) {
                    ownerMsgs = new OwnerMessages(new java.io.File(
                            ctx.getFilesDir(), "owner-messages.tsv"));
                }
                m = ownerMsgs;
            }
        }
        return m;
    }

    public boolean isOwnerComposeOpen() { return composeOpen; }

    /** A hands gesture was refused for touching the pill cluster.
     *  Rate-limited so a retry loop cannot spam events/audit; zone
     *  name only, no coordinates. */
    public void notePillRefusal(String verb, String zoneName) {
        long now = System.currentTimeMillis();
        synchronized (this) {
            if (now - lastRefusalNoteMs < 5000) return;
            lastRefusalNoteMs = now;
        }
        String detail = verb + " zone=" + zoneName;
        BridgeEvents.emit("pill_zone_refusal", detail);
        BridgeEvents.audit("pill_zone_refusal", detail);
    }

    public void setOnPause(Runnable r) { onPause = r; }

    public int state() { return state; }
    public boolean isPaused() { return state == PAUSED; }
    public boolean isGuarding() { return state == GUARDING; }

    public String stateName() {
        return state == GUARDING ? "guarding" : state == PAUSED ? "paused" : "off";
    }

    public String summary() {
        if (state == OFF) return "OFF";
        return stateName().toUpperCase() + " (blocked " + blockedTouches + " touches)";
    }

    public JSONObject stateJson() throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("guard", stateName());
        o.put("blocked_touches", blockedTouches);
        o.put("passthroughs", passthroughs);
        o.put("armed_ms", armedMs);
        o.put("last_keel_action_ms", lastKeelActionMs);
        o.put("deadman_ms", DEADMAN_MS);
        o.put("packages", String.join(",", armPackages));
        o.put("foreground", foreground);
        o.put("last_blocked", lastBlocked);
        o.put("last_error", lastError);
        // Pill cluster bounds (v0.11.5): hands refuse gestures that
        // intersect these, so publish them for client-side planning.
        JSONArray bounds = new JSONArray();
        for (PillZone.Zone z : PillZone.zones()) {
            JSONObject zo = new JSONObject();
            zo.put("name", z.name);
            JSONArray b = new JSONArray();
            b.put(z.x1); b.put(z.y1); b.put(z.x2); b.put(z.y2);
            zo.put("bounds", b);
            bounds.put(zo);
        }
        o.put("pill_bounds", bounds);
        o.put("owner_compose_open", composeOpen);
        o.put("owner_messages_pending", ownerMessages(ctx).pending());
        return o;
    }

    /* ---------------- state changes ----------------
     * physical=true: owner's finger (pill / MainActivity).
     * physical=false: API. API may arm and may disarm-while-guarding;
     * API may never resume or disarm a paused guard. */

    public JSONObject arm(boolean physical) { return arm(physical, null); }

    /** Per-app guarding: packagesCsv empty/null = guard everywhere.
     *  With a list, the shield only eats touches while one of those
     *  apps is foreground; elsewhere it is transparent standby. */
    public JSONObject arm(boolean physical, String packagesCsv) {
        if (packagesCsv != null) {
            java.util.Set<String> set = new java.util.HashSet<>();
            for (String p : packagesCsv.split(",")) {
                p = p.trim();
                if (!p.isEmpty()) set.add(p);
            }
            armPackages = set;
        }
        if (state == PAUSED && !physical) return refuse("paused by owner: resume is physical-tap only");
        return runOnMain(() -> {
            if (!ensureWindows()) return false;
            state = GUARDING;
            BridgeEvents.emit("guard", "guarding");
            armedMs = System.currentTimeMillis();
            lastKeelActionMs = armedMs;
            applyShieldFlags();
            refreshPill();
            scheduleDeadman();
            buzz(40);
            return true;
        });
    }

    public JSONObject pause(boolean physical) {
        if (!physical) return refuse("pause is the owner's button, not an API verb");
        if (state != GUARDING) return refuse("not guarding");
        return runOnMain(() -> {
            state = PAUSED;
            BridgeEvents.emit("guard", "paused");
            applyShieldFlags();
            refreshPill();
            buzz(80);
            if (onPause != null) new Thread(onPause, "keel-guard-pause").start();
            return true;
        });
    }

    public JSONObject resume(boolean physical) {
        if (!physical) return refuse("resume is physical-tap only");
        if (state != PAUSED) return refuse("not paused");
        return arm(true);
    }

    public JSONObject disarm(boolean physical) {
        if (state == PAUSED && !physical)
            return refuse("paused by owner: disarm is physical (long-press the pill)");
        return runOnMain(() -> {
            state = OFF;
            BridgeEvents.emit("guard", "off");
            removeWindows();
            buzz(40);
            return true;
        });
    }

    public void onForegroundChanged(String pkg) {
        foreground = pkg == null ? "" : pkg;
        if (state == GUARDING) main.post(() -> { applyShieldFlags(); refreshPill(); });
    }

    private boolean foregroundGuarded() {
        return armPackages.isEmpty() || armPackages.contains(foreground);
    }

    /** Service going away: never leave windows behind. */
    public void detach() {
        main.post(() -> { state = OFF; removeWindows(); });
    }

    private JSONObject refuse(String why) {
        try {
            JSONObject o = stateJson();
            o.put("ok", false);
            o.put("stage", "guard");
            o.put("error", why);
            return o;
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private interface MainTask { boolean run(); }

    private JSONObject runOnMain(MainTask task) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            boolean ok = task.run();
            return result(ok);
        }
        CountDownLatch latch = new CountDownLatch(1);
        boolean[] ok = {false};
        main.post(() -> { try { ok[0] = task.run(); } finally { latch.countDown(); } });
        try { latch.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        return result(ok[0]);
    }

    private JSONObject result(boolean ok) {
        try {
            JSONObject o = stateJson();
            o.put("ok", ok);
            if (!ok && !lastError.isEmpty()) o.put("error", lastError);
            return o;
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /* ---------------- agent gesture pass-through ---------------- */

    /** Call before dispatching an agent gesture. Flips the shield
     *  non-touchable (first caller only) and waits a beat for the
     *  input dispatcher to see the new flags. No-op unless guarding. */
    public void beginKeelGesture() {
        lastKeelActionMs = System.currentTimeMillis();
        if (state != GUARDING) return;
        boolean first;
        synchronized (this) { first = (++passDepth == 1); }
        if (!first) return;
        passthroughs++;
        CountDownLatch latch = new CountDownLatch(1);
        main.post(() -> { applyShieldFlags(); latch.countDown(); });
        try {
            latch.await(2, TimeUnit.SECONDS);
            Thread.sleep(PASS_SETTLE_MS);
        } catch (InterruptedException ignored) {}
    }

    public void endKeelGesture() {
        lastKeelActionMs = System.currentTimeMillis();
        boolean last;
        synchronized (this) {
            if (passDepth > 0) passDepth--;
            last = (passDepth == 0);
        }
        if (last && state == GUARDING) main.post(this::applyShieldFlags);
    }

    /** Any hands action counts as life for the deadman. */
    public void noteKeelAction() { lastKeelActionMs = System.currentTimeMillis(); }

    private void schedulePillTick() {
        main.postDelayed(() -> {
            if (windowsUp) { refreshPill(); schedulePillTick(); }
        }, 20000);
    }

    private void scheduleDeadman() {
        main.postDelayed(() -> {
            if (state == GUARDING
                    && System.currentTimeMillis() - lastKeelActionMs > DEADMAN_MS) {
                // Session died or wandered off: hand the screen back.
                state = PAUSED;
                applyShieldFlags();
                refreshPill();
                buzz(120);
                lastError = "auto-paused: no agent action for 5m (deadman)";
            } else if (state == GUARDING) {
                scheduleDeadman();
            }
        }, 30000);
    }

    /* ---------------- windows (main thread only) ---------------- */

    private int overlayType() {
        return Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                : WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY;
    }

    private boolean ensureWindows() {
        if (windowsUp) return true;
        try {
            shield = new ShieldView(ctx);
            shieldLp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    overlayType(),
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            shieldLp.gravity = Gravity.TOP | Gravity.START;
            shieldLp.setTitle("keel-touch-shield");
            wm.addView(shield, shieldLp);

            pill = new TextView(ctx);
            pill.setTextSize(15);
            pill.setTextColor(KeelTheme.BONE);
            pill.setTypeface(android.graphics.Typeface.create(
                    "sans-serif-medium", android.graphics.Typeface.NORMAL));
            pill.setMinHeight(dp(52));
            pill.setGravity(Gravity.CENTER);
            pill.setPadding(dp(20), dp(13), dp(20), dp(13));
            pill.setOnTouchListener(new PillTouch());
            pillLp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    overlayType(),
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            pillLp.gravity = Gravity.TOP | Gravity.START;
            pillLp.setTitle("keel-touch-guard-pill");
            DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            pillLp.x = Math.max(0, dm.widthPixels - dp(230));
            pillLp.y = Math.max(0, dm.heightPixels - dp(170));
            wm.addView(pill, pillLp);

            // Push-to-talk (v0.11.2, owner request): its own button on
            // the pill cluster. Hold to record, release to send the
            // voice note to your agent's inbox. Works guarding or paused.
            ptt = new TextView(ctx);
            ptt.setText("🎙"); // mic only: cluster now carries kb too
            ptt.setTextSize(17);
            ptt.setTextColor(KeelTheme.BONE);
            ptt.setMinWidth(dp(56));
            ptt.setMinHeight(dp(52));
            ptt.setGravity(Gravity.CENTER);
            ptt.setPadding(dp(14), dp(12), dp(14), dp(12));
            ptt.setBackground(KeelTheme.glass(ctx, KeelTheme.AMBER, 28));
            ptt.setOnTouchListener(new PttTouch());
            pttLp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    overlayType(),
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            pttLp.gravity = Gravity.TOP | Gravity.START;
            pttLp.setTitle("keel-ptt-button");
            wm.addView(ptt, pttLp);

            // Keyboard (v0.11.5, owner request): tap to text your agent while
            // hands run, without fighting the workflow for the screen.
            kb = new TextView(ctx);
            kb.setText("⌨");
            kb.setTextSize(17);
            kb.setTextColor(KeelTheme.BONE);
            kb.setMinWidth(dp(56));
            kb.setMinHeight(dp(52));
            kb.setGravity(Gravity.CENTER);
            kb.setPadding(dp(14), dp(12), dp(14), dp(12));
            kb.setBackground(KeelTheme.glass(ctx, KeelTheme.TEAL, 28));
            kb.setOnClickListener(v -> openCompose());
            kbLp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    overlayType(),
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            kbLp.gravity = Gravity.TOP | Gravity.START;
            kbLp.setTitle("keel-kb-button");
            wm.addView(kb, kbLp);
            windowsUp = true;
            positionCluster();
            registerZones();
            // Widths are real only after first layout; re-register then.
            pill.post(() -> { positionCluster(); registerZones(); });
            lastError = "";
            schedulePillTick();
            return true;
        } catch (Exception e) {
            lastError = "overlay failed: " + e;
            removeWindows();
            return false;
        }
    }

    private int viewW(View v, int fallbackDp) {
        return v != null && v.getWidth() > 0 ? v.getWidth() : dp(fallbackDp);
    }

    private int viewH(View v, int fallbackDp) {
        return v != null && v.getHeight() > 0 ? v.getHeight() : dp(fallbackDp);
    }

    /** Cluster layout: kb left of ptt left of pill, following drags.
     *  If the row would run off the left edge, ptt+kb stack in a
     *  column under the pill (or above it near the bottom edge) so
     *  nothing overlaps and nothing clamps on top of the pill. */
    private void positionCluster() {
        if (pillLp == null) return;
        int gap = dp(8);
        int pttW = viewW(ptt, 64), kbW = viewW(kb, 64);
        int pillH = viewH(pill, 52), pttH = viewH(ptt, 52), kbH = viewH(kb, 52);
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        if (pttLp != null && kbLp != null) {
            int pttX = pillLp.x - gap - pttW;
            int kbX = pttX - gap - kbW;
            if (kbX >= 0) {
                pttLp.x = pttX; pttLp.y = pillLp.y;
                kbLp.x = kbX; kbLp.y = pillLp.y;
            } else {
                int colX = Math.max(0, Math.min(pillLp.x,
                        dm.widthPixels - Math.max(pttW, kbW)));
                int belowY = pillLp.y + pillH + gap;
                if (belowY + pttH + gap + kbH <= dm.heightPixels) {
                    pttLp.x = colX; pttLp.y = belowY;
                    kbLp.x = colX; kbLp.y = belowY + pttH + gap;
                } else {
                    kbLp.x = colX;
                    kbLp.y = Math.max(0, pillLp.y - gap - kbH);
                    pttLp.x = colX;
                    pttLp.y = Math.max(0, kbLp.y - gap - pttH);
                }
            }
        }
        if (windowsUp) {
            if (ptt != null && pttLp != null) {
                try { wm.updateViewLayout(ptt, pttLp); } catch (Exception ignored) {}
            }
            if (kb != null && kbLp != null) {
                try { wm.updateViewLayout(kb, kbLp); } catch (Exception ignored) {}
            }
        }
    }

    /** Publish pill/ptt/kb bounds to PillZone (normalized). Hands
     *  refuse any gesture intersecting these; called on window up,
     *  drag, pill text change, rotation, compose open/close. */
    private void registerZones() {
        if (!windowsUp || pill == null) { PillZone.clear(); return; }
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        double w = Math.max(1, dm.widthPixels);
        double h = Math.max(1, dm.heightPixels);
        java.util.List<PillZone.Zone> zs = new java.util.ArrayList<>();
        zs.add(new PillZone.Zone("pill",
                pillLp.x / w, pillLp.y / h,
                (pillLp.x + viewW(pill, 220)) / w,
                (pillLp.y + viewH(pill, 52)) / h));
        if (ptt != null && pttLp != null) {
            zs.add(new PillZone.Zone("ptt",
                    pttLp.x / w, pttLp.y / h,
                    (pttLp.x + viewW(ptt, 64)) / w,
                    (pttLp.y + viewH(ptt, 52)) / h));
        }
        if (kb != null && kbLp != null) {
            zs.add(new PillZone.Zone("kb",
                    kbLp.x / w, kbLp.y / h,
                    (kbLp.x + viewW(kb, 64)) / w,
                    (kbLp.y + viewH(kb, 52)) / h));
        }
        PillZone.setZones(zs);
    }

    /* ---------------- owner compose (keyboard button) ----------------
     * Owner taps kb, types, sends. While open, hands gestures/type/
     * key/click/node refuse (owner_compose_open) so agent typing can
     * never land in the owner's draft and vice versa. Guard state is
     * untouched by compose. Message content never enters events or
     * audit: id and length only.
     *
     * v0.11.6 trap fix (2026-12-15, owner locked out by v0.11.5):
     * the box used to anchor BOTTOM with FLAG_LAYOUT_IN_SCREEN, so
     * the keyboard opened over its own Close/Send row and the pill,
     * and the focusable full-screen-frame window swallowed the nav
     * bar — a keyboard with no exit. Now the box anchors TOP with
     * no layout-in-screen flag, so it can never sit under the
     * keyboard or over either system bar, and Close is always
     * reachable. Extra exits, all owner-side: Hide-kb button, Back
     * key, screen-off/lock auto-close, and an API compose-close
     * (stop-class: it grants KEEL nothing, guard state untouched)
     * so a stuck compose can always be cleared remotely. */

    private void openCompose() {
        if (composeOpen || !windowsUp) return;
        // Never open over the lockscreen: the kb button floats above
        // keyguard, and a compose there strands the owner (v0.11.5).
        KeyguardManager km = (KeyguardManager)
                ctx.getSystemService(Context.KEYGUARD_SERVICE);
        if (km != null && km.isKeyguardLocked()) { buzz(200); return; }
        try {
            LinearLayout box = new LinearLayout(ctx);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(dp(16), dp(14), dp(16), dp(14));
            box.setBackground(KeelTheme.glass(ctx, KeelTheme.TEAL, 24));
            TextView composeTitle = new TextView(ctx);
            composeTitle.setText("// TEXT YOUR AGENT");
            composeTitle.setTextSize(12);
            composeTitle.setTextColor(KeelTheme.TEAL);
            composeTitle.setTypeface(android.graphics.Typeface.MONOSPACE);
            composeTitle.setLetterSpacing(0.15f);
            composeTitle.setPadding(dp(4), 0, 0, dp(6));
            box.addView(composeTitle);

            composeEdit = new EditText(ctx);
            composeEdit.setHint("Message your agent");
            composeEdit.setTextColor(KeelTheme.BONE);
            composeEdit.setHintTextColor(KeelTheme.MUTED);
            composeEdit.setBackground(KeelTheme.panel(ctx,
                    KeelTheme.INSET, KeelTheme.LINE, 14));
            composeEdit.setPadding(dp(14), dp(10), dp(14), dp(10));
            composeEdit.setTextSize(16);
            composeEdit.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            composeEdit.setMinLines(1);
            composeEdit.setMaxLines(4);
            box.addView(composeEdit, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));

            // Back key closes compose (second press, after the IME
            // takes the first to hide itself). Nav-bar Back and the
            // edge gesture both land here once the keyboard is down.
            composeEdit.setOnKeyListener((v, keyCode, ev) -> {
                if (keyCode == KeyEvent.KEYCODE_BACK
                        && ev.getAction() == KeyEvent.ACTION_UP) {
                    closeCompose();
                    return true;
                }
                return false;
            });

            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.END);
            row.setPadding(0, dp(10), 0, 0);
            Button hideKb = new Button(ctx);
            hideKb.setText("⌄ Keys");
            KeelTheme.styleButton(ctx, hideKb, KeelTheme.OFF_GREY);
            hideKb.setOnClickListener(v -> hideKeyboard());
            Button close = new Button(ctx);
            close.setText("Close");
            KeelTheme.styleButton(ctx, close, KeelTheme.AMBER);
            close.setOnClickListener(v -> closeCompose());
            Button send = new Button(ctx);
            send.setText("Send");
            KeelTheme.styleButton(ctx, send, KeelTheme.TEAL);
            send.setOnClickListener(v -> sendCompose());
            row.addView(hideKb);
            row.addView(close);
            row.addView(send);
            box.addView(row, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));

            DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            // TOP-anchored, no FLAG_LAYOUT_IN_SCREEN: the window
            // lives inside the system-bar frame, so it cannot cover
            // the nav bar (the v0.11.5 trap) and the keyboard, which
            // rises from the bottom, can never cover Close/Send.
            // NOT_TOUCH_MODAL: touches outside the box still reach
            // the pill and the app below. ADJUST_NOTHING: the IME
            // must not pan/resize this window around.
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    Math.max(dp(260), dm.widthPixels - dp(32)),
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    overlayType(),
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            lp.y = dp(16);
            lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
                    | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING;
            lp.setTitle("keel-owner-compose");
            composeView = box;
            wm.addView(box, lp);
            composeOpen = true;
            if (kb != null) kb.setBackground(
                    KeelTheme.glass(ctx, KeelTheme.GOLD, 28));
            registerZones();
            // Locking the phone closes compose: never strand an
            // open box (and its keyboard) over the lockscreen.
            try {
                composeScreenOff = new BroadcastReceiver() {
                    @Override public void onReceive(Context c, Intent i) {
                        closeCompose();
                    }
                };
                ctx.registerReceiver(composeScreenOff,
                        new IntentFilter(Intent.ACTION_SCREEN_OFF));
            } catch (Exception e) {
                // Non-fatal: other exits (Close/Back/API) still work.
                composeScreenOff = null;
                lastError = "compose screen-off receiver: " + e;
            }
            composeEdit.requestFocus();
            main.postDelayed(() -> {
                try {
                    InputMethodManager imm = (InputMethodManager)
                            ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (imm != null) imm.showSoftInput(composeEdit,
                            InputMethodManager.SHOW_IMPLICIT);
                } catch (Exception ignored) {}
            }, 120);
            buzz(40);
        } catch (Exception e) {
            lastError = "compose failed: " + e;
            // Never strand a half-open box on screen (v0.11.6).
            closeCompose();
            composeView = null;
            composeEdit = null;
            composeOpen = false;
        }
    }

    private void sendCompose() {
        if (!composeOpen || composeEdit == null) return;
        String text = composeEdit.getText().toString().trim();
        if (text.isEmpty()) { buzz(120); return; } // stay open, no send
        long id = ownerMessages(ctx).add(text);
        if (id < 0) { buzz(200); return; } // too long: stay open
        String detail = "id=" + id + " len=" + text.length();
        BridgeEvents.emit("owner_message", detail);
        BridgeEvents.audit("owner_message", detail);
        closeCompose();
        buzz(60);
    }

    private void hideKeyboard() {
        try {
            InputMethodManager imm = (InputMethodManager)
                    ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null && composeEdit != null)
                imm.hideSoftInputFromWindow(composeEdit.getWindowToken(), 0);
        } catch (Exception ignored) {}
    }

    /** Main thread only (clicks, receiver, removeWindows, remote
     *  close via runOnMain). Hides the IME explicitly so closing
     *  the box always drops the keyboard and frees the pill. */
    private void closeCompose() {
        hideKeyboard();
        if (composeScreenOff != null) {
            try { ctx.unregisterReceiver(composeScreenOff); }
            catch (Exception ignored) {}
            composeScreenOff = null;
        }
        if (composeView != null) {
            try { wm.removeView(composeView); } catch (Exception ignored) {}
        }
        composeView = null;
        composeEdit = null;
        if (composeOpen) {
            composeOpen = false;
            if (kb != null) kb.setBackground(
                    KeelTheme.glass(ctx, KeelTheme.TEAL, 28));
            registerZones();
        }
    }

    /** API escape hatch (v0.11.6): close a stuck compose remotely.
     *  Stop-class like autonomy-stop — it grants KEEL nothing and
     *  leaves guard state exactly as the owner set it, so it is
     *  allowed even while PAUSED, where disarm stays physical. */
    public JSONObject closeComposeRemote() {
        boolean wasOpen = composeOpen;
        JSONObject o = runOnMain(() -> { closeCompose(); return true; });
        try {
            o.put("compose_was_open", wasOpen);
            o.put("owner_compose_open", composeOpen);
        } catch (Exception ignored) {}
        if (wasOpen) {
            BridgeEvents.emit("owner_compose", "closed via API");
            BridgeEvents.audit("owner_compose", "closed via API");
        }
        return o;
    }

    private void removeWindows() {
        stopPttRecording(false);
        closeCompose();
        try { if (shield != null) wm.removeView(shield); } catch (Exception ignored) {}
        try { if (pill != null) wm.removeView(pill); } catch (Exception ignored) {}
        try { if (ptt != null) wm.removeView(ptt); } catch (Exception ignored) {}
        try { if (kb != null) wm.removeView(kb); } catch (Exception ignored) {}
        shield = null; pill = null; ptt = null; kb = null; windowsUp = false;
        PillZone.clear();
        synchronized (this) { passDepth = 0; }
    }

    /** Shield eats touches only while GUARDING and no agent gesture is
     *  passing through. Paused/off: fully touch-transparent. */
    private void applyShieldFlags() {
        if (!windowsUp || shield == null) return;
        boolean eat;
        synchronized (this) { eat = state == GUARDING && passDepth == 0 && foregroundGuarded(); }
        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | (eat ? 0 : WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
        if (shieldLp.flags != flags) {
            shieldLp.flags = flags;
            try { wm.updateViewLayout(shield, shieldLp); }
            catch (Exception e) { lastError = "shield flags: " + e; }
        }
        shield.invalidate();
    }

    private void refreshPill() {
        if (pill == null) return;
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(28));
        // public beta: state color language -- green guarding, amber paused.
        if (state == GUARDING) {
            String suffix = "";
            if (Autonomy.active(ctx)) {
                long mins = Math.max(0,
                        (Autonomy.expiryMs(ctx) - System.currentTimeMillis()) / 60000);
                suffix = " · " + mins + "m";
            }
            pill.setText(foregroundGuarded()
                    ? "⏸ Agent driving — Pause" + suffix
                    : "⏸ Agent standby — Pause" + suffix);
            bg.setColor(Color.argb(235, 10, 26, 18));      // dark glass
            bg.setStroke(dp(2), KeelTheme.GREEN);          // armed
        } else {
            pill.setText("▶ Start agent");
            bg.setColor(Color.argb(235, 34, 22, 8));       // ember glass
            bg.setStroke(dp(2), KeelTheme.AMBER);          // caution
        }
        pill.setBackground(bg);
        // Text width may have changed; re-register once laid out.
        pill.post(() -> { positionCluster(); registerZones(); });
    }

    public void onConfigurationChanged(Configuration c) {
        main.post(() -> {
            if (!windowsUp || pill == null) return;
            DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            pillLp.x = Math.max(0, Math.min(pillLp.x, dm.widthPixels - dp(120)));
            pillLp.y = Math.max(0, Math.min(pillLp.y, dm.heightPixels - dp(80)));
            try { wm.updateViewLayout(pill, pillLp); } catch (Exception ignored) {}
            positionCluster();
            registerZones();
            pill.post(() -> { positionCluster(); registerZones(); });
        });
    }

    private int dp(int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    private void buzz(long ms) {
        try {
            Vibrator v = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null) return;
            if (Build.VERSION.SDK_INT >= 26)
                v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
            else v.vibrate(ms);
        } catch (Exception ignored) {}
    }

    /** Full-screen shield: transparent, thin teal frame so the owner
     *  can see the guard is up, eats every touch it receives. */
    private class ShieldView extends View {
        private final Paint frame = new Paint();
        ShieldView(Context c) {
            super(c);
            frame.setStyle(Paint.Style.STROKE);
            frame.setStrokeWidth(dp(5));
            frame.setColor(Color.argb(190, 255, 179, 64)); // amber guard frame
        }
        @Override protected void onDraw(Canvas canvas) {
            if (state == GUARDING) {
                float i = dp(3);
                canvas.drawRect(i, i, getWidth() - i, getHeight() - i, frame);
            }
        }
        @Override public boolean onTouchEvent(MotionEvent e) {
            if (Macro.recording) {
                Macro.onShieldTouch(e, getWidth(), getHeight());
                return true;
            }
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                blockedTouches++;
                lastBlocked = "device=" + e.getDeviceId()
                        + " source=" + e.getSource()
                        + " tool=" + e.getToolType(0)
                        + " at " + System.currentTimeMillis();
                long now = System.currentTimeMillis();
                if (now - lastBuzzMs > 1000) { lastBuzzMs = now; buzz(25); }
                // Flash the pill so the owner sees where Pause lives.
                if (pill != null) {
                    pill.setAlpha(0.45f);
                    main.postDelayed(() -> { if (pill != null) pill.setAlpha(1f); }, 160);
                }
            }
            return true; // eaten, never reaches the app below
        }
    }

    /** Pill: tap toggles pause/start, drag moves, long-press disarms. */
    private class PillTouch implements View.OnTouchListener {
        private float downRawX, downRawY;
        private int startX, startY;
        private long downMs;
        private boolean dragged;
        @Override public boolean onTouch(View v, MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downRawX = e.getRawX(); downRawY = e.getRawY();
                    startX = pillLp.x; startY = pillLp.y;
                    downMs = System.currentTimeMillis();
                    dragged = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    int dx = Math.round(e.getRawX() - downRawX);
                    int dy = Math.round(e.getRawY() - downRawY);
                    if (Math.abs(dx) > dp(14) || Math.abs(dy) > dp(14)) dragged = true;
                    if (dragged) {
                        pillLp.x = startX + dx;
                        pillLp.y = startY + dy;
                        try { wm.updateViewLayout(pill, pillLp); }
                        catch (Exception ignored) {}
                        positionCluster();
                        registerZones();
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP: {
                    long held = System.currentTimeMillis() - downMs;
                    if (!dragged && held > 650) disarm(true);
                    else if (!dragged) {
                        if (state == GUARDING) pause(true);
                        else if (state == PAUSED) resume(true);
                    }
                    return true;
                }
                default:
                    return true;
            }
        }
    }

    /** Hold-to-talk: DOWN starts mic, UP/CANCEL stops and drops the
     *  voice note in the share inbox + emits an event Your agent can hear. */
    private class PttTouch implements View.OnTouchListener {
        @Override public boolean onTouch(View v, MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    startPttRecording();
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    stopPttRecording(true);
                    return true;
                default:
                    return true;
            }
        }
    }

    private void startPttRecording() {
        if (pttRecorder != null) return;
        try {
            java.io.File dir = new java.io.File(ctx.getFilesDir(), "inbox");
            if (!dir.exists()) dir.mkdirs();
            pttFile = new java.io.File(dir,
                    System.currentTimeMillis() + "-voice.m4a");
            pttRecorder = Build.VERSION.SDK_INT >= 31
                    ? new android.media.MediaRecorder(ctx)
                    : new android.media.MediaRecorder();
            pttRecorder.setAudioSource(android.media.MediaRecorder.AudioSource.MIC);
            pttRecorder.setOutputFormat(android.media.MediaRecorder.OutputFormat.MPEG_4);
            pttRecorder.setAudioEncoder(android.media.MediaRecorder.AudioEncoder.AAC);
            pttRecorder.setOutputFile(pttFile.getAbsolutePath());
            pttRecorder.prepare();
            pttRecorder.start();
            pttStartMs = System.currentTimeMillis();
            buzz(40);
            if (ptt != null) {
                ptt.setText("● REC");
                ptt.setBackground(KeelTheme.glass(ctx, KeelTheme.RED, 28));
                ptt.post(() -> { positionCluster(); registerZones(); });
            }
        } catch (Exception e) {
            lastError = "ptt record failed: " + e
                    + " (mic permission granted in app?)";
            BridgeEvents.emit("voice_note", "failed: " + e);
            if (pttRecorder != null) {
                try { pttRecorder.release(); } catch (Exception ignored) {}
                pttRecorder = null;
            }
            buzz(200);
        }
    }

    private void stopPttRecording(boolean send) {
        if (pttRecorder == null) return;
        long heldMs = System.currentTimeMillis() - pttStartMs;
        try { pttRecorder.stop(); } catch (Exception ignored) {}
        try { pttRecorder.release(); } catch (Exception ignored) {}
        pttRecorder = null;
        if (ptt != null) {
            ptt.setText("🎙");
            ptt.post(() -> { positionCluster(); registerZones(); });
            ptt.setBackground(KeelTheme.glass(ctx, KeelTheme.AMBER, 28));
        }
        if (send && pttFile != null && pttFile.exists() && heldMs > 400) {
            buzz(60);
            BridgeEvents.emit("voice_note", pttFile.getAbsolutePath()
                    + " (" + heldMs + "ms, " + pttFile.length() + " bytes)");
            BridgeEvents.audit("voice_note", pttFile.getName());
        } else if (pttFile != null && pttFile.exists()) {
            pttFile.delete(); // accidental tap, not a message
        }
        pttFile = null;
    }
}
