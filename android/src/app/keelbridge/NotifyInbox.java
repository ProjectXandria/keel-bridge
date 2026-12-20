package app.keelbridge;

import android.app.Notification;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Notification inbox (v0.10.0): closes the background-DM blind spot.
 * Enabled only by the owner in system Settings (Notification access),
 * revocable there instantly. In-memory ring of the last 100, title +
 * text truncated, token-authenticated API reads only. Nothing is
 * persisted, nothing leaves the phone except through the bridge.
 */
public class NotifyInbox extends NotificationListenerService {
    public static volatile NotifyInbox instance;
    private static final int CAP = 100;
    private static final Deque<JSONObject> RING = new ArrayDeque<>();

    @Override public void onListenerConnected() { instance = this; }
    @Override public void onListenerDisconnected() { instance = null; }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        try {
            Notification n = sbn.getNotification();
            Bundle ex = n.extras;
            JSONObject o = new JSONObject();
            o.put("ms", sbn.getPostTime());
            o.put("package", sbn.getPackageName());
            o.put("title", trunc(String.valueOf(ex.getCharSequence(Notification.EXTRA_TITLE))));
            CharSequence text = ex.getCharSequence(Notification.EXTRA_BIG_TEXT);
            if (text == null) text = ex.getCharSequence(Notification.EXTRA_TEXT);
            o.put("text", trunc(String.valueOf(text)));
            o.put("ongoing", sbn.isOngoing());
            BridgeEvents.emit("notification",
                    sbn.getPackageName() + ": " + o.optString("title"));
            synchronized (RING) {
                RING.addLast(o);
                while (RING.size() > CAP) RING.removeFirst();
            }
        } catch (Exception ignored) {}
    }

    private static String trunc(String s) {
        if (s == null || "null".equals(s)) return "";
        return s.length() > 500 ? s.substring(0, 500) : s;
    }

    public static JSONObject listJson(String pkgFilter, int limit) throws Exception {
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("listener", instance != null ? "on" : "off (enable Notification access in Settings)");
        JSONArray arr = new JSONArray();
        synchronized (RING) {
            int skipped = 0;
            for (JSONObject o : RING) {
                if (pkgFilter != null && !pkgFilter.isEmpty()
                        && !pkgFilter.equals(o.optString("package"))) continue;
                arr.put(o);
            }
            while (arr.length() > limit) arr.remove(0);
        }
        out.put("notifications", arr);
        out.put("count", arr.length());
        return out;
    }

    public static void clear() { synchronized (RING) { RING.clear(); } }
}
