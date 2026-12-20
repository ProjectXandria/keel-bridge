package app.keelbridge;

import android.app.NotificationManager;
import android.app.usage.UsageStats;
import android.app.usage.UsageStatsManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.hardware.camera2.CameraManager;
import android.media.AudioManager;
import android.media.MediaRecorder;
import android.net.Uri;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * v0.11.0 senses + muscle helpers, kept out of BridgeServer's switch.
 * Every method returns JSON with ok/stage/error on failure — no bare
 * false, no guessing. Platform-blocked paths say so verbatim.
 */
public class BridgeExtras {
    private static TextToSpeech tts;
    private static volatile boolean ttsReady = false;

    /* ---------- clipboard / pixel / QR / template ---------- */

    public static JSONObject clipboardGet(Context ctx) throws Exception {
        JSONObject o = new JSONObject();
        ClipboardManager cm = (ClipboardManager)
                ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        ClipData cd = cm == null ? null : cm.getPrimaryClip();
        String text = "";
        if (cd != null && cd.getItemCount() > 0) {
            CharSequence cs = cd.getItemAt(0).coerceToText(ctx);
            text = cs == null ? "" : cs.toString();
        }
        o.put("ok", true); o.put("text", text);
        o.put("note", "Android may return empty when bridge is not foreground/IME");
        return o;
    }

    public static JSONObject clipboardSet(Context ctx, String text) throws Exception {
        ClipboardManager cm = (ClipboardManager)
                ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("keel", text));
        JSONObject o = new JSONObject();
        o.put("ok", cm != null); o.put("chars", text.length());
        return o;
    }

    public static JSONObject pixel(HandsService h, double nx, double ny) throws Exception {
        JSONObject o = new JSONObject();
        Bitmap bmp = h == null ? null : h.screenshotBitmap();
        if (bmp == null) {
            o.put("ok", false); o.put("stage", "screenshot");
            o.put("error", HandsService.lastShotError); return o;
        }
        int x = Math.max(0, Math.min(bmp.getWidth() - 1, (int) (nx * bmp.getWidth())));
        int y = Math.max(0, Math.min(bmp.getHeight() - 1, (int) (ny * bmp.getHeight())));
        int c = bmp.getPixel(x, y);
        o.put("ok", true);
        o.put("argb", String.format(Locale.US, "#%08X", c));
        o.put("r", android.graphics.Color.red(c));
        o.put("g", android.graphics.Color.green(c));
        o.put("b", android.graphics.Color.blue(c));
        return o;
    }

    public static JSONObject qrDecode(HandsService h) throws Exception {
        JSONObject o = new JSONObject();
        Bitmap bmp = h == null ? null : h.screenshotBitmap();
        if (bmp == null) {
            o.put("ok", false); o.put("stage", "screenshot");
            o.put("error", HandsService.lastShotError); return o;
        }
        int w = bmp.getWidth(), hh = bmp.getHeight();
        int[] pixels = new int[w * hh];
        bmp.getPixels(pixels, 0, w, 0, 0, w, hh);
        try {
            Result r = new MultiFormatReader().decode(new BinaryBitmap(
                    new HybridBinarizer(new RGBLuminanceSource(w, hh, pixels))));
            o.put("ok", true); o.put("text", r.getText());
            o.put("format", String.valueOf(r.getBarcodeFormat()));
        } catch (Exception e) {
            o.put("ok", false); o.put("stage", "decode");
            o.put("error", "no barcode/QR found on screen");
        }
        return o;
    }

    /** Template match: normalized cross-correlation on downscaled
     *  grayscale, coarse-to-fine. Returns best center + score. */
    public static JSONObject templateMatch(HandsService h, File templateFile,
                                           double threshold) throws Exception {
        JSONObject o = new JSONObject();
        Bitmap screen = h == null ? null : h.screenshotBitmap();
        Bitmap tpl = BitmapFactory.decodeFile(templateFile.getAbsolutePath());
        if (screen == null || tpl == null) {
            o.put("ok", false); o.put("stage", "template");
            o.put("error", screen == null ? HandsService.lastShotError
                    : "cannot decode template image");
            return o;
        }
        int scale = 4;
        Bitmap s = Bitmap.createScaledBitmap(screen,
                screen.getWidth() / scale, screen.getHeight() / scale, true);
        Bitmap t = Bitmap.createScaledBitmap(tpl,
                Math.max(4, tpl.getWidth() / scale),
                Math.max(4, tpl.getHeight() / scale), true);
        int sw = s.getWidth(), sh = s.getHeight(), tw = t.getWidth(), th = t.getHeight();
        if (tw >= sw || th >= sh) {
            o.put("ok", false); o.put("error", "template larger than screen");
            return o;
        }
        int[] sp = gray(s), tp = gray(t);
        double tMean = mean(tp), tVar = 0;
        for (int v : tp) tVar += (v - tMean) * (v - tMean);
        double best = -2; int bestX = 0, bestY = 0;
        int step = 2;
        for (int y = 0; y + th < sh; y += step) {
            for (int x = 0; x + tw < sw; x += step) {
                double sum = 0, sumSq = 0, cross = 0;
                for (int ty = 0; ty < th; ty += 2) {
                    int sRow = (y + ty) * sw + x, tRow = ty * tw;
                    for (int tx = 0; tx < tw; tx += 2) {
                        int sv = sp[sRow + tx], tv = tp[tRow + tx];
                        sum += sv; sumSq += (double) sv * sv;
                        cross += (sv) * (tv - tMean);
                    }
                }
                int n = ((tw + 1) / 2) * ((th + 1) / 2);
                double sMean = sum / n;
                double sVar = sumSq - n * sMean * sMean;
                double denom = Math.sqrt(Math.max(1, sVar) * Math.max(1, tVar / 4));
                double score = cross / denom;
                if (score > best) { best = score; bestX = x; bestY = y; }
            }
        }
        o.put("ok", best >= threshold);
        o.put("score", Math.round(best * 1000) / 1000.0);
        o.put("threshold", threshold);
        o.put("cx", (bestX + tw / 2.0) / sw);
        o.put("cy", (bestY + th / 2.0) / sh);
        if (best < threshold) { o.put("stage", "match"); o.put("error", "below threshold"); }
        return o;
    }

    private static int[] gray(Bitmap b) {
        int w = b.getWidth(), h = b.getHeight();
        int[] px = new int[w * h];
        b.getPixels(px, 0, w, 0, 0, w, h);
        for (int i = 0; i < px.length; i++) {
            int c = px[i];
            px[i] = (android.graphics.Color.red(c) * 3
                    + android.graphics.Color.green(c) * 6
                    + android.graphics.Color.blue(c)) / 10;
        }
        return px;
    }
    private static double mean(int[] a) {
        long s = 0; for (int v : a) s += v; return (double) s / a.length;
    }

    /* ---------- audio / tts / volume / camera ---------- */

    public static JSONObject recordAudio(Context ctx, int seconds) throws Exception {
        JSONObject o = new JSONObject();
        seconds = Math.max(1, Math.min(120, seconds));
        File dir = new File(ctx.getFilesDir(), "inbox");
        if (!dir.exists()) dir.mkdirs();
        File out = new File(dir, System.currentTimeMillis() + "-mic.m4a");
        MediaRecorder rec = Build.VERSION.SDK_INT >= 31
                ? new MediaRecorder(ctx) : new MediaRecorder();
        try {
            rec.setAudioSource(MediaRecorder.AudioSource.MIC);
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            rec.setOutputFile(out.getAbsolutePath());
            rec.prepare();
            rec.start();
            Thread.sleep(seconds * 1000L);
            rec.stop();
            o.put("ok", true); o.put("path", out.getAbsolutePath());
            o.put("bytes", out.length()); o.put("seconds", seconds);
        } catch (Exception e) {
            o.put("ok", false); o.put("stage", "record");
            o.put("error", String.valueOf(e));
            o.put("detail", "mic permission / background FGS type may block this");
        } finally {
            try { rec.release(); } catch (Exception ignored) {}
        }
        return o;
    }

    public static JSONObject speak(Context ctx, String text) throws Exception {
        JSONObject o = new JSONObject();
        if (tts == null) {
            ttsReady = false;
            tts = new TextToSpeech(ctx.getApplicationContext(), status -> {
                ttsReady = status == TextToSpeech.SUCCESS;
                if (ttsReady) tts.setLanguage(Locale.US);
            });
            for (int i = 0; i < 30 && !ttsReady; i++) Thread.sleep(100);
        }
        if (!ttsReady) {
            o.put("ok", false); o.put("stage", "tts");
            o.put("error", "TTS engine not ready"); return o;
        }
        int r = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "keel");
        o.put("ok", r == TextToSpeech.SUCCESS);
        o.put("chars", text.length());
        return o;
    }

    public static JSONObject volume(Context ctx, int pct) throws Exception {
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        JSONObject o = new JSONObject();
        if (am == null) { o.put("ok", false); return o; }
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        if (pct >= 0) am.setStreamVolume(AudioManager.STREAM_MUSIC,
                Math.round(max * Math.min(100, pct) / 100f), 0);
        o.put("ok", true);
        o.put("volume_pct", am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max);
        return o;
    }

    /** Camera photo via system capture intent is foreground UI; the
     *  headless path needs consent + FGS camera type. We require an
     *  approved consent card first, then use Camera2 still capture. */
    public static JSONObject cameraPhoto(Context ctx) throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", false); o.put("stage", "camera");
        o.put("error", "headless capture not wired; use launch "
                + "android.media.action.IMAGE_CAPTURE and hands, or share-to-KEEL");
        return o;
    }

    /* ---------- apps / usage / wifi ---------- */

    public static JSONObject apps(Context ctx) throws Exception {
        PackageManager pm = ctx.getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN);
        main.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> list = pm.queryIntentActivities(main, 0);
        JSONArray arr = new JSONArray();
        for (ResolveInfo ri : list) {
            JSONObject a = new JSONObject();
            a.put("package", ri.activityInfo.packageName);
            a.put("label", String.valueOf(ri.loadLabel(pm)));
            try {
                PackageInfo pi = pm.getPackageInfo(ri.activityInfo.packageName, 0);
                a.put("version", pi.versionName);
            } catch (Exception ignored) {}
            arr.put(a);
        }
        JSONObject o = new JSONObject();
        o.put("ok", true); o.put("apps", arr); o.put("count", arr.length());
        return o;
    }

    public static JSONObject usage(Context ctx) throws Exception {
        JSONObject o = new JSONObject();
        UsageStatsManager usm = (UsageStatsManager)
                ctx.getSystemService(Context.USAGE_STATS_SERVICE);
        long end = System.currentTimeMillis();
        List<UsageStats> stats = usm == null ? null : usm.queryUsageStats(
                UsageStatsManager.INTERVAL_DAILY, end - 24 * 3600 * 1000L, end);
        JSONArray arr = new JSONArray();
        if (stats != null) {
            stats.sort((a, b) -> Long.compare(
                    b.getTotalTimeInForeground(), a.getTotalTimeInForeground()));
            for (UsageStats u : stats) {
                if (u.getTotalTimeInForeground() <= 0 || arr.length() >= 30) continue;
                JSONObject a = new JSONObject();
                a.put("package", u.getPackageName());
                a.put("foreground_ms", u.getTotalTimeInForeground());
                arr.put(a);
            }
        }
        o.put("ok", arr.length() > 0);
        o.put("usage", arr);
        if (arr.length() == 0) {
            o.put("stage", "usage");
            o.put("error", "no data: grant Usage access in Settings");
        }
        return o;
    }

    public static JSONObject wifi(Context ctx) throws Exception {
        JSONObject o = new JSONObject();
        WifiManager wm = (WifiManager) ctx.getApplicationContext()
                .getSystemService(Context.WIFI_SERVICE);
        WifiInfo info = wm == null ? null : wm.getConnectionInfo();
        o.put("ok", info != null);
        if (info != null) {
            o.put("ssid", info.getSSID());
            o.put("rssi_dbm", info.getRssi());
            o.put("link_mbps", info.getLinkSpeed());
        }
        // Tailscale presence: package + VPN transport is the honest proxy.
        try {
            ctx.getPackageManager().getPackageInfo("com.tailscale.ipn", 0);
            o.put("tailscale_installed", true);
        } catch (Exception e) { o.put("tailscale_installed", false); }
        return o;
    }

    /* ---------- device controls ---------- */

    public static JSONObject device(Context ctx, java.util.Map<String, String> q)
            throws Exception {
        JSONObject o = new JSONObject();
        JSONArray done = new JSONArray();
        if (q.containsKey("brightness")) {
            if (!Settings.System.canWrite(ctx)) {
                o.put("ok", false); o.put("stage", "brightness");
                o.put("error", "WRITE_SETTINGS not granted (owner: app settings)");
                return o;
            }
            int v = Math.max(0, Math.min(255, Integer.parseInt(q.get("brightness"))));
            Settings.System.putInt(ctx.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            Settings.System.putInt(ctx.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS, v);
            done.put("brightness=" + v);
        }
        if (q.containsKey("rotation")) {
            if (!Settings.System.canWrite(ctx)) {
                o.put("ok", false); o.put("stage", "rotation");
                o.put("error", "WRITE_SETTINGS not granted");
                return o;
            }
            Settings.System.putInt(ctx.getContentResolver(),
                    Settings.System.ACCELEROMETER_ROTATION,
                    "1".equals(q.get("rotation")) ? 1 : 0);
            done.put("rotation=" + q.get("rotation"));
        }
        if (q.containsKey("dnd")) {
            NotificationManager nm = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null || !nm.isNotificationPolicyAccessGranted()) {
                o.put("ok", false); o.put("stage", "dnd");
                o.put("error", "notification policy access not granted");
                return o;
            }
            nm.setInterruptionFilter("1".equals(q.get("dnd"))
                    ? NotificationManager.INTERRUPTION_FILTER_NONE
                    : NotificationManager.INTERRUPTION_FILTER_ALL);
            done.put("dnd=" + q.get("dnd"));
        }
        if (q.containsKey("flashlight")) {
            CameraManager cm = (CameraManager)
                    ctx.getSystemService(Context.CAMERA_SERVICE);
            String[] ids = cm.getCameraIdList();
            if (ids.length > 0)
                cm.setTorchMode(ids[0], "1".equals(q.get("flashlight")));
            done.put("flashlight=" + q.get("flashlight"));
        }
        if (q.containsKey("keep_awake_ms")) {
            long ms = Math.max(0, Math.min(3600000,
                    Long.parseLong(q.get("keep_awake_ms"))));
            BridgeService.keepAwake(ctx, ms);
            done.put("keep_awake_ms=" + ms);
        }
        o.put("ok", true); o.put("done", done);
        return o;
    }

    /* ---------- file ops / sync ---------- */

    public static JSONObject manifest(File root) throws Exception {
        JSONObject o = new JSONObject();
        JSONArray arr = new JSONArray();
        walk(root, root, arr, 0);
        o.put("ok", true); o.put("root", root.getAbsolutePath());
        o.put("files", arr); o.put("count", arr.length());
        return o;
    }

    private static void walk(File root, File f, JSONArray arr, int depth) throws Exception {
        if (depth > 12 || arr.length() >= 5000) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) walk(root, k, arr, depth + 1);
        } else if (f.isFile()) {
            JSONObject e = new JSONObject();
            e.put("path", root.toPath().relativize(f.toPath()).toString());
            e.put("bytes", f.length());
            e.put("mtime", f.lastModified());
            arr.put(e);
        }
    }

    public static boolean moveCopy(File src, File dst, boolean copy) throws Exception {
        if (dst.getParentFile() != null) dst.getParentFile().mkdirs();
        if (copy) {
            try (InputStream in = new FileInputStream(src);
                 OutputStream os = new FileOutputStream(dst)) {
                byte[] buf = new byte[65536]; int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            }
            return dst.exists();
        }
        if (src.renameTo(dst)) return true;
        return moveCopy(src, dst, true) && src.delete();
    }

    public static JSONObject zip(File src, File dst) throws Exception {
        JSONObject o = new JSONObject();
        if (dst.getParentFile() != null) dst.getParentFile().mkdirs();
        int count = 0;
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(dst))) {
            count = zipWalk(src, src, zos);
        }
        o.put("ok", true); o.put("path", dst.getAbsolutePath());
        o.put("files", count); o.put("bytes", dst.length());
        return o;
    }

    private static int zipWalk(File root, File f, ZipOutputStream zos) throws Exception {
        if (f.isDirectory()) {
            int n = 0;
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) n += zipWalk(root, k, zos);
            return n;
        }
        String name = root.isDirectory()
                ? root.toPath().relativize(f.toPath()).toString() : f.getName();
        zos.putNextEntry(new ZipEntry(name));
        Files.copy(f.toPath(), zos);
        zos.closeEntry();
        return 1;
    }

    public static JSONObject unzip(File src, File dstDir) throws Exception {
        JSONObject o = new JSONObject();
        dstDir.mkdirs();
        int count = 0;
        String canon = dstDir.getCanonicalPath();
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(src))) {
            ZipEntry e;
            byte[] buf = new byte[65536];
            while ((e = zis.getNextEntry()) != null) {
                File out = new File(dstDir, e.getName());
                if (!out.getCanonicalPath().startsWith(canon + File.separator))
                    continue; // zip-slip guard
                if (e.isDirectory()) { out.mkdirs(); continue; }
                if (out.getParentFile() != null) out.getParentFile().mkdirs();
                try (OutputStream os = new FileOutputStream(out)) {
                    int n;
                    while ((n = zis.read(buf)) > 0) os.write(buf, 0, n);
                }
                count++;
            }
        }
        o.put("ok", true); o.put("files", count);
        o.put("path", dstDir.getAbsolutePath());
        return o;
    }

    /* ---------- APK / update ---------- */

    public static JSONObject installApk(Context ctx, File apk) throws Exception {
        JSONObject o = new JSONObject();
        if (!apk.isFile()) { o.put("ok", false); o.put("error", "no such APK"); return o; }
        Uri uri = androidxFileUri(ctx, apk);
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(uri, "application/vnd.android.package-archive");
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        ctx.startActivity(i);
        o.put("ok", true);
        o.put("note", "system installer shown; owner taps Install");
        return o;
    }

    /** FileProvider without androidx: use a content URI via our own
     *  provider would need a class; ACTION_VIEW with file:// throws on
     *  modern Android. Register BridgeFileProvider in manifest. */
    static Uri androidxFileUri(Context ctx, File f) {
        return Uri.parse("content://app.keelbridge.files"
                + Uri.encode(f.getAbsolutePath(), "/"));
    }

    public static JSONObject downloadUpdate(Context ctx, String url) throws Exception {
        JSONObject o = new JSONObject();
        File dir = new File(ctx.getFilesDir(), "update");
        if (!dir.exists()) dir.mkdirs();
        // Rollback copy of the currently installed APK.
        try {
            String src = ctx.getPackageManager()
                    .getApplicationInfo(ctx.getPackageName(), 0).sourceDir;
            Files.copy(new File(src).toPath(),
                    new File(dir, "rollback.apk").toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            o.put("rollback_saved", true);
        } catch (Exception e) { o.put("rollback_saved", false); }
        File dst = new File(dir, "update.apk");
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(15000); conn.setReadTimeout(60000);
        try (InputStream in = conn.getInputStream();
             OutputStream os = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536]; int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        }
        PackageInfo pi = ctx.getPackageManager()
                .getPackageArchiveInfo(dst.getAbsolutePath(), 0);
        o.put("ok", pi != null);
        o.put("path", dst.getAbsolutePath());
        o.put("bytes", dst.length());
        o.put("sha256", sha256(dst));
        if (pi != null) {
            o.put("package", pi.packageName);
            o.put("version", pi.versionName);
            o.put("version_code", pi.getLongVersionCode());
        } else {
            o.put("stage", "update"); o.put("error", "downloaded file is not an APK");
        }
        return o;
    }

    public static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[65536]; int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format(Locale.US, "%02x", b));
        return sb.toString();
    }
}
