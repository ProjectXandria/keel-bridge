package app.keelbridge;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Semantic eyes (KEEL Bridge v1.1, lane C) -- PURE LOGIC, no Android deps.
 *
 * Turns a raw accessibility node tree (supplied by SemanticGlue on device,
 * or synthetic trees in the JVM harness) into the contract model:
 *
 *   GET /semantic -> {package, screen_id, ts, elements:[
 *     {id, role, text, desc, bounds:[x1,y1,x2,y2] normalized 0..1,
 *      clickable, editable, scrollable, enabled, confidence, redacted}],
 *     changes:{added, removed, changed}}
 *
 * Stable element id (contract formula):
 *   "el_" + first16hex(SHA256(package + class + identityText + boundsBucket))
 * where identityText is text, else desc, else hint, and boundsBucket is the
 * element center+size quantized to a 2%-of-screen grid. Consequences, by
 * design:
 *   - sub-bucket jitter (scroll settle, 1px layout shifts) keeps the id;
 *   - a material text change or move produces a NEW id, so diff reports it
 *     as removed+added, while "changed" catches same-id mutations
 *     (enabled/checked/focused toggles, desc edits, sub-bucket moves);
 *   - identical twin elements (same class+text+bucket) are disambiguated
 *     with an occurrence index folded into the hash, in tree order. If one
 *     twin disappears the survivor's id changes -- documented, unavoidable
 *     without a persistent view identity, and tap resolution revalidates
 *     against a fresh tree anyway.
 *   - sensitive fields hash the literal "[redacted]" instead of their text,
 *     so a password/card value never enters an id, screen_id, fingerprint,
 *     diff, or JSON -- and typing in a password field does not churn its id.
 *
 * Redaction: password nodes, editable fields whose label/desc/hint/viewId
 * names a payment/secret concept, and text that itself looks like a card
 * number / long digit secret. Raw sensitive text is dropped at build time;
 * nothing downstream ever sees it.
 *
 * Free/Pro split (contract): basic elements+bounds and tap-by-id are free
 * (safety); change detection + confidence are Pro. toJson(..., pro=false)
 * omits "confidence" and "changes" entirely. Redaction is always on.
 */
public final class SemanticEyes {

    private SemanticEyes() {}

    public static final String REDACTED = "[redacted]";

    /** Bounds-bucket grid: 2% of screen per axis. */
    static final double BUCKET = 0.02;
    /** Fresh-center drift beyond this vs the observed screen = stale. */
    static final double MAX_TAP_DRIFT = 0.08;
    /** Mirror HandsService.collect() caps so /semantic ~ /ui in size. */
    static final int MAX_DEPTH = 24;
    static final int MAX_ELEMENTS = 400;

    /* ------------------------------------------------------------------ */
    /* Input model: one raw accessibility node (glue fills, tests fake).  */
    /* ------------------------------------------------------------------ */

    public static final class RawNode {
        public String className = "";
        public String text = "";
        public String desc = "";
        public String hint = "";
        public String viewId = "";
        /** Normalized [x1,y1,x2,y2], 0..1 (may exceed slightly offscreen). */
        public double[] bounds = new double[]{0, 0, 0, 0};
        public boolean clickable, editable, scrollable, enabled = true;
        public boolean focused, password, checkable, checked, selected;
        public boolean longClickable, visible = true;
        public final List<RawNode> children = new ArrayList<RawNode>();

        public RawNode() {}
        public RawNode(String className, String text, double x1, double y1,
                       double x2, double y2) {
            this.className = className == null ? "" : className;
            this.text = text == null ? "" : text;
            this.bounds = new double[]{x1, y1, x2, y2};
        }
        public RawNode add(RawNode child) { children.add(child); return this; }
        public RawNode desc(String d) { desc = d == null ? "" : d; return this; }
        public RawNode hint(String h) { hint = h == null ? "" : h; return this; }
        public RawNode viewId(String v) { viewId = v == null ? "" : v; return this; }
        public RawNode flags(boolean click, boolean edit, boolean scroll) {
            clickable = click; editable = edit; scrollable = scroll; return this;
        }
    }

    /* ------------------------------------------------------------------ */
    /* Output model.                                                      */
    /* ------------------------------------------------------------------ */

    public static final class Element {
        public final String id;
        public final String role;
        /** Post-redaction. Never raw sensitive text. */
        public final String text;
        public final String desc;
        public final double[] bounds; // normalized [x1,y1,x2,y2]
        public final boolean clickable, editable, scrollable, enabled;
        public final boolean redacted;
        public final double confidence; // 0..1
        // Internal (not serialized): identity/diff/tap bookkeeping.
        public final String className;
        public final String viewId;
        final String fingerprint;

        Element(String id, String role, String text, String desc,
                double[] bounds, boolean clickable, boolean editable,
                boolean scrollable, boolean enabled, boolean redacted,
                double confidence, String className, String viewId,
                String fingerprint) {
            this.id = id; this.role = role; this.text = text; this.desc = desc;
            this.bounds = bounds; this.clickable = clickable;
            this.editable = editable; this.scrollable = scrollable;
            this.enabled = enabled; this.redacted = redacted;
            this.confidence = confidence; this.className = className;
            this.viewId = viewId; this.fingerprint = fingerprint;
        }

        public double centerX() { return (bounds[0] + bounds[2]) / 2.0; }
        public double centerY() { return (bounds[1] + bounds[3]) / 2.0; }
    }

    public static final class Screen {
        public final String packageName;
        public final String screenId;
        public final long ts;
        public final List<Element> elements;
        private final Map<String, Element> byId;

        Screen(String packageName, String screenId, long ts,
               List<Element> elements) {
            this.packageName = packageName; this.screenId = screenId;
            this.ts = ts; this.elements = elements;
            this.byId = new HashMap<String, Element>();
            for (Element e : elements) byId.put(e.id, e);
        }

        public Element find(String elementId) {
            return elementId == null ? null : byId.get(elementId);
        }
    }

    public static final class Changes {
        public final List<String> added = new ArrayList<String>();
        public final List<String> removed = new ArrayList<String>();
        public final List<String> changed = new ArrayList<String>();
        public boolean isEmpty() {
            return added.isEmpty() && removed.isEmpty() && changed.isEmpty();
        }
    }

    /* ------------------------------------------------------------------ */
    /* Build: raw tree -> Screen.                                         */
    /* ------------------------------------------------------------------ */

    public static Screen build(String packageName, RawNode root, long ts) {
        String pkg = packageName == null ? "" : packageName;
        List<Element> out = new ArrayList<Element>();
        Map<String, Integer> seenBase = new HashMap<String, Integer>();
        if (root != null) collect(pkg, root, 0, out, seenBase);
        StringBuilder sb = new StringBuilder(pkg);
        for (Element e : out) sb.append('\n').append(e.id);
        return new Screen(pkg, "scr_" + sha16(sb.toString()), ts, out);
    }

    private static void collect(String pkg, RawNode node, int depth,
                                List<Element> out,
                                Map<String, Integer> seenBase) {
        if (node == null || depth > MAX_DEPTH || out.size() >= MAX_ELEMENTS) {
            return;
        }
        if (isInteresting(node)) {
            out.add(toElement(pkg, node, seenBase));
        }
        for (RawNode child : node.children) {
            if (out.size() >= MAX_ELEMENTS) return;
            collect(pkg, child, depth + 1, out, seenBase);
        }
    }

    /**
     * Wider than HandsService.collect() (text/desc/clickable/editable):
     * scrollable containers and checkables are semantic landmarks too.
     * Invisible or zero-area nodes are not emitted (nothing to tap or
     * read) but their children still are -- containers lie about both.
     */
    static boolean isInteresting(RawNode n) {
        if (!n.visible) return false;
        double w = n.bounds[2] - n.bounds[0];
        double h = n.bounds[3] - n.bounds[1];
        if (w <= 0 || h <= 0) return false;
        return !n.text.isEmpty() || !n.desc.isEmpty() || !n.hint.isEmpty()
                || n.clickable || n.editable || n.scrollable || n.checkable;
    }

    private static Element toElement(String pkg, RawNode n,
                                     Map<String, Integer> seenBase) {
        boolean sensitive = isSensitive(n);
        String text = sensitive && !n.text.isEmpty() ? REDACTED : n.text;
        // desc falls back to hint so an empty field still carries its label;
        // a desc that echoes the secret (or a long digit run) is dropped.
        String desc = !n.desc.isEmpty() ? n.desc : n.hint;
        if ((sensitive && !n.text.isEmpty() && desc.contains(n.text))
                || looksLikeSecret(desc)) {
            desc = REDACTED;
        }
        String role = inferRole(n);
        double[] b = new double[]{
                round3(clamp01(n.bounds[0])), round3(clamp01(n.bounds[1])),
                round3(clamp01(n.bounds[2])), round3(clamp01(n.bounds[3]))};

        String identity = sensitive ? REDACTED
                : !n.text.isEmpty() ? n.text
                : !n.desc.isEmpty() ? n.desc : n.hint;
        String base = pkg + '|' + n.className + '|' + identity + '|'
                + bucket(b[0], b[2]) + ',' + bucket(b[1], b[3]) + ','
                + bucketSize(b[2] - b[0]) + ',' + bucketSize(b[3] - b[1]);
        Integer prior = seenBase.get(base);
        int occurrence = prior == null ? 0 : prior.intValue();
        seenBase.put(base, occurrence + 1);
        String id = "el_" + sha16(occurrence == 0 ? base
                : base + '#' + occurrence);

        String fingerprint = role + '|' + text + '|' + desc + '|'
                + b[0] + ',' + b[1] + ',' + b[2] + ',' + b[3] + '|'
                + n.clickable + n.editable + n.scrollable + n.enabled
                + n.focused + n.checked + n.selected;
        double confidence = confidence(n, role, sensitive, b);
        return new Element(id, role, text, desc, b, n.clickable, n.editable,
                n.scrollable, n.enabled, sensitive, confidence,
                n.className, n.viewId, fingerprint);
    }

    private static long bucket(double lo, double hi) {
        return Math.round(((lo + hi) / 2.0) / BUCKET);
    }

    private static long bucketSize(double size) {
        return Math.round(size / BUCKET);
    }

    /* ------------------------------------------------------------------ */
    /* Role inference.                                                    */
    /* ------------------------------------------------------------------ */

    /**
     * Class-name first (suffix rules cover androidx/material/AppCompat
     * variants: MaterialButton, AppCompatEditText, SwitchCompat...),
     * flag fallback second (Compose surfaces as android.view.View with
     * only flags/text to go on). Order matters: ImageButton before
     * Button/Image, EditText before TextView, CheckBox before generic.
     */
    public static String inferRole(RawNode n) {
        if (n.password) return "password_field";
        String simple = simpleName(n.className);
        if (simple.endsWith("ImageButton") || simple.endsWith("FloatingActionButton")) {
            return "button";
        }
        if (simple.contains("EditText") || simple.equals("TextInputLayout")) {
            return "text_field";
        }
        if (simple.endsWith("CheckBox")) return "checkbox";
        if (simple.endsWith("RadioButton")) return "radio";
        if (simple.contains("Switch") || simple.endsWith("ToggleButton")) {
            return "switch";
        }
        if (simple.endsWith("SeekBar") || simple.contains("Slider")) {
            return "slider";
        }
        if (simple.endsWith("ProgressBar")) return "progress";
        if (simple.endsWith("Spinner") || simple.contains("DropDown")
                || simple.contains("Dropdown")) {
            return "dropdown";
        }
        if (simple.endsWith("Button")) return "button";
        if (simple.endsWith("WebView")) return "webview";
        if (simple.endsWith("RecyclerView") || simple.endsWith("ListView")
                || simple.endsWith("GridView") || simple.contains("ScrollView")
                || simple.endsWith("ViewPager") || simple.endsWith("ViewPager2")) {
            return "scroll_container";
        }
        if (simple.endsWith("ImageView") || simple.endsWith("Image")) {
            return "image";
        }
        if (simple.endsWith("TextView") || simple.endsWith("CheckedTextView")) {
            return n.checkable ? "checkbox" : "text";
        }
        if (simple.endsWith("TabLayout") || simple.contains("BottomNavigation")
                || simple.contains("NavigationBar")) {
            return "navigation";
        }
        if (simple.endsWith("Layout") || simple.endsWith("ViewGroup")
                || simple.endsWith("CardView") || simple.endsWith("Toolbar")) {
            if (n.scrollable) return "scroll_container";
            return n.clickable ? "button" : "container";
        }
        // Flag fallback: unknown/Compose class.
        if (n.editable) return "text_field";
        if (n.checkable) return "checkbox";
        if (n.scrollable) return "scroll_container";
        if (n.clickable) return "button";
        if (!n.text.isEmpty() || !n.desc.isEmpty()) return "text";
        return "element";
    }

    private static String simpleName(String className) {
        if (className == null) return "";
        int dot = className.lastIndexOf('.');
        return dot >= 0 ? className.substring(dot + 1) : className;
    }

    private static boolean classKnown(String className) {
        String s = simpleName(className);
        return s.endsWith("Button") || s.contains("EditText")
                || s.endsWith("CheckBox") || s.endsWith("RadioButton")
                || s.contains("Switch") || s.endsWith("SeekBar")
                || s.endsWith("ProgressBar") || s.endsWith("Spinner")
                || s.endsWith("WebView") || s.endsWith("RecyclerView")
                || s.endsWith("ListView") || s.contains("ScrollView")
                || s.endsWith("ImageView") || s.endsWith("TextView");
        // Layout/ViewGroup deliberately excluded: generic containers
        // earn no known-class confidence even when scrollable/clickable.
    }

    /* ------------------------------------------------------------------ */
    /* Confidence: how much to trust this element as an action target.    */
    /* ------------------------------------------------------------------ */

    static double confidence(RawNode n, String role, boolean sensitive,
                             double[] b) {
        double c;
        if (classKnown(n.className) && !"container".equals(role)
                && !"element".equals(role)) {
            c = 0.85;
        } else if (!"element".equals(role) && !"container".equals(role)) {
            c = 0.60; // role inferred from flags only (e.g. Compose View)
        } else {
            c = 0.35;
        }
        if (!n.text.isEmpty() || !n.desc.isEmpty() || !n.hint.isEmpty()) {
            c += 0.08;
        }
        // Interactive targets outrank passive landmarks.
        if (n.clickable || n.editable || n.checkable) c += 0.05;
        if ("container".equals(role) || "scroll_container".equals(role)) {
            c -= 0.10;
        }
        if (!n.viewId.isEmpty()) c += 0.04;
        if (n.enabled) c += 0.03; else c -= 0.15;
        double w = b[2] - b[0], h = b[3] - b[1];
        if (w < 0.02 || h < 0.01) c -= 0.20;          // too small to tap well
        if (b[0] <= 0.0 || b[1] <= 0.0 || b[2] >= 1.0 || b[3] >= 1.0) {
            c -= 0.05;                                  // clipped by screen edge
        }
        if (sensitive) c -= 0.05;                       // identity text unknown
        if (c < 0.05) c = 0.05;
        if (c > 0.99) c = 0.99;
        return Math.round(c * 100.0) / 100.0;
    }

    /* ------------------------------------------------------------------ */
    /* Sensitive-field detection + redaction.                             */
    /* ------------------------------------------------------------------ */

    /**
     * Phrases matched against tokenized label text (desc/hint/viewId and,
     * for non-editable nodes, the text itself). Token matching keeps
     * "shipping"/"opinion" from tripping "pin", and "gift card" from
     * tripping "card number".
     */
    private static final String[] SENSITIVE_PHRASES = {
            "password", "passcode", "passphrase", "pin code", "otp",
            "one time code", "verification code", "security code",
            "card number", "credit card", "debit card", "cvv", "cvc",
            "card expiry", "expiry date", "expiration date",
            "social security", "ssn", "bank account", "account number",
            "routing number", "iban", "swift code", "secret key",
            "api key", "private key", "seed phrase", "recovery code",
    };

    public static boolean isSensitive(RawNode n) {
        if (n.password) return true;
        String label = (n.desc + ' ' + n.hint + ' ' + n.viewId)
                .toLowerCase(Locale.US);
        if (containsSensitivePhrase(label)) {
            // A label naming a secret only redacts fields that can hold
            // one, or nodes whose own text is the value. A static
            // "Card number" caption keeps its text (it IS the label).
            if (n.editable) return true;
            if (!n.text.isEmpty() && looksLikeSecret(n.text)) return true;
            if (!n.text.isEmpty() && !n.desc.isEmpty()
                    && !n.text.equals(n.desc) && n.clickable == false
                    && containsSensitivePhrase(n.text.toLowerCase(Locale.US))
                    == false && digitCount(n.text) >= 4) {
                return true;
            }
            return false;
        }
        // Unlabeled value that is itself secret-shaped (card number
        // rendered as plain text, long digit run in a field).
        if (!n.text.isEmpty() && looksLikeSecret(n.text)) return true;
        return false;
    }

    private static boolean containsSensitivePhrase(String lower) {
        String tokens = ' ' + lower.replaceAll("[^a-z0-9]+", " ").trim() + ' ';
        for (String phrase : SENSITIVE_PHRASES) {
            if (tokens.contains(' ' + phrase + ' ')) return true;
        }
        return false;
    }

    /**
     * Secret-shaped value: 13-19 digit card-number run (spaces/dashes
     * allowed), or a bare digit run of 9+ (account/SSN-ish). Short
     * numbers (prices, counts, years, OTP-length 6) are left alone
     * unless a label already marked the field sensitive.
     */
    static boolean looksLikeSecret(String s) {
        if (s == null || s.isEmpty()) return false;
        String digits = s.replaceAll("[^0-9]", "");
        if (digits.length() < 9) return false;
        String stripped = s.replaceAll("[0-9 \\-]", "");
        if (!stripped.isEmpty()) return false; // prose containing digits
        return digits.length() <= 19;
    }

    private static int digitCount(String s) {
        int c = 0;
        for (int i = 0; i < s.length(); i++) {
            if (Character.isDigit(s.charAt(i))) c++;
        }
        return c;
    }

    /* ------------------------------------------------------------------ */
    /* Change detection.                                                  */
    /* ------------------------------------------------------------------ */

    public static Changes diff(Screen prev, Screen curr) {
        Changes ch = new Changes();
        if (curr == null) return ch;
        if (prev == null) {
            for (Element e : curr.elements) ch.added.add(e.id);
            return ch;
        }
        for (Element e : curr.elements) {
            Element before = prev.find(e.id);
            if (before == null) ch.added.add(e.id);
            else if (!before.fingerprint.equals(e.fingerprint)) {
                ch.changed.add(e.id);
            }
        }
        for (Element e : prev.elements) {
            if (curr.find(e.id) == null) ch.removed.add(e.id);
        }
        return ch;
    }

    /**
     * Per-session previous-screen store for GET /semantic change
     * detection ("vs previous call for session", contract). Bounded;
     * eldest session evicted. Thread-safe: BridgeServer is multi-client.
     */
    public static final class SessionStore {
        private static final int MAX_SESSIONS = 32;
        private final LinkedHashMap<String, Screen> prev =
                new LinkedHashMap<String, Screen>();

        /** Diff vs this session's previous screen, then remember curr. */
        public synchronized Changes observe(String sessionId, Screen curr) {
            String key = sessionId == null || sessionId.isEmpty()
                    ? "default" : sessionId;
            Changes ch = diff(prev.get(key), curr);
            prev.remove(key);
            prev.put(key, curr);
            while (prev.size() > MAX_SESSIONS) {
                String eldest = prev.keySet().iterator().next();
                prev.remove(eldest);
            }
            return ch;
        }

        public synchronized Screen previous(String sessionId) {
            String key = sessionId == null || sessionId.isEmpty()
                    ? "default" : sessionId;
            return prev.get(key);
        }

        public synchronized int size() { return prev.size(); }
    }

    /* ------------------------------------------------------------------ */
    /* Stale-id tap resolution.                                           */
    /* ------------------------------------------------------------------ */

    public enum TapVerdict { OK, STALE, NOT_TAPPABLE }

    public static final class TapResolution {
        public final TapVerdict verdict;
        /** Fresh element when verdict is OK; null otherwise. */
        public final Element element;
        public final String reason;

        TapResolution(TapVerdict v, Element e, String reason) {
            this.verdict = v; this.element = e; this.reason = reason;
        }
    }

    /**
     * Resolve an element_id against a FRESH screen before tapping.
     * Refuses (STALE -> HTTP 409 stage:"stale_element") when the id is
     * absent from the fresh tree, the foreground package changed since
     * the id was observed, or the element drifted materially. Refuses
     * NOT_TAPPABLE for disabled / degenerate / offscreen-center targets.
     * observed may be null (id minted by another session): then only
     * fresh-tree presence + tappability are checked.
     */
    public static TapResolution resolveTap(Screen observed, Screen fresh,
                                           String elementId) {
        if (fresh == null) {
            return new TapResolution(TapVerdict.STALE, null,
                    "no active window");
        }
        if (elementId == null || elementId.isEmpty()) {
            return new TapResolution(TapVerdict.STALE, null,
                    "missing element_id");
        }
        if (observed != null
                && !observed.packageName.equals(fresh.packageName)) {
            return new TapResolution(TapVerdict.STALE, null,
                    "foreground package changed: " + observed.packageName
                            + " -> " + fresh.packageName);
        }
        Element e = fresh.find(elementId);
        if (e == null) {
            return new TapResolution(TapVerdict.STALE, null,
                    "element_id not present in current screen; "
                            + "re-read /semantic");
        }
        if (observed != null) {
            Element before = observed.find(elementId);
            if (before != null) {
                double dx = e.centerX() - before.centerX();
                double dy = e.centerY() - before.centerY();
                if (Math.sqrt(dx * dx + dy * dy) > MAX_TAP_DRIFT) {
                    return new TapResolution(TapVerdict.STALE, null,
                            "element moved materially since observed");
                }
            }
        }
        if (!e.enabled) {
            return new TapResolution(TapVerdict.NOT_TAPPABLE, null,
                    "element is disabled");
        }
        double w = e.bounds[2] - e.bounds[0];
        double h = e.bounds[3] - e.bounds[1];
        if (w <= 0 || h <= 0 || e.centerX() < 0 || e.centerX() > 1
                || e.centerY() < 0 || e.centerY() > 1) {
            return new TapResolution(TapVerdict.NOT_TAPPABLE, null,
                    "element has no on-screen tap point");
        }
        return new TapResolution(TapVerdict.OK, e, "ok");
    }

    /* ------------------------------------------------------------------ */
    /* JSON serialization (contract shape; hand-rolled so logic stays     */
    /* dependency-free on JVM and Android alike).                         */
    /* ------------------------------------------------------------------ */

    public static String toJson(Screen screen, Changes changes, boolean pro) {
        StringBuilder sb = new StringBuilder(4096);
        sb.append("{\"ok\":true");
        sb.append(",\"package\":").append(jsonString(screen.packageName));
        sb.append(",\"screen_id\":").append(jsonString(screen.screenId));
        sb.append(",\"ts\":").append(screen.ts);
        sb.append(",\"elements\":[");
        boolean first = true;
        for (Element e : screen.elements) {
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"id\":").append(jsonString(e.id));
            sb.append(",\"role\":").append(jsonString(e.role));
            sb.append(",\"text\":").append(jsonString(e.text));
            sb.append(",\"desc\":").append(jsonString(e.desc));
            sb.append(",\"bounds\":[")
                    .append(num(e.bounds[0])).append(',')
                    .append(num(e.bounds[1])).append(',')
                    .append(num(e.bounds[2])).append(',')
                    .append(num(e.bounds[3])).append(']');
            sb.append(",\"clickable\":").append(e.clickable);
            sb.append(",\"editable\":").append(e.editable);
            sb.append(",\"scrollable\":").append(e.scrollable);
            sb.append(",\"enabled\":").append(e.enabled);
            if (pro) sb.append(",\"confidence\":").append(num(e.confidence));
            sb.append(",\"redacted\":").append(e.redacted);
            sb.append('}');
        }
        sb.append(']');
        if (pro && changes != null) {
            sb.append(",\"changes\":{");
            appendIdList(sb, "added", changes.added);
            sb.append(',');
            appendIdList(sb, "removed", changes.removed);
            sb.append(',');
            appendIdList(sb, "changed", changes.changed);
            sb.append('}');
        }
        sb.append('}');
        return sb.toString();
    }

    private static void appendIdList(StringBuilder sb, String key,
                                     List<String> ids) {
        sb.append(jsonString(key)).append(":[");
        boolean first = true;
        for (String id : ids) {
            if (!first) sb.append(',');
            first = false;
            sb.append(jsonString(id));
        }
        sb.append(']');
    }

    static String jsonString(String s) {
        if (s == null) return "\"\"";
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private static String num(double v) {
        if (v == Math.floor(v)) return String.valueOf((long) v);
        return String.valueOf(Math.round(v * 1000.0) / 1000.0);
    }

    /* ------------------------------------------------------------------ */
    /* Small helpers.                                                     */
    /* ------------------------------------------------------------------ */

    private static double clamp01(double v) {
        // Bounds may legitimately sit partly offscreen; clamp for output
        // and bucketing so ids stay in a sane grid.
        if (v < 0) return 0;
        if (v > 1) return 1;
        return v;
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }

    static String sha16(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                sb.append(String.format(Locale.US, "%02x", digest[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            // SHA-256 is guaranteed on JVM + Android; unreachable.
            throw new IllegalStateException(e);
        }
    }
}
