package app.keelbridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import java.security.SecureRandom;

public class BridgeService extends Service {
    public static final String ACTION_SCREEN_START = "app.keelbridge.SCREEN_START";
    public static final String ACTION_SCREEN_STOP = "app.keelbridge.SCREEN_STOP";
    public static final String ACTION_AUTONOMY_STOP = "app.keelbridge.AUTONOMY_STOP";
    public static BridgeServer server;
    private PowerManager.WakeLock wakeLock;
    private static PowerManager.WakeLock keepAwakeLock;
    private final android.os.Handler watchdog =
            new android.os.Handler(android.os.Looper.getMainLooper());

    /** Scoped tokens (v0.11.0): full token = admin; read/hands tokens
     *  for lesser agents. Generated once, shown in app for pairing. */
    public static String scopedToken(Context ctx, String scope) {
        SharedPreferences p = ctx.getSharedPreferences("keelbridge", MODE_PRIVATE);
        String key = "token_" + scope;
        String t = p.getString(key, null);
        if (t == null) {
            byte[] b = new byte[18];
            new SecureRandom().nextBytes(b);
            StringBuilder sb = new StringBuilder();
            for (byte x : b) sb.append(String.format("%02x", x));
            t = sb.toString();
            p.edit().putString(key, t).apply();
        }
        return t;
    }

    public static String rotateScopedToken(Context ctx, String scope) {
        ctx.getSharedPreferences("keelbridge", MODE_PRIVATE)
                .edit().remove("token_" + scope).apply();
        return scopedToken(ctx, scope);
    }

    public static void keepAwake(Context ctx, long ms) {
        PowerManager pm = (PowerManager) ctx.getSystemService(POWER_SERVICE);
        if (keepAwakeLock == null)
            keepAwakeLock = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "keelbridge:keepawake");
        keepAwakeLock.setReferenceCounted(false);
        if (ms <= 0) { if (keepAwakeLock.isHeld()) keepAwakeLock.release(); }
        else keepAwakeLock.acquire(ms);
    }

    public static String token(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences("keelbridge", MODE_PRIVATE);
        String t = p.getString("token", null);
        if (t == null) {
            byte[] b = new byte[18];
            new SecureRandom().nextBytes(b);
            StringBuilder sb = new StringBuilder();
            for (byte x : b) sb.append(String.format("%02x", x));
            t = sb.toString();
            p.edit().putString("token", t).apply();
        }
        return t;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(
                    "keelbridge", "KEEL Bridge", NotificationManager.IMPORTANCE_LOW));
        }
        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, "keelbridge")
                : new Notification.Builder(this);
        Notification n = nb.setContentTitle("KEEL Bridge running")
                .setContentText("File API on port " + BridgeServer.PORT + " (token required)")
                .setSmallIcon(R.drawable.ic_stat_keel)
                .setOngoing(true).build();
        // Android 14+: declaring the mediaProjection FGS type before the
        // user grants capture consent throws SecurityException and kills
        // the app on plain Start. Claim that type only on SCREEN_START,
        // after consent, immediately before getMediaProjection.
        boolean screenStart = intent != null && ACTION_SCREEN_START.equals(intent.getAction());
        boolean screenStop = intent != null && ACTION_SCREEN_STOP.equals(intent.getAction());
        // v0.9.4 root-cause fix: EVERY onStartCommand used to re-claim
        // foreground with dataSync only unless it was SCREEN_START.
        // Tapping plain Start (or autonomy-stop, or a sticky restart)
        // after consent therefore STRIPPED the mediaProjection type,
        // and Android killed the projection session: share worked,
        // then stopped and never stuck. Keep the type claimed for as
        // long as a session is active or starting; only an explicit
        // screen stop may drop it. Claiming mediaProjection before any
        // consent still throws (v0.2.0 lesson), so claim it only when
        // starting now or already sharing. No silent fallback: a
        // failed claim is logged with stage+error, and on SCREEN_START
        // it aborts before the single-use token is consumed.
        boolean claimProjection = screenStart || (ScreenCapture.active && !screenStop);
        boolean projectionClaimed = false;
        if (Build.VERSION.SDK_INT >= 29) {
            int type = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
            if (claimProjection) {
                type |= android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
            }
            try {
                startForeground(1, n, type);
                projectionClaimed = claimProjection;
                if (claimProjection) ScreenCapture.diag("FGS mediaProjection type claimed");
            } catch (Exception e) {
                ScreenCapture.diag("FGS claim failed claimProjection=" + claimProjection
                        + " " + e.getClass().getSimpleName() + ": " + e.getMessage());
                if (screenStart) {
                    ScreenCapture.fail("fgs_claim", e);
                }
                try {
                    startForeground(1, n,
                            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                } catch (Exception ignored) {}
            }
        } else {
            startForeground(1, n);
            projectionClaimed = true;
        }

        if (screenStart && projectionClaimed) {
            int resultCode = intent.getIntExtra("resultCode", 0);
            Intent data = intent.getParcelableExtra("data");
            if (data != null) {
                try { ScreenCapture.start(this, resultCode, data); }
                catch (Exception e) { ScreenCapture.fail(ScreenCapture.stage, e); }
            } else {
                ScreenCapture.fail("consent_intent",
                        new IllegalStateException("SCREEN_START with null data intent"));
            }
        }
        if (intent != null && ACTION_AUTONOMY_STOP.equals(intent.getAction())) {
            Autonomy.turnOff(this);
            if (server != null) server.lastEvent = "autonomy stopped via notification";
        }
        if (intent != null && ACTION_SCREEN_STOP.equals(intent.getAction())) {
            ScreenCapture.stop();
        }

        if (wakeLock == null || !wakeLock.isHeld()) {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "keelbridge:server");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        }

        BridgeEvents.init(this);
        Sensors.start(this);
        if (server == null) server = new BridgeServer(this, token(this));
        try { server.start(); } catch (Exception e) { server.lastEvent = "start failed: " + e.getMessage(); }
        // Watchdog: if the accept loop dies, resurrect it; heartbeat
        // event every minute so /events subscribers see life.
        watchdog.removeCallbacksAndMessages(null);
        watchdog.postDelayed(new Runnable() {
            @Override public void run() {
                if (server != null && !server.isRunning()) {
                    BridgeEvents.audit("watchdog", "server down, restarting");
                    try { server.start(); } catch (Exception ignored) {}
                }
                BridgeEvents.emit("heartbeat", server == null ? "no server"
                        : server.lastEvent);
                watchdog.postDelayed(this, 60000);
            }
        }, 60000);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        ScreenCapture.stop();
        if (server != null) server.stop();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
