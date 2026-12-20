package app.keelbridge;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.util.Log;

import java.util.Map;

/**
 * DeviceIdentityNsd -- Android glue for DeviceIdentity (lane D, v1.1).
 * Kept separate from DeviceIdentity.java so the identity logic stays
 * JVM-testable with zero Android deps. This file compiles against
 * android.jar (verified in-lane) but only RUNS on a device.
 *
 * Responsibilities:
 *  - SharedPreferences-backed DeviceIdentity.Store (app-private).
 *  - mDNS/NSD advertisement of _keelbridge._tcp while the bridge server
 *    is running, so SDK coordinators on the LAN can discover the phone.
 *
 * Manifest / permissions (coordinator, both trees):
 *  - No new permission is required for NsdManager registerService on
 *    modern Android. (CHANGE_WIFI_MULTICAST_STATE is only needed for
 *    holding a WifiManager.MulticastLock, which NSD does not require;
 *    some OEM builds historically needed it for discovery, not
 *    advertising. Do not add it unless a device proves otherwise.)
 *  - Advertising reveals presence + device name + model + stable id to
 *    the LAN. That is the point of discovery, but it is still owner
 *    data: gate advertise() behind an owner-visible setting, default
 *    ON only while the bridge server itself is running (the server
 *    being up already implies the owner started it), and stop
 *    advertising when the server stops. Never advertise a token.
 *
 * Lifecycle (coordinator wires into BridgeService/BridgeServer):
 *    DeviceIdentityNsd nsd = new DeviceIdentityNsd(context, identity, port);
 *    nsd.advertise();   // after server socket is listening
 *    nsd.stop();        // when server stops / service destroyed
 * Registration is async; failures are logged, never fatal -- discovery
 * is a convenience, the registry-file path works without it.
 */
public final class DeviceIdentityNsd {

    private static final String TAG = "KeelBridgeNsd";
    private static final String PREFS_NAME = "keelbridge_identity";

    /** SharedPreferences store: app-private, survives restarts/updates,
     *  cleared only with app data (which correctly mints a new id). */
    public static final class SharedPrefsStore implements DeviceIdentity.Store {
        private final SharedPreferences prefs;

        public SharedPrefsStore(Context context) {
            this.prefs = context.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        }

        @Override public String get(String key) {
            return prefs.getString(key, null);
        }

        @Override public void put(String key, String value) {
            // commit(), not apply(): the device_id must be durable before
            // it is ever advertised or returned, or a crash between mint
            // and flush would silently change identity on next boot.
            prefs.edit().putString(key, value).commit();
        }
    }

    /** "Manufacturer Model" as shown in /ping's device field today. */
    public static String modelName() {
        String mfr = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim();
        String model = Build.MODEL == null ? "" : Build.MODEL.trim();
        if (mfr.isEmpty()) return model;
        if (model.toLowerCase().startsWith(mfr.toLowerCase())) return model;
        return mfr + " " + model;
    }

    /** Convenience factory used by BridgeServer integration. */
    public static DeviceIdentity identity(Context context) {
        return new DeviceIdentity(new SharedPrefsStore(context));
    }

    // ------------------------------------------------------------ advertise

    private final Context context;
    private final DeviceIdentity identity;
    private final int port;
    private NsdManager.RegistrationListener listener;
    private boolean registered;

    public DeviceIdentityNsd(Context context, DeviceIdentity identity, int port) {
        this.context = context.getApplicationContext();
        this.identity = identity;
        this.port = port;
    }

    /** Start advertising _keelbridge._tcp. Idempotent. */
    public synchronized void advertise() {
        if (registered) return;
        NsdManager nsd = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
        if (nsd == null) {
            Log.w(TAG, "NSD service unavailable; discovery advertisement skipped");
            return;
        }
        String model = modelName();
        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName(identity.serviceName(model));
        info.setServiceType(DeviceIdentity.SERVICE_TYPE);
        info.setPort(port);
        for (Map.Entry<String, String> e : identity.txtRecord(model).entrySet()) {
            info.setAttribute(e.getKey(), e.getValue());
        }
        listener = new NsdManager.RegistrationListener() {
            @Override public void onServiceRegistered(NsdServiceInfo serviceInfo) {
                // Android may rename on collision ("... (2)"). Harmless:
                // coordinators key on the TXT id, not the instance name.
                Log.i(TAG, "advertising " + serviceInfo.getServiceName()
                        + " " + DeviceIdentity.SERVICE_TYPE + " port " + port);
            }
            @Override public void onRegistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
                Log.w(TAG, "NSD registration failed: " + errorCode);
                synchronized (DeviceIdentityNsd.this) { registered = false; }
            }
            @Override public void onServiceUnregistered(NsdServiceInfo serviceInfo) {
                Log.i(TAG, "NSD advertisement stopped");
            }
            @Override public void onUnregistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
                Log.w(TAG, "NSD unregistration failed: " + errorCode);
            }
        };
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener);
            registered = true;
        } catch (RuntimeException e) {
            // Discovery must never take the bridge down with it.
            Log.w(TAG, "NSD registerService threw", e);
            registered = false;
        }
    }

    /** Stop advertising. Idempotent; safe to call from onDestroy. */
    public synchronized void stop() {
        if (!registered || listener == null) return;
        NsdManager nsd = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
        if (nsd != null) {
            try {
                nsd.unregisterService(listener);
            } catch (RuntimeException e) {
                Log.w(TAG, "NSD unregisterService threw", e);
            }
        }
        registered = false;
        listener = null;
    }

    public synchronized boolean isAdvertising() {
        return registered;
    }
}
