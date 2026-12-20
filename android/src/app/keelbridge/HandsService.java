package app.keelbridge;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Bitmap;
import android.os.Build;
import android.view.Display;
import java.io.ByteArrayOutputStream;
import java.util.concurrent.Executors;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.WindowManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Hands: taps, swipes, keys, typing, UI-tree reads via Accessibility.
 * Enabled only by the phone owner in system Settings; revocable there instantly.
 * Coordinates arrive normalized (0..1) so they match the half-res
 * screen frames your agent sees, regardless of panel resolution.
 */
public class HandsService extends AccessibilityService {
    public static volatile HandsService instance;
    public static volatile String state = "off (enable in Settings > Accessibility)";
    public static volatile String foregroundPackage = "";
    public static volatile long lastEventMs = 0;

    @Override
    protected void onServiceConnected() {
        instance = this;
        state = "on";
        TouchGuard g = TouchGuard.attach(this);
        g.setOnPause(this::twinStop);
        ConsentCard.attach(this);
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration c) {
        super.onConfigurationChanged(c);
        TouchGuard g = TouchGuard.get();
        if (g != null) g.onConfigurationChanged(c);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        lastEventMs = System.currentTimeMillis();
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && event.getPackageName() != null) {
            foregroundPackage = event.getPackageName().toString();
            BridgeEvents.emit("foreground", foregroundPackage);
            TouchGuard g = TouchGuard.get();
            if (g != null) g.onForegroundChanged(foregroundPackage);
        }
    }

    /** Accessibility screenshot (API 30+): eyes without MediaProjection
     *  consent. Returns JPEG bytes or null; lastShotError says why. */
    public static volatile String lastShotError = "";
    public byte[] screenshotJpeg(int quality) {
        Bitmap bmp = screenshotBitmap();
        if (bmp == null) return null;
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.JPEG,
                Math.max(10, Math.min(95, quality)), bos);
        return bos.toByteArray();
    }

    public Bitmap screenshotBitmap() {
        if (Build.VERSION.SDK_INT < 30) {
            lastShotError = "accessibility screenshot needs Android 11+";
            return null;
        }
        CountDownLatch latch = new CountDownLatch(1);
        Bitmap[] out = {null};
        try {
        takeScreenshot(Display.DEFAULT_DISPLAY,
                Executors.newSingleThreadExecutor(),
                new TakeScreenshotCallback() {
                    @Override public void onSuccess(ScreenshotResult r) {
                        try {
                            Bitmap hw = Bitmap.wrapHardwareBuffer(
                                    r.getHardwareBuffer(), r.getColorSpace());
                            if (hw != null) out[0] = hw.copy(Bitmap.Config.ARGB_8888, false);
                        } catch (Exception e) { lastShotError = String.valueOf(e); }
                        latch.countDown();
                    }
                    @Override public void onFailure(int code) {
                        lastShotError = "takeScreenshot failed code=" + code;
                        latch.countDown();
                    }
                });
        } catch (Exception e) {
            lastShotError = "takeScreenshot threw: " + e;
            return null;
        }
        try { latch.await(5, TimeUnit.SECONDS); }
        catch (InterruptedException ignored) {}
        if (out[0] == null && lastShotError.isEmpty()) lastShotError = "screenshot timed out";
        return out[0];
    }

    /** Two-finger pinch: fingers start dist0 apart, end dist1 apart,
     *  along the given angle (degrees). Normalized center/distances. */
    public boolean pinch(double cx, double cy, double dist0, double dist1,
                         double angleDeg, long durationMs) {
        double a = Math.toRadians(angleDeg);
        double ux = Math.cos(a), uy = Math.sin(a);
        String s1 = pt(cx - ux * dist0 / 2, cy - uy * dist0 / 2) + ";"
                + pt(cx - ux * dist1 / 2, cy - uy * dist1 / 2);
        String s2 = pt(cx + ux * dist0 / 2, cy + uy * dist0 / 2) + ";"
                + pt(cx + ux * dist1 / 2, cy + uy * dist1 / 2);
        return multiStroke(s1 + "|" + s2, durationMs);
    }

    /** Two-finger rotate around center by degrees (sign = direction). */
    public boolean rotate(double cx, double cy, double radius,
                          double degrees, long durationMs) {
        StringBuilder s1 = new StringBuilder(), s2 = new StringBuilder();
        int steps = 16;
        for (int i = 0; i <= steps; i++) {
            double a = Math.toRadians(degrees * i / steps);
            if (i > 0) { s1.append(';'); s2.append(';'); }
            s1.append(pt(cx + radius * Math.cos(a), cy + radius * Math.sin(a)));
            s2.append(pt(cx - radius * Math.cos(a), cy - radius * Math.sin(a)));
        }
        return multiStroke(s1 + "|" + s2, durationMs);
    }

    private static String pt(double x, double y) {
        return String.format(java.util.Locale.US, "%.4f,%.4f",
                Math.max(0, Math.min(1, x)), Math.max(0, Math.min(1, y)));
    }

    @Override
    public void onInterrupt() { }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        TouchGuard g = TouchGuard.get();
        if (g != null) g.detach();
        instance = null;
        state = "off (enable in Settings > Accessibility)";
        return super.onUnbind(intent);
    }

    private int[] screenSize() {
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);
        return new int[]{dm.widthPixels, dm.heightPixels};
    }

    /* ---------------- pill-zone + owner-compose refusal (v0.11.5) ----
     * Structural, app-enforced: an agent gesture that would land on the
     * guard pill cluster is refused before dispatch, however stale the
     * frame it was planned from. While the owner compose overlay is
     * open, gestures/type/key/click/node all refuse so agent input can
     * never land in the owner's draft. Boolean methods report detail
     * via lastRefusal/consumeRefusal; drag returns it directly;
     * string methods return a stage-prefixed string. */

    private volatile JSONObject lastRefusal = null;

    public JSONObject consumeRefusal() {
        JSONObject r = lastRefusal;
        lastRefusal = null;
        return r;
    }

    private boolean composeOpen() {
        TouchGuard g = TouchGuard.get();
        return g != null && g.isOwnerComposeOpen();
    }

    private JSONObject composeRefusal(String verb) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("stage", "owner_compose_open");
            o.put("error", "owner is typing a message to your agent; hands held");
            o.put("hint", "wait for owner to send/close, then re-frame");
        } catch (Exception ignored) {}
        lastRefusal = o;
        return o;
    }

    private JSONObject pillRefusal(String verb, PillZone.Zone z) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("stage", "pill_zone");
            o.put("error", "hands gesture intersects guard pill zone");
            JSONArray b = new JSONArray();
            b.put(z.x1); b.put(z.y1); b.put(z.x2); b.put(z.y2);
            o.put("pill_bounds", b);
            o.put("zone", z.name);
            o.put("hint", "re-frame, pill moved? tap clear of pill");
        } catch (Exception ignored) {}
        lastRefusal = o;
        TouchGuard g = TouchGuard.get();
        if (g != null) g.notePillRefusal(verb, z.name);
        return o;
    }

    /** 12dp margin around the cluster, normalized per axis. */
    private double[] pillMargins() {
        int[] s = screenSize();
        double m = 12.0 * getResources().getDisplayMetrics().density;
        return new double[]{m / Math.max(1, s[0]), m / Math.max(1, s[1])};
    }

    /** True (refusal recorded) if owner compose is open. Call first
     *  in each hands entry point; also clears any stale refusal. */
    private boolean refuseIfCompose(String verb) {
        lastRefusal = null;
        if (!composeOpen()) return false;
        composeRefusal(verb);
        return true;
    }

    private boolean refuseIfPill(String verb, double[][] pts) {
        double[] m = pillMargins();
        PillZone.Zone z = PillZone.checkPath(pts, m[0], m[1]);
        if (z == null) return false;
        pillRefusal(verb, z);
        return true;
    }

    private boolean refuseIfPillPaths(String verb, double[][][] paths) {
        double[] m = pillMargins();
        PillZone.Zone z = PillZone.checkPaths(paths, m[0], m[1]);
        if (z == null) return false;
        pillRefusal(verb, z);
        return true;
    }

    /** Parse "nx,ny;nx,ny;..." to normalized points, null on error. */
    private static double[][] parsePoints(String points) {
        try {
            String[] parts = points.split(";");
            double[][] pts = new double[parts.length][2];
            for (int i = 0; i < parts.length; i++) {
                String[] xy = parts[i].trim().split(",");
                pts[i][0] = Double.parseDouble(xy[0]);
                pts[i][1] = Double.parseDouble(xy[1]);
            }
            return pts;
        } catch (Exception e) { return null; }
    }

    private boolean gesture(Path path, long durationMs) {
        TouchGuard g = TouchGuard.get();
        if (g != null && g.isPaused()) return false;
        // Backstop: compose may have opened after the entry check.
        if (composeOpen()) { composeRefusal("gesture"); return false; }
        if (g != null) g.beginKeelGesture();
        try {
            return gestureInner(path, durationMs);
        } finally {
            if (g != null) g.endKeelGesture();
        }
    }

    private boolean gestureInner(Path path, long durationMs) {
        GestureDescription desc = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, durationMs))
                .build();
        CountDownLatch latch = new CountDownLatch(1);
        boolean[] ok = {false};
        boolean dispatched = dispatchGesture(desc, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription g) { ok[0] = true; latch.countDown(); }
            @Override public void onCancelled(GestureDescription g) { latch.countDown(); }
        }, null);
        if (!dispatched) return false;
        try { latch.await(durationMs + 3000, TimeUnit.MILLISECONDS); }
        catch (InterruptedException ignored) {}
        return ok[0];
    }

    public boolean tap(double nx, double ny) { return tap(nx, ny, 60); }

    public boolean tap(double nx, double ny, long durationMs) {
        if (refuseIfCompose("tap")) return false;
        if (refuseIfPill("tap", new double[][]{{nx, ny}})) return false;
        int[] s = screenSize();
        Path p = new Path();
        p.moveTo((float) (nx * s[0]), (float) (ny * s[1]));
        // Some games ignore very short taps; ms lets caller dwell 120-200.
        return gesture(p, Math.max(40, Math.min(1000, durationMs)));
    }

    public boolean longPress(double nx, double ny) {
        if (refuseIfCompose("longpress")) return false;
        if (refuseIfPill("longpress", new double[][]{{nx, ny}})) return false;
        int[] s = screenSize();
        Path p = new Path();
        p.moveTo((float) (nx * s[0]), (float) (ny * s[1]));
        return gesture(p, 650);
    }

    public boolean swipe(double nx1, double ny1, double nx2, double ny2, long durationMs) {
        if (refuseIfCompose("swipe")) return false;
        if (refuseIfPill("swipe", new double[][]{{nx1, ny1}, {nx2, ny2}})) return false;
        int[] s = screenSize();
        Path p = new Path();
        p.moveTo((float) (nx1 * s[0]), (float) (ny1 * s[1]));
        p.lineTo((float) (nx2 * s[0]), (float) (ny2 * s[1]));
        return gesture(p, Math.max(80, durationMs));
    }

    /** Build a smoothed path from "nx,ny;nx,ny;..." normalized 0..1. */
    private Path buildPath(String points, int[] s) {
        String[] parts = points.split(";");
        if (parts.length < 1) return null;
        float[][] pts = new float[parts.length][2];
        try {
            for (int i = 0; i < parts.length; i++) {
                String[] xy = parts[i].split(",");
                pts[i][0] = Float.parseFloat(xy[0]) * s[0];
                pts[i][1] = Float.parseFloat(xy[1]) * s[1];
            }
        } catch (Exception e) { return null; }
        Path p = new Path();
        p.moveTo(pts[0][0], pts[0][1]);
        if (parts.length == 1) {
            // A held finger: a zero-length path the gesture can dwell on.
            p.lineTo(pts[0][0] + 1f, pts[0][1] + 1f);
            return p;
        }
        for (int i = 1; i < pts.length - 1; i++) {
            float mx = (pts[i][0] + pts[i + 1][0]) / 2f;
            float my = (pts[i][1] + pts[i + 1][1]) / 2f;
            p.quadTo(pts[i][0], pts[i][1], mx, my);
        }
        p.lineTo(pts[pts.length - 1][0], pts[pts.length - 1][1]);
        return p;
    }

    /** Drag along a polyline: points = "nx,ny;nx,ny;..." normalized 0..1.
     *  One continuous stroke with midpoint quadratic smoothing - this is
     *  the drawing hand: pen down at first point, drag, lift at last. */
    public boolean stroke(String points, long durationMs) {
        if (refuseIfCompose("stroke")) return false;
        if (points.split(";").length < 2) return false;
        double[][] pts = parsePoints(points);
        if (pts == null) return false;
        if (refuseIfPill("stroke", pts)) return false;
        Path p = buildPath(points, screenSize());
        if (p == null) return false;
        return gesture(p, Math.max(100, durationMs));
    }

    /** Detailed single-gesture dispatch: never a bare ok:false. */
    private JSONObject gestureDetailed(Path path, long durationMs, String stage) {
        TouchGuard g = TouchGuard.get();
        if (g != null && g.isPaused()) {
            JSONObject o = new JSONObject();
            try {
                o.put("ok", false); o.put("stage", "paused");
                o.put("error", "touch guard paused by owner");
                o.put("detail", "owner tapped Pause; resume is physical-tap only");
            } catch (Exception ignored) {}
            return o;
        }
        if (composeOpen()) return composeRefusal(stage);
        if (g != null) g.beginKeelGesture();
        try {
            return gestureDetailedInner(path, durationMs, stage);
        } finally {
            if (g != null) g.endKeelGesture();
        }
    }

    private JSONObject gestureDetailedInner(Path path, long durationMs, String stage) {
        JSONObject o = new JSONObject();
        try {
            GestureDescription desc = new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(path, 0, durationMs))
                    .build();
            CountDownLatch latch = new CountDownLatch(1);
            boolean[] ok = {false};
            boolean[] cancelled = {false};
            boolean dispatched = dispatchGesture(desc, new GestureResultCallback() {
                @Override public void onCompleted(GestureDescription g) { ok[0] = true; latch.countDown(); }
                @Override public void onCancelled(GestureDescription g) { cancelled[0] = true; latch.countDown(); }
            }, null);
            if (!dispatched) {
                o.put("ok", false); o.put("stage", "dispatch");
                o.put("error", "dispatchGesture returned false");
                o.put("detail", "system refused gesture at " + stage);
                return o;
            }
            boolean finished = latch.await(durationMs + 3000, TimeUnit.MILLISECONDS);
            if (!finished) {
                o.put("ok", false); o.put("stage", "timeout");
                o.put("error", "gesture callback timed out");
                o.put("detail", "no completed/cancelled callback within " + (durationMs + 3000) + "ms at " + stage);
                return o;
            }
            if (cancelled[0] || !ok[0]) {
                o.put("ok", false); o.put("stage", "cancelled");
                o.put("error", "gesture cancelled by system");
                o.put("detail", "onCancelled at " + stage + " (another gesture, touch, or system interruption)");
                return o;
            }
            o.put("ok", true); o.put("stage", stage);
            return o;
        } catch (Exception e) {
            try {
                o.put("ok", false); o.put("stage", stage);
                o.put("error", String.valueOf(e));
                o.put("detail", "exception during " + stage);
            } catch (Exception ignored) {}
            return o;
        }
    }

    /** True drag-and-drop (v0.9.3): ONE gesture, finger down throughout.
     *  v0.9.2 used continued strokes (hold segment, then continueStroke
     *  segments) and returned ok:false on some devices while
     *  tap/swipe worked: the continued-stroke chain gets cancelled.
     *  Android interpolates a stroke along path LENGTH over its duration,
     *  so dwell cannot be a tiny segment (it would get ~no time). Instead
     *  hold/settle are micro-jitter zigzags whose length is proportional
     *  to their time share at the move speed: finger stays within ~2px
     *  of the pickup/drop point for holdMs/settleMs, then travels. */
    public JSONObject drag(double nx1, double ny1, double nx2, double ny2,
                        long moveMs, long holdMs, long settleMs) {
        JSONObject o = new JSONObject();
        if (refuseIfCompose("drag")) return lastRefusal;
        {
            double[] m = pillMargins();
            PillZone.Zone z = PillZone.checkPath(
                    new double[][]{{nx1, ny1}, {nx2, ny2}}, m[0], m[1]);
            if (z != null) return pillRefusal("drag", z);
        }
        try {
            int[] s = screenSize();
            float x1 = (float) (nx1 * s[0]), y1 = (float) (ny1 * s[1]);
            float x2 = (float) (nx2 * s[0]), y2 = (float) (ny2 * s[1]);
            moveMs = Math.max(200, Math.min(5000, moveMs));
            holdMs = Math.max(0, Math.min(2000, holdMs));
            settleMs = Math.max(0, Math.min(2000, settleMs));
            double dist = Math.max(40.0, Math.hypot(x2 - x1, y2 - y1));
            double speed = dist / moveMs; // px per ms during move
            Path p = new Path();
            p.moveTo(x1, y1);
            // Pickup hold: zigzag +-2px perpendicular, length ~ holdMs*speed.
            double ux = (x2 - x1) / dist, uy = (y2 - y1) / dist;
            double pxn = -uy, pyn = ux;
            appendJitter(p, x1, y1, pxn, pyn, holdMs * speed);
            p.lineTo(x1, y1);
            // Move: intermediate points (constant speed along length).
            int steps = 24;
            for (int i = 1; i <= steps; i++) {
                double f = (double) i / steps;
                p.lineTo((float) (x1 + (x2 - x1) * f), (float) (y1 + (y2 - y1) * f));
            }
            // Settle hold over target.
            appendJitter(p, x2, y2, pxn, pyn, settleMs * speed);
            p.lineTo(x2, y2);
            long totalMs = holdMs + moveMs + settleMs;
            JSONObject r = gestureDetailed(p, totalMs, "drag");
            r.put("drag_ms", totalMs); r.put("hold_ms", holdMs);
            r.put("move_ms", moveMs); r.put("settle_ms", settleMs);
            return r;
        } catch (Exception e) {
            try {
                o.put("ok", false); o.put("stage", "hands");
                o.put("error", String.valueOf(e));
                o.put("detail", "exception building drag gesture");
            } catch (Exception ignored) {}
            return o;
        }
    }

    private void appendJitter(Path p, float cx, float cy,
                              double pxn, double pyn, double lengthPx) {
        // +-2px zigzag: each leg ~4px. Cap legs so path stays sane.
        int legs = (int) Math.max(0, Math.min(400, Math.round(lengthPx / 4.0)));
        for (int i = 0; i < legs; i++) {
            double sign = (i % 2 == 0) ? 2.0 : -2.0;
            p.lineTo((float) (cx + pxn * sign), (float) (cy + pyn * sign));
        }
    }

    /** Two (or more) hands at once: strokes = "pts|pts|..." where each pts
     *  is a "nx,ny;nx,ny;..." polyline. All strokes go into ONE
     *  GestureDescription, so Android dispatches them as simultaneous
     *  touches - the twin-stick hand (left move + right aim/fire).
     *  Parallel single-stroke calls do NOT do this: the second
     *  dispatchGesture cancels the first (proven on STARFALL 2026-12-09).
     *  All strokes share start time 0 and the same duration; a stroke
     *  that should dwell ends with a repeated final point. */
    public boolean multiStroke(String strokes, long durationMs) {
        if (refuseIfCompose("multi")) return false;
        String[] groups = strokes.split("\\|");
        if (groups.length < 2 || groups.length > 5) return false;
        double[][][] paths = new double[groups.length][][];
        for (int i = 0; i < groups.length; i++) {
            paths[i] = parsePoints(groups[i].trim());
            if (paths[i] == null) return false;
        }
        if (refuseIfPillPaths("multi", paths)) return false;
        int[] s = screenSize();
        long dur = Math.max(100, durationMs);
        GestureDescription.Builder builder = new GestureDescription.Builder();
        for (String group : groups) {
            Path p = buildPath(group.trim(), s);
            if (p == null) return false;
            builder.addStroke(new GestureDescription.StrokeDescription(p, 0, dur));
        }
        TouchGuard g = TouchGuard.get();
        if (g != null && g.isPaused()) return false;
        if (composeOpen()) { composeRefusal("multi"); return false; }
        if (g != null) g.beginKeelGesture();
        try {
        CountDownLatch latch = new CountDownLatch(1);
        boolean[] ok = {false};
        boolean dispatched = dispatchGesture(builder.build(),
            new GestureResultCallback() {
                @Override public void onCompleted(GestureDescription g) { ok[0] = true; latch.countDown(); }
                @Override public void onCancelled(GestureDescription g) { latch.countDown(); }
            }, null);
        if (!dispatched) return false;
        try { latch.await(dur + 3000, TimeUnit.MILLISECONDS); }
        catch (InterruptedException ignored) {}
        return ok[0];
        } finally {
            if (g != null) g.endKeelGesture();
        }
    }

    /* ---------------- sustained twin-stick session (v0.7.0) ----------------
     * Two thumbs go down at fixed origins and STAY down. A server thread
     * dispatches 120ms continued-stroke segments steering each thumb
     * toward origin + deflection, so the pilot only sends target vectors
     * (twin/set) instead of re-touching every decision. Deadman: no set
     * for 3s, or 60s total, and both thumbs lift on their own. Any other
     * gesture dispatch cancels the session (Android rule) - the thread
     * sees the cancellation and stops cleanly. */
    private volatile boolean twinActive = false;
    private volatile double twinLdx, twinLdy, twinRdx, twinRdy;
    private volatile long twinLastSetMs = 0;
    private Thread twinThread;
    // v0.9.6 dynamic-drag diagnostics: why did the session end?
    private volatile String twinDiag = "never started";
    private volatile int twinSegments = 0;
    private volatile long twinMaxMs = 60000;
    private volatile long twinDeadmanMs = 3000;
    private volatile double twinScaleX = 0.07, twinScaleY = 0.15;
    private volatile double[] twinOriginL = null, twinOriginR = null;

    public synchronized boolean twinStart(double lx, double ly, double rx, double ry) {
        return twinStart(lx, ly, rx, ry, 60000, 3000, 0.07, 0.15);
    }

    /** Dynamic drag session: thumbs stay down indefinitely (to maxMs),
     *  steering vectors update live via twinSet, deadman lifts thumbs
     *  if no set arrives within deadmanMs. Scales map deflection -1..1
     *  to normalized screen travel per axis. */
    public synchronized boolean twinStart(double lx, double ly, double rx, double ry,
                                          long maxMs, long deadmanMs,
                                          double scaleX, double scaleY) {
        TouchGuard g = TouchGuard.get();
        if (g != null && g.isPaused()) { twinDiag = "refused: touch guard paused"; return false; }
        if (refuseIfCompose("twin/start")) {
            twinDiag = "refused: owner compose open"; return false;
        }
        // Origins plus full-deflection extremes: if any reachable
        // thumb position touches the pill cluster, refuse the session
        // before thumbs go down (existing session left untouched).
        double[][][] reach = new double[8][][];
        double[][] origins = {{lx, ly}, {rx, ry}};
        int ri = 0;
        for (double[] o : origins) {
            reach[ri++] = new double[][]{o, {o[0] - scaleX, o[1]}};
            reach[ri++] = new double[][]{o, {o[0] + scaleX, o[1]}};
            reach[ri++] = new double[][]{o, {o[0], o[1] - scaleY}};
            reach[ri++] = new double[][]{o, {o[0], o[1] + scaleY}};
        }
        if (refuseIfPillPaths("twin/start", reach)) {
            twinDiag = "refused: pill zone in thumb reach"; return false;
        }
        twinStop();
        if (g != null) g.beginKeelGesture(); // held open until twinLoop ends
        twinMaxMs = Math.max(1000, Math.min(600000, maxMs));
        twinDeadmanMs = Math.max(500, Math.min(30000, deadmanMs));
        twinScaleX = scaleX; twinScaleY = scaleY;
        twinSegments = 0;
        twinDiag = "starting";
        twinLdx = twinLdy = twinRdx = twinRdy = 0;
        twinLastSetMs = System.currentTimeMillis();
        twinActive = true;
        final double[] originL = {lx, ly};
        final double[] originR = {rx, ry};
        twinOriginL = originL; twinOriginR = originR;
        twinThread = new Thread(() -> twinLoop(originL, originR), "keel-twin");
        twinThread.setDaemon(true);
        twinThread.start();
        return true;
    }

    public boolean twinSet(double ldx, double ldy, double rdx, double rdy) {
        TouchGuard g = TouchGuard.get();
        if (g != null) g.noteKeelAction();
        if (refuseIfCompose("twin/set")) return false;
        if (!twinActive) return false;
        // Pill may have been dragged into reach since start: check
        // the computed targets (origin-to-target segments). On
        // refusal the deflections and deadman clock are NOT updated,
        // so the session lifts its thumbs on the deadman.
        if (twinOriginL != null && twinOriginR != null) {
            double[] tgtL = {twinOriginL[0] + clamp(ldx) * twinScaleX,
                    twinOriginL[1] + clamp(ldy) * twinScaleY};
            double[] tgtR = {twinOriginR[0] + clamp(rdx) * twinScaleX,
                    twinOriginR[1] + clamp(rdy) * twinScaleY};
            if (refuseIfPillPaths("twin/set", new double[][][]{
                    {twinOriginL, tgtL}, {twinOriginR, tgtR}})) {
                twinDiag = "set refused: pill zone at target";
                return false;
            }
        }
        twinLdx = clamp(ldx); twinLdy = clamp(ldy);
        twinRdx = clamp(rdx); twinRdy = clamp(rdy);
        twinLastSetMs = System.currentTimeMillis();
        return true;
    }

    public synchronized boolean twinStop() {
        boolean was = twinActive;
        twinActive = false;
        if (twinThread != null) {
            try { twinThread.join(1500); } catch (InterruptedException ignored) {}
            twinThread = null;
        }
        return was;
    }

    public String twinInfo() {
        return (twinActive ? "twin active" : "twin off")
                + " segments=" + twinSegments + " diag=" + twinDiag;
    }

    private static double clamp(double v) {
        return Math.max(-1.0, Math.min(1.0, v));
    }

    private void twinLoop(double[] originL, double[] originR) {
        int[] s = screenSize();
        double[] curL = originL.clone();
        double[] curR = originR.clone();
        GestureDescription.StrokeDescription lastL = null, lastR = null;
        long startMs = System.currentTimeMillis();
        try {
            while (true) {
                long now = System.currentTimeMillis();
                boolean finalSegment = !twinActive
                        || now - twinLastSetMs > twinDeadmanMs
                        || now - startMs > twinMaxMs;
                // Thumb targets: joystick radius is ~60 CSS px; normalized
                // display fractions are anisotropic in landscape, hence
                // different x/y scales.
                double[] tgtL = {originL[0] + twinLdx * twinScaleX, originL[1] + twinLdy * twinScaleY};
                double[] tgtR = {originR[0] + twinRdx * twinScaleX, originR[1] + twinRdy * twinScaleY};
                // Pill dragged into the path (or owner opened compose)
                // mid-session: lift thumbs in place and end, never
                // steer through the cluster.
                boolean pillStop = false;
                if (!finalSegment) {
                    double[] m = pillMargins();
                    PillZone.Zone hit = PillZone.checkPaths(new double[][][]{
                            {curL, tgtL}, {curR, tgtR}}, m[0], m[1]);
                    if (hit != null) {
                        pillRefusal("twin/loop", hit);
                        twinDiag = "stopped: pill zone " + hit.name
                                + " moved into thumb path";
                        pillStop = true;
                    } else if (composeOpen()) {
                        composeRefusal("twin/loop");
                        twinDiag = "stopped: owner compose open";
                        pillStop = true;
                    }
                    if (pillStop) {
                        finalSegment = true;
                        tgtL = curL; tgtR = curR;
                    }
                }
                Path pL = segmentPath(curL, tgtL, s);
                Path pR = segmentPath(curR, tgtR, s);
                long seg = 250;
                GestureDescription.StrokeDescription sL = (lastL == null)
                        ? new GestureDescription.StrokeDescription(pL, 0, seg, !finalSegment)
                        : lastL.continueStroke(pL, 0, seg, !finalSegment);
                GestureDescription.StrokeDescription sR = (lastR == null)
                        ? new GestureDescription.StrokeDescription(pR, 0, seg, !finalSegment)
                        : lastR.continueStroke(pR, 0, seg, !finalSegment);
                GestureDescription desc = new GestureDescription.Builder()
                        .addStroke(sL).addStroke(sR).build();
                CountDownLatch latch = new CountDownLatch(1);
                boolean[] ok = {false};
                boolean[] cancelled = {false};
                boolean dispatched = dispatchGesture(desc, new GestureResultCallback() {
                    @Override public void onCompleted(GestureDescription g) { ok[0] = true; latch.countDown(); }
                    @Override public void onCancelled(GestureDescription g) { cancelled[0] = true; latch.countDown(); }
                }, null);
                if (!dispatched) { twinDiag = "dispatchGesture returned false at segment " + twinSegments; break; }
                boolean callbackFired = latch.await(seg + 2000, TimeUnit.MILLISECONDS);
                if (cancelled[0]) { twinDiag = "cancelled at segment " + twinSegments; break; }
                // Continued strokes may not fire onCompleted per segment
                // on some OEM builds; a dispatched, uncancelled segment
                // is alive - keep steering instead of dying on timeout.
                if (!callbackFired) twinDiag = "no callback, continuing seg " + twinSegments;
                twinSegments++;
                lastL = sL; lastR = sR;
                curL = tgtL; curR = tgtR;
                if (finalSegment) {
                    if (!pillStop) twinDiag = "ended cleanly after " + twinSegments + " segments";
                    break;
                }
            }
        } catch (Exception e) {
            twinDiag = "exception " + e.getClass().getSimpleName() + ": " + e.getMessage()
                    + " at segment " + twinSegments;
        } finally {
            twinActive = false;
            TouchGuard g = TouchGuard.get();
            if (g != null) g.endKeelGesture();
        }
    }

    private Path segmentPath(double[] from, double[] to, int[] s) {
        Path p = new Path();
        float x1 = (float) (from[0] * s[0]), y1 = (float) (from[1] * s[1]);
        float x2 = (float) (to[0] * s[0]), y2 = (float) (to[1] * s[1]);
        p.moveTo(x1, y1);
        if (Math.abs(x2 - x1) < 1f && Math.abs(y2 - y1) < 1f) x2 += 1f;
        p.lineTo(x2, y2);
        return p;
    }

    public boolean key(String action) {
        TouchGuard g = TouchGuard.get();
        if (g != null && g.isPaused()) return false;
        if (refuseIfCompose("key")) return false;
        if (g != null) g.noteKeelAction();
        switch (action) {
            case "back": return performGlobalAction(GLOBAL_ACTION_BACK);
            case "home": return performGlobalAction(GLOBAL_ACTION_HOME);
            case "recents": return performGlobalAction(GLOBAL_ACTION_RECENTS);
            case "notifications": return performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS);
            case "quicksettings": return performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS);
            case "lock": return performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
            default: return false;
        }
    }

    /** Click the first node whose text or description contains needle. */
    public String clickByText(String needle) {
        TouchGuard g = TouchGuard.get();
        if (g != null && g.isPaused()) return "paused by owner (touch guard)";
        if (refuseIfCompose("click")) return "owner_compose_open: owner is typing to your agent; hands held";
        if (g != null) g.noteKeelAction();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return "no active window";
        AccessibilityNodeInfo found = findByText(root, needle.toLowerCase());
        if (found == null) return "not found: " + needle;
        AccessibilityNodeInfo target = found;
        while (target != null && !target.isClickable()) target = target.getParent();
        // Pill-zone check on the resolved bounds center, whichever
        // dispatch route would follow. Refuse outright: no fallthrough
        // to the other route, which lands on the same spot.
        {
            Rect r = new Rect();
            (target != null ? target : found).getBoundsInScreen(r);
            int[] s = screenSize();
            double[] m = pillMargins();
            PillZone.Zone z = PillZone.checkPoint(
                    (double) r.centerX() / s[0], (double) r.centerY() / s[1],
                    m[0], m[1]);
            if (z != null) {
                pillRefusal("click", z);
                return "pill_zone: hands gesture intersects guard pill zone (zone="
                        + z.name + ")";
            }
        }
        if (target == null) {
            Rect r = new Rect();
            found.getBoundsInScreen(r);
            int[] s = screenSize();
            boolean ok = tap((double) r.centerX() / s[0], (double) r.centerY() / s[1]);
            if (ok) return "tapped bounds of: " + needle;
            JSONObject ref = lastRefusal; // pill moved in since the check
            if (ref != null) return ref.optString("stage", "pill_zone")
                    + ": " + ref.optString("error", "refused");
            return "tap failed";
        }
        boolean ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        return ok ? "clicked: " + needle : "click action refused";
    }

    private AccessibilityNodeInfo findByText(AccessibilityNodeInfo node, String needle) {
        if (node == null) return null;
        CharSequence t = node.getText();
        CharSequence d = node.getContentDescription();
        if ((t != null && t.toString().toLowerCase().contains(needle))
                || (d != null && d.toString().toLowerCase().contains(needle))) {
            return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo hit = findByText(node.getChild(i), needle);
            if (hit != null) return hit;
        }
        return null;
    }

    public String type(String text) { return type(text, "replace"); }

    /** Set/insert/append text on the focused editable node. Insert
     *  splices at the cursor (selection start) instead of replacing
     *  the whole field; append goes at the end. */
    public String type(String text, String mode) {
        TouchGuard g = TouchGuard.get();
        if (g != null && g.isPaused()) return "paused by owner (touch guard)";
        if (refuseIfCompose("type")) return "owner_compose_open: owner is typing to your agent; hands held";
        if (g != null) g.noteKeelAction();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return "no active window";
        AccessibilityNodeInfo focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (focused == null) return "no focused input (tap a text field first)";
        String out = text;
        int cursor = -1;
        if ("insert".equals(mode) || "append".equals(mode)) {
            CharSequence cur = focused.getText();
            String curStr = cur == null ? "" : cur.toString();
            int at = "append".equals(mode) ? curStr.length()
                    : Math.max(0, Math.min(curStr.length(),
                            focused.getTextSelectionStart()));
            out = curStr.substring(0, at) + text + curStr.substring(at);
            cursor = at + text.length();
        }
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, out);
        boolean ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        if (ok && cursor >= 0) {
            Bundle sel = new Bundle();
            sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor);
            sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor);
            focused.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel);
        }
        return ok ? "typed " + text.length() + " chars (" + mode + ")" : "set-text refused";
    }

    /** Node actions (v0.11.0): scroll/focus/copy/paste/select-all on
     *  the first node containing text (or focused node for paste). */
    public String nodeAction(String action, String needle) {
        TouchGuard g = TouchGuard.get();
        if (g != null && g.isPaused()) return "paused by owner (touch guard)";
        if (refuseIfCompose("node")) return "owner_compose_open: owner is typing to your agent; hands held";
        if (g != null) g.noteKeelAction();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return "no active window";
        AccessibilityNodeInfo target = needle == null || needle.isEmpty()
                ? root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                : findByText(root, needle.toLowerCase());
        if (target == null) return "not found: " + needle;
        int act;
        switch (action) {
            case "scroll_down": act = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD; break;
            case "scroll_up": act = AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD; break;
            case "focus": act = AccessibilityNodeInfo.ACTION_FOCUS; break;
            case "copy": act = AccessibilityNodeInfo.ACTION_COPY; break;
            case "cut": act = AccessibilityNodeInfo.ACTION_CUT; break;
            case "paste": act = AccessibilityNodeInfo.ACTION_PASTE; break;
            case "select_all": {
                Bundle b = new Bundle();
                CharSequence t = target.getText();
                b.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0);
                b.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT,
                        t == null ? 0 : t.length());
                return target.performAction(
                        AccessibilityNodeInfo.ACTION_SET_SELECTION, b)
                        ? "ok select_all" : "refused select_all";
            }
            default: return "unknown node action: " + action;
        }
        // Scroll actions often live on an ancestor.
        AccessibilityNodeInfo n = target;
        while (n != null) {
            if (n.performAction(act)) return "ok " + action;
            n = n.getParent();
        }
        return "refused " + action;
    }

    /** Compact UI tree: text/desc/id/bounds/clickable, normalized bounds. */
    public JSONObject uiTree() throws Exception {
        JSONObject out = new JSONObject();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        out.put("ok", root != null);
        if (root == null) { out.put("error", "no active window"); return out; }
        out.put("package", String.valueOf(root.getPackageName()));
        JSONArray nodes = new JSONArray();
        int[] s = screenSize();
        collect(root, nodes, s, 0);
        out.put("nodes", nodes);
        out.put("count", nodes.length());
        return out;
    }

    private void collect(AccessibilityNodeInfo node, JSONArray arr, int[] s, int depth) throws Exception {
        if (node == null || depth > 24 || arr.length() >= 400) return;
        CharSequence t = node.getText();
        CharSequence d = node.getContentDescription();
        String id = node.getViewIdResourceName();
        if ((t != null && t.length() > 0) || (d != null && d.length() > 0)
                || node.isClickable() || node.isEditable()) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            JSONObject o = new JSONObject();
            if (t != null) o.put("text", t.toString());
            if (d != null) o.put("desc", d.toString());
            if (id != null) o.put("id", id);
            o.put("class", String.valueOf(node.getClassName()));
            o.put("clickable", node.isClickable());
            o.put("editable", node.isEditable());
            o.put("focused", node.isFocused());
            JSONArray b = new JSONArray();
            b.put(Math.round(1000.0 * r.left / s[0]) / 1000.0);
            b.put(Math.round(1000.0 * r.top / s[1]) / 1000.0);
            b.put(Math.round(1000.0 * r.right / s[0]) / 1000.0);
            b.put(Math.round(1000.0 * r.bottom / s[1]) / 1000.0);
            o.put("bounds_norm", b);
            arr.put(o);
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            collect(node.getChild(i), arr, s, depth + 1);
        }
    }
}
