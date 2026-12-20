package app.keelbridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.PowerManager;
import android.os.StatFs;
import android.app.KeyguardManager;
import android.graphics.Bitmap;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.Build;
import android.os.Environment;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * KEEL Bridge HTTP file API. Token-authenticated, root-allowlisted.
 * Verbs: ping, roots, list, stat, hash, read, write, mkdir, delete, search.
 * No shell. No path outside the allowed roots, ever.
 */
public class BridgeServer {
    public static final int PORT = 8778; // public edition; can run beside private builds
    private static final long MAX_READ = 64L * 1024 * 1024;
    private static final long MAX_WRITE = 256L * 1024 * 1024;
    // Keep-alive (v0.11.4): one socket serves sequential requests so
    // batch clients skip CONNECT tunnel setup per verb. Idle between
    // requests is capped so pool threads do not leak; a connection
    // serves at most MAX_REQUESTS_PER_CONN requests, then closes.
    private static final int KEEPALIVE_IDLE_MS = 30000;
    private static final int MAX_REQUESTS_PER_CONN = 100;
    private static final long MAX_DRAIN = 64L * 1024 * 1024;
    // Per-connection response state; handle() runs on pool threads and
    // each connection stays on one thread for its whole loop.
    private final ThreadLocal<Boolean> tlKeepAlive = new ThreadLocal<>();
    private final ThreadLocal<Boolean> tlForceClose = new ThreadLocal<>();

    private final Context ctx;
    private final String token;
    private ServerSocket server;
    private ExecutorService pool;
    private volatile boolean running;
    public volatile String lastEvent = "not started";

    public BridgeServer(Context ctx, String token) {
        this.ctx = ctx.getApplicationContext();
        this.token = token;
    }

    public synchronized void start() throws IOException {
        if (running) return;
        server = new ServerSocket(PORT);
        pool = Executors.newFixedThreadPool(8);
        running = true;
        lastEvent = "listening on " + PORT;
        Thread t = new Thread(() -> {
            while (running) {
                try {
                    Socket s = server.accept();
                    pool.execute(() -> handle(s));
                } catch (IOException e) {
                    if (running) lastEvent = "accept error: " + e.getMessage();
                }
            }
        }, "keel-bridge-accept");
        t.setDaemon(true);
        t.start();
    }

    public synchronized void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (IOException ignored) {}
        if (pool != null) pool.shutdownNow();
        lastEvent = "stopped";
    }

    public boolean isRunning() { return running; }

    /** Allowed roots, in priority order. Shared storage only when granted. */
    public List<File> roots() {
        List<File> out = new ArrayList<>();
        if (Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()) {
            out.add(Environment.getExternalStorageDirectory());
        }
        File ext = ctx.getExternalFilesDir(null);
        if (ext != null) out.add(ext);
        out.add(ctx.getFilesDir());
        return out;
    }

    private File resolve(String path) throws IOException {
        if (path == null || path.isEmpty()) throw new IOException("missing path");
        File f = new File(path).getCanonicalFile();
        for (File root : roots()) {
            String rp = root.getCanonicalPath();
            String fp = f.getPath();
            if (fp.equals(rp) || fp.startsWith(rp + File.separator)) return f;
        }
        throw new IOException("path outside allowed roots: " + path);
    }

    private void handle(Socket s) {
        try (Socket sock = s) {
            InputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();
            requests:
            for (int reqIdx = 0; reqIdx < MAX_REQUESTS_PER_CONN; reqIdx++) {
            tlKeepAlive.set(false);
            tlForceClose.set(false);
            // First request keeps the historic 120s read window; idle
            // between keep-alive requests is capped at 30s.
            sock.setSoTimeout(reqIdx == 0 ? 120000 : KEEPALIVE_IDLE_MS);
            String head;
            try {
                head = readHead(in);
            } catch (java.net.SocketTimeoutException idle) {
                break; // keep-alive idle timeout: close quietly
            }
            if (head == null) break;
            if (!head.endsWith("\r\n\r\n")) {
                sendJson(out, 400, err("malformed request head"));
                break;
            }
            String[] lines = head.split("\r\n");
            String[] req = lines[0].split(" ");
            if (req.length < 2 || !req[1].startsWith("/")) {
                sendJson(out, 400, err("bad request"));
                break;
            }
            String method = req[0];
            String target = req[1];
            String httpVersion = req.length >= 3 ? req[2] : "HTTP/1.0";
            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int c = lines[i].indexOf(':');
                if (c > 0) headers.put(lines[i].substring(0, c).trim().toLowerCase(Locale.US),
                        lines[i].substring(c + 1).trim());
            }
            // Body framing must be exact before keep-alive is possible.
            long contentLength = 0;
            try {
                contentLength = Long.parseLong(
                        headers.getOrDefault("content-length", "0"));
            } catch (NumberFormatException badLen) {
                sendJson(out, 400, err("bad content-length"));
                break;
            }
            if (contentLength < 0) {
                sendJson(out, 400, err("bad content-length"));
                break;
            }
            if (headers.getOrDefault("transfer-encoding", "")
                    .toLowerCase(Locale.US).contains("chunked")) {
                sendJson(out, 400, err("chunked request bodies not supported"));
                break;
            }
            String connReq = headers.getOrDefault("connection", "")
                    .toLowerCase(Locale.US);
            boolean wantKeepAlive = connReq.contains("close") ? false
                    : connReq.contains("keep-alive") ? true
                    : "HTTP/1.1".equals(httpVersion);
            tlKeepAlive.set(wantKeepAlive
                    && reqIdx < MAX_REQUESTS_PER_CONN - 1);
            CountingInputStream bodyIn = new CountingInputStream(in);
            sock.setSoTimeout(120000);
            String path = target;
            Map<String, String> q = new HashMap<>();
            int qi = target.indexOf('?');
            if (qi >= 0) {
                path = target.substring(0, qi);
                for (String pair : target.substring(qi + 1).split("&")) {
                    int eq = pair.indexOf('=');
                    if (eq > 0) q.put(URLDecoder.decode(pair.substring(0, eq), "UTF-8"),
                            URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
                }
            }
            String presented = headers.getOrDefault("x-bridge-token", q.getOrDefault("token", ""));
            String scope = scopeFor(presented);
            if (scope == null) {
                lastEvent = "rejected bad token from " + sock.getInetAddress();
                sendJson(out, 401, err("bad token"));
                if (!drainBody(bodyIn, contentLength) || !wantKeepAlive) break;
                continue requests;
            }
            if (!scopeAllows(scope, path)) {
                lastEvent = "refused " + path + " for scope " + scope;
                sendJson(out, 403, err("token scope " + scope + " cannot use " + path));
                if (!drainBody(bodyIn, contentLength) || !wantKeepAlive) break;
                continue requests;
            }
            String sigError = verifySignature(headers, presented, method, path);
            if (sigError != null) {
                lastEvent = "rejected signature: " + sigError;
                sendJson(out, 401, err(sigError));
                if (!drainBody(bodyIn, contentLength) || !wantKeepAlive) break;
                continue requests;
            }
            BridgeEvents.init(ctx);
            if (!path.equals("/ping") && !path.equals("/events"))
                BridgeEvents.audit(method + " " + path, "scope=" + scope);
            // v1.1 single native authorization gate: emergency stop ->
            // recovery pause -> capability firewall -> transaction guard.
            long v11t0 = System.currentTimeMillis();
            V11.GateResult v11refusal = V11.gate(ctx, method, path, q, headers, scope);
            if (v11refusal != null) {
                lastEvent = "refused v1.1 gate " + path + " (" + v11refusal.code + ")";
                sendJson(out, v11refusal.code, v11refusal.body);
                if (!drainBody(bodyIn, contentLength) || !wantKeepAlive) break;
                continue requests;
            }
            if (V11.handles(path)) {
                String v11body = "";
                if (contentLength > 0) {
                    byte[] buf = new byte[(int) Math.min(contentLength, 1 << 20)];
                    int got = 0;
                    while (got < buf.length) {
                        int n = bodyIn.read(buf, got, buf.length - got);
                        if (n < 0) break; got += n;
                    }
                    v11body = new String(buf, 0, got, StandardCharsets.UTF_8);
                }
                Object[] v11r = V11.handle(ctx, method, path, q, v11body, scope);
                int v11code = (Integer) v11r[0];
                if ("application/json".equals(v11r[2])) {
                    sendJson(out, v11code, new JSONObject((String) v11r[1]));
                } else {
                    byte[] payload = ((String) v11r[1]).getBytes(StandardCharsets.UTF_8);
                    String head2 = "HTTP/1.1 " + v11code + " OK\r\nContent-Type: " + v11r[2]
                            + "\r\nContent-Length: " + payload.length + "\r\n\r\n";
                    out.write(head2.getBytes(StandardCharsets.US_ASCII));
                    out.write(payload); out.flush();
                }
                V11.recordAllowed(ctx, path, q, headers, v11code, v11t0);
                if (!wantKeepAlive) break;
                continue requests;
            }
            // Free/Pro entitlement. Free remains a complete manual bridge:
            // eyes, basic hands, guard, owner interrupt, notifications.
            // Pro gates autonomy/elevated, event-loop hooks, macros,
            // advanced multitouch, and file-sync/write operations. Stop
            // verbs are always free: a lapsed license must never trap the
            // owner in an active lease.
            String proFeature = proFeatureFor(path, q);
            if (proFeature != null && !License.isPro(ctx)) {
                lastEvent = "refused " + path + " (pro_required: " + proFeature + ")";
                sendJson(out, 402, proRequired(proFeature));
                if (!drainBody(bodyIn, contentLength) || !wantKeepAlive) break;
                continue requests;
            }
            // Autonomous requests carry auto=1 and are refused unless the
            // physical switch is ON inside its lease. Manual per-task
            // hands (no auto flag) are unchanged.
            if ("1".equals(q.get("auto")) && !Autonomy.active(ctx)) {
                lastEvent = "refused autonomous " + path + " (autonomy off/expired)";
                sendJson(out, 403, err("autonomy off or lease expired"));
                if (!drainBody(bodyIn, contentLength) || !wantKeepAlive) break;
                continue requests;
            }
            // Owner-blocked apps are refused for autonomous requests,
            // including elevated ones. The list is owner-configured and
            // empty by default in the public edition.
            if ("1".equals(q.get("auto"))) {
                String pkg = q.getOrDefault("package", "");
                if (!pkg.isEmpty() && Allowlist.isBlocked(ctx, pkg)) {
                    lastEvent = "refused autonomous blocked app " + pkg;
                    JSONObject blocked = err("app is on the owner blocked-apps list");
                    blocked.put("stage", "blocked_app");
                    blocked.put("package", pkg);
                    sendJson(out, 403, blocked);
                    if (!drainBody(bodyIn, contentLength) || !wantKeepAlive) break;
                    continue requests;
                }
            }
            // Elevated-risk autonomous requests also carry category=.
            // Autonomy ON alone never implies elevated.
            String elevatedCategory = q.get("category");
            if ("1".equals(q.get("auto")) && elevatedCategory != null) {
                if (!Elevated.isCategory(elevatedCategory)) {
                    sendJson(out, 403, err("unknown elevated category: " + elevatedCategory));
                    if (!drainBody(bodyIn, contentLength) || !wantKeepAlive) break;
                    continue requests;
                }
                if (!Elevated.allowed(ctx, elevatedCategory)) {
                    lastEvent = "refused elevated " + elevatedCategory + " (off/expired/category off)";
                    sendJson(out, 403, err("elevated switch off/expired or category not enabled: " + elevatedCategory));
                    if (!drainBody(bodyIn, contentLength) || !wantKeepAlive) break;
                    continue requests;
                }
                lastEvent = "elevated " + elevatedCategory + " " + path;
            }
            if (headers.getOrDefault("expect", "")
                    .toLowerCase(Locale.US).contains("100-continue")) {
                out.write("HTTP/1.1 100 Continue\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();
            }
            lastEvent = method + " " + path;
            switch (path) {
                case "/ping": {
                    JSONObject o = new JSONObject();
                    o.put("ok", true); o.put("app", "keel-bridge"); o.put("version", "1.1.0-beta.5"); o.put("api_version", 13); o.put("edition", License.isPro(ctx) ? "pro" : "free"); o.put("license", License.json(ctx));
                    o.put("screen", ScreenCapture.state);
                    o.put("hands", HandsService.state);
                    o.put("device", Build.MANUFACTURER + " " + Build.MODEL);
                    o.put("all_files_access", Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager());
                    o.put("notify_permission", notifyPermission());
                    o.put("autonomy", Autonomy.summary(ctx));
                    o.put("elevated", Elevated.summary(ctx));
                    TouchGuard tg = TouchGuard.get();
                    o.put("guard", tg == null ? "OFF (hands off)" : tg.summary());
                    o.put("owner_messages_pending",
                            TouchGuard.ownerMessages(ctx).pending());
                    o.put("owner_compose_open",
                            tg != null && tg.isOwnerComposeOpen());
                    o.put("telemetry", telemetry());
                    o.put("notifications", NotifyInbox.instance != null ? "on" : "off");
                    o.put("ime", KeelImeService.instance != null ? "on" : "off");
                    sendJson(out, 200, o); break;
                }
                case "/guard": case "/guard/arm": case "/guard/disarm":
                case "/guard/pause": case "/guard/resume":
                case "/guard/compose-close": {
                    // Touch guard (v0.9.7): Your agent may arm at session start
                    // and disarm while guarding. Pause/resume are the
                    // owner's physical pill button only; a paused guard
                    // cannot be changed over the network at all. Sole
                    // exception (v0.11.6): compose-close, a stop-class
                    // escape that clears a stuck owner-compose box
                    // without touching guard state.
                    TouchGuard tg = TouchGuard.get();
                    if (tg == null || HandsService.instance == null) {
                        sendJson(out, 409, err("hands not enabled: " + HandsService.state));
                        break;
                    }
                    JSONObject o;
                    switch (path) {
                        case "/guard/arm": o = tg.arm(false, q.get("packages")); break;
                        case "/guard/disarm": o = tg.disarm(false); break;
                        case "/guard/pause": o = tg.pause(false); break;
                        case "/guard/resume": o = tg.resume(false); break;
                        case "/guard/compose-close":
                            o = tg.closeComposeRemote(); break;
                        default: o = tg.stateJson(); break;
                    }
                    lastEvent = "guard " + path + " -> " + tg.stateName();
                    sendJson(out, o.optBoolean("ok") ? 200 : 403, o); break;
                }
                case "/notify": {
                    // Hands-off signal (v0.7.1): high-visibility notification
                    // + optional double-buzz so the owner never stares at an
                    // idle screen wondering if KEEL is still driving.
                    String title = q.getOrDefault("title", "Agent done - phone is yours");
                    String text = q.getOrDefault("text", "");
                    boolean vibrate = !"0".equals(q.getOrDefault("vibrate", "1"));
                    JSONObject o = signal(title, text, vibrate);
                    sendJson(out, 200, o); break;
                }
                case "/license": {
                    JSONObject o = License.json(ctx);
                    o.put("ok", true);
                    sendJson(out, 200, o); break;
                }
                case "/autonomy": {
                    // Read-only state. Turning ON is physical-toggle only;
                    // the network can never start autonomy.
                    sendJson(out, 200, Autonomy.stateJson(ctx)); break;
                }
                case "/elevated/stop": {
                    // Elevated kill switch: stop always allowed, start never.
                    Elevated.turnOff(ctx);
                    lastEvent = "elevated stopped via API";
                    sendJson(out, 200, Autonomy.stateJson(ctx)); break;
                }
                case "/autonomy/stop": {
                    // Kill switch over the network: stop is always allowed.
                    // v0.11.6: also clear any stuck owner-compose box,
                    // so the kill switch fully hands the screen back.
                    Autonomy.turnOff(ctx);
                    TouchGuard tgStop = TouchGuard.get();
                    if (tgStop != null && tgStop.isOwnerComposeOpen())
                        tgStop.closeComposeRemote();
                    lastEvent = "autonomy stopped via API";
                    sendJson(out, 200, Autonomy.stateJson(ctx)); break;
                }
                case "/roots": {
                    JSONArray arr = new JSONArray();
                    for (File r : roots()) arr.put(r.getAbsolutePath());
                    JSONObject o = new JSONObject(); o.put("ok", true); o.put("roots", arr);
                    sendJson(out, 200, o); break;
                }
                case "/list": {
                    File dir = resolve(q.get("path"));
                    if (!dir.isDirectory()) { sendJson(out, 404, err("not a directory")); break; }
                    JSONArray arr = new JSONArray();
                    File[] kids = dir.listFiles();
                    if (kids != null) for (File k : kids) arr.put(entry(k));
                    JSONObject o = new JSONObject();
                    o.put("ok", true); o.put("path", dir.getAbsolutePath()); o.put("entries", arr);
                    sendJson(out, 200, o); break;
                }
                case "/stat": {
                    File f = resolve(q.get("path"));
                    JSONObject o = entry(f); o.put("ok", true); o.put("exists", f.exists());
                    sendJson(out, f.exists() ? 200 : 404, o); break;
                }
                case "/hash": {
                    File f = resolve(q.get("path"));
                    if (!f.isFile()) { sendJson(out, 404, err("not a file")); break; }
                    JSONObject o = entry(f);
                    o.put("ok", true);
                    o.put("sha256", sha256(f));
                    sendJson(out, 200, o); break;
                }
                case "/read": {
                    File f = resolve(q.get("path"));
                    if (!f.isFile()) { sendJson(out, 404, err("not a file")); break; }
                    if (f.length() > MAX_READ) { sendJson(out, 413, err("file too large for read; cap 64MB")); break; }
                    byte[] headBytes = ("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n"
                            + "Content-Length: " + f.length() + "\r\n" + connHeader() + "\r\n")
                            .getBytes(StandardCharsets.US_ASCII);
                    out.write(headBytes);
                    long sentBytes = 0;
                    try (InputStream fis = new FileInputStream(f)) {
                        byte[] buf = new byte[65536]; int n;
                        while ((n = fis.read(buf)) > 0) {
                            out.write(buf, 0, n);
                            sentBytes += n;
                        }
                    }
                    out.flush();
                    // File changed size mid-read: framing no longer
                    // exact, so this socket must not be reused.
                    if (sentBytes != f.length()) tlForceClose.set(true);
                    break;
                }
                case "/write": {
                    if (!"POST".equals(method)) { sendJson(out, 405, err("POST only")); break; }
                    if (contentLength > MAX_WRITE) { sendJson(out, 413, err("too large; cap 256MB")); break; }
                    File f = resolve(q.get("path"));
                    File parent = f.getParentFile();
                    if (parent != null && !parent.exists()) parent.mkdirs();
                    long written = 0;
                    boolean append = "1".equals(q.get("append"));
                    try (OutputStream fos = new FileOutputStream(f, append)) {
                        byte[] buf = new byte[65536];
                        long remaining = contentLength;
                        while (remaining > 0) {
                            int n = bodyIn.read(buf, 0, (int) Math.min(buf.length, remaining));
                            if (n < 0) break;
                            fos.write(buf, 0, n); written += n; remaining -= n;
                        }
                    }
                    boolean scanned = maybeScan(f, "1".equals(q.get("scan")));
                    JSONObject o = new JSONObject();
                    o.put("ok", true); o.put("path", f.getAbsolutePath()); o.put("bytes", written);
                    o.put("sha256", sha256(f));
                    o.put("media_scanned", scanned);
                    sendJson(out, 200, o); break;
                }
                case "/mkdir": {
                    File f = resolve(q.get("path"));
                    boolean made = f.mkdirs();
                    JSONObject o = new JSONObject();
                    o.put("ok", f.isDirectory()); o.put("created", made); o.put("path", f.getAbsolutePath());
                    sendJson(out, 200, o); break;
                }
                case "/delete": {
                    if (!"POST".equals(method)) { sendJson(out, 405, err("POST only")); break; }
                    File f = resolve(q.get("path"));
                    if (f.isDirectory()) { sendJson(out, 400, err("refusing to delete directories")); break; }
                    boolean gone = f.delete();
                    JSONObject o = new JSONObject();
                    o.put("ok", gone); o.put("path", f.getAbsolutePath());
                    sendJson(out, gone ? 200 : 404, o); break;
                }
                case "/search": {
                    String needle = q.getOrDefault("q", "").toLowerCase(Locale.US);
                    int limit = 200;
                    try { limit = Math.min(1000, Integer.parseInt(q.getOrDefault("limit", "200"))); }
                    catch (NumberFormatException ignored) {}
                    JSONArray arr = new JSONArray();
                    List<File> starts = new ArrayList<>();
                    if (q.containsKey("path")) starts.add(resolve(q.get("path")));
                    else starts.addAll(roots());
                    for (File st : starts) search(st, needle, arr, limit, 0);
                    JSONObject o = new JSONObject();
                    o.put("ok", true); o.put("matches", arr); o.put("count", arr.length());
                    sendJson(out, 200, o); break;
                }
                case "/screen/info": {
                    JSONObject o = new JSONObject();
                    o.put("ok", true); o.put("active", ScreenCapture.active);
                    o.put("state", ScreenCapture.state);
                    o.put("width", ScreenCapture.width); o.put("height", ScreenCapture.height);
                    o.put("last_frame_ms", ScreenCapture.lastFrameMs);
                    o.put("consent_needed", ScreenCapture.consentNeeded);
                    o.put("stopped_reason", ScreenCapture.stoppedReason);
                    o.put("stage", ScreenCapture.stage);
                    o.put("last_error", ScreenCapture.lastError);
                    o.put("last_consent_result", ScreenCapture.lastConsentResult);
                    o.put("last_consent_ms", ScreenCapture.lastConsentMs);
                    o.put("last_start_ms", ScreenCapture.lastStartMs);
                    o.put("last_stop_ms", ScreenCapture.lastStopMs);
                    org.json.JSONArray diagArr = new org.json.JSONArray();
                    for (String line : ScreenCapture.diagLog()) diagArr.put(line);
                    o.put("diag_log", diagArr);
                    sendJson(out, 200, o); break;
                }
                case "/screen": {
                    int quality = 72;
                    try { quality = Integer.parseInt(q.getOrDefault("quality", "72")); }
                    catch (NumberFormatException ignored) {}
                    byte[] jpeg = ScreenCapture.frameJpeg(q.get("crop"), quality);
                    if (jpeg == null) {
                        sendJson(out, 409, err("screen share not enabled on phone: " + ScreenCapture.state));
                        break;
                    }
                    String headBytes = "HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\n"
                            + "Content-Length: " + jpeg.length + "\r\n" + connHeader() + "\r\n";
                    out.write(headBytes.getBytes(StandardCharsets.US_ASCII));
                    out.write(jpeg);
                    out.flush(); break;
                }
                case "/screen/stream": {
                    // MJPEG push stream (v0.9.5): one CONNECT tunnel, frames
                    // pushed at up to 30fps. Per-frame HTTP requests cap
                    // at ~1/s sequential / ~7/s parallel because every
                    // grab pays tunnel setup; a stream pays it once.
                    // Params: fps (1-30, default 15), quality (30-90,
                    // default 50), crop (x,y,w,h), seconds (1-300,
                    // default 60). Token auth already checked above.
                    int fps = 15, quality = 50, seconds = 60;
                    try { fps = Integer.parseInt(q.getOrDefault("fps", "15")); }
                    catch (NumberFormatException ignored) {}
                    try { quality = Integer.parseInt(q.getOrDefault("quality", "50")); }
                    catch (NumberFormatException ignored) {}
                    try { seconds = Integer.parseInt(q.getOrDefault("seconds", "60")); }
                    catch (NumberFormatException ignored) {}
                    fps = Math.max(1, Math.min(30, fps));
                    seconds = Math.max(1, Math.min(300, seconds));
                    if (!ScreenCapture.active) {
                        sendJson(out, 409, err("screen share not enabled on phone: " + ScreenCapture.state));
                        break;
                    }
                    tlForceClose.set(true); // stream owns the socket
                    String boundary = "keelframe";
                    String headBytes = "HTTP/1.1 200 OK\r\n"
                            + "Content-Type: multipart/x-mixed-replace; boundary=" + boundary + "\r\n"
                            + "Cache-Control: no-cache\r\nConnection: close\r\n\r\n";
                    out.write(headBytes.getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    long frameMs = Math.max(33, 1000 / fps);
                    long deadline = System.currentTimeMillis() + seconds * 1000L;
                    try {
                        while (System.currentTimeMillis() < deadline && ScreenCapture.active) {
                            long t0 = System.currentTimeMillis();
                            byte[] jpeg = ScreenCapture.frameJpeg(q.get("crop"), quality);
                            if (jpeg != null) {
                                String part = "--" + boundary + "\r\n"
                                        + "Content-Type: image/jpeg\r\n"
                                        + "Content-Length: " + jpeg.length + "\r\n"
                                        + "X-Frame-Ms: " + ScreenCapture.lastFrameMs + "\r\n\r\n";
                                out.write(part.getBytes(StandardCharsets.US_ASCII));
                                out.write(jpeg);
                                out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                                out.flush();
                            }
                            long spent = System.currentTimeMillis() - t0;
                            if (spent < frameMs) Thread.sleep(frameMs - spent);
                        }
                    } catch (Exception streamDone) {
                        // Client hung up or share stopped: stream ends.
                    }
                    break;
                }
                case "/telemetry": {
                    JSONObject o = telemetry(); o.put("ok", true);
                    sendJson(out, 200, o); break;
                }
                case "/scan": {
                    File f = resolve(q.get("path"));
                    boolean scanned = maybeScan(f, true);
                    JSONObject o = new JSONObject();
                    o.put("ok", scanned); o.put("path", f.getAbsolutePath());
                    if (!scanned) o.put("error", "not a scannable media file");
                    sendJson(out, scanned ? 200 : 400, o); break;
                }
                case "/launch": {
                    JSONObject gate = composeGate();
                    if (gate != null) { sendJson(out, 409, gate); break; }
                    JSONObject o = launch(q);
                    sendJson(out, o.optBoolean("ok") ? 200 : 400, o); break;
                }
                case "/owner-messages": {
                    // Owner texts to your agent (v0.11.5), typed from the
                    // pill keyboard. Read scope may poll; ack is
                    // hands/admin only (see scopeAllows).
                    long since = 0;
                    try { since = Long.parseLong(q.getOrDefault("since", "0")); }
                    catch (NumberFormatException ignored) {}
                    OwnerMessages om = TouchGuard.ownerMessages(ctx);
                    JSONArray arr = new JSONArray();
                    for (OwnerMessages.Msg m : om.listSince(since)) {
                        JSONObject mo = new JSONObject();
                        mo.put("id", m.id); mo.put("ts", m.ts);
                        mo.put("text", m.text);
                        arr.put(mo);
                    }
                    JSONObject o = new JSONObject();
                    o.put("ok", true); o.put("messages", arr);
                    o.put("pending", om.pending());
                    o.put("latest_id", om.latestId());
                    sendJson(out, 200, o); break;
                }
                case "/owner-messages/ack": {
                    if (!"POST".equals(method)) { sendJson(out, 405, err("POST only")); break; }
                    long ackId = 0;
                    try { ackId = Long.parseLong(q.getOrDefault("id", "0")); }
                    catch (NumberFormatException ignored) {}
                    OwnerMessages om = TouchGuard.ownerMessages(ctx);
                    int removed = om.ack(ackId);
                    JSONObject o = new JSONObject();
                    o.put("ok", true); o.put("acked", ackId);
                    o.put("removed", removed);
                    o.put("pending", om.pending());
                    sendJson(out, 200, o); break;
                }
                case "/wait": {
                    JSONObject o = waitFor(q);
                    sendJson(out, 200, o); break;
                }
                case "/consent/request": {
                    ConsentCard cc = ConsentCard.get();
                    if (cc == null || HandsService.instance == null) {
                        sendJson(out, 409, err("hands not enabled: " + HandsService.state));
                        break;
                    }
                    long tmo = 120000;
                    try { tmo = Long.parseLong(q.getOrDefault("timeout_ms", "120000")); }
                    catch (NumberFormatException ignored) {}
                    JSONObject o = cc.request(q.getOrDefault("title", "action"),
                            q.getOrDefault("detail", ""), tmo);
                    sendJson(out, o.optBoolean("ok") ? 200 : 409, o); break;
                }
                case "/consent": {
                    ConsentCard cc = ConsentCard.get();
                    if (cc == null) { sendJson(out, 409, err("hands not enabled")); break; }
                    sendJson(out, 200, cc.stateJson()); break;
                }
                case "/notifications": {
                    int limit = 50;
                    try { limit = Math.max(1, Math.min(100,
                            Integer.parseInt(q.getOrDefault("limit", "50")))); }
                    catch (NumberFormatException ignored) {}
                    sendJson(out, 200, NotifyInbox.listJson(q.get("package"), limit));
                    break;
                }
                case "/notifications/clear": {
                    NotifyInbox.clear();
                    JSONObject o = new JSONObject(); o.put("ok", true);
                    sendJson(out, 200, o); break;
                }
                case "/inbox": {
                    File dir = new File(ctx.getFilesDir(), "inbox");
                    JSONArray arr = new JSONArray();
                    File[] kids = dir.listFiles();
                    if (kids != null) {
                        java.util.Arrays.sort(kids,
                                (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                        for (File k : kids) arr.put(entry(k));
                    }
                    JSONObject o = new JSONObject();
                    o.put("ok", true); o.put("path", dir.getAbsolutePath());
                    o.put("entries", arr); o.put("count", arr.length());
                    sendJson(out, 200, o); break;
                }
                case "/screen/a11y": {
                    HandsService h = HandsService.instance;
                    if (h == null) {
                        sendJson(out, 409, err("hands not enabled: " + HandsService.state));
                        break;
                    }
                    int quality = 72;
                    try { quality = Integer.parseInt(q.getOrDefault("quality", "72")); }
                    catch (NumberFormatException ignored) {}
                    byte[] jpeg = h.screenshotJpeg(quality);
                    if (jpeg == null) {
                        sendJson(out, 409, err("a11y screenshot failed: "
                                + HandsService.lastShotError));
                        break;
                    }
                    String headBytes = "HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\n"
                            + "Content-Length: " + jpeg.length + "\r\n" + connHeader() + "\r\n";
                    out.write(headBytes.getBytes(StandardCharsets.US_ASCII));
                    out.write(jpeg);
                    out.flush(); break;
                }
                case "/keyevent": {
                    JSONObject gate = composeGate();
                    if (gate != null) { sendJson(out, 409, gate); break; }
                    TouchGuard tg = TouchGuard.get();
                    if (tg != null && tg.isPaused()) {
                        JSONObject o = new JSONObject();
                        o.put("ok", false); o.put("stage", "paused");
                        o.put("error", "touch guard paused by owner");
                        sendJson(out, 409, o); break;
                    }
                    int code = KeelImeService.keyCodeFor(q.getOrDefault("key", ""));
                    KeelImeService ime = KeelImeService.instance;
                    JSONObject o = new JSONObject();
                    if (code < 0) {
                        o.put("ok", false); o.put("stage", "parse");
                        o.put("error", "unknown key: " + q.get("key"));
                    } else if (ime == null) {
                        o.put("ok", false); o.put("stage", "ime");
                        o.put("error", "KEEL Bridge keyboard not selected on phone");
                        o.put("detail", "owner: Settings > Keyboard > select KEEL Bridge keys, focus a field");
                    } else {
                        o.put("ok", ime.sendKey(code));
                        o.put("keycode", code);
                    }
                    sendJson(out, 200, o); break;
                }
                case "/watch-region": {
                    JSONObject o = watchRegion(q);
                    sendJson(out, 200, o); break;
                }
                case "/events": {
                    int seconds = 30;
                    try { seconds = Math.max(1, Math.min(300,
                            Integer.parseInt(q.getOrDefault("seconds", "30")))); }
                    catch (NumberFormatException ignored) {}
                    long after = BridgeEvents.currentSeq();
                    try { after = Long.parseLong(q.getOrDefault("after",
                            String.valueOf(after))); }
                    catch (NumberFormatException ignored) {}
                    tlForceClose.set(true); // event stream owns the socket
                    String headBytes = "HTTP/1.1 200 OK\r\n"
                            + "Content-Type: application/x-ndjson\r\n"
                            + "Connection: close\r\n\r\n";
                    out.write(headBytes.getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    long deadline = System.currentTimeMillis() + seconds * 1000L;
                    try {
                        while (System.currentTimeMillis() < deadline) {
                            for (JSONObject e : BridgeEvents.since(after)) {
                                out.write((e.toString() + "\n")
                                        .getBytes(StandardCharsets.UTF_8));
                                after = e.optLong("seq");
                            }
                            out.flush();
                            Thread.sleep(250);
                        }
                    } catch (Exception streamDone) { /* client hung up */ }
                    break;
                }
                case "/diag": {
                    JSONObject o = new JSONObject();
                    o.put("ok", true); o.put("version", "1.1.0-beta.5");
                    o.put("last_event", lastEvent);
                    o.put("telemetry", telemetry());
                    o.put("autonomy", Autonomy.stateJson(ctx));
                    TouchGuard tg = TouchGuard.get();
                    o.put("guard", tg == null ? "off" : tg.stateJson());
                    o.put("screen_state", ScreenCapture.state);
                    o.put("screen_stage", ScreenCapture.stage);
                    o.put("screen_error", ScreenCapture.lastError);
                    o.put("hands", HandsService.state);
                    o.put("audit_tail", BridgeEvents.auditTail(50));
                    sendJson(out, 200, o); break;
                }
                case "/sensors": {
                    Sensors sensors = Sensors.start(ctx);
                    JSONObject o = sensors.snapshot(); o.put("ok", true);
                    sendJson(out, 200, o); break;
                }
                case "/apps": sendJson(out, 200, BridgeExtras.apps(ctx)); break;
                case "/usage": sendJson(out, 200, BridgeExtras.usage(ctx)); break;
                case "/wifi": sendJson(out, 200, BridgeExtras.wifi(ctx)); break;
                case "/clipboard": {
                    if (q.containsKey("set"))
                        sendJson(out, 200, BridgeExtras.clipboardSet(ctx, q.get("set")));
                    else sendJson(out, 200, BridgeExtras.clipboardGet(ctx));
                    break;
                }
                case "/pixel":
                    sendJson(out, 200, BridgeExtras.pixel(HandsService.instance,
                            dbl(q, "x"), dbl(q, "y"))); break;
                case "/qr":
                    sendJson(out, 200, BridgeExtras.qrDecode(HandsService.instance));
                    break;
                case "/template": {
                    double threshold = 0.7;
                    try { threshold = Double.parseDouble(
                            q.getOrDefault("threshold", "0.7")); }
                    catch (NumberFormatException ignored) {}
                    sendJson(out, 200, BridgeExtras.templateMatch(
                            HandsService.instance, resolve(q.get("path")), threshold));
                    break;
                }
                case "/audio/record": {
                    int secs = 5;
                    try { secs = Integer.parseInt(q.getOrDefault("seconds", "5")); }
                    catch (NumberFormatException ignored) {}
                    sendJson(out, 200, BridgeExtras.recordAudio(ctx, secs));
                    break;
                }
                case "/tts":
                    sendJson(out, 200, BridgeExtras.speak(ctx,
                            q.getOrDefault("text", ""))); break;
                case "/volume": {
                    int pct = -1;
                    try { pct = Integer.parseInt(q.getOrDefault("pct", "-1")); }
                    catch (NumberFormatException ignored) {}
                    sendJson(out, 200, BridgeExtras.volume(ctx, pct)); break;
                }
                case "/camera/photo":
                    sendJson(out, 200, BridgeExtras.cameraPhoto(ctx)); break;
                case "/device":
                    sendJson(out, 200, BridgeExtras.device(ctx, q)); break;
                case "/node": {
                    JSONObject gate = composeGate();
                    if (gate != null) { sendJson(out, 409, gate); break; }
                    HandsService h = HandsService.instance;
                    if (h == null) {
                        sendJson(out, 409, err("hands not enabled")); break;
                    }
                    String r = h.nodeAction(q.getOrDefault("action", ""),
                            q.getOrDefault("text", ""));
                    JSONObject o = new JSONObject();
                    o.put("ok", r.startsWith("ok")); o.put("result", r);
                    sendJson(out, 200, o); break;
                }
                case "/macro/record/start":
                    sendJson(out, 200, Macro.start(q.getOrDefault("name", "macro")));
                    break;
                case "/macro/record/stop":
                    sendJson(out, 200, Macro.stop(ctx)); break;
                case "/macro/list":
                    sendJson(out, 200, Macro.list(ctx)); break;
                case "/macro/replay": {
                    JSONObject gate = composeGate();
                    if (gate != null) { sendJson(out, 409, gate); break; }
                    sendJson(out, 200, Macro.replay(ctx,
                            q.getOrDefault("name", "macro"))); break;
                }
                case "/files/manifest":
                    sendJson(out, 200, BridgeExtras.manifest(resolve(q.get("path"))));
                    break;
                case "/files/move": case "/files/copy": {
                    File src = resolve(q.get("from"));
                    File dst = resolve(q.get("to"));
                    boolean ok = BridgeExtras.moveCopy(src, dst,
                            "/files/copy".equals(path));
                    JSONObject o = new JSONObject();
                    o.put("ok", ok); o.put("from", src.getAbsolutePath());
                    o.put("to", dst.getAbsolutePath());
                    sendJson(out, ok ? 200 : 500, o); break;
                }
                case "/files/zip":
                    sendJson(out, 200, BridgeExtras.zip(
                            resolve(q.get("from")), resolve(q.get("to")))); break;
                case "/files/unzip":
                    sendJson(out, 200, BridgeExtras.unzip(
                            resolve(q.get("from")), resolve(q.get("to")))); break;
                case "/files/trash": {
                    File src = resolve(q.get("path"));
                    File trashDir = new File(ctx.getFilesDir(), "trash");
                    if (!trashDir.exists()) trashDir.mkdirs();
                    File dst = new File(trashDir,
                            System.currentTimeMillis() + "-" + src.getName());
                    boolean ok = BridgeExtras.moveCopy(src, dst, false);
                    JSONObject o = new JSONObject();
                    o.put("ok", ok); o.put("trashed_to", dst.getAbsolutePath());
                    o.put("note", "trash, not delete: recoverable from app files");
                    sendJson(out, ok ? 200 : 500, o); break;
                }
                case "/apk/install": {
                    // Consent-gated: card first, owner approves, then
                    // the system installer still asks its own question.
                    ConsentCard cc = ConsentCard.get();
                    if (cc == null) {
                        sendJson(out, 409, err("hands not enabled")); break;
                    }
                    File apk = resolve(q.get("path"));
                    JSONObject creq = cc.request("Install APK",
                            apk.getName() + " (" + apk.length() + " bytes)", 120000);
                    if (!creq.optBoolean("ok")) { sendJson(out, 409, creq); break; }
                    long deadline = System.currentTimeMillis() + 125000;
                    String verdict = "pending";
                    while (System.currentTimeMillis() < deadline) {
                        verdict = cc.stateJson().optString("status");
                        if (!"pending".equals(verdict)) break;
                        Thread.sleep(500);
                    }
                    if (!"approved".equals(verdict)) {
                        JSONObject o = new JSONObject();
                        o.put("ok", false); o.put("stage", "consent");
                        o.put("error", "install " + verdict);
                        sendJson(out, 403, o); break;
                    }
                    sendJson(out, 200, BridgeExtras.installApk(ctx, apk));
                    break;
                }
                case "/apk/settings": {
                    Intent i = new Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + q.getOrDefault("package", "")));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(i);
                    JSONObject o = new JSONObject(); o.put("ok", true);
                    sendJson(out, 200, o); break;
                }
                case "/update/download":
                    sendJson(out, 200, BridgeExtras.downloadUpdate(ctx,
                            q.getOrDefault("url", ""))); break;
                case "/update/install": {
                    File apk = new File(new File(ctx.getFilesDir(), "update"),
                            "update.apk");
                    sendJson(out, 200, BridgeExtras.installApk(ctx, apk)); break;
                }
                case "/update/rollback": {
                    File apk = new File(new File(ctx.getFilesDir(), "update"),
                            "rollback.apk");
                    JSONObject o = BridgeExtras.installApk(ctx, apk);
                    o.put("note", "Android may refuse downgrade; uninstall-first "
                            + "is the fallback, owner taps either way");
                    sendJson(out, 200, o); break;
                }
                case "/tokens": {
                    JSONObject o = new JSONObject();
                    o.put("ok", true);
                    if (q.containsKey("rotate")) {
                        String sc = q.get("rotate");
                        if ("read".equals(sc) || "hands".equals(sc)) {
                            BridgeService.rotateScopedToken(ctx, sc);
                            o.put("rotated", sc);
                            o.put("note", "new token shown in app; old one dead");
                        } else {
                            o.put("ok", false);
                            o.put("error", "rotate read|hands (admin rotates in app)");
                        }
                    } else {
                        o.put("scopes", "admin(full) hands read; values in app only");
                    }
                    sendJson(out, 200, o); break;
                }
                case "/geofence": {
                    android.content.SharedPreferences p = ctx
                            .getSharedPreferences("keelbridge", Context.MODE_PRIVATE);
                    JSONObject o = new JSONObject();
                    o.put("ok", true);
                    o.put("enabled", p.getBoolean("geofence_on", false));
                    o.put("radius_m", p.getFloat("home_radius_m", 200));
                    o.put("inside", Autonomy.geofenceOk(ctx));
                    sendJson(out, 200, o); break;
                }
                case "/geofence/set": {
                    android.content.SharedPreferences.Editor ed = ctx
                            .getSharedPreferences("keelbridge", Context.MODE_PRIVATE)
                            .edit();
                    if (q.containsKey("lat"))
                        ed.putFloat("home_lat", Float.parseFloat(q.get("lat")));
                    if (q.containsKey("lon"))
                        ed.putFloat("home_lon", Float.parseFloat(q.get("lon")));
                    if (q.containsKey("radius"))
                        ed.putFloat("home_radius_m", Float.parseFloat(q.get("radius")));
                    if (q.containsKey("enabled"))
                        ed.putBoolean("geofence_on", "1".equals(q.get("enabled")));
                    ed.apply();
                    JSONObject o = new JSONObject(); o.put("ok", true);
                    sendJson(out, 200, o); break;
                }
                case "/boot": {
                    JSONObject o = new JSONObject();
                    o.put("ok", true);
                    o.put("boot_start", BootReceiver.enabled(ctx));
                    o.put("note", "toggle is physical, in the app");
                    sendJson(out, 200, o); break;
                }
                case "/hands/info": {
                    JSONObject o = new JSONObject();
                    o.put("ok", true); o.put("active", HandsService.instance != null);
                    o.put("state", HandsService.state);
                    TouchGuard tg = TouchGuard.get();
                    o.put("guard", tg == null ? "off" : tg.stateName());
                    sendJson(out, 200, o); break;
                }
                case "/tap": case "/longpress": case "/swipe": case "/stroke": case "/drag": case "/multi":
                case "/pinch": case "/rotate":
                case "/twin/start": case "/twin/set": case "/twin/stop": case "/twin/info":
                case "/key": case "/click": case "/type": case "/ui": {
                    HandsService h = HandsService.instance;
                    if (h == null) {
                        sendJson(out, 409, err("hands not enabled: " + HandsService.state));
                        break;
                    }
                    TouchGuard tg = TouchGuard.get();
                    boolean readOnly = "/ui".equals(path) || "/twin/info".equals(path)
                            || "/twin/stop".equals(path);
                    if (tg != null && tg.isPaused() && !readOnly) {
                        JSONObject o = new JSONObject();
                        o.put("ok", false); o.put("stage", "paused");
                        o.put("error", "touch guard paused by owner");
                        o.put("detail", "owner tapped Pause and has the screen; "
                                + "resume is physical-tap only, wait for Start");
                        lastEvent = "refused " + path + " (guard paused)";
                        sendJson(out, 409, o);
                        break;
                    }
                    if (!readOnly) {
                        JSONObject gate = composeGate();
                        if (gate != null) {
                            lastEvent = "refused " + path + " (owner compose open)";
                            sendJson(out, 409, gate);
                            break;
                        }
                    }
                    JSONObject o = new JSONObject();
                    boolean responded = false;
                    switch (path) {
                        case "/tap": {
                            long tapMs = 60;
                            try { tapMs = Long.parseLong(q.getOrDefault("ms", "60")); }
                            catch (NumberFormatException ignored) {}
                            o.put("ok", h.tap(dbl(q, "nx"), dbl(q, "ny"), tapMs)); break;
                        }
                        case "/longpress":
                            o.put("ok", h.longPress(dbl(q, "nx"), dbl(q, "ny"))); break;
                        case "/swipe": {
                            long dur = 300;
                            try { dur = Long.parseLong(q.getOrDefault("ms", "300")); }
                            catch (NumberFormatException ignored) {}
                            o.put("ok", h.swipe(dbl(q, "nx1"), dbl(q, "ny1"),
                                    dbl(q, "nx2"), dbl(q, "ny2"), dur));
                            break;
                        }
                        case "/stroke": {
                            long dur = 800;
                            try { dur = Long.parseLong(q.getOrDefault("ms", "800")); }
                            catch (NumberFormatException ignored) {}
                            o.put("ok", h.stroke(q.getOrDefault("points", ""), dur));
                            break;
                        }
                        case "/drag": {
                            // Aliases accepted (field report): x1/nx1,
                            // hold/hold_ms, settle/settle_ms, ms/duration/
                            // move_ms, or points="x1,y1;x2,y2".
                            Double[] c = dragCoords(q);
                            if (c == null) {
                                o.put("ok", false); o.put("stage", "parse");
                                o.put("error", "missing drag coordinates");
                                o.put("detail", "need nx1,ny1,nx2,ny2 (aliases x1,y1,x2,y2 or points=x1,y1;x2,y2); got keys " + q.keySet());
                                break;
                            }
                            long moveMs = lngAlias(q, 1100, "ms", "duration", "move_ms", "moveMs");
                            long holdMs = lngAlias(q, 250, "hold", "hold_ms", "holdMs");
                            long settleMs = lngAlias(q, 180, "settle", "settle_ms", "settleMs");
                            JSONObject r = h.drag(c[0], c[1], c[2], c[3], moveMs, holdMs, settleMs);
                            java.util.Iterator<String> keys = r.keys();
                            while (keys.hasNext()) { String k = keys.next(); o.put(k, r.get(k)); }
                            break;
                        }
                        case "/multi": {
                            long dur = 800;
                            try { dur = Long.parseLong(q.getOrDefault("ms", "800")); }
                            catch (NumberFormatException ignored) {}
                            o.put("ok", h.multiStroke(q.getOrDefault("strokes", ""), dur));
                            break;
                        }
                        case "/pinch": {
                            long dur = 600;
                            try { dur = Long.parseLong(q.getOrDefault("ms", "600")); }
                            catch (NumberFormatException ignored) {}
                            o.put("ok", h.pinch(dbl(q, "cx"), dbl(q, "cy"),
                                    dbl(q, "dist0"), dbl(q, "dist1"),
                                    dbl(q, "angle"), dur));
                            break;
                        }
                        case "/rotate": {
                            long dur = 800;
                            try { dur = Long.parseLong(q.getOrDefault("ms", "800")); }
                            catch (NumberFormatException ignored) {}
                            o.put("ok", h.rotate(dbl(q, "cx"), dbl(q, "cy"),
                                    dbl(q, "radius"), dbl(q, "degrees"), dur));
                            break;
                        }
                        case "/key":
                            o.put("ok", h.key(q.getOrDefault("action", ""))); break;
                        case "/click": {
                            String r = h.clickByText(q.getOrDefault("text", ""));
                            o.put("ok", r.startsWith("clicked") || r.startsWith("tapped"));
                            o.put("result", r); break;
                        }
                        case "/type": {
                            String r = h.type(q.getOrDefault("text", ""), q.getOrDefault("mode", "replace"));
                            o.put("ok", r.startsWith("typed"));
                            o.put("result", r); break;
                        }
                        case "/twin/start": {
                            // Dynamic drag session params (v0.9.6):
                            // max_ms, deadman_ms, scale_x, scale_y optional.
                            long maxMs = 60000, deadmanMs = 3000;
                            double scaleX = 0.07, scaleY = 0.15;
                            try { maxMs = Long.parseLong(q.getOrDefault("max_ms", "60000")); } catch (NumberFormatException ignored) {}
                            try { deadmanMs = Long.parseLong(q.getOrDefault("deadman_ms", "3000")); } catch (NumberFormatException ignored) {}
                            if (q.containsKey("scale_x")) scaleX = dbl(q, "scale_x");
                            if (q.containsKey("scale_y")) scaleY = dbl(q, "scale_y");
                            o.put("ok", h.twinStart(dbl(q, "lx"), dbl(q, "ly"),
                                    dbl(q, "rx"), dbl(q, "ry"),
                                    maxMs, deadmanMs, scaleX, scaleY));
                            o.put("result", h.twinInfo()); break;
                        }
                        case "/twin/set": {
                            boolean okSet = h.twinSet(dbl(q, "ldx"), dbl(q, "ldy"),
                                    dbl(q, "rdx"), dbl(q, "rdy"));
                            if ("1".equals(q.get("frame"))) {
                                // Pilot step: set thumbs AND return the next
                                // frame in one roundtrip.
                                int quality = 55;
                                try { quality = Integer.parseInt(q.getOrDefault("quality", "55")); }
                                catch (NumberFormatException ignored) {}
                                byte[] jpeg = ScreenCapture.frameJpeg(q.get("crop"), quality);
                                if (jpeg != null) {
                                    JSONObject ref = okSet ? null : h.consumeRefusal();
                                    String headBytes = "HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\n"
                                            + "Content-Length: " + jpeg.length
                                            + "\r\nX-Twin-Ok: " + okSet
                                            + (ref == null ? ""
                                                    : "\r\nX-Refusal-Stage: "
                                                            + ref.optString("stage", ""))
                                            + "\r\n" + connHeader() + "\r\n";
                                    out.write(headBytes.getBytes(StandardCharsets.US_ASCII));
                                    out.write(jpeg);
                                    out.flush();
                                    responded = true;
                                    break;
                                }
                            }
                            o.put("ok", okSet);
                            o.put("result", h.twinInfo()); break;
                        }
                        case "/twin/stop":
                            o.put("ok", h.twinStop());
                            o.put("result", h.twinInfo()); break;
                        case "/twin/info":
                            o.put("ok", true);
                            o.put("result", h.twinInfo()); break;
                        case "/ui":
                            o = h.uiTree(); break;
                    }
                    if (!responded) {
                        // Merge structured refusal detail (pill_zone /
                        // owner_compose_open) into boolean-method
                        // results; string results carry a stage prefix.
                        if (!readOnly && !o.optBoolean("ok")) {
                            JSONObject ref = h.consumeRefusal();
                            if (ref != null) {
                                java.util.Iterator<String> keys = ref.keys();
                                while (keys.hasNext()) {
                                    String k = keys.next();
                                    if (!"ok".equals(k)) o.put(k, ref.get(k));
                                }
                            }
                            String res = o.optString("result", "");
                            if (res.startsWith("pill_zone:"))
                                o.put("stage", "pill_zone");
                            else if (res.startsWith("owner_compose_open:"))
                                o.put("stage", "owner_compose_open");
                        } else if (!readOnly) {
                            h.consumeRefusal(); // clear any stale refusal
                        }
                        sendJson(out, 200, o);
                    }
                    break;
                }
                default:
                    sendJson(out, 404, err("unknown verb: " + path));
            }
            V11.recordAllowed(ctx, path, q, headers, 200, v11t0);
            out.flush();
            if (!wantKeepAlive || Boolean.TRUE.equals(tlForceClose.get()))
                break;
            // Any unread request body must be drained exactly, or the
            // next request would parse from the wrong offset: close.
            if (!drainBody(bodyIn, contentLength)) break;
            } // requests loop
        } catch (Throwable e) {
            lastEvent = "error: " + e;
            BridgeEvents.audit("handler-error", String.valueOf(e));
            try {
                tlKeepAlive.set(false);
                tlForceClose.set(true);
                OutputStream out = s.getOutputStream();
                sendJson(out, 500, err(String.valueOf(e.getMessage())));
            } catch (Exception ignored) {}
        } finally {
            tlKeepAlive.remove();
            tlForceClose.remove();
        }
    }

    /** Connection response header for this request. */
    private String connHeader() {
        if (Boolean.TRUE.equals(tlKeepAlive.get())
                && !Boolean.TRUE.equals(tlForceClose.get())) {
            return "Connection: keep-alive\r\n"
                    + "Keep-Alive: timeout=" + (KEEPALIVE_IDLE_MS / 1000)
                    + ", max=" + MAX_REQUESTS_PER_CONN + "\r\n";
        }
        return "Connection: close\r\n";
    }

    /** Discard exactly the unread remainder of the request body.
     *  Returns false when framing cannot be trusted (over-read,
     *  huge rejected body, EOF/timeout mid-drain): caller closes. */
    private boolean drainBody(CountingInputStream bodyIn, long contentLength) {
        long remaining = contentLength - bodyIn.count;
        if (remaining < 0) return false;
        if (remaining == 0) return true;
        if (remaining > MAX_DRAIN) return false;
        try {
            byte[] buf = new byte[65536];
            while (remaining > 0) {
                int n = bodyIn.read(buf, 0,
                        (int) Math.min(buf.length, remaining));
                if (n < 0) return false;
                remaining -= n;
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Counts bytes the handler actually consumed from the body. */
    private static class CountingInputStream extends InputStream {
        private final InputStream delegate;
        long count = 0;
        CountingInputStream(InputStream delegate) { this.delegate = delegate; }
        @Override public int read() throws IOException {
            int b = delegate.read();
            if (b >= 0) count++;
            return b;
        }
        @Override public int read(byte[] b, int off, int len)
                throws IOException {
            int n = delegate.read(b, off, len);
            if (n > 0) count += n;
            return n;
        }
    }

    /* Scoped tokens (v0.11.0): admin=full token, hands=drive+read,
     * read=observe only. Request signing: HMAC-SHA256(token,
     * ts.nonce.method.path), 5m window, nonce replay cache. Signing
     * is verified when headers present; owner can require it. */
    private final java.util.Set<String> seenNonces =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    private String scopeFor(String presented) {
        if (constantTimeEquals(presented, token)) return "admin";
        if (constantTimeEquals(presented, BridgeService.scopedToken(ctx, "hands")))
            return "hands";
        if (constantTimeEquals(presented, BridgeService.scopedToken(ctx, "read")))
            return "read";
        return null;
    }

    private boolean scopeAllows(String scope, String path) {
        if ("admin".equals(scope)) return true;
        boolean readVerb = path.equals("/ping") || path.equals("/roots")
                || path.equals("/list") || path.equals("/stat") || path.equals("/hash")
                || path.equals("/read") || path.equals("/search")
                || path.startsWith("/screen") || path.equals("/ui")
                || path.equals("/telemetry") || path.equals("/notifications")
                || path.equals("/inbox") || path.equals("/guard")
                || path.equals("/consent") || path.equals("/events")
                || path.equals("/diag") || path.equals("/sensors")
                || path.equals("/apps") || path.equals("/usage")
                || path.equals("/wifi") || path.equals("/clipboard")
                || path.equals("/pixel") || path.equals("/qr")
                || path.equals("/hands/info") || path.equals("/autonomy") || path.equals("/license")
                || path.equals("/macro/list") || path.equals("/files/manifest")
                || path.equals("/geofence") || path.equals("/boot")
                || path.equals("/twin/info")
                // Owner messages: poll is read; ack is hands/admin
                // only, so exact-match here, never startsWith.
                || path.equals("/owner-messages");
        if ("read".equals(scope)) return readVerb;
        // hands scope: everything except admin file/install/update ops
        boolean adminVerb = path.equals("/write") || path.equals("/delete")
                || path.equals("/mkdir") || path.startsWith("/files/")
                || path.startsWith("/apk/install") || path.startsWith("/update")
                || path.equals("/tokens") || path.equals("/geofence/set")
                || path.equals("/notifications/clear");
        return !adminVerb;
    }

    private String verifySignature(Map<String, String> headers, String presented,
                                   String method, String path) {
        String sig = headers.get("x-bridge-sig");
        boolean required = ctx.getSharedPreferences("keelbridge", Context.MODE_PRIVATE)
                .getBoolean("require_signing", false);
        if (sig == null) return required ? "request signing required" : null;
        String ts = headers.getOrDefault("x-bridge-ts", "");
        String nonce = headers.getOrDefault("x-bridge-nonce", "");
        long tsMs;
        try { tsMs = Long.parseLong(ts); }
        catch (NumberFormatException e) { return "bad signature timestamp"; }
        if (Math.abs(System.currentTimeMillis() - tsMs) > 300000)
            return "signature timestamp outside 5m window";
        if (!seenNonces.add(nonce)) return "nonce replay";
        if (seenNonces.size() > 5000) seenNonces.clear();
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(
                    presented.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] raw = mac.doFinal((ts + "." + nonce + "." + method + "." + path)
                    .getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : raw) sb.append(String.format(Locale.US, "%02x", b));
            return constantTimeEquals(sig, sb.toString()) ? null : "bad signature";
        } catch (Exception e) { return "signature check failed"; }
    }

    private JSONObject telemetry() throws Exception {
        JSONObject o = new JSONObject();
        Intent batt = ctx.registerReceiver(null,
                new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (batt != null) {
            int level = batt.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = batt.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            o.put("battery_pct", scale > 0 ? level * 100 / scale : -1);
            int status = batt.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            o.put("charging", status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL);
        }
        StatFs fs = new StatFs(Environment.getExternalStorageDirectory().getPath());
        o.put("storage_free_mb", fs.getAvailableBytes() / (1024 * 1024));
        o.put("storage_total_mb", fs.getTotalBytes() / (1024 * 1024));
        PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
        o.put("screen_on", pm != null && pm.isInteractive());
        if (pm != null && Build.VERSION.SDK_INT >= 29)
            o.put("thermal_status", pm.getCurrentThermalStatus());
        KeyguardManager km = (KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
        o.put("locked", km != null && km.isKeyguardLocked());
        o.put("foreground", HandsService.foregroundPackage);
        o.put("last_event_ms", HandsService.lastEventMs);
        return o;
    }

    private boolean maybeScan(File f, boolean force) {
        String n = f.getName().toLowerCase(Locale.US);
        boolean media = n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png")
                || n.endsWith(".webp") || n.endsWith(".gif") || n.endsWith(".mp4")
                || n.endsWith(".mov") || n.endsWith(".mp3") || n.endsWith(".wav")
                || n.endsWith(".m4a") || n.endsWith(".ogg");
        if (!f.isFile() || (!media && !force)) return false;
        MediaScannerConnection.scanFile(ctx, new String[]{f.getAbsolutePath()},
                null, null);
        return true;
    }

    private JSONObject launch(Map<String, String> q) throws Exception {
        JSONObject o = new JSONObject();
        String pkg = q.get("package");
        String url = q.get("url");
        Intent intent = null;
        if (url != null && !url.isEmpty()) {
            intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            if (pkg != null && !pkg.isEmpty()) intent.setPackage(pkg);
        } else if (pkg != null && !pkg.isEmpty()) {
            intent = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
            if (intent == null) {
                o.put("ok", false); o.put("stage", "launch");
                o.put("error", "no launch intent for package: " + pkg);
                return o;
            }
        } else {
            o.put("ok", false); o.put("stage", "parse");
            o.put("error", "need package= or url=");
            return o;
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(intent);
        o.put("ok", true);
        o.put("launched", url != null ? url : pkg);
        return o;
    }

    /** Server-side wait: text in UI tree, foreground package, or UI
     *  idle (no accessibility event for idle_ms). Polls locally so the
     *  client pays one roundtrip instead of dozens. */
    private JSONObject waitFor(Map<String, String> q) throws Exception {
        long timeout = 10000;
        try { timeout = Math.max(100, Math.min(120000,
                Long.parseLong(q.getOrDefault("timeout_ms", "10000")))); }
        catch (NumberFormatException ignored) {}
        String text = q.get("text");
        String pkg = q.get("package");
        long idleMs = 0;
        try { idleMs = Long.parseLong(q.getOrDefault("idle_ms", "0")); }
        catch (NumberFormatException ignored) {}
        long start = System.currentTimeMillis();
        boolean matched = false;
        while (System.currentTimeMillis() - start < timeout) {
            matched = true;
            if (pkg != null && !pkg.equals(HandsService.foregroundPackage)) matched = false;
            if (idleMs > 0 && System.currentTimeMillis() - HandsService.lastEventMs < idleMs)
                matched = false;
            if (text != null) {
                HandsService h = HandsService.instance;
                if (h == null) matched = false;
                else {
                    JSONObject tree = h.uiTree();
                    matched = tree.toString().toLowerCase(Locale.US)
                            .contains(text.toLowerCase(Locale.US));
                }
            }
            if (matched) break;
            Thread.sleep(200);
        }
        JSONObject o = new JSONObject();
        o.put("ok", matched);
        o.put("waited_ms", System.currentTimeMillis() - start);
        o.put("foreground", HandsService.foregroundPackage);
        if (!matched) { o.put("stage", "wait"); o.put("error", "condition not met in " + timeout + "ms"); }
        return o;
    }

    /** Region watch: baseline hash of a normalized screen region via
     *  accessibility screenshot, poll until it changes (pilot reflex). */
    private JSONObject watchRegion(Map<String, String> q) throws Exception {
        JSONObject o = new JSONObject();
        HandsService h = HandsService.instance;
        if (h == null) {
            o.put("ok", false); o.put("stage", "hands");
            o.put("error", "hands not enabled: " + HandsService.state);
            return o;
        }
        double x = dbl(q, "x"), y = dbl(q, "y"), w = dbl(q, "w"), hh = dbl(q, "h");
        long timeout = 10000;
        try { timeout = Math.max(200, Math.min(120000,
                Long.parseLong(q.getOrDefault("timeout_ms", "10000")))); }
        catch (NumberFormatException ignored) {}
        Bitmap first = h.screenshotBitmap();
        if (first == null) {
            o.put("ok", false); o.put("stage", "screenshot");
            o.put("error", HandsService.lastShotError);
            return o;
        }
        long base = regionHash(first, x, y, w, hh);
        long start = System.currentTimeMillis();
        boolean changed = false;
        while (System.currentTimeMillis() - start < timeout) {
            Thread.sleep(200);
            Bitmap bmp = h.screenshotBitmap();
            if (bmp != null && regionHash(bmp, x, y, w, hh) != base) {
                changed = true; break;
            }
        }
        o.put("ok", changed);
        o.put("changed", changed);
        o.put("waited_ms", System.currentTimeMillis() - start);
        if (!changed) { o.put("stage", "watch"); o.put("error", "region unchanged in " + timeout + "ms"); }
        return o;
    }

    private long regionHash(Bitmap bmp, double x, double y, double w, double h) {
        int bx = Math.max(0, (int) (x * bmp.getWidth()));
        int by = Math.max(0, (int) (y * bmp.getHeight()));
        int bw = Math.max(1, Math.min(bmp.getWidth() - bx, (int) (w * bmp.getWidth())));
        int bh = Math.max(1, Math.min(bmp.getHeight() - by, (int) (h * bmp.getHeight())));
        long hash = 1125899906842597L;
        int stepX = Math.max(1, bw / 32), stepY = Math.max(1, bh / 32);
        for (int py = by; py < by + bh; py += stepY)
            for (int px = bx; px < bx + bw; px += stepX)
                hash = hash * 31 + bmp.getPixel(px, py);
        return hash;
    }

    private boolean notifyPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            return ctx.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    == PackageManager.PERMISSION_GRANTED;
        }
        NotificationManager nm = (NotificationManager)
                ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        return nm != null && nm.areNotificationsEnabled();
    }

    /** Post a signal notification + optional double-buzz. Never throws. */
    private JSONObject signal(String title, String text, boolean vibrate) {
        JSONObject o = new JSONObject();
        boolean posted = false;
        boolean buzzed = false;
        try {
            NotificationManager nm = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && notifyPermission()) {
                if (Build.VERSION.SDK_INT >= 26) {
                    NotificationChannel ch = new NotificationChannel(
                            "keelbridge-signals", "KEEL Bridge signals",
                            NotificationManager.IMPORTANCE_HIGH);
                    ch.setDescription("KEEL working / done / blocked signals");
                    nm.createNotificationChannel(ch);
                }
                Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                        ? new Notification.Builder(ctx, "keelbridge-signals")
                        : new Notification.Builder(ctx);
                if (Autonomy.active(ctx)) {
                    Intent stop = new Intent(ctx, BridgeService.class);
                    stop.setAction(BridgeService.ACTION_AUTONOMY_STOP);
                    PendingIntent pi = PendingIntent.getService(ctx, 7, stop,
                            PendingIntent.FLAG_UPDATE_CURRENT
                                    | PendingIntent.FLAG_IMMUTABLE);
                    nb.addAction(android.R.drawable.ic_menu_close_clear_cancel,
                            "Stop autonomy", pi);
                }
                Notification n = nb.setContentTitle(title)
                        .setContentText(text)
                        .setStyle(new Notification.BigTextStyle().bigText(text))
                        .setSmallIcon(R.drawable.ic_stat_keel)
                        .setAutoCancel(true)
                        .setCategory(Notification.CATEGORY_STATUS)
                        .build();
                // Fixed id: each new signal replaces the last, no pile-up.
                nm.notify(2, n);
                posted = true;
            }
        } catch (Exception e) {
            lastEvent = "notify failed: " + e.getMessage();
        }
        if (vibrate) {
            try {
                Vibrator v = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
                if (v != null && v.hasVibrator()) {
                    long[] pattern = {0, 180, 120, 180};
                    if (Build.VERSION.SDK_INT >= 26) {
                        v.vibrate(VibrationEffect.createWaveform(pattern, -1));
                    } else {
                        v.vibrate(pattern, -1);
                    }
                    buzzed = true;
                }
            } catch (Exception ignored) {}
        }
        try {
            o.put("ok", posted || buzzed);
            o.put("notification_posted", posted);
            o.put("vibrated", buzzed);
            o.put("notify_permission", notifyPermission());
                    o.put("autonomy", Autonomy.summary(ctx));
            if (!posted && !notifyPermission()) {
                o.put("hint", "grant notifications: Settings > Apps > KEEL Bridge > Notifications");
            }
        } catch (Exception ignored) {}
        lastEvent = "signal: " + title;
        return o;
    }

    private void search(File dir, String needle, JSONArray arr, int limit, int depth) throws Exception {
        if (arr.length() >= limit || depth > 12 || !dir.isDirectory()) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (arr.length() >= limit) return;
            if (k.getName().toLowerCase(Locale.US).contains(needle)) arr.put(entry(k));
            if (k.isDirectory()) search(k, needle, arr, limit, depth + 1);
        }
    }

    private JSONObject entry(File f) throws Exception {
        JSONObject o = new JSONObject();
        o.put("name", f.getName());
        o.put("path", f.getAbsolutePath());
        o.put("dir", f.isDirectory());
        o.put("size", f.isFile() ? f.length() : 0);
        o.put("modified_ms", f.lastModified());
        return o;
    }

    private Double[] dragCoords(Map<String, String> q) {
        try {
            String pts = q.get("points");
            if (pts != null && pts.contains(";")) {
                String[] a = pts.split(";")[0].split(",");
                String[] b = pts.split(";")[1].split(",");
                return new Double[]{Double.parseDouble(a[0]), Double.parseDouble(a[1]),
                        Double.parseDouble(b[0]), Double.parseDouble(b[1])};
            }
            String x1 = q.containsKey("nx1") ? q.get("nx1") : q.get("x1");
            String y1 = q.containsKey("ny1") ? q.get("ny1") : q.get("y1");
            String x2 = q.containsKey("nx2") ? q.get("nx2") : q.get("x2");
            String y2 = q.containsKey("ny2") ? q.get("ny2") : q.get("y2");
            if (x1 == null || y1 == null || x2 == null || y2 == null) return null;
            return new Double[]{Double.parseDouble(x1), Double.parseDouble(y1),
                    Double.parseDouble(x2), Double.parseDouble(y2)};
        } catch (Exception e) { return null; }
    }

    private long lngAlias(Map<String, String> q, long dflt, String... names) {
        for (String n : names) {
            String v = q.get(n);
            if (v != null) {
                try { return Long.parseLong(v); }
                catch (NumberFormatException ignored) { return dflt; }
            }
        }
        return dflt;
    }

    private double dbl(Map<String, String> q, String key) {
        try { return Double.parseDouble(q.getOrDefault(key, "0")); }
        catch (NumberFormatException e) { return 0; }
    }

    /** Owner compose gate (v0.11.5): while the owner is typing to
     *  KEEL from the pill keyboard, anything that would move the
     *  screen or inject input refuses. Null when compose is closed. */
    private JSONObject composeGate() {
        TouchGuard tg = TouchGuard.get();
        if (tg == null || !tg.isOwnerComposeOpen()) return null;
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("stage", "owner_compose_open");
            o.put("error", "owner is typing a message to your agent; hands held");
            o.put("hint", "wait for owner to send/close, then re-frame");
        } catch (Exception ignored) {}
        return o;
    }

    private String proFeatureFor(String path, Map<String, String> q) {
        if ("1".equals(q.get("auto"))) return "autonomy";
        if (q.get("category") != null) return "elevated";
        switch (path) {
            case "/events":
            case "/watch-region":
                return "event_loop";
            case "/macro/record/start":
            case "/macro/record/stop":
            case "/macro/list":
            case "/macro/replay":
                return "macros";
            case "/multi":
            case "/pinch":
            case "/rotate":
            case "/twin/start":
            case "/twin/set":
                return "advanced_multitouch";
            case "/write":
            case "/mkdir":
            case "/delete":
            case "/files/manifest":
            case "/files/move":
            case "/files/copy":
            case "/files/zip":
            case "/files/unzip":
            case "/files/trash":
                return "file_sync";
            case "/apk/install":
            case "/update/download":
            case "/update/install":
            case "/update/rollback":
                return "app_management";
            default:
                return null;
        }
    }

    private JSONObject proRequired(String feature) {
        JSONObject o = err("KEEL Bridge Pro required for " + feature);
        try {
            o.put("stage", "pro_required");
            o.put("feature", feature);
            o.put("edition", "free");
            o.put("price_usd", 30);
            o.put("hint", "Activate a Pro license in the app. Free manual bridge features remain available.");
        } catch (Exception ignored) {}
        return o;
    }

    private JSONObject err(String msg) {
        JSONObject o = new JSONObject();
        try { o.put("ok", false); o.put("error", msg); } catch (Exception ignored) {}
        return o;
    }

    private String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int matched = 0;
        int b;
        while ((b = in.read()) >= 0) {
            buf.write(b);
            if (buf.size() > 65536) return null;
            if ((matched == 0 || matched == 2) && b == '\r') matched++;
            else if ((matched == 1 || matched == 3) && b == '\n') { matched++; if (matched == 4) break; }
            else matched = (b == '\r') ? 1 : 0;
        }
        if (buf.size() == 0) return null;
        return buf.toString("UTF-8");
    }

    private void sendJson(OutputStream out, int code, JSONObject body) throws IOException {
        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + code + " X\r\nContent-Type: application/json\r\n"
                + "Content-Length: " + payload.length + "\r\n" + connHeader() + "\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(payload);
        out.flush();
    }

    private boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private String sha256(File f) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[65536]; int n;
                while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            }
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) { return ""; }
    }
}
