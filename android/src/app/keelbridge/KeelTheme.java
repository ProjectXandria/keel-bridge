package app.keelbridge;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.Switch;
import android.widget.TextView;

/**
 * KEEL visual identity (public beta redesign): amber-on-obsidian instrument panel.
 * Presentation only -- no behavior, gates, or semantics live here.
 * Palette: obsidian ground, amber/gold primary, bone-white text,
 * teal secondary. State language everywhere: green = armed/live,
 * amber = caution/paused, red = danger/elevated, grey = off.
 */
public final class KeelTheme {
    private KeelTheme() {}

    public static final int OBSIDIAN = Color.rgb(10, 9, 6);
    public static final int PANEL    = Color.rgb(22, 19, 16);
    public static final int PANEL_HI = Color.rgb(32, 27, 20);
    public static final int INSET    = Color.rgb(13, 11, 8);
    public static final int LINE     = Color.rgb(62, 52, 36);
    public static final int AMBER    = Color.rgb(255, 179, 64);
    public static final int GOLD     = Color.rgb(255, 205, 110);
    public static final int EMBER    = Color.rgb(255, 122, 41);
    public static final int TEAL     = Color.rgb(46, 230, 200);
    public static final int BONE     = Color.rgb(242, 234, 216);
    public static final int MUTED    = Color.rgb(196, 182, 152);
    public static final int GREEN    = Color.rgb(52, 224, 122);
    public static final int RED      = Color.rgb(255, 77, 77);
    public static final int OFF_GREY = Color.rgb(122, 113, 96);

    public static int dp(Context c, int v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    /** Rounded panel with a hairline instrument edge. */
    public static GradientDrawable panel(Context c, int fill, int stroke,
                                         int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(c, radiusDp));
        g.setColor(fill);
        g.setStroke(Math.max(1, dp(c, 1)), stroke);
        return g;
    }

    /** Dark-glass pill/button surface with a state-colored ring. */
    public static GradientDrawable glass(Context c, int ring, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(c, radiusDp));
        g.setColor(Color.argb(232, 16, 14, 10));
        g.setStroke(dp(c, 2), ring);
        return g;
    }

    /** Chunky instrument button: dark panel, amber edge, bone text,
     *  pressed state flashes the accent. Min height 52dp. */
    public static void styleButton(Context c, Button b, int accent) {
        GradientDrawable normal = panel(c, PANEL_HI, accent, 14);
        GradientDrawable pressed = panel(c, Color.rgb(52, 40, 20), GOLD, 14);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_pressed}, pressed);
        states.addState(new int[]{}, normal);
        b.setBackground(states);
        b.setTextColor(BONE);
        b.setTextSize(15);
        b.setAllCaps(false);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setMinHeight(dp(c, 52));
        b.setPadding(dp(c, 16), dp(c, 10), dp(c, 16), dp(c, 10));
        b.setStateListAnimator(null);
    }

    /** Big physical-feeling toggle: amber thumb when on, grey when
     *  off; track tints to match. Label stays bone, never grey. */
    public static void styleSwitch(Context c, Switch s, int onColor) {
        s.setTextColor(BONE);
        s.setTextSize(17);
        s.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        s.setMinHeight(dp(c, 56));
        s.setPadding(dp(c, 4), dp(c, 6), dp(c, 4), dp(c, 6));
        int[][] states = {{android.R.attr.state_checked}, {}};
        s.setThumbTintList(new ColorStateList(states,
                new int[]{onColor, OFF_GREY}));
        s.setTrackTintList(new ColorStateList(states,
                new int[]{Color.argb(150, Color.red(onColor),
                        Color.green(onColor), Color.blue(onColor)),
                        Color.rgb(58, 52, 42)}));
    }

    public static void styleCheckBox(Context c, CheckBox box) {
        box.setTextColor(BONE);
        box.setTextSize(15);
        box.setMinHeight(dp(c, 48));
        box.setButtonTintList(new ColorStateList(
                new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{RED, OFF_GREY}));
    }

    public static TextView label(Context c, String text, float sp,
                                 int color, boolean mono) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setTypeface(mono ? Typeface.MONOSPACE
                : Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    /** Section header: amber mono caps with a leading tick mark. */
    public static TextView sectionHeader(Context c, String text) {
        TextView t = label(c, "// " + text, 15, AMBER, true);
        t.setLetterSpacing(0.12f);
        t.setPadding(0, dp(c, 26), 0, dp(c, 6));
        return t;
    }

    public static TextView body(Context c, String text) {
        TextView t = label(c, text, 14, MUTED, false);
        t.setLineSpacing(0, 1.25f);
        return t;
    }

    /** One-line plain-English consequence under a dangerous switch. */
    public static TextView consequence(Context c, String text, int color) {
        TextView t = label(c, text, 13, color, false);
        t.setLineSpacing(0, 1.25f);
        t.setPadding(dp(c, 4), 0, dp(c, 4), dp(c, 8));
        return t;
    }
}
