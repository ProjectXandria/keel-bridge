package app.keelbridge;

import android.content.Context;
import android.view.MotionEvent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Macro recorder (v0.11.0): owner demonstrates, you own the routine.
 * While recording, the touch-guard shield doubles as the recording
 * surface: each owner gesture is captured with timing and immediately
 * replayed into the app underneath (so the demonstration actually
 * drives the app, with a beat of delay), then stored as JSON.
 * Replay dispatches the same gestures with the same delays.
 */
public class Macro {
    public static volatile boolean recording = false;
    private static String currentName = "";
    private static final List<JSONObject> gestures = new ArrayList<>();
    private static long recordStartMs = 0;
    private static long lastGestureEndMs = 0;
    // in-progress gesture
    private static long downMs = 0;
    private static float downX, downY, lastX, lastY;
    private static int screenW = 1, screenH = 1;

    public static JSONObject start(String name) throws Exception {
        JSONObject o = new JSONObject();
        if (recording) { o.put("ok", false); o.put("error", "already recording"); return o; }
        TouchGuard g = TouchGuard.get();
        if (g == null || !g.isGuarding()) {
            o.put("ok", false); o.put("stage", "macro");
            o.put("error", "arm the touch guard first (shield is the recording surface)");
            return o;
        }
        currentName = sanitize(name);
        gestures.clear();
        recording = true;
        recordStartMs = lastGestureEndMs = System.currentTimeMillis();
        BridgeEvents.emit("macro", "recording " + currentName);
        o.put("ok", true); o.put("recording", currentName);
        return o;
    }

    public static JSONObject stop(Context ctx) throws Exception {
        JSONObject o = new JSONObject();
        if (!recording) { o.put("ok", false); o.put("error", "not recording"); return o; }
        recording = false;
        File dir = new File(ctx.getFilesDir(), "macros");
        if (!dir.exists()) dir.mkdirs();
        JSONObject macro = new JSONObject();
        macro.put("name", currentName);
        macro.put("recorded_ms", recordStartMs);
        macro.put("gestures", new JSONArray(gestures));
        File f = new File(dir, currentName + ".json");
        Files.write(f.toPath(), macro.toString().getBytes(StandardCharsets.UTF_8));
        BridgeEvents.emit("macro", "saved " + currentName + " (" + gestures.size() + ")");
        o.put("ok", true); o.put("name", currentName);
        o.put("gestures", gestures.size()); o.put("path", f.getAbsolutePath());
        return o;
    }

    /** Called by the guard shield for every touch while recording. */
    public static void onShieldTouch(MotionEvent e, int w, int h) {
        if (!recording) return;
        screenW = Math.max(1, w); screenH = Math.max(1, h);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downMs = System.currentTimeMillis();
                downX = lastX = e.getX(); downY = lastY = e.getY();
                break;
            case MotionEvent.ACTION_MOVE:
                lastX = e.getX(); lastY = e.getY();
                break;
            case MotionEvent.ACTION_UP: {
                long now = System.currentTimeMillis();
                long dur = Math.max(50, now - downMs);
                double dist = Math.hypot(lastX - downX, lastY - downY);
                try {
                    JSONObject g = new JSONObject();
                    g.put("delay_ms", Math.max(0, downMs - lastGestureEndMs));
                    g.put("duration_ms", dur);
                    g.put("x1", downX / screenW); g.put("y1", downY / screenH);
                    g.put("x2", lastX / screenW); g.put("y2", lastY / screenH);
                    g.put("type", dist < 30 && dur < 400 ? "tap"
                            : dist < 30 ? "longpress" : "swipe");
                    gestures.add(g);
                    lastGestureEndMs = now;
                    // Replay into the app so the demo drives it live.
                    final HandsService hs = HandsService.instance;
                    if (hs != null) {
                        final JSONObject gg = g;
                        new Thread(() -> {
                            try { Thread.sleep(180); } catch (Exception ignored) {}
                            dispatch(hs, gg);
                        }, "keel-macro-echo").start();
                    }
                } catch (Exception ignored) {}
                break;
            }
        }
    }

    private static boolean dispatch(HandsService h, JSONObject g) {
        String type = g.optString("type");
        if ("tap".equals(type))
            return h.tap(g.optDouble("x1"), g.optDouble("y1"),
                    Math.max(60, g.optLong("duration_ms", 60)));
        if ("longpress".equals(type))
            return h.longPress(g.optDouble("x1"), g.optDouble("y1"));
        return h.swipe(g.optDouble("x1"), g.optDouble("y1"),
                g.optDouble("x2"), g.optDouble("y2"),
                Math.max(80, g.optLong("duration_ms", 300)));
    }

    public static JSONObject replay(Context ctx, String name) throws Exception {
        JSONObject o = new JSONObject();
        HandsService h = HandsService.instance;
        if (h == null) { o.put("ok", false); o.put("error", "hands not enabled"); return o; }
        TouchGuard tg = TouchGuard.get();
        if (tg != null && tg.isPaused()) {
            o.put("ok", false); o.put("stage", "paused");
            o.put("error", "touch guard paused by owner"); return o;
        }
        File f = new File(new File(ctx.getFilesDir(), "macros"),
                sanitize(name) + ".json");
        if (!f.exists()) { o.put("ok", false); o.put("error", "no macro: " + name); return o; }
        JSONObject macro = new JSONObject(new String(
                Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
        JSONArray arr = macro.optJSONArray("gestures");
        int done = 0;
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject g = arr.getJSONObject(i);
                long delay = Math.min(10000, g.optLong("delay_ms", 0));
                if (delay > 0) Thread.sleep(delay);
                if (dispatch(h, g)) done++;
            }
        }
        BridgeEvents.audit("macro-replay", name + " " + done + " gestures");
        o.put("ok", true); o.put("name", name); o.put("gestures_done", done);
        return o;
    }

    public static JSONObject list(Context ctx) throws Exception {
        JSONObject o = new JSONObject();
        JSONArray arr = new JSONArray();
        File dir = new File(ctx.getFilesDir(), "macros");
        File[] kids = dir.listFiles();
        if (kids != null) for (File k : kids) arr.put(k.getName());
        o.put("ok", true); o.put("macros", arr); o.put("recording", recording);
        return o;
    }

    private static String sanitize(String name) {
        String n = name == null ? "macro" : name.replaceAll("[^A-Za-z0-9._\\-]", "_");
        return n.isEmpty() ? "macro" : n;
    }
}
