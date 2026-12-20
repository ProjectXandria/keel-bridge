package app.keelbridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

/**
 * Boot auto-start (v0.11.0): if the owner enabled it in the app, the
 * bridge resurrects after reboot instead of dying silently. Default
 * off; physical toggle only, like everything else that matters.
 */
public class BootReceiver extends BroadcastReceiver {
    public static boolean enabled(Context ctx) {
        return ctx.getSharedPreferences("keelbridge", Context.MODE_PRIVATE)
                .getBoolean("boot_start", false);
    }
    public static void setEnabled(Context ctx, boolean on) {
        ctx.getSharedPreferences("keelbridge", Context.MODE_PRIVATE)
                .edit().putBoolean("boot_start", on).apply();
    }

    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        if (!enabled(ctx)) return;
        BridgeEvents.init(ctx);
        BridgeEvents.emit("boot", "auto-starting bridge");
        BridgeEvents.audit("boot", "auto-start");
        Intent i = new Intent(ctx, BridgeService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
        } catch (Exception e) {
            BridgeEvents.audit("boot", "start failed: " + e.getMessage());
        }
    }
}
