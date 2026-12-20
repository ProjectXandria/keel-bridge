package app.keelbridge;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * Screen share via MediaProjection. Consent is per-session and granted
 * by the phone owner (system dialog); nothing captures without it.
 * Frames are JPEG, half resolution, grabbed on demand from the latest
 * mirrored frame. No recording, no stream leaves the tailnet.
 */
public class ScreenCapture {
    public static volatile boolean active = false;
    public static volatile String state = "off";
    public static volatile long lastFrameMs = 0;
    public static volatile boolean consentNeeded = true;
    public static volatile String stoppedReason = "never started";
    public static volatile int width = 0, height = 0;
    // Diagnostics (v0.9.4): no silent screen-share failure. Every stage
    // of the consent sequence is logged with a timestamp; /screen/info
    // exposes last stage/error so a remote agent can report verbatim.
    public static volatile String stage = "idle";
    public static volatile String lastError = "";
    public static volatile String lastConsentResult = "none";
    public static volatile long lastConsentMs = 0;
    public static volatile long lastStartMs = 0;
    public static volatile long lastStopMs = 0;
    private static final java.util.ArrayDeque<String> DIAG = new java.util.ArrayDeque<>();
    public static synchronized void diag(String msg) {
        String line = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                .format(new java.util.Date()) + " " + msg;
        DIAG.addLast(line);
        while (DIAG.size() > 40) DIAG.removeFirst();
    }
    public static synchronized java.util.List<String> diagLog() {
        return new java.util.ArrayList<>(DIAG);
    }
    public static void fail(String stageName, Throwable e) {
        stage = stageName;
        lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
        diag("FAIL stage=" + stageName + " " + lastError);
        active = false;
        consentNeeded = true;
        stoppedReason = "start_failed";
        state = "start failed at " + stageName + ": " + lastError
                + " (consent_needed, re-enable screen share)";
    }

    private static MediaProjection projection;
    private static volatile boolean suppressStopCallback = false;
    private static VirtualDisplay display;
    private static ImageReader reader;
    private static HandlerThread thread;
    private static byte[] lastJpeg;

    public static synchronized void start(Context ctx, int resultCode, Intent data) {
        lastConsentResult = "resultCode=" + resultCode + " data=" + (data != null);
        lastConsentMs = System.currentTimeMillis();
        diag("consent received " + lastConsentResult);
        // Full cleanup of any prior session BEFORE touching the fresh
        // token: a leaked display/reader/projection from a stopped
        // session (pre-0.9.3 onStop never cleaned) can block the new
        // createVirtualDisplay permanently until force-stop.
        stage = "cleanup_prior";
        stopInternal();
        stage = "get_projection";
        MediaProjectionManager mpm =
                (MediaProjectionManager) ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        // Clone: the consent intent is single-use; never hand the
        // parcelled original around twice.
        projection = mpm.getMediaProjection(resultCode, (Intent) data.clone());
        if (projection == null) throw new IllegalStateException("getMediaProjection returned null");
        diag("projection obtained");
        final MediaProjection mine = projection;
        stage = "register_callback";
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() {
                synchronized (ScreenCapture.class) {
                    if (projection != mine) return; // stale session callback
                    if (suppressStopCallback) return;
                    diag("onStop from system");
                    cleanupLocked();
                    projection = null;
                    active = false;
                    consentNeeded = true;
                    stoppedReason = "stopped_by_system";
                    lastStopMs = System.currentTimeMillis();
                    stage = "stopped_by_system";
                    state = "stopped_by_system: consent_needed (re-enable screen share in KEEL Bridge app)";
                }
            }
        }, null);
        diag("callback registered");

        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);
        width = Math.max(320, dm.widthPixels / 2);
        height = Math.max(320, dm.heightPixels / 2);

        stage = "image_reader";
        reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
        thread = new HandlerThread("keel-screen");
        thread.start();
        Handler handler = new Handler(thread.getLooper());
        stage = "create_virtual_display";
        display = projection.createVirtualDisplay(
                "keel-bridge-screen", width, height, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.getSurface(), null, handler);
        if (display == null) throw new IllegalStateException("createVirtualDisplay returned null");
        active = true;
        consentNeeded = false;
        stoppedReason = "";
        lastError = "";
        lastStartMs = System.currentTimeMillis();
        stage = "sharing";
        state = "sharing " + width + "x" + height;
        diag("sharing " + width + "x" + height);
    }

    private static void cleanupLocked() {
        if (display != null) { try { display.release(); } catch (Exception ignored) {} display = null; }
        if (reader != null) { try { reader.close(); } catch (Exception ignored) {} reader = null; }
        if (thread != null) { thread.quitSafely(); thread = null; }
        lastJpeg = null;
    }

    private static void stopInternal() {
        active = false;
        cleanupLocked();
        if (projection != null) {
            MediaProjection p = projection; projection = null;
            suppressStopCallback = true;
            try { p.stop(); } catch (Exception ignored) {}
            suppressStopCallback = false;
        }
    }

    public static synchronized void stop() {
        boolean wasActive = active;
        stopInternal();
        consentNeeded = true;
        lastStopMs = System.currentTimeMillis();
        if (wasActive) {
            diag("stopped by user/app");
            stoppedReason = "stopped_by_user_or_app";
            stage = "stopped_by_user_or_app";
            state = "off: consent_needed (re-enable screen share in KEEL Bridge app)";
        } else if (!state.startsWith("stopped_by_system") && !state.startsWith("start failed")) {
            state = "off: consent_needed (re-enable screen share in KEEL Bridge app)";
        }
    }

    public static synchronized byte[] frameJpeg() {
        return frameJpeg(null, 72);
    }

    /** Latest frame as JPEG, optionally cropped ("x,y,w,h" in frame
     *  pixels) and at a chosen quality - a cropped game strip at q55 is
     *  a fraction of the full frame's encode + transfer cost, which is
     *  the pilot loop's reaction budget. */
    public static synchronized byte[] frameJpeg(String crop, int quality) {
        if (!active || reader == null) return null;
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null) return lastJpeg; // static screen: last frame stands
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int rowPadding = rowStride - pixelStride * width;
            Bitmap bitmap = Bitmap.createBitmap(
                    width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888);
            bitmap.copyPixelsFromBuffer(buffer);
            int cx = 0, cy = 0, cw = width, ch = height;
            if (crop != null && !crop.isEmpty()) {
                try {
                    String[] p = crop.split(",");
                    cx = Math.max(0, Math.min(width - 1, Integer.parseInt(p[0].trim())));
                    cy = Math.max(0, Math.min(height - 1, Integer.parseInt(p[1].trim())));
                    cw = Math.max(1, Math.min(width - cx, Integer.parseInt(p[2].trim())));
                    ch = Math.max(1, Math.min(height - cy, Integer.parseInt(p[3].trim())));
                } catch (Exception ignored) { cx = 0; cy = 0; cw = width; ch = height; }
            }
            Bitmap cropped = Bitmap.createBitmap(bitmap, cx, cy, cw, ch);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            cropped.compress(Bitmap.CompressFormat.JPEG,
                    Math.max(30, Math.min(90, quality)), out);
            if (cropped != bitmap) cropped.recycle();
            bitmap.recycle();
            // Only full frames may stand in for a static screen later.
            // BUGFIX v0.9.5: return the bytes just encoded. Pre-fix this
            // returned lastJpeg unconditionally, so every cropped grab
            // silently returned the previous full frame (stale-frame
            // pilot blindness, 2026-12-13).
            byte[] encoded = out.toByteArray();
            if (cx == 0 && cy == 0 && cw == width && ch == height) {
                lastJpeg = encoded;
            }
            lastFrameMs = System.currentTimeMillis();
            return encoded;
        } catch (Exception e) {
            state = "frame error: " + e.getMessage();
            return lastJpeg;
        } finally {
            if (image != null) image.close();
        }
    }
}
