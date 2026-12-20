package app.keelbridge;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.widget.RemoteViews;

/**
 * Home-screen widget (v0.11.0): guard state at a glance, tap cycles
 * off -> guarding -> paused -> guarding. Physical tap, owner-sovereign.
 */
public class GuardWidget extends AppWidgetProvider {
    public static final String ACTION_TOGGLE = "app.keelbridge.WIDGET_TOGGLE";

    @Override
    public void onUpdate(Context ctx, AppWidgetManager mgr, int[] ids) {
        for (int id : ids) mgr.updateAppWidget(id, views(ctx));
    }

    @Override
    public void onReceive(Context ctx, Intent intent) {
        super.onReceive(ctx, intent);
        if (ACTION_TOGGLE.equals(intent.getAction())) {
            TouchGuard g = TouchGuard.get();
            if (g != null && HandsService.instance != null) {
                if (g.state() == TouchGuard.OFF) g.arm(true);
                else if (g.state() == TouchGuard.GUARDING) g.pause(true);
                else g.resume(true);
            }
            AppWidgetManager mgr = AppWidgetManager.getInstance(ctx);
            int[] ids = mgr.getAppWidgetIds(new ComponentName(ctx, GuardWidget.class));
            for (int id : ids) mgr.updateAppWidget(id, views(ctx));
        }
    }

    private RemoteViews views(Context ctx) {
        RemoteViews rv = new RemoteViews(ctx.getPackageName(), R.layout.widget_guard);
        TouchGuard g = TouchGuard.get();
        int state = g == null ? TouchGuard.OFF : g.state();
        rv.setTextViewText(R.id.widget_state,
                state == TouchGuard.GUARDING ? "Agent driving — tap to pause"
                        : state == TouchGuard.PAUSED ? "Paused — tap to start agent"
                        : "Guard off — tap to arm");
        Intent i = new Intent(ctx, GuardWidget.class);
        i.setAction(ACTION_TOGGLE);
        PendingIntent pi = PendingIntent.getBroadcast(ctx, 0, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        rv.setOnClickPendingIntent(R.id.widget_title, pi);
        rv.setOnClickPendingIntent(R.id.widget_state, pi);
        return rv;
    }
}
