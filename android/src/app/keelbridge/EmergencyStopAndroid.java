package app.keelbridge;

// =====================================================================
// ANDROID GLUE -- not part of the JVM-testable logic core.
// Compiled only into the app (needs android.jar); excluded from the
// Lane A harness. All decisions live in EmergencyStop.java; this
// class only binds it to app-private storage + SharedPrefs.
// =====================================================================

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;

/**
 * Binds EmergencyStop to the phone: flag file in app-private storage
 * (getFilesDir()/emergency-stop.json, same pattern as
 * owner-messages.tsv) mirrored into the "keelbridge" SharedPrefs.
 * Either source saying ON means ON: if they ever diverge (partial
 * write, restore from backup), the stop re-asserts itself instead
 * of silently clearing.
 *
 * clearPhysical() must be called ONLY from the in-app toggle in
 * MainActivity. Never from BridgeServer, a workflow, or an SDK path.
 */
public class EmergencyStopAndroid {
    private static EmergencyStop instance;

    private EmergencyStopAndroid() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("keelbridge", Context.MODE_PRIVATE);
    }

    public static synchronized EmergencyStop get(Context ctx) {
        if (instance == null) {
            instance = new EmergencyStop(
                    new File(ctx.getFilesDir(), "emergency-stop.json"));
        }
        return instance;
    }

    /** ON if file or prefs say so; heals divergence toward ON. */
    public static synchronized boolean isOn(Context ctx) {
        EmergencyStop es = get(ctx);
        boolean prefsOn = prefs(ctx).getBoolean("emergency_stop_on", false);
        if (prefsOn && !es.isOn()) {
            es.turnOn("prefs_mirror", "restored from SharedPrefs mirror");
        } else if (es.isOn() && !prefsOn) {
            prefs(ctx).edit().putBoolean("emergency_stop_on", true).apply();
        }
        return es.isOn();
    }

    /** Stop is always free: API, in-app button, notification action. */
    public static synchronized boolean turnOn(Context ctx, String source,
            String reason) {
        boolean transitioned = get(ctx).turnOn(source, reason);
        prefs(ctx).edit().putBoolean("emergency_stop_on", true).apply();
        return transitioned;
    }

    /** PHYSICAL TOGGLE ONLY (MainActivity). Never wire to the API. */
    public static synchronized boolean clearPhysical(Context ctx) {
        boolean transitioned = get(ctx).clearPhysical();
        prefs(ctx).edit().putBoolean("emergency_stop_on", false).apply();
        return transitioned;
    }
}
