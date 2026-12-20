package app.keelbridge;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Pure-Java model helpers for the in-app console windows.
 *  No Android deps: JVM-harness testable. UI lives in ConsoleActivity. */
public final class ConsoleModel {
    private ConsoleModel() {}

    /** Capability groups for the firewall editor, contract order. */
    public static final String[][] CAP_GROUPS = {
        {"Eyes", "eyes.read", "eyes.screen", "notifications.read"},
        {"Hands", "hands.tap", "hands.type", "hands.swipe", "hands.launch"},
        {"Messages", "messages.read", "messages.send"},
        {"Files", "files.read", "files.write", "files.delete"},
        {"Browse + money", "browser.browse", "purchases.make", "account.change"},
        {"Power", "autonomy.run", "elevated.use", "workflows.run", "device.admin"},
    };

    public static final String[] CAP_LABELS = {
        "Read screen structure", "See screenshots", "Read notifications",
        "Tap", "Type", "Swipe / scroll", "Launch apps",
        "Read messages", "Send messages",
        "Read files", "Write / edit files", "Delete files",
        "Browse the web", "Make purchases", "Change accounts",
        "Run autonomy", "Use elevated", "Run workflows", "Device admin",
    };

    /** Flat capability list in group order (== contract set). */
    public static List<String> groupedCaps() {
        List<String> out = new ArrayList<>();
        for (String[] g : CAP_GROUPS)
            for (int i = 1; i < g.length; i++) out.add(g[i]);
        return out;
    }

    public static String capLabel(String cap) {
        List<String> caps = groupedCaps();
        int i = caps.indexOf(cap);
        return i >= 0 && i < CAP_LABELS.length ? CAP_LABELS[i] : cap;
    }

    /** Owner presets: read-not-send, browse-not-buy, edit-not-delete. */
    public static Map<String, Set<String>> presets() {
        Map<String, Set<String>> m = new LinkedHashMap<>();
        m.put("messaging-safe", set("eyes.read", "eyes.screen",
                "messages.read", "notifications.read", "browser.browse"));
        m.put("browse-only", set("eyes.read", "eyes.screen", "browser.browse",
                "hands.tap", "hands.swipe", "hands.type", "hands.launch"));
        m.put("editor-safe", set("eyes.read", "eyes.screen", "files.read",
                "files.write", "hands.tap", "hands.type"));
        m.put("observer-plus", set("eyes.read", "eyes.screen", "messages.read",
                "files.read", "notifications.read"));
        return m;
    }

    private static Set<String> set(String... v) {
        Set<String> s = new LinkedHashSet<>();
        for (String x : v) s.add(x);
        return s;
    }

    /** Switch state -> allow/deny sets. OFF is an explicit deny so
     *  deny-wins is visible and persisted, never implicit. */
    public static Set<String>[] allowDenyFromSwitches(Map<String, Boolean> on) {
        Set<String> allow = new LinkedHashSet<>(), deny = new LinkedHashSet<>();
        for (String cap : CapabilityFirewall.ALL_CAPABILITIES) {
            if (Boolean.TRUE.equals(on.get(cap))) allow.add(cap);
            else deny.add(cap);
        }
        @SuppressWarnings("unchecked")
        Set<String>[] out = new Set[]{allow, deny};
        return out;
    }

    public static Map<String, Boolean> switchesFromProfile(
            CapabilityFirewall.Profile p) {
        Map<String, Boolean> on = new LinkedHashMap<>();
        for (String cap : CapabilityFirewall.ALL_CAPABILITIES)
            on.put(cap, p != null && p.allows(cap));
        return on;
    }

    // ---------------- workflows ----------------

    public static final String[] STEP_TYPES = {
        "inspect", "classify", "draft", "approval", "action",
        "condition", "delay", "notify"};

    public static final String[] TRIGGER_TYPES = {
        "manual", "notification", "schedule", "event"};

    /** Primary editable text field per step type. */
    public static String stepPrimaryKey(String type) {
        switch (type == null ? "" : type) {
            case "inspect": return "source";
            case "classify": return "input";
            case "draft": return "template";
            case "approval": return "prompt";
            case "action": return "action";
            case "condition": return "if";
            case "delay": return "ms";
            case "notify": return "body";
            default: return "text";
        }
    }

    public static String stepSummary(Map<String, Object> step) {
        if (step == null) return "";
        String type = WorkflowEngine.str(step.get("type"));
        Object v = step.get(stepPrimaryKey(type));
        String s = v == null ? "" : String.valueOf(v);
        if (s.length() > 90) s = s.substring(0, 90) + "…";
        return type + (s.isEmpty() ? "" : " · " + s);
    }

    public static Map<String, Object> newStep(String type, int n) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("id", type + "-" + n);
        s.put("type", type);
        switch (type) {
            case "inspect": s.put("source", "notification"); break;
            case "classify":
                s.put("input", "{{trigger.title}} {{trigger.text}}");
                s.put("default_category", "general");
                s.put("rules", new ArrayList<>());
                break;
            case "draft": s.put("template", "Draft reply: {{trigger.title}}"); break;
            case "approval":
                s.put("prompt", "Approve this step?");
                s.put("category", "workflow");
                break;
            case "action":
                s.put("action", "notify_owner");
                s.put("capability", "workflows.run");
                s.put("requires_approval", Boolean.TRUE);
                s.put("params", new LinkedHashMap<>());
                break;
            case "condition":
                s.put("if", "exists(trigger.title)");
                s.put("then", new ArrayList<>());
                s.put("else", new ArrayList<>());
                break;
            case "delay": s.put("ms", 1000L); break;
            case "notify":
                s.put("title", "KEEL Bridge");
                s.put("body", "Workflow update");
                s.put("channel", "owner");
                break;
            default: break;
        }
        return s;
    }

    public static Map<String, Object> blankWorkflow(String id, String name) {
        Map<String, Object> wf = new LinkedHashMap<>();
        wf.put("id", id);
        wf.put("name", name);
        wf.put("version", 1L);
        wf.put("schema_version", 1L);
        wf.put("enabled", Boolean.FALSE); // opt-in: nothing auto-runs
        Map<String, Object> trig = new LinkedHashMap<>();
        trig.put("type", "manual");
        trig.put("match", new LinkedHashMap<>());
        wf.put("trigger", trig);
        List<Object> steps = new ArrayList<>();
        steps.add(newStep("inspect", 1));
        steps.add(newStep("approval", 2));
        steps.add(newStep("notify", 3));
        wf.put("steps", steps);
        wf.put("on_error", "stop");
        return wf;
    }

    public static boolean workflowEnabled(Map<String, Object> wf) {
        Object e = wf == null ? null : wf.get("enabled");
        // Optional layer: absent flag = disabled. Owner enables explicitly.
        return e instanceof Boolean && (Boolean) e;
    }

    // ---------------- black box ----------------

    public static boolean recordMatches(BlackBox.Record r, String query,
                                        String verdict) {
        if (r == null) return false;
        if (verdict != null && !verdict.isEmpty() && !"all".equals(verdict)
                && !verdict.equals(r.verdict)) return false;
        if (query == null || query.trim().isEmpty()) return true;
        String q = query.trim().toLowerCase();
        String hay = (r.action + " " + r.endpoint + " " + r.targetPackage
                + " " + r.capability + " " + r.session + " " + r.actor
                + " " + r.verdict + " " + r.result + " "
                + r.ownerIntervention).toLowerCase();
        return hay.contains(q);
    }

    // ---------------- devices ----------------

    /** Validate owner-entered device address. Returns error or null. */
    public static String deviceError(String host, String portText) {
        if (host == null || host.trim().isEmpty()) return "host is empty";
        String h = host.trim();
        if (h.contains(" ") || h.contains("/") || h.contains("@"))
            return "host must be an IP or hostname, no spaces or path";
        int port;
        try { port = Integer.parseInt(portText.trim()); }
        catch (Exception e) { return "port must be a number"; }
        if (port < 1 || port > 65535) return "port out of range";
        return null;
    }

    public static String nextOf(String[] options, String current) {
        for (int i = 0; i < options.length; i++)
            if (options[i].equals(current))
                return options[(i + 1) % options.length];
        return options[0];
    }
}
