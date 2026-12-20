package app.keelbridge;

// =====================================================================
// ANDROID GLUE -- not part of the JVM-testable logic core.
// Compiled only into the app (needs android.jar); excluded from the
// Lane A harness. All math/text lives in LeaseCountdown.java; this
// class only posts/refreshes the ongoing notification once a minute.
// =====================================================================

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.time.ZoneId;

/**
 * Ongoing lease-countdown notification (v1.1 contract): while the
 * autonomy lease runs, an ongoing notification shows time left,
 * refreshed on each minute boundary. Tapping it opens MainActivity;
 * it carries a "Stop autonomy" action (same PendingIntent pattern as
 * BridgeServer.signal). When the lease ends or is stopped, the
 * notification cancels itself -- a stale "ON" notification would be
 * a lie about the switch state.
 *
 * Notification id 3 (1 = BridgeService foreground, 2 = signals).
 * Coordinator: call refresh(ctx) from BridgeService.onStartCommand
 * and from the MainActivity autonomy toggle; the minute ticker then
 * keeps it current and self-cancels at expiry. See INTEGRATION.md.
 */
public class LeaseCountdownNotifier {
    private static final int NOTIF_ID = 3;
    private static final String CHANNEL = "keelbridge"; // BridgeService's

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static Context appCtx;
    private static boolean ticking;

    private LeaseCountdownNotifier() {}

    private static final Runnable tick = new Runnable() {
        @Override public void run() {
            if (appCtx == null) { ticking = false; return; }
            boolean live = post(appCtx);
            if (live) {
                main.postDelayed(this,
                        LeaseCountdown.nextTickDelayMs(
                                System.currentTimeMillis()));
            } else {
                ticking = false;
            }
        }
    };

    /** Post/refresh now and (re)arm the minute ticker. Safe to call
     *  repeatedly; cancels the notification when no lease is live. */
    public static synchronized void refresh(Context ctx) {
        appCtx = ctx.getApplicationContext();
        boolean live = post(appCtx);
        main.removeCallbacks(tick);
        if (live) {
            ticking = true;
            main.postDelayed(tick, LeaseCountdown.nextTickDelayMs(
                    System.currentTimeMillis()));
        } else {
            ticking = false;
        }
    }

    public static synchronized void cancel(Context ctx) {
        main.removeCallbacks(tick);
        ticking = false;
        NotificationManager nm = (NotificationManager)
                ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(NOTIF_ID);
    }

    /** Returns true while a lease is live and the notification posted. */
    private static boolean post(Context ctx) {
        NotificationManager nm = (NotificationManager)
                ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return false;
        long now = System.currentTimeMillis();
        boolean autonomyLive = Autonomy.active(ctx);
        boolean elevatedLive = Elevated.active(ctx);
        if (!autonomyLive && !elevatedLive) {
            nm.cancel(NOTIF_ID);
            return false;
        }
        // Autonomy is the headline lease; elevated rides in the text.
        String label = autonomyLive ? "autonomy" : "elevated";
        String mode = autonomyLive ? Autonomy.mode(ctx) : null;
        long expiry = autonomyLive ? Autonomy.expiryMs(ctx)
                : Elevated.expiryMs(ctx);
        String text = LeaseCountdown.notificationText(expiry, now,
                ZoneId.systemDefault());
        if (autonomyLive && elevatedLive) {
            text += " Elevated ends in " + LeaseCountdown.formatRemaining(
                    LeaseCountdown.remainingSeconds(
                            Elevated.expiryMs(ctx), now)) + ".";
        }

        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL, "KEEL Bridge",
                    NotificationManager.IMPORTANCE_LOW));
        }
        Intent open = new Intent(ctx, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(ctx, 11, open,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(ctx, CHANNEL)
                : new Notification.Builder(ctx);
        nb.setContentTitle(LeaseCountdown.notificationTitle(label, mode))
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(contentPi)
                .setCategory(Notification.CATEGORY_STATUS);
        if (autonomyLive) {
            Intent stop = new Intent(ctx, BridgeService.class);
            stop.setAction(BridgeService.ACTION_AUTONOMY_STOP);
            PendingIntent stopPi = PendingIntent.getService(ctx, 12, stop,
                    PendingIntent.FLAG_UPDATE_CURRENT
                            | PendingIntent.FLAG_IMMUTABLE);
            nb.addAction(android.R.drawable.ic_menu_close_clear_cancel,
                    "Stop autonomy", stopPi);
        }
        try {
            nm.notify(NOTIF_ID, nb.build());
        } catch (Exception ignored) {
            // Notification permission revoked etc.: countdown still
            // available via GET /autonomy; never crash the service.
            return false;
        }
        return true;
    }
}
