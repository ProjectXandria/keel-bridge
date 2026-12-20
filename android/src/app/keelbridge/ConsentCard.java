package app.keelbridge;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Consent cards (v0.10.0): Your agent asks on the phone, the owner's finger
 * decides. One card at a time, overlay above everything (same
 * accessibility-overlay type as the touch guard pill), Approve/Deny
 * buttons, timeout = denied. The API can only create and poll; it can
 * never answer its own card. This is the physical-consent surface for
 * sends/installs/deletes during autonomy.
 */
public class ConsentCard {
    private static ConsentCard instance;
    private static final AtomicLong SEQ = new AtomicLong(1);

    private final Context ctx;
    private final WindowManager wm;
    private final Handler main = new Handler(Looper.getMainLooper());
    private View card;
    private volatile long currentId = 0;
    private volatile String status = "none"; // pending|approved|denied|timeout
    private volatile String title = "";
    private volatile long decidedMs = 0;
    private Runnable expiry;

    private ConsentCard(Context ctx) {
        this.ctx = ctx;
        this.wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
    }

    public static synchronized ConsentCard attach(Context ctx) {
        if (instance == null) instance = new ConsentCard(ctx);
        return instance;
    }
    public static ConsentCard get() { return instance; }

    public JSONObject request(String titleIn, String detail, long timeoutMs) {
        timeoutMs = Math.max(5000, Math.min(600000, timeoutMs));
        if ("pending".equals(status)) {
            try {
                JSONObject o = stateJson();
                o.put("ok", false); o.put("stage", "consent");
                o.put("error", "a consent card is already pending");
                return o;
            } catch (Exception e) { return new JSONObject(); }
        }
        currentId = SEQ.getAndIncrement();
        title = titleIn;
        status = "pending";
        decidedMs = 0;
        final long id = currentId;
        final long tmo = timeoutMs;
        main.post(() -> show(id, titleIn, detail, tmo));
        try {
            JSONObject o = stateJson();
            o.put("ok", true);
            o.put("timeout_ms", timeoutMs);
            return o;
        } catch (Exception e) { return new JSONObject(); }
    }

    public JSONObject stateJson() throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("consent_id", currentId);
        o.put("status", status);
        o.put("title", title);
        o.put("decided_ms", decidedMs);
        return o;
    }

    private void show(long id, String titleIn, String detail, long timeoutMs) {
        dismiss();
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        box.setPadding(pad, pad, pad, pad);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(20));
        bg.setColor(Color.argb(242, 16, 14, 10));
        bg.setStroke(dp(2), KeelTheme.AMBER);
        box.setBackground(bg);

        TextView t = new TextView(ctx);
        t.setText("Your agent asks: " + titleIn);
        t.setTextColor(Color.WHITE);
        t.setTextSize(18);
        box.addView(t);

        TextView d = new TextView(ctx);
        d.setText(detail);
        d.setTextColor(Color.argb(255, 200, 215, 220));
        d.setTextSize(15);
        d.setPadding(0, dp(8), 0, dp(14));
        box.addView(d);

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button deny = new Button(ctx);
        deny.setText("Deny");
        deny.setOnClickListener(v -> decide(id, "denied"));
        Button approve = new Button(ctx);
        approve.setText("Approve");
        approve.setOnClickListener(v -> decide(id, "approved"));
        row.addView(deny, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(approve, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(row);

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                Build.VERSION.SDK_INT >= 26
                        ? WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                        : WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        lp.y = dp(90);
        lp.setTitle("keel-consent-card");
        try {
            wm.addView(box, lp);
            card = box;
        } catch (Exception e) {
            status = "denied";
            decidedMs = System.currentTimeMillis();
            return;
        }
        expiry = () -> decide(id, "timeout");
        main.postDelayed(expiry, timeoutMs);
    }

    private void decide(long id, String verdict) {
        if (id != currentId || !"pending".equals(status)) return;
        status = verdict;
        decidedMs = System.currentTimeMillis();
        BridgeEvents.emit("consent", verdict + ": " + title);
        BridgeEvents.audit("consent", verdict + ": " + title);
        if (expiry != null) main.removeCallbacks(expiry);
        dismiss();
    }

    private void dismiss() {
        if (card != null) {
            try { wm.removeView(card); } catch (Exception ignored) {}
            card = null;
        }
    }

    private int dp(int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}
