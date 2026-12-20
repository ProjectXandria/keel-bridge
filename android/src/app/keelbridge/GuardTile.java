package app.keelbridge;

import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Quick Settings tile (v0.11.0): guard toggle one swipe away.
 * Tap cycles off -> guarding -> paused -> guarding; the pill remains
 * the primary control, this is the shortcut. Physical tap only, so
 * resume from here is owner-sovereign like the pill.
 */
public class GuardTile extends TileService {
    @Override public void onStartListening() { refresh(); }

    @Override public void onClick() {
        TouchGuard g = TouchGuard.get();
        if (g == null || HandsService.instance == null) { refresh(); return; }
        if (g.state() == TouchGuard.OFF) g.arm(true);
        else if (g.state() == TouchGuard.GUARDING) g.pause(true);
        else g.resume(true);
        refresh();
    }

    private void refresh() {
        Tile t = getQsTile();
        if (t == null) return;
        TouchGuard g = TouchGuard.get();
        int state = g == null ? TouchGuard.OFF : g.state();
        t.setLabel("KEEL Bridge guard");
        if (Build.VERSION.SDK_INT >= 29) {
            t.setSubtitle(state == TouchGuard.GUARDING ? "Agent driving"
                    : state == TouchGuard.PAUSED ? "Paused — your screen" : "Off");
        }
        t.setState(state == TouchGuard.OFF ? Tile.STATE_INACTIVE : Tile.STATE_ACTIVE);
        t.updateTile();
    }
}
