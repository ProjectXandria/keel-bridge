package app.keelbridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * In-app console windows for the v1.1 platform features. Bottom nav
 * selects HOME / FIREWALL / BUILDER / BLACK BOX / DEVICES. Every
 * window reads and writes the real engines (CapabilityFirewall,
 * WorkflowStore, BlackBox, DeviceIdentity) -- no mock screens.
 * Owner exits stay sacred: plain Activity, back returns home.
 */
public class ConsoleActivity extends Activity {
    public static final String EXTRA_TAB = "tab";
    private static final String[] TABS =
            {"HOME", "FIREWALL", "BUILDER", "BLACK BOX", "DEVICES"};

    private LinearLayout content;
    private Button[] navBtns;
    private int tab = 0;
    private boolean pro;

    // firewall editor state
    private String fwSelected = "observer";
    private final Map<String, Switch> capSwitches = new HashMap<>();

    // builder editor state
    private Map<String, Object> wfEdit;
    private boolean wfIsNew;

    // black box state
    private String bbQuery = "", bbVerdict = "all";
    private int bbPlayIndex = -1;
    private List<BlackBox.Record> bbShown = new ArrayList<>();

    // devices state
    private final List<String> discovered = new ArrayList<>();
    private NsdManager.DiscoveryListener discovery;
    private final Map<String, String> deviceStatus = new HashMap<>();

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        try { V11.init(this); } catch (Throwable ignored) {}
        try { pro = V11.isPro(this); } catch (Throwable t) { pro = false; }
        getWindow().setStatusBarColor(KeelTheme.OBSIDIAN);
        getWindow().setNavigationBarColor(KeelTheme.OBSIDIAN);
        String want = getIntent().getStringExtra(EXTRA_TAB);
        for (int i = 0; i < TABS.length; i++)
            if (TABS[i].equalsIgnoreCase(want == null ? "" : want)) tab = i;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(KeelTheme.OBSIDIAN);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        int pad = KeelTheme.dp(this, 16);
        header.setPadding(pad, KeelTheme.dp(this, 10), pad, KeelTheme.dp(this, 4));
        TextView title = KeelTheme.label(this, "KEEL CONSOLE", 20,
                KeelTheme.AMBER, true);
        title.setLetterSpacing(0.14f);
        header.addView(title, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(KeelTheme.label(this, versionName()
                + (V11.PUBLIC ? (pro ? "  PRO" : "  FREE") : "  PRIVATE"),
                12, KeelTheme.TEAL, true));
        root.addView(header);

        ScrollView scroll = new ScrollView(this);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(pad, KeelTheme.dp(this, 4), pad,
                KeelTheme.dp(this, 28));
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setBackgroundColor(KeelTheme.PANEL);
        nav.setPadding(KeelTheme.dp(this, 4), KeelTheme.dp(this, 6),
                KeelTheme.dp(this, 4), KeelTheme.dp(this, 16));
        navBtns = new Button[TABS.length];
        for (int i = 0; i < TABS.length; i++) {
            final int idx = i;
            Button b = new Button(this);
            b.setText(TABS[i]);
            styleNavLabel(b);
            b.setAllCaps(false);
            b.setMinHeight(KeelTheme.dp(this, 52));
            b.setOnClickListener(v -> { tab = idx; render(); });
            navBtns[i] = b;
            nav.addView(b, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        }
        root.addView(nav);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            root.setPadding(0, insets.getSystemWindowInsetTop(), 0,
                    insets.getSystemWindowInsetBottom());
            return insets;
        });
        setContentView(root);
        render();
    }

    @Override protected void onDestroy() {
        stopDiscovery();
        super.onDestroy();
    }

    private String versionName() {
        try {
            return "v" + getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) { return ""; }
    }

    /** Bottom-nav labels: one line, shrink-to-fit. styleButton's
     *  15sp + 16dp side padding wrapped FIREWALL/BUILDER/DEVICES
     *  mid-word at phone width (2026-12-17 S25 screenshot). */
    private void styleNavLabel(Button b) {
        b.setSingleLine(true);
        b.setMaxLines(1);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setTextSize(10);
        b.setPadding(KeelTheme.dp(this, 2), KeelTheme.dp(this, 10),
                KeelTheme.dp(this, 2), KeelTheme.dp(this, 10));
        b.setAutoSizeTextTypeUniformWithConfiguration(
                8, 10, 1, TypedValue.COMPLEX_UNIT_SP);
    }

    /** Full cause chain: NoClassDefFoundError alone hides its root
     *  (failed static init / verification). Name every link. */
    static String causeChain(Throwable t) {
        StringBuilder sb = new StringBuilder();
        Throwable cur = t;
        for (int depth = 0; cur != null && depth < 8; depth++) {
            if (depth > 0) sb.append("\ncaused by: ");
            sb.append(cur.getClass().getName());
            if (cur.getMessage() != null)
                sb.append(": ").append(cur.getMessage());
            cur = cur.getCause();
        }
        Throwable root = t;
        while (root.getCause() != null) root = root.getCause();
        StackTraceElement[] frames = root.getStackTrace();
        for (int i = 0; i < Math.min(3, frames.length); i++)
            sb.append("\nat ").append(frames[i]);
        return sb.toString();
    }

    private void render() {
        try { pro = V11.isPro(this); } catch (Throwable t) { pro = false; }
        for (int i = 0; i < navBtns.length; i++) {
            KeelTheme.styleButton(this, navBtns[i],
                    i == tab ? KeelTheme.AMBER : KeelTheme.LINE);
            styleNavLabel(navBtns[i]);
        }
        content.removeAllViews();
        capSwitches.clear();
        try {
            switch (tab) {
                case 1: renderFirewall(); break;
                case 2: renderBuilder(); break;
                case 3: renderBlackBox(); break;
                case 4: renderDevices(); break;
                default: renderHome(); break;
            }
        } catch (Throwable t) {
            // Console windows must NEVER crash the app (2026-12-16 live
            // report: Builder exited app, Black Box tap crashed).
            // Show the failure in-window and record it.
            try {
                BlackBoxGlue.record(new BlackBox.Entry().actor("owner")
                        .action("console.error").endpoint("/console")
                        .capability("eyes.read").permissionBasis("owner")
                        .verdict("error").result("fail")
                        .ownerIntervention("none"));
            } catch (Throwable ignored) {}
            content.removeAllViews();
            LinearLayout c = card(KeelTheme.RED);
            c.addView(KeelTheme.label(this, "WINDOW ERROR — app is safe",
                    15, KeelTheme.RED, true));
            c.addView(KeelTheme.body(this, TABS[tab] + " failed to render:\n"
                    + causeChain(t)
                    + "\nPick another window below, or go back. "
                    + "Nothing was changed by this failure."));
            btn("Retry " + TABS[tab], KeelTheme.AMBER, v -> render());
            btn("Back to main controls", KeelTheme.OFF_GREY, v -> finish());
        }
    }

    // ---------------- shared widgets ----------------

    private Button btn(String text, int accent, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        KeelTheme.styleButton(this, b, accent);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = KeelTheme.dp(this, 6);
        content.addView(b, lp);
        return b;
    }

    private Button btnIn(LinearLayout parent, String text, int accent,
                         View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        KeelTheme.styleButton(this, b, accent);
        b.setOnClickListener(l);
        parent.addView(b, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        return b;
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        content.addView(r, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        return r;
    }

    private LinearLayout card(int ring) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        int p = KeelTheme.dp(this, 14);
        c.setPadding(p, p, p, p);
        c.setBackground(KeelTheme.panel(this, KeelTheme.PANEL, ring, 16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = KeelTheme.dp(this, 10);
        content.addView(c, lp);
        return c;
    }

    private EditText field(LinearLayout parent, String hint, String value) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(value == null ? "" : value);
        e.setTextColor(KeelTheme.BONE);
        e.setHintTextColor(KeelTheme.MUTED);
        e.setTextSize(15);
        e.setBackground(KeelTheme.panel(this, KeelTheme.INSET,
                KeelTheme.LINE, 12));
        int p = KeelTheme.dp(this, 12);
        e.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = KeelTheme.dp(this, 6);
        parent.addView(e, lp);
        return e;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    private void upsell(String feature, String what) {
        LinearLayout c = card(KeelTheme.AMBER);
        c.addView(KeelTheme.label(this, "PRO  ·  $30 one-time", 15,
                KeelTheme.AMBER, true));
        c.addView(KeelTheme.body(this, what
                + " Free safety features stay fully working; activate Pro "
                + "on the home window to unlock " + feature + "."));
        Button b = new Button(this);
        b.setText("Go to Pro activation");
        KeelTheme.styleButton(this, b, KeelTheme.AMBER);
        b.setOnClickListener(v -> finish());
        c.addView(b);
    }

    // ---------------- HOME ----------------

    private void renderHome() {
        content.addView(KeelTheme.sectionHeader(this, "CONSOLE"));
        content.addView(KeelTheme.body(this,
                "Four windows over the v1.1 platform. Everything here "
                + "reads and writes the live engines on this phone."));
        BlackBox bb = BlackBoxGlue.blackBox();
        LinearLayout c = card(KeelTheme.TEAL);
        c.addView(KeelTheme.label(this, "THIS PHONE", 14, KeelTheme.TEAL, true));
        DeviceIdentity id = V11.identity();
        c.addView(KeelTheme.body(this,
                (id == null ? Build.MODEL : id.name(Build.MODEL))
                + "  ·  " + Build.MODEL
                + "\nEmergency stop: "
                + (EmergencyStopAndroid.isOn(this) ? "ON — agent blocked"
                        : "off")
                + "\nBlack Box records: " + (bb == null ? "unavailable" : bb.size())
                + "\nProfiles: " + V11.firewall().profileNames().size()
                + "  ·  port " + BridgeServer.PORT));
        btn("Firewall — who may do what", KeelTheme.AMBER,
                v -> { tab = 1; render(); });
        btn("Builder — conditional workflows", KeelTheme.AMBER,
                v -> { tab = 2; render(); });
        btn("Black Box — action recorder", KeelTheme.AMBER,
                v -> { tab = 3; render(); });
        btn("Devices — multi-device network", KeelTheme.AMBER,
                v -> { tab = 4; render(); });
        btn("Back to main controls", KeelTheme.OFF_GREY, v -> finish());
    }

    // ---------------- FIREWALL (per-session, optional) ----------------

    private void renderFirewall() {
        CapabilityFirewall fw = V11.firewall();
        if (fw == null) {
            content.addView(KeelTheme.body(this, "Firewall engine unavailable."));
            return;
        }
        content.addView(KeelTheme.sectionHeader(this, "CAPABILITY FIREWALL"));
        LinearLayout master = card(fw.enabled() ? KeelTheme.AMBER : KeelTheme.LINE);
        Switch toggle = new Switch(this);
        toggle.setText("Per-session firewall (optional)");
        KeelTheme.styleSwitch(this, toggle, KeelTheme.AMBER);
        toggle.setChecked(fw.enabled());
        toggle.setOnCheckedChangeListener((v, on) -> {
            fw.setEnabled(on);
            toast(on ? "Per-session firewall ON — bound profiles now apply"
                    : "Per-session firewall OFF — back to current settings");
            render();
        });
        master.addView(toggle);
        master.addView(KeelTheme.body(this, fw.enabled()
                ? "ON: each agent session gets only the capabilities in "
                  + "the profile you bind to it. Deny always wins."
                : "OFF (default): nothing changes. Your current settings "
                  + "govern exactly as before — autonomy lease, elevated, "
                  + "allowlist, hard-nevers, transaction guard, and "
                  + "emergency stop all stay on. Profiles below are "
                  + "inert until you turn this on and bind one."));
        if (V11.PUBLIC && !pro)
            master.addView(KeelTheme.body(this,
                    "Free includes 1 custom profile when enabled; "
                    + "Pro unlocks unlimited profiles."));

        content.addView(KeelTheme.sectionHeader(this, "PROFILES"));
        for (String name : fw.profileNames()) {
            CapabilityFirewall.Profile p = fw.profile(name);
            int allowed = 0;
            for (String cap : CapabilityFirewall.ALL_CAPABILITIES)
                if (p.allows(cap)) allowed++;
            final String n = name;
            btn((name.equals(fwSelected) ? "● " : "○ ") + name
                    + (p.builtin ? "  (built-in)" : "  (custom)")
                    + "  ·  " + allowed + "/19 allowed",
                    name.equals(fwSelected) ? KeelTheme.AMBER : KeelTheme.LINE,
                    v -> { fwSelected = n; render(); });
        }

        CapabilityFirewall.Profile sel = fw.profile(fwSelected);
        if (sel == null) { fwSelected = "observer"; sel = fw.profile(fwSelected); }
        LinearLayout ed = card(KeelTheme.TEAL);
        ed.addView(KeelTheme.label(this, "EDIT · " + sel.name
                + (sel.builtin ? " (built-in, copy to customize)" : ""),
                15, KeelTheme.TEAL, true));
        EditText nameField = field(ed, "profile name (letters, - _)",
                sel.builtin ? sel.name + "-custom" : sel.name);
        LinearLayout presets = new LinearLayout(this);
        presets.setOrientation(LinearLayout.HORIZONTAL);
        ed.addView(presets);
        for (Map.Entry<String, Set<String>> e : ConsoleModel.presets().entrySet()) {
            final Set<String> caps = e.getValue();
            Button pb = new Button(this);
            pb.setText(e.getKey());
            pb.setTextSize(11);
            KeelTheme.styleButton(this, pb, KeelTheme.TEAL);
            pb.setOnClickListener(v -> {
                for (Map.Entry<String, Switch> s : capSwitches.entrySet())
                    s.getValue().setChecked(caps.contains(s.getKey()));
                nameField.setText(e.getKey());
            });
            presets.addView(pb, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        }
        ed.addView(KeelTheme.body(this,
                "Examples: messaging-safe reads messages but cannot send. "
                + "browse-only browses but cannot purchase. editor-safe "
                + "edits files but cannot delete. Switch OFF = explicit "
                + "deny, and deny wins over allow."));
        Map<String, Boolean> on = ConsoleModel.switchesFromProfile(sel);
        for (String[] group : ConsoleModel.CAP_GROUPS) {
            ed.addView(KeelTheme.sectionHeader(this, group[0].toUpperCase(Locale.US)));
            for (int i = 1; i < group.length; i++) {
                String cap = group[i];
                Switch sw = new Switch(this);
                sw.setText(ConsoleModel.capLabel(cap) + "  (" + cap + ")");
                sw.setTextSize(14);
                KeelTheme.styleSwitch(this, sw, KeelTheme.GREEN);
                sw.setChecked(Boolean.TRUE.equals(on.get(cap)));
                capSwitches.put(cap, sw);
                ed.addView(sw);
            }
        }
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        ed.addView(actions);
        btnIn(actions, "Save profile", KeelTheme.GREEN, v -> {
            Map<String, Boolean> state = new HashMap<>();
            for (Map.Entry<String, Switch> s : capSwitches.entrySet())
                state.put(s.getKey(), s.getValue().isChecked());
            Set<String>[] ad = ConsoleModel.allowDenyFromSwitches(state);
            CapabilityFirewall.PutResult r = fw.putProfile(
                    nameField.getText().toString().trim(), ad[0], ad[1]);
            if (r == CapabilityFirewall.PutResult.OK) {
                fwSelected = nameField.getText().toString().trim();
                toast("Profile saved" + (fw.enabled()
                        ? "" : " (inert until firewall is ON)"));
                render();
            } else if (r == CapabilityFirewall.PutResult.LIMIT_REACHED) {
                toast("Free includes 1 custom profile. Pro = unlimited.");
            } else toast("Save refused: " + r.name());
        });
        if (!sel.builtin) {
            final String del = sel.name;
            btnIn(actions, "Delete", KeelTheme.RED, v ->
                    new AlertDialog.Builder(this)
                            .setTitle("Delete profile " + del + "?")
                            .setMessage("Sessions bound to it will be denied "
                                    + "everything until rebound — never widened.")
                            .setPositiveButton("Delete", (d, w) -> {
                                fw.deleteProfile(del);
                                fwSelected = "observer";
                                render();
                            })
                            .setNegativeButton("Keep", null).show());
        }

        content.addView(KeelTheme.sectionHeader(this, "BIND TO SESSION"));
        LinearLayout bind = card(KeelTheme.LINE);
        bind.addView(KeelTheme.body(this,
                "An agent session identifies itself with the X-Keel-Session "
                + "header. Bind that session id to the selected profile. "
                + "Unbound sessions use your current settings."));
        EditText sessionField = field(bind, "session id, e.g. messenger-bot", "");
        LinearLayout bindRow = new LinearLayout(this);
        bindRow.setOrientation(LinearLayout.HORIZONTAL);
        bind.addView(bindRow);
        btnIn(bindRow, "Bind to " + fwSelected, KeelTheme.AMBER, v -> {
            String sid = sessionField.getText().toString().trim();
            boolean ok = fw.bindSession(sid, fwSelected);
            toast(ok ? "Bound " + sid + " → " + fwSelected
                    + (fw.enabled() ? "" : " (applies when firewall ON)")
                    : "Bind refused: check session id / profile");
        });
        btnIn(bindRow, "Unbind", KeelTheme.OFF_GREY, v -> {
            boolean ok = fw.unbindSession(
                    sessionField.getText().toString().trim());
            toast(ok ? "Unbound" : "No such binding");
        });
    }

    // ---------------- BUILDER ----------------

    private void renderBuilder() {
        content.addView(KeelTheme.sectionHeader(this, "WORKFLOW BUILDER"));
        content.addView(KeelTheme.body(this,
                "Reusable conditional workflows. Every action step passes "
                + "the same native gate as hands: emergency stop, "
                + "per-session firewall (when on), autonomy/elevated, "
                + "transaction guard. Optional layer: nothing runs "
                + "until you create a workflow AND enable it. Templates "
                + "are starting points, never armed automations. "
                + "Approval gates default ON for send/irreversible steps."));
        if (V11.PUBLIC && !pro) {
            upsell("the workflow builder",
                    "Workflows and the builder are Pro. Templates: "
                    + "notification → inspect → classify → draft → "
                    + "approval → send, morning briefing, and file "
                    + "cleanup with approval.");
            return;
        }
        try {
            Class.forName(WorkflowEngine.class.getName(), true,
                    getClassLoader());
        } catch (Throwable t) {
            LinearLayout c = card(KeelTheme.RED);
            c.addView(KeelTheme.label(this,
                    "BUILDER ENGINE FAILED TO LOAD", 15,
                    KeelTheme.RED, true));
            c.addView(KeelTheme.body(this, causeChain(t)
                    + "\nThe workflow engine class would not "
                    + "initialize in this process. Force-stop KEEL "
                    + "Bridge and reopen it; if this panel returns, "
                    + "reinstall the newest build over this one. "
                    + "Screenshot this panel either way. Nothing "
                    + "was changed, no workflow ran."));
            btn("Retry BUILDER", KeelTheme.AMBER, v -> render());
            return;
        }
        WorkflowStore store = V11.workflowStore();
        if (store == null) {
            content.addView(KeelTheme.body(this,
                    "Workflow store unavailable on this phone."));
            return;
        }
        if (wfEdit != null) { renderWorkflowEditor(store); return; }

        content.addView(KeelTheme.sectionHeader(this, "YOUR WORKFLOWS"));
        try {
            List<Map<String, Object>> list = store.listWorkflows();
            if (list.isEmpty())
                content.addView(KeelTheme.body(this,
                        "None yet. Start from a template below."));
            for (Map<String, Object> s : list) {
                final String id = WorkflowEngine.str(s.get("id"));
                Map<String, Object> full = store.getWorkflow(id);
                boolean enabled = ConsoleModel.workflowEnabled(full);
                btn((enabled ? "● " : "○ ") + WorkflowEngine.str(s.get("name"))
                        + "  ·  v" + WorkflowEngine.num(s.get("version"), 1)
                        + "  ·  " + WorkflowEngine.num(s.get("steps"), 0)
                        + " steps" + (enabled ? "" : "  ·  disabled"),
                        KeelTheme.AMBER, v -> {
                            try {
                                wfEdit = store.getWorkflow(id);
                                wfIsNew = false;
                                render();
                            } catch (Exception e) { toast(e.getMessage()); }
                        });
            }
        } catch (Exception e) { toast("List failed: " + e.getMessage()); }

        btn("+ Blank workflow", KeelTheme.GREEN, v -> {
            wfEdit = ConsoleModel.blankWorkflow(
                    "workflow-" + (System.currentTimeMillis() % 100000),
                    "New workflow");
            wfIsNew = true;
            render();
        });

        content.addView(KeelTheme.sectionHeader(this, "TEMPLATE GALLERY"));
        for (String asset : new String[]{
                "template-notification-approval-send.json",
                "template-morning-briefing.json",
                "template-file-cleanup-approval.json"}) {
            try {
                String json = readAsset(asset);
                if (json == null) continue;
                Map<String, Object> t = WorkflowEngine.parseWorkflow(json);
                btn(WorkflowEngine.str(t.get("name")) + "  ·  "
                        + (WorkflowEngine.list(t.get("steps")) == null ? 0 : WorkflowEngine.list(t.get("steps")).size()) + " steps",
                        KeelTheme.TEAL, v -> {
                            Map<String, Object> copy =
                                    WorkflowEngine.Json.deepCopyMap(t);
                            copy.put("id", WorkflowEngine.str(t.get("id"))
                                    .replace("template-", "")
                                    + "-" + (System.currentTimeMillis() % 10000));
                            copy.put("version", 1L);
                            copy.put("enabled", Boolean.FALSE); // template = starting point, not armed
                            wfEdit = copy;
                            wfIsNew = true;
                            render();
                        });
                content.addView(KeelTheme.body(this,
                        WorkflowEngine.str(t.get("description"))));
            } catch (Exception ignored) {}
        }

        content.addView(KeelTheme.sectionHeader(this, "RUN HISTORY"));
        try {
            List<Map<String, Object>> runs = store.listRuns(null, 10);
            if (runs.isEmpty())
                content.addView(KeelTheme.body(this, "No runs yet."));
            for (Map<String, Object> r : runs)
                content.addView(KeelTheme.body(this,
                        fmtTime(WorkflowEngine.num(r.get("started_at"), 0))
                        + "  ·  " + WorkflowEngine.str(r.get("workflow_id"))
                        + "  ·  " + WorkflowEngine.str(r.get("status"))));
        } catch (Exception ignored) {}
    }

    private String readAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) { return null; }
    }

    @SuppressWarnings("unchecked")
    private List<Object> wfSteps() {
        Object s = wfEdit.get("steps");
        if (!(s instanceof List)) {
            s = new ArrayList<>();
            wfEdit.put("steps", s);
        }
        return (List<Object>) s;
    }

    private void renderWorkflowEditor(WorkflowStore store) {
        LinearLayout head = card(KeelTheme.TEAL);
        head.addView(KeelTheme.label(this,
                (wfIsNew ? "NEW WORKFLOW" : "EDIT WORKFLOW")
                + "  ·  v" + WorkflowEngine.num(wfEdit.get("version"), 1),
                15, KeelTheme.TEAL, true));
        EditText nameF = field(head, "workflow name",
                WorkflowEngine.str(wfEdit.get("name")));
        EditText idF = field(head, "workflow id",
                WorkflowEngine.str(wfEdit.get("id")));
        Map<String, Object> trig = WorkflowEngine.map(wfEdit.get("trigger"));
        if (trig == null) { trig = new LinkedHashMap<>(); wfEdit.put("trigger", trig); }
        final Map<String, Object> trigger = trig;
        Button trigBtn = new Button(this);
        trigBtn.setText("Trigger: " + WorkflowEngine.str(trigger.get("type"))
                + "  (tap to change)");
        KeelTheme.styleButton(this, trigBtn, KeelTheme.AMBER);
        trigBtn.setOnClickListener(v -> {
            syncWfHead(nameF, idF);
            trigger.put("type", ConsoleModel.nextOf(ConsoleModel.TRIGGER_TYPES,
                    WorkflowEngine.str(trigger.get("type"))));
            if (trigger.get("match") == null)
                trigger.put("match", new LinkedHashMap<>());
            render();
        });
        head.addView(trigBtn);
        Switch enabledSw = new Switch(this);
        enabledSw.setText("Enabled");
        KeelTheme.styleSwitch(this, enabledSw, KeelTheme.GREEN);
        enabledSw.setChecked(ConsoleModel.workflowEnabled(wfEdit));
        enabledSw.setOnCheckedChangeListener((v, on) ->
                wfEdit.put("enabled", on));
        head.addView(enabledSw);
        head.addView(KeelTheme.body(this,
                "Disabled workflows stay saved but will not run from here "
                + "or from notification triggers. New and template "
                + "workflows start disabled — enabling is your call."));

        content.addView(KeelTheme.sectionHeader(this, "STEP CHAIN"));
        List<Object> steps = wfSteps();
        List<EditText> stepFields = new ArrayList<>();
        for (int i = 0; i < steps.size(); i++) {
            final int idx = i;
            Map<String, Object> step = WorkflowEngine.map(steps.get(i));
            if (step == null) continue;
            LinearLayout c = card(KeelTheme.LINE);
            c.addView(KeelTheme.label(this, (i + 1) + ". "
                    + ConsoleModel.stepSummary(step), 14, KeelTheme.BONE, true));
            String key = ConsoleModel.stepPrimaryKey(
                    WorkflowEngine.str(step.get("type")));
            Object cur = step.get(key);
            EditText f = field(c, key, cur == null ? "" : String.valueOf(cur));
            stepFields.add(f);
            LinearLayout r = new LinearLayout(this);
            r.setOrientation(LinearLayout.HORIZONTAL);
            c.addView(r);
            btnIn(r, "Type: " + WorkflowEngine.str(step.get("type")), KeelTheme.TEAL,
                    v -> {
                        syncWfHead(nameF, idF);
                        syncSteps(stepFields);
                        Map<String, Object> fresh = ConsoleModel.newStep(
                                ConsoleModel.nextOf(ConsoleModel.STEP_TYPES,
                                        WorkflowEngine.str(step.get("type"))),
                                idx + 1);
                        fresh.put("id", step.get("id"));
                        steps.set(idx, fresh);
                        render();
                    });
            btnIn(r, "↑", KeelTheme.OFF_GREY, v -> {
                if (idx == 0) return;
                syncWfHead(nameF, idF); syncSteps(stepFields);
                Object tmp = steps.get(idx - 1);
                steps.set(idx - 1, steps.get(idx));
                steps.set(idx, tmp);
                render();
            });
            btnIn(r, "↓", KeelTheme.OFF_GREY, v -> {
                if (idx >= steps.size() - 1) return;
                syncWfHead(nameF, idF); syncSteps(stepFields);
                Object tmp = steps.get(idx + 1);
                steps.set(idx + 1, steps.get(idx));
                steps.set(idx, tmp);
                render();
            });
            btnIn(r, "✕", KeelTheme.RED, v -> {
                syncWfHead(nameF, idF); syncSteps(stepFields);
                steps.remove(idx);
                render();
            });
        }

        content.addView(KeelTheme.sectionHeader(this, "ADD STEP"));
        LinearLayout addRow = row();
        for (String type : new String[]{"inspect", "classify", "draft", "approval"})
            btnIn(addRow, "+ " + type, KeelTheme.TEAL, v -> {
                syncWfHead(nameF, idF); syncSteps(stepFields);
                steps.add(ConsoleModel.newStep(type, steps.size() + 1));
                render();
            });
        LinearLayout addRow2 = row();
        for (String type : new String[]{"action", "condition", "delay", "notify"})
            btnIn(addRow2, "+ " + type, KeelTheme.TEAL, v -> {
                syncWfHead(nameF, idF); syncSteps(stepFields);
                if ("action".equals(type))
                    steps.add(ConsoleModel.newStep("approval", steps.size() + 1));
                steps.add(ConsoleModel.newStep(type, steps.size() + 1));
                render();
            });

        LinearLayout acts = row();
        btnIn(acts, "Save", KeelTheme.GREEN, v -> {
            syncWfHead(nameF, idF); syncSteps(stepFields);
            List<String> err = WorkflowEngine.validate(wfEdit);
            if (!err.isEmpty()) { toast("Invalid: " + err.get(0)); return; }
            try {
                if (!wfIsNew) wfEdit = WorkflowEngine.bumpVersion(
                        wfEdit, System.currentTimeMillis());
                store.saveWorkflow(wfEdit);
                toast("Workflow saved v"
                        + WorkflowEngine.num(wfEdit.get("version"), 1));
                wfEdit = null;
                render();
            } catch (Exception e) { toast("Save failed: " + e.getMessage()); }
        });
        btnIn(acts, "Run now", KeelTheme.AMBER, v -> {
            syncWfHead(nameF, idF); syncSteps(stepFields);
            if (!ConsoleModel.workflowEnabled(wfEdit)) {
                toast("Workflow is disabled");
                return;
            }
            final String id = WorkflowEngine.str(wfEdit.get("id"));
            try { store.saveWorkflow(wfEdit); }
            catch (Exception e) { toast("Save first: " + e.getMessage()); return; }
            toast("Running… approval steps will wait for you");
            new Thread(() -> {
                String msg;
                try {
                    Object[] r = V11.handle(this, "POST",
                            "/workflows/" + id + "/run",
                            new HashMap<>(), "{}", "admin");
                    msg = "Run finished: HTTP " + r[0];
                } catch (Exception e) { msg = "Run failed: " + e.getMessage(); }
                final String m = msg;
                runOnUiThread(() -> { toast(m); wfEdit = null; render(); });
            }).start();
        });
        btnIn(acts, "Back", KeelTheme.OFF_GREY, v -> { wfEdit = null; render(); });
        if (!wfIsNew)
            btn("Delete workflow (history kept)", KeelTheme.RED, v ->
                    new AlertDialog.Builder(this)
                            .setTitle("Delete this workflow?")
                            .setMessage("Run history and archived versions "
                                    + "stay for audit.")
                            .setPositiveButton("Delete", (d, w) -> {
                                try {
                                    store.deleteWorkflow(
                                            WorkflowEngine.str(wfEdit.get("id")));
                                } catch (Exception ignored) {}
                                wfEdit = null;
                                render();
                            })
                            .setNegativeButton("Keep", null).show());
    }

    private void syncWfHead(EditText nameF, EditText idF) {
        wfEdit.put("name", nameF.getText().toString().trim());
        wfEdit.put("id", idF.getText().toString().trim());
    }

    private void syncSteps(List<EditText> fields) {
        List<Object> steps = wfSteps();
        for (int i = 0; i < Math.min(steps.size(), fields.size()); i++) {
            Map<String, Object> step = WorkflowEngine.map(steps.get(i));
            if (step == null) continue;
            String key = ConsoleModel.stepPrimaryKey(
                    WorkflowEngine.str(step.get("type")));
            String val = fields.get(i).getText().toString();
            if ("ms".equals(key)) {
                try { step.put(key, Long.parseLong(val.trim())); }
                catch (Exception e) { step.put(key, 1000L); }
            } else step.put(key, val);
        }
    }

    // ---------------- BLACK BOX ----------------

    private String fmtTime(long ts) {
        if (ts <= 0) return "—";
        return new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
                .format(new Date(ts));
    }

    private void renderBlackBox() {
        content.addView(KeelTheme.sectionHeader(this, "BLACK BOX"));
        content.addView(KeelTheme.body(this,
                "Hash-chained record of every agent action: time, target "
                + "app, permission used, result, and your interventions. "
                + "No message contents, typed text, tokens, or screenshots "
                + "are ever recorded."));
        BlackBox bb = BlackBoxGlue.blackBox();
        if (bb == null) {
            content.addView(KeelTheme.body(this, "Black Box unavailable."));
            return;
        }
        LinearLayout tools = card(KeelTheme.TEAL);
        EditText search = field(tools, "search action / app / session…", bbQuery);
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        tools.addView(r);
        btnIn(r, "Search", KeelTheme.AMBER, v -> {
            bbQuery = search.getText().toString();
            bbPlayIndex = -1;
            render();
        });
        btnIn(r, "Verdict: " + bbVerdict, KeelTheme.TEAL, v -> {
            bbQuery = search.getText().toString();
            bbVerdict = ConsoleModel.nextOf(
                    new String[]{"all", "allowed", "denied", "blocked",
                            "confirmed", "error"}, bbVerdict);
            render();
        });
        LinearLayout r2 = new LinearLayout(this);
        r2.setOrientation(LinearLayout.HORIZONTAL);
        tools.addView(r2);
        btnIn(r2, "Verify chain", KeelTheme.GREEN, v -> {
            BlackBox.VerifyResult vr = bb.verify();
            toast(vr.ok ? "Chain intact · " + bb.size() + " records"
                    : "CHAIN BROKEN at seq " + vr.badSeq + ": " + vr.detail);
        });
        btnIn(r2, "Export audit report", KeelTheme.AMBER, v -> exportBlackBox(bb));

        bbShown = new ArrayList<>();
        for (BlackBox.Record rec : bb.records())
            if (ConsoleModel.recordMatches(rec, bbQuery, bbVerdict))
                bbShown.add(rec);
        content.addView(KeelTheme.sectionHeader(this,
                "TIMELINE · " + bbShown.size() + " of " + bb.size()));

        if (bbShown.isEmpty()) {
            content.addView(KeelTheme.body(this, bb.size() == 0
                    ? "No agent actions recorded yet. Drive the bridge "
                      + "once and this fills in."
                    : "Nothing matches that search."));
            return;
        }

        // Playback (Pro in public): step through the filtered session.
        if (V11.PUBLIC && !pro) {
            upsell("session playback",
                    "Timeline search and chain verification are free. "
                    + "Step-by-step playback and the signed export are Pro.");
        } else {
            LinearLayout play = card(KeelTheme.AMBER);
            play.addView(KeelTheme.label(this, "SESSION PLAYBACK", 14,
                    KeelTheme.AMBER, true));
            if (bbPlayIndex < 0 || bbPlayIndex >= bbShown.size()) {
                play.addView(KeelTheme.body(this,
                        "Step through these " + bbShown.size()
                        + " records in order."));
            } else {
                BlackBox.Record rec = bbShown.get(bbPlayIndex);
                play.addView(KeelTheme.body(this,
                        "Step " + (bbPlayIndex + 1) + "/" + bbShown.size()
                        + "\n" + recordLine(rec)
                        + "\nScreen hash: " + shortHash(rec.uiHash)
                        + "  ·  chain " + shortHash(rec.hash)));
            }
            LinearLayout pr = new LinearLayout(this);
            pr.setOrientation(LinearLayout.HORIZONTAL);
            play.addView(pr);
            btnIn(pr, "◀ Prev", KeelTheme.OFF_GREY, v -> {
                bbPlayIndex = Math.max(0, bbPlayIndex - 1);
                render();
            });
            btnIn(pr, bbPlayIndex < 0 ? "▶ Play" : "Next ▶", KeelTheme.GREEN,
                    v -> {
                        bbPlayIndex = bbPlayIndex < 0 ? 0
                                : Math.min(bbShown.size() - 1, bbPlayIndex + 1);
                        render();
                    });
            btnIn(pr, "Reset", KeelTheme.OFF_GREY, v -> {
                bbPlayIndex = -1;
                render();
            });
        }

        int from = Math.max(0, bbShown.size() - 60);
        for (int i = bbShown.size() - 1; i >= from; i--) {
            BlackBox.Record rec = bbShown.get(i);
            int ring = "allowed".equals(rec.verdict) ? KeelTheme.LINE
                    : "denied".equals(rec.verdict)
                      || "blocked".equals(rec.verdict)
                      ? KeelTheme.RED : KeelTheme.AMBER;
            LinearLayout c = card(ring);
            c.addView(KeelTheme.body(this, recordLine(rec)));
        }
        if (from > 0)
            content.addView(KeelTheme.body(this,
                    "Showing newest 60 — search to narrow."));
    }

    private String shortHash(String h) {
        return h == null || h.isEmpty() ? "—"
                : h.substring(0, Math.min(12, h.length())) + "…";
    }

    private String recordLine(BlackBox.Record r) {
        StringBuilder sb = new StringBuilder();
        sb.append(fmtTime(r.ts)).append("  #").append(r.seq)
          .append("  ").append(r.action);
        if (r.targetPackage != null && !r.targetPackage.isEmpty())
            sb.append("\nApp: ").append(r.targetPackage);
        sb.append("\nPermission: ").append(r.capability == null || r.capability.isEmpty() ? "—" : r.capability)
          .append("  ·  basis ").append(r.permissionBasis)
          .append("\nVerdict: ").append(r.verdict)
          .append("  ·  result ").append(r.result)
          .append("  ·  ").append(r.durationMs).append("ms");
        if (r.ownerIntervention != null && !"none".equals(r.ownerIntervention)
                && !r.ownerIntervention.isEmpty())
            sb.append("\n★ Owner intervention: ").append(r.ownerIntervention);
        if (r.session != null && !r.session.isEmpty())
            sb.append("\nSession: ").append(r.session);
        return sb.toString();
    }

    private void exportBlackBox(BlackBox bb) {
        if (V11.PUBLIC && !pro) {
            toast("Signed audit export is Pro ($30). Timeline stays free.");
            return;
        }
        try {
            String json = bb.exportJson();
            File dir = getExternalFilesDir(null);
            if (dir == null) dir = getFilesDir();
            File out = new File(dir, "keel-blackbox-audit-"
                    + System.currentTimeMillis() + ".json");
            try (FileOutputStream fos = new FileOutputStream(out)) {
                fos.write(json.getBytes(StandardCharsets.UTF_8));
            }
            Intent share = new Intent(Intent.ACTION_SEND);
            share.setType("application/json");
            share.putExtra(Intent.EXTRA_SUBJECT, "KEEL Bridge audit report");
            share.putExtra(Intent.EXTRA_TEXT, json);
            startActivity(Intent.createChooser(share, "Share audit report"));
            toast("Saved " + out.getName() + " · key "
                    + shortHash(bb.keyFingerprint()));
        } catch (Exception e) {
            toast("Export failed: " + e.getMessage());
        }
    }

    // ---------------- DEVICES ----------------

    private SharedPreferences devicePrefs() {
        return getSharedPreferences("console_devices", MODE_PRIVATE);
    }

    private JSONArray pairedDevices() {
        try {
            return new JSONArray(devicePrefs().getString("devices", "[]"));
        } catch (Exception e) { return new JSONArray(); }
    }

    private void saveDevices(JSONArray arr) {
        devicePrefs().edit().putString("devices", arr.toString()).apply();
    }

    private void renderDevices() {
        content.addView(KeelTheme.sectionHeader(this, "DEVICE NETWORK"));
        DeviceIdentity id = V11.identity();
        LinearLayout self = card(KeelTheme.TEAL);
        self.addView(KeelTheme.label(this, "THIS DEVICE", 14,
                KeelTheme.TEAL, true));
        self.addView(KeelTheme.body(this,
                (id == null ? Build.MODEL : id.name(Build.MODEL))
                + "  ·  " + Build.MODEL
                + "\nID: " + (id == null ? "—" : id.deviceId())
                + "\nPort " + BridgeServer.PORT
                + "  ·  advertising _keelbridge._tcp"
                + "\nEmergency stop: "
                + (EmergencyStopAndroid.isOn(this) ? "ON" : "off")));
        EditText nameF = field(self, "device name",
                id == null ? "" : id.name(Build.MODEL));
        LinearLayout sr = new LinearLayout(this);
        sr.setOrientation(LinearLayout.HORIZONTAL);
        self.addView(sr);
        btnIn(sr, "Rename", KeelTheme.TEAL, v -> {
            try {
                if (id != null) id.setName(nameF.getText().toString());
                toast("Renamed");
                render();
            } catch (Exception e) { toast(e.getMessage()); }
        });
        btnIn(sr, EmergencyStopAndroid.isOn(this)
                        ? "Clear stop (physical)" : "EMERGENCY STOP",
                KeelTheme.RED, v -> {
                    if (EmergencyStopAndroid.isOn(this))
                        EmergencyStopAndroid.clearPhysical(this);
                    else EmergencyStopAndroid.turnOn(this, "owner-console", "");
                    render();
                });

        if (V11.PUBLIC && !pro) {
            upsell("the multi-device network",
                    "Pairing other phones, per-device profiles, and "
                    + "fan-out emergency stop are Pro. This device's "
                    + "own stop above is always free.");
            return;
        }

        content.addView(KeelTheme.sectionHeader(this, "PAIRED DEVICES"));
        JSONArray devices = pairedDevices();
        if (devices.length() == 0)
            content.addView(KeelTheme.body(this,
                    "No other phones paired yet. Discover on this Wi-Fi "
                    + "or add one by address below. Each device keeps "
                    + "its own profile and emergency stop."));
        List<String> profileNames = V11.firewall().profileNames();
        for (int i = 0; i < devices.length(); i++) {
            final int idx = i;
            JSONObject d = devices.optJSONObject(i);
            if (d == null) continue;
            String host = d.optString("host"), name = d.optString("name", host);
            int port = d.optInt("port", BridgeServer.PORT);
            LinearLayout c = card(KeelTheme.LINE);
            c.addView(KeelTheme.label(this, name, 15, KeelTheme.BONE, true));
            c.addView(KeelTheme.body(this, host + ":" + port
                    + "\nProfile: " + d.optString("profile", "full")
                    + "\nStatus: " + deviceStatus.getOrDefault(host, "unknown")));
            LinearLayout r = new LinearLayout(this);
            r.setOrientation(LinearLayout.HORIZONTAL);
            c.addView(r);
            btnIn(r, "Check", KeelTheme.TEAL,
                    v -> probeDevice(host, port));
            btnIn(r, "Profile", KeelTheme.AMBER, v -> {
                String cur = d.optString("profile", "full");
                String next = ConsoleModel.nextOf(
                        profileNames.toArray(new String[0]), cur);
                try {
                    d.put("profile", next);
                    devices.put(idx, d);
                    saveDevices(devices);
                } catch (Exception ignored) {}
                render();
            });
            btnIn(r, "STOP", KeelTheme.RED,
                    v -> remoteStop(host, port, name));
            btnIn(r, "Remove", KeelTheme.OFF_GREY, v -> {
                JSONArray kept = new JSONArray();
                for (int j = 0; j < devices.length(); j++)
                    if (j != idx) kept.put(devices.optJSONObject(j));
                saveDevices(kept);
                render();
            });
        }
        if (devices.length() > 0)
            btn("STOP ALL DEVICES", KeelTheme.RED, v -> {
                for (int i = 0; i < devices.length(); i++) {
                    JSONObject d = devices.optJSONObject(i);
                    if (d != null) remoteStop(d.optString("host"),
                            d.optInt("port", BridgeServer.PORT),
                            d.optString("name", d.optString("host")));
                }
                EmergencyStopAndroid.turnOn(this, "owner-console-fanout", "");
                render();
            });

        content.addView(KeelTheme.sectionHeader(this, "DISCOVER / PAIR"));
        LinearLayout pair = card(KeelTheme.LINE);
        pair.addView(KeelTheme.body(this,
                "Discovery uses mDNS (_keelbridge._tcp) on this network. "
                + "Pairing stores the address here; the other phone still "
                + "enforces its own tokens, allowlist, and stop."));
        LinearLayout dr = new LinearLayout(this);
        dr.setOrientation(LinearLayout.HORIZONTAL);
        pair.addView(dr);
        btnIn(dr, discovery == null ? "Discover" : "Stop discovery",
                KeelTheme.TEAL, v -> {
                    if (discovery == null) startDiscovery();
                    else stopDiscovery();
                    render();
                });
        for (String found : discovered)
            pair.addView(KeelTheme.body(this, "Found: " + found));
        EditText hostF = field(pair, "host / IP, e.g. 192.168.1.40", "");
        EditText portF = field(pair, "port",
                String.valueOf(BridgeServer.PORT));
        EditText codeF = field(pair, "name / pairing code label", "");
        Button add = new Button(this);
        add.setText("Pair device");
        KeelTheme.styleButton(this, add, KeelTheme.GREEN);
        add.setOnClickListener(v -> {
            String err = ConsoleModel.deviceError(
                    hostF.getText().toString(), portF.getText().toString());
            if (err != null) { toast(err); return; }
            try {
                JSONObject d = new JSONObject();
                d.put("host", hostF.getText().toString().trim());
                d.put("port", Integer.parseInt(
                        portF.getText().toString().trim()));
                String label = codeF.getText().toString().trim();
                d.put("name", label.isEmpty()
                        ? hostF.getText().toString().trim() : label);
                d.put("profile", "full");
                JSONArray arr = pairedDevices();
                arr.put(d);
                saveDevices(arr);
                toast("Paired — tap Check to verify");
                render();
            } catch (Exception e) { toast(e.getMessage()); }
        });
        pair.addView(add);
    }

    private void probeDevice(String host, int port) {
        deviceStatus.put(host, "checking…");
        render();
        new Thread(() -> {
            String status;
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(
                        "http://" + host + ":" + port + "/ping")
                        .openConnection();
                c.setConnectTimeout(3000);
                c.setReadTimeout(3000);
                status = "reachable · HTTP " + c.getResponseCode();
                c.disconnect();
            } catch (Exception e) {
                status = "unreachable (" + e.getClass().getSimpleName() + ")";
            }
            deviceStatus.put(host, status);
            runOnUiThread(this::render);
        }).start();
    }

    private void remoteStop(String host, int port, String name) {
        new Thread(() -> {
            String msg;
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(
                        "http://" + host + ":" + port + "/emergency-stop")
                        .openConnection();
                c.setConnectTimeout(3000);
                c.setReadTimeout(3000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                try (OutputStream os = c.getOutputStream()) {
                    os.write("{\"on\":true}".getBytes(StandardCharsets.UTF_8));
                }
                int code = c.getResponseCode();
                msg = code < 300 ? "Stop sent to " + name
                        : name + " refused stop (HTTP " + code
                          + ") — its token gate applies";
                c.disconnect();
            } catch (Exception e) {
                msg = name + " unreachable — stop NOT confirmed";
            }
            final String m = msg;
            runOnUiThread(() -> toast(m));
        }).start();
    }

    private void startDiscovery() {
        try {
            NsdManager nsd = (NsdManager) getSystemService(NSD_SERVICE);
            discovery = new NsdManager.DiscoveryListener() {
                @Override public void onDiscoveryStarted(String t) {}
                @Override public void onDiscoveryStopped(String t) {}
                @Override public void onStartDiscoveryFailed(String t, int e) {
                    runOnUiThread(() -> toast("Discovery failed: " + e));
                }
                @Override public void onStopDiscoveryFailed(String t, int e) {}
                @Override public void onServiceFound(NsdServiceInfo info) {
                    String s = info.getServiceName();
                    runOnUiThread(() -> {
                        if (!discovered.contains(s)) {
                            discovered.add(s);
                            render();
                        }
                    });
                }
                @Override public void onServiceLost(NsdServiceInfo info) {}
            };
            nsd.discoverServices("_keelbridge._tcp",
                    NsdManager.PROTOCOL_DNS_SD, discovery);
            toast("Discovering _keelbridge._tcp…");
        } catch (Exception e) {
            toast("Discovery unavailable: " + e.getMessage());
            discovery = null;
        }
    }

    private void stopDiscovery() {
        if (discovery == null) return;
        try {
            NsdManager nsd = (NsdManager) getSystemService(NSD_SERVICE);
            nsd.stopServiceDiscovery(discovery);
        } catch (Exception ignored) {}
        discovery = null;
    }
}
