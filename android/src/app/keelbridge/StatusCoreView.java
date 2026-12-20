package app.keelbridge;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;

/**
 * Status core (public beta): canvas-drawn instrument gauges for the main
 * screen. Concentric arcs -- outer autonomy lease, then guard,
 * hands, screen -- around a bridge pin mark.
 * Pure presentation: state is pushed in by MainActivity.refresh(),
 * redraw happens only on state change. No animation loop, no
 * battery burn; the guarding "pulse" is a static bright edge.
 */
public class StatusCoreView extends View {
    private final Paint arc = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);

    private boolean bridgeOn, handsOn, screenOn, elevatedOn;
    private int guardState = TouchGuard.OFF;
    private float leaseFrac = 0f; // 0..1 of autonomy lease remaining
    private String centerLine = "OFFLINE";

    public StatusCoreView(Context c) {
        super(c);
        arc.setStyle(Paint.Style.STROKE);
        arc.setStrokeCap(Paint.Cap.ROUND);
        fill.setStyle(Paint.Style.FILL);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTypeface(Typeface.MONOSPACE);
    }

    public void setState(boolean bridge, boolean hands, boolean screen,
                         int guard, boolean elevated, float lease,
                         String center) {
        bridgeOn = bridge; handsOn = hands; screenOn = screen;
        guardState = guard; elevatedOn = elevated;
        leaseFrac = Math.max(0f, Math.min(1f, lease));
        centerLine = center == null ? "" : center;
        invalidate();
    }

    @Override protected void onMeasure(int wSpec, int hSpec) {
        int w = MeasureSpec.getSize(wSpec);
        int h = KeelTheme.dp(getContext(), 232);
        setMeasuredDimension(w, h);
    }

    private void ring(Canvas cv, float cx, float cy, float r,
                      float frac, int color, float widthDp) {
        RectF box = new RectF(cx - r, cy - r, cx + r, cy + r);
        arc.setStrokeWidth(KeelTheme.dp(getContext(), (int) widthDp));
        arc.setColor(Color.rgb(44, 38, 28)); // track
        cv.drawArc(box, -90, 360, false, arc);
        if (frac > 0.005f) {
            arc.setColor(color);
            cv.drawArc(box, -90, 360 * frac, false, arc);
        }
    }

    @Override protected void onDraw(Canvas cv) {
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f - KeelTheme.dp(getContext(), 8);
        float unit = Math.min(getWidth(), getHeight()) / 2f;

        // Outer: autonomy lease (amber; red edge if elevated armed).
        ring(cv, cx, cy, unit * 0.92f, leaseFrac,
                elevatedOn ? KeelTheme.RED : KeelTheme.AMBER, 7);
        // Guard: full ring green guarding, half amber paused.
        float guardFrac = guardState == TouchGuard.GUARDING ? 1f
                : guardState == TouchGuard.PAUSED ? 0.5f : 0f;
        ring(cv, cx, cy, unit * 0.78f, guardFrac,
                guardState == TouchGuard.GUARDING
                        ? KeelTheme.GREEN : KeelTheme.AMBER, 6);
        // Hands + screen: two half arcs.
        ring(cv, cx, cy, unit * 0.65f, handsOn ? 0.5f : 0f,
                KeelTheme.TEAL, 6);
        RectF sb = new RectF(cx - unit * 0.65f, cy - unit * 0.65f,
                cx + unit * 0.65f, cy + unit * 0.65f);
        if (screenOn) {
            arc.setStrokeWidth(KeelTheme.dp(getContext(), 6));
            arc.setColor(KeelTheme.GOLD);
            cv.drawArc(sb, 90, 180, false, arc);
        }

        // Core disc.
        fill.setColor(KeelTheme.INSET);
        cv.drawCircle(cx, cy, unit * 0.52f, fill);
        arc.setStrokeWidth(KeelTheme.dp(getContext(), 1));
        arc.setColor(KeelTheme.LINE);
        cv.drawCircle(cx, cy, unit * 0.52f, arc);

        drawPin(cv, cx, cy - unit * 0.10f, unit * 0.34f);

        text.setColor(bridgeOn ? KeelTheme.GREEN : KeelTheme.OFF_GREY);
        text.setTextSize(KeelTheme.dp(getContext(), 11));
        text.setLetterSpacing(0.10f);
        cv.drawText(centerLine, cx, cy + unit * 0.34f, text);
        text.setColor(KeelTheme.MUTED);
        text.setTextSize(KeelTheme.dp(getContext(), 10));
        cv.drawText("YOUR THUMB WINS", cx, cy + unit * 0.47f, text);
    }

    /** Bone-white pin silhouette with amber neck stripes and
     *  two hollow eyes -- the haunted pin, drawn not shipped. */
    private void drawPin(Canvas cv, float cx, float cy, float h) {
        float w = h * 0.42f;
        Path p = new Path();
        p.moveTo(cx - w * 0.32f, cy - h * 0.5f);
        p.cubicTo(cx - w * 0.34f, cy - h * 0.28f,
                cx - w * 0.20f, cy - h * 0.16f,
                cx - w * 0.30f, cy - h * 0.02f);
        p.cubicTo(cx - w * 0.52f, cy + h * 0.18f,
                cx - w * 0.50f, cy + h * 0.42f,
                cx - w * 0.34f, cy + h * 0.5f);
        p.lineTo(cx + w * 0.34f, cy + h * 0.5f);
        p.cubicTo(cx + w * 0.50f, cy + h * 0.42f,
                cx + w * 0.52f, cy + h * 0.18f,
                cx + w * 0.30f, cy - h * 0.02f);
        p.cubicTo(cx + w * 0.20f, cy - h * 0.16f,
                cx + w * 0.34f, cy - h * 0.28f,
                cx + w * 0.32f, cy - h * 0.5f);
        p.cubicTo(cx + w * 0.16f, cy - h * 0.58f,
                cx - w * 0.16f, cy - h * 0.58f,
                cx - w * 0.32f, cy - h * 0.5f);
        p.close();
        fill.setColor(KeelTheme.BONE);
        cv.drawPath(p, fill);
        // Neck stripes.
        fill.setColor(KeelTheme.EMBER);
        cv.drawRect(cx - w * 0.30f, cy - h * 0.20f,
                cx + w * 0.30f, cy - h * 0.13f, fill);
        cv.drawRect(cx - w * 0.32f, cy - h * 0.09f,
                cx + w * 0.32f, cy - h * 0.03f, fill);
        // Hollow eyes.
        fill.setColor(KeelTheme.OBSIDIAN);
        float er = h * 0.045f;
        cv.drawCircle(cx - w * 0.16f, cy + h * 0.14f, er, fill);
        cv.drawCircle(cx + w * 0.16f, cy + h * 0.14f, er, fill);
    }
}
