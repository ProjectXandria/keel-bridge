package app.keelbridge;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Event bus + audit journal (v0.11.0 reliability pack).
 * Events: in-memory ring with sequence numbers; /events streams new
 * ones as they land (foreground, notification, guard, consent).
 * Audit: append-only file in filesDir, one JSON line per hands/API
 * action, capped by rotation at ~2MB. Receipts on the phone itself.
 */
public class BridgeEvents {
    private static final Deque<JSONObject> RING = new ArrayDeque<>();
    private static long seq = 0;
    private static Context appCtx;

    public static void init(Context ctx) { appCtx = ctx.getApplicationContext(); }

    public static synchronized long emit(String type, String detail) {
        try {
            JSONObject o = new JSONObject();
            o.put("seq", ++seq);
            o.put("ms", System.currentTimeMillis());
            o.put("type", type);
            o.put("detail", detail == null ? "" : detail);
            RING.addLast(o);
            while (RING.size() > 300) RING.removeFirst();
            return seq;
        } catch (Exception e) { return seq; }
    }

    public static synchronized long currentSeq() { return seq; }

    /** Events after the given seq, oldest first. */
    public static synchronized java.util.List<JSONObject> since(long after) {
        java.util.List<JSONObject> out = new java.util.ArrayList<>();
        for (JSONObject o : RING) if (o.optLong("seq") > after) out.add(o);
        return out;
    }

    public static void audit(String action, String result) {
        if (appCtx == null) return;
        try {
            File f = new File(appCtx.getFilesDir(), "audit.jsonl");
            if (f.exists() && f.length() > 2 * 1024 * 1024) {
                File old = new File(appCtx.getFilesDir(), "audit.1.jsonl");
                if (old.exists()) old.delete();
                f.renameTo(old);
            }
            JSONObject o = new JSONObject();
            o.put("ms", System.currentTimeMillis());
            o.put("action", action);
            o.put("result", result == null ? "" : result);
            try (OutputStream os = new FileOutputStream(f, true)) {
                os.write((o.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {}
    }

    public static String auditTail(int lines) {
        if (appCtx == null) return "";
        try {
            File f = new File(appCtx.getFilesDir(), "audit.jsonl");
            if (!f.exists()) return "";
            String all = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    StandardCharsets.UTF_8);
            String[] parts = all.split("\n");
            StringBuilder sb = new StringBuilder();
            for (int i = Math.max(0, parts.length - lines); i < parts.length; i++)
                sb.append(parts[i]).append("\n");
            return sb.toString();
        } catch (Exception e) { return ""; }
    }
}
