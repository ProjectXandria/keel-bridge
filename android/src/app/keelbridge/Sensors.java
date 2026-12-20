package app.keelbridge;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;
import android.location.LocationManager;

import org.json.JSONObject;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Sensor node (v0.11.0): location, accelerometer, light, compass
 * heading from rotation vector, plus pickup detection — a still phone
 * that suddenly moves while the guard is up means the owner grabbed
 * it, so the guard pauses before KEEL fights a human hand.
 */
public class Sensors {
    private static Sensors instance;
    private final Context ctx;
    private final SensorManager sm;
    private volatile float[] accel = new float[3];
    private volatile float light = -1;
    private volatile float heading = -1;
    private volatile double lastJerk = 0;
    private long stillSinceMs = System.currentTimeMillis();
    private boolean pickupArmed = false;

    private Sensors(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.sm = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
    }

    public static synchronized Sensors start(Context ctx) {
        if (instance == null) {
            instance = new Sensors(ctx);
            instance.register();
        }
        return instance;
    }
    public static Sensors get() { return instance; }

    private void register() {
        if (sm == null) return;
        SensorEventListener l = new SensorEventListener() {
            @Override public void onSensorChanged(SensorEvent e) {
                if (e.sensor.getType() == Sensor.TYPE_ACCELEROMETER) {
                    double dx = e.values[0] - accel[0];
                    double dy = e.values[1] - accel[1];
                    double dz = e.values[2] - accel[2];
                    lastJerk = Math.sqrt(dx * dx + dy * dy + dz * dz);
                    accel = e.values.clone();
                    long now = System.currentTimeMillis();
                    if (lastJerk < 0.15) {
                        if (now - stillSinceMs > 3000) pickupArmed = true;
                    } else {
                        if (pickupArmed && lastJerk > 4.5) onPickup();
                        stillSinceMs = now;
                        pickupArmed = false;
                    }
                } else if (e.sensor.getType() == Sensor.TYPE_LIGHT) {
                    light = e.values[0];
                } else if (e.sensor.getType() == Sensor.TYPE_ROTATION_VECTOR) {
                    float[] r = new float[9];
                    SensorManager.getRotationMatrixFromVector(r, e.values);
                    float[] orient = new float[3];
                    SensorManager.getOrientation(r, orient);
                    heading = (float) Math.toDegrees(orient[0]);
                    if (heading < 0) heading += 360;
                }
            }
            @Override public void onAccuracyChanged(Sensor s, int a) {}
        };
        registerType(l, Sensor.TYPE_ACCELEROMETER);
        registerType(l, Sensor.TYPE_LIGHT);
        registerType(l, Sensor.TYPE_ROTATION_VECTOR);
    }

    private void registerType(SensorEventListener l, int type) {
        Sensor s = sm.getDefaultSensor(type);
        if (s != null) sm.registerListener(l, s, SensorManager.SENSOR_DELAY_UI);
    }

    private void onPickup() {
        BridgeEvents.emit("pickup", "phone grabbed");
        TouchGuard g = TouchGuard.get();
        if (g != null && g.isGuarding()) {
            // Owner's hand wins, always. Pause is physical here: the
            // grab itself is the owner's signal.
            g.pause(true);
            BridgeEvents.audit("pickup", "guard auto-paused");
        }
    }

    public JSONObject snapshot() throws Exception {
        JSONObject o = new JSONObject();
        o.put("accel", new org.json.JSONArray(
                new double[]{accel[0], accel[1], accel[2]}));
        o.put("light_lux", light);
        o.put("heading_deg", heading);
        Location loc = lastLocation();
        if (loc != null) {
            o.put("lat", loc.getLatitude());
            o.put("lon", loc.getLongitude());
            o.put("accuracy_m", loc.getAccuracy());
            o.put("location_ms", loc.getTime());
        } else {
            o.put("location", "unavailable (permission or no fix)");
        }
        return o;
    }

    public Location lastLocation() {
        try {
            LocationManager lm = (LocationManager)
                    ctx.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return null;
            Location best = null;
            for (String provider : lm.getProviders(true)) {
                try {
                    Location l = lm.getLastKnownLocation(provider);
                    if (l != null && (best == null || l.getTime() > best.getTime()))
                        best = l;
                } catch (SecurityException ignored) {}
            }
            return best;
        } catch (Exception e) { return null; }
    }
}
