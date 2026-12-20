package app.keelbridge;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Rect;
import android.os.Build;
import android.util.DisplayMetrics;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Semantic eyes (KEEL Bridge v1.1, lane C) -- ANDROID GLUE.
 *
 * *** GLUE: Android-only, not JVM-testable. Compile-checked against
 * android.jar; all decisions live in SemanticEyes (pure logic). ***
 *
 * This class only translates: AccessibilityNodeInfo tree -> RawNode tree,
 * and tap verdicts -> gesture dispatch. It deliberately does NOT
 * reference HandsService/BridgeServer types so it compiles standalone;
 * the coordinator wires it in (see INTEGRATION.md):
 *
 *   SemanticGlue.semanticJson(h, sessionId, pro)
 *   SemanticGlue.tapById(h, h::tap, sessionId, elementId)
 *
 * Passing HandsService.tap as the Tapper is load-bearing: that method
 * carries the owner-compose and pill-zone refusals, so a semantic tap
 * can never land where a coordinate tap would be refused. The caller
 * (BridgeServer) must still run the full auth gate first -- token scope,
 * capability profile (eyes.read / hands.tap), emergency stop, TouchGuard
 * pause, transaction guard -- exactly as for /ui and /tap. This glue
 * performs no authorization of its own.
 *
 * Tree walk mirrors HandsService.uiTree()/collect(): root from
 * getRootInActiveWindow(), depth cap 24, bounds normalized 0..1 and
 * rounded to 3 decimals. Raw-node cap is higher (2000) because
 * SemanticEyes applies its own 400-element emission cap after
 * filtering; the walk cap only bounds pathological trees.
 */
public final class SemanticGlue {

    private SemanticGlue() {}

    /** Gesture dispatch; coordinator passes HandsService::tap. */
    public interface Tapper {
        boolean tap(double nx, double ny);
    }

    /**
     * Per-session previous screens for change detection + stale checks.
     * Owned here so BridgeServer needs no new state; bounded inside.
     */
    public static final SemanticEyes.SessionStore SESSIONS =
            new SemanticEyes.SessionStore();

    private static final int MAX_DEPTH = 24;
    private static final int MAX_RAW_NODES = 2000;

    /* ------------------------------------------------------------------ */
    /* Capture.                                                           */
    /* ------------------------------------------------------------------ */

    /** Fresh semantic screen, or null when there is no active window. */
    public static SemanticEyes.Screen capture(AccessibilityService svc) {
        if (svc == null) return null;
        AccessibilityNodeInfo root = svc.getRootInActiveWindow();
        if (root == null) return null;
        int[] s = screenSize(svc);
        SemanticEyes.RawNode raw = toRawTree(root, s[0], s[1]);
        String pkg = root.getPackageName() == null
                ? "" : root.getPackageName().toString();
        return SemanticEyes.build(pkg, raw, System.currentTimeMillis());
    }

    /** AccessibilityNodeInfo tree -> RawNode tree (bounds normalized). */
    public static SemanticEyes.RawNode toRawTree(AccessibilityNodeInfo root,
                                                 int screenW, int screenH) {
        int[] budget = new int[]{MAX_RAW_NODES};
        return convert(root, screenW, screenH, 0, budget);
    }

    private static SemanticEyes.RawNode convert(AccessibilityNodeInfo node,
                                                int screenW, int screenH,
                                                int depth, int[] budget) {
        SemanticEyes.RawNode raw = new SemanticEyes.RawNode();
        if (node == null) return raw;
        raw.className = str(node.getClassName());
        raw.text = str(node.getText());
        raw.desc = str(node.getContentDescription());
        if (Build.VERSION.SDK_INT >= 26) {
            raw.hint = str(node.getHintText());
        }
        raw.viewId = str(node.getViewIdResourceName());
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        raw.bounds = new double[]{
                norm(r.left, screenW), norm(r.top, screenH),
                norm(r.right, screenW), norm(r.bottom, screenH)};
        raw.clickable = node.isClickable();
        raw.editable = node.isEditable();
        raw.scrollable = node.isScrollable();
        raw.enabled = node.isEnabled();
        raw.focused = node.isFocused();
        raw.password = node.isPassword();
        raw.checkable = node.isCheckable();
        raw.checked = node.isChecked();
        raw.selected = node.isSelected();
        raw.longClickable = node.isLongClickable();
        raw.visible = node.isVisibleToUser();
        if (depth < MAX_DEPTH) {
            for (int i = 0; i < node.getChildCount(); i++) {
                if (--budget[0] < 0) break;
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    raw.children.add(
                            convert(child, screenW, screenH, depth + 1, budget));
                }
            }
        }
        return raw;
    }

    private static String str(CharSequence cs) {
        return cs == null ? "" : cs.toString();
    }

    private static double norm(int px, int total) {
        if (total <= 0) return 0;
        return Math.round(1000.0 * px / total) / 1000.0;
    }

    /** Same real-metrics size HandsService.screenSize() uses. */
    private static int[] screenSize(AccessibilityService svc) {
        WindowManager wm = (WindowManager)
                svc.getSystemService(AccessibilityService.WINDOW_SERVICE);
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);
        return new int[]{dm.widthPixels, dm.heightPixels};
    }

    /* ------------------------------------------------------------------ */
    /* Endpoint bodies (coordinator maps ok/stage to HTTP status).        */
    /* ------------------------------------------------------------------ */

    /**
     * GET /semantic body. pro=false omits confidence + changes (free
     * tier); redaction applies either way. No active window mirrors
     * uiTree()'s {ok:false,error:"no active window"} shape.
     */
    public static JSONObject semanticJson(AccessibilityService svc,
                                          String sessionId, boolean pro)
            throws Exception {
        SemanticEyes.Screen screen = capture(svc);
        if (screen == null) {
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("error", "no active window");
            return o;
        }
        SemanticEyes.Changes changes = SESSIONS.observe(sessionId, screen);
        return new JSONObject(SemanticEyes.toJson(screen, changes, pro));
    }

    /**
     * POST /semantic/tap {element_id} body. Re-captures a fresh tree and
     * revalidates the id before dispatching (contract: resolves fresh
     * bounds, refuses stale id). Result shapes:
     *   ok:            {ok:true, element_id, role, bounds, center:[x,y]}
     *   stale:         {ok:false, stage:"stale_element", error, hint}
     *   not tappable:  {ok:false, stage:"not_tappable", error, hint}
     *   gesture refused downstream (pill/compose): {ok:false,
     *     stage:"tap_refused", error:...} -- coordinator should merge
     *     HandsService.consumeRefusal() detail like the /tap path does.
     * Coordinator maps stale/not_tappable to HTTP 409.
     */
    public static JSONObject tapById(AccessibilityService svc, Tapper tapper,
                                     String sessionId, String elementId)
            throws Exception {
        JSONObject o = new JSONObject();
        SemanticEyes.Screen fresh = capture(svc);
        if (fresh == null) {
            o.put("ok", false);
            o.put("stage", "stale_element");
            o.put("error", "no active window");
            o.put("hint", "re-read /semantic when an app is foreground");
            return o;
        }
        SemanticEyes.Screen observed = SESSIONS.previous(sessionId);
        SemanticEyes.TapResolution res =
                SemanticEyes.resolveTap(observed, fresh, elementId);
        // Remember the pre-tap screen either way: the next /semantic
        // diff then describes what the tap changed.
        SESSIONS.observe(sessionId, fresh);
        if (res.verdict == SemanticEyes.TapVerdict.STALE) {
            o.put("ok", false);
            o.put("stage", "stale_element");
            o.put("error", res.reason);
            o.put("hint", "re-read /semantic and tap a current element_id");
            return o;
        }
        if (res.verdict == SemanticEyes.TapVerdict.NOT_TAPPABLE) {
            o.put("ok", false);
            o.put("stage", "not_tappable");
            o.put("error", res.reason);
            o.put("hint", "pick an enabled on-screen element");
            return o;
        }
        SemanticEyes.Element e = res.element;
        boolean ok = tapper != null && tapper.tap(e.centerX(), e.centerY());
        o.put("ok", ok);
        o.put("element_id", e.id);
        o.put("role", e.role);
        JSONArray b = new JSONArray();
        b.put(e.bounds[0]); b.put(e.bounds[1]);
        b.put(e.bounds[2]); b.put(e.bounds[3]);
        o.put("bounds", b);
        JSONArray c = new JSONArray();
        c.put(Math.round(e.centerX() * 1000.0) / 1000.0);
        c.put(Math.round(e.centerY() * 1000.0) / 1000.0);
        o.put("center", c);
        if (!ok) {
            o.put("stage", "tap_refused");
            o.put("error", "gesture refused downstream "
                    + "(pill zone / owner compose / guard)");
        }
        return o;
    }
}
