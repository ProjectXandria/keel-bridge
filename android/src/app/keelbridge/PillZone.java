package app.keelbridge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Pill zone registry (v0.11.5): the structural fix for hands tapping
 * the guard pill in a loop. TouchGuard registers the live normalized
 * bounds of the pill cluster (pill, push-to-talk, keyboard buttons);
 * HandsService refuses any gesture whose point or path intersects a
 * registered zone (plus a caller-supplied margin) BEFORE dispatch, so
 * an agent gesture can never land on the owner's Pause button no matter
 * how stale the frame it was planned from is.
 *
 * Pure Java, no Android imports, so it is harness-testable off-device.
 * All coordinates are normalized 0..1 fractions of the display.
 * Margins are per-axis because a dp is a different fraction of width
 * than of height on a non-square panel.
 */
public final class PillZone {
    private PillZone() {}

    /** One named normalized rect. x1<=x2, y1<=y2 after construction. */
    public static final class Zone {
        public final String name;
        public final double x1, y1, x2, y2;
        public Zone(String name, double x1, double y1, double x2, double y2) {
            this.name = name == null ? "" : name;
            this.x1 = Math.min(x1, x2);
            this.y1 = Math.min(y1, y2);
            this.x2 = Math.max(x1, x2);
            this.y2 = Math.max(y1, y2);
        }
    }

    private static List<Zone> zones = Collections.emptyList();

    /** Replace the whole registry (TouchGuard recomputes all bounds
     *  at once whenever the cluster moves or resizes). */
    public static synchronized void setZones(List<Zone> next) {
        zones = next == null ? Collections.<Zone>emptyList()
                : Collections.unmodifiableList(new ArrayList<>(next));
    }

    public static synchronized void clear() {
        zones = Collections.emptyList();
    }

    /** Snapshot of the current zones (unmodifiable copy semantics:
     *  the list is replaced, never mutated, on setZones/clear). */
    public static synchronized List<Zone> zones() {
        return zones;
    }

    private static boolean inside(Zone z, double nx, double ny,
                                  double marginX, double marginY) {
        return nx >= z.x1 - marginX && nx <= z.x2 + marginX
                && ny >= z.y1 - marginY && ny <= z.y2 + marginY;
    }

    /** First zone containing the point (margin-expanded), or null. */
    public static Zone checkPoint(double nx, double ny,
                                  double marginX, double marginY) {
        for (Zone z : zones()) {
            if (inside(z, nx, ny, marginX, marginY)) return z;
        }
        return null;
    }

    /** First zone the polyline touches (margin-expanded), or null.
     *  Each segment is sampled densely (step <= 0.004 normalized) so
     *  a fast swipe crossing the pill between its endpoints is still
     *  caught. A single-point path is a point check. */
    public static Zone checkPath(double[][] pts,
                                 double marginX, double marginY) {
        if (pts == null || pts.length == 0) return null;
        List<Zone> zs = zones();
        if (zs.isEmpty()) return null;
        for (Zone z : zs) {
            if (pathHits(z, pts, marginX, marginY)) return z;
        }
        return null;
    }

    /** Multi-stroke variant: first zone any of the paths touches. */
    public static Zone checkPaths(double[][][] paths,
                                  double marginX, double marginY) {
        if (paths == null) return null;
        for (double[][] p : paths) {
            Zone hit = checkPath(p, marginX, marginY);
            if (hit != null) return hit;
        }
        return null;
    }

    private static boolean pathHits(Zone z, double[][] pts,
                                    double marginX, double marginY) {
        for (int i = 0; i < pts.length; i++) {
            double ax = pts[i][0], ay = pts[i][1];
            if (inside(z, ax, ay, marginX, marginY)) return true;
            if (i + 1 >= pts.length) break;
            double bx = pts[i + 1][0], by = pts[i + 1][1];
            double len = Math.hypot(bx - ax, by - ay);
            int steps = Math.max(1, (int) Math.ceil(len / 0.004));
            for (int s = 1; s < steps; s++) {
                double f = (double) s / steps;
                if (inside(z, ax + (bx - ax) * f, ay + (by - ay) * f,
                        marginX, marginY)) return true;
            }
        }
        return false;
    }
}
