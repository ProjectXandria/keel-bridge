package app.keelbridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.text.InputType;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;

public class MainActivity extends Activity {
    private TextView status;
    private Switch autoSwitch;
    private Button leaseBtn;
    private Button modeBtn;
    private Button allowBtn;
    private Switch elevatedSwitch;
    private Button elevatedLeaseBtn;
    private CheckBox[] elevatedBoxes;
    private StatusCoreView core;
    private LinearLayout chips;
    private TextView deviceStrip;
    private LinearLayout onboardingBox;
    private TextView onboardingTitle;
    private TextView onboardingBody;
    private Button onboardingAction;
    private Button onboardingNext;
    private TextView proStatus;
    private EditText licenseInput;
    private boolean updatingSwitches = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        }
        // public beta redesign: amber-on-obsidian instrument panel.
        // Presentation only -- every control and listener below is
        // the same behavior as v0.11.6, restyled.
        getWindow().setStatusBarColor(KeelTheme.OBSIDIAN);
        getWindow().setNavigationBarColor(KeelTheme.OBSIDIAN);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(KeelTheme.OBSIDIAN);
        int pad = KeelTheme.dp(this, 18);
        root.setPadding(pad, pad, pad, KeelTheme.dp(this, 32));

        // Hero header: logo + wordmark + version + tagline.
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.HORIZONTAL);
        hero.setGravity(android.view.Gravity.CENTER_VERTICAL);
        android.widget.ImageView logo = new android.widget.ImageView(this);
        logo.setImageResource(R.drawable.ic_logo_header);
        logo.setContentDescription("KEEL Bridge logo");
        int logoPx = KeelTheme.dp(this, 76);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(logoPx, logoPx);
        logoLp.rightMargin = KeelTheme.dp(this, 14);
        hero.addView(logo, logoLp);
        LinearLayout heroText = new LinearLayout(this);
        heroText.setOrientation(LinearLayout.VERTICAL);
        TextView title = KeelTheme.label(this, "KEEL", 40, KeelTheme.AMBER, true);
        title.setLetterSpacing(0.22f);
        heroText.addView(title);
        TextView title2 = KeelTheme.label(this, "BRIDGE  public beta", 16,
                KeelTheme.BONE, true);
        title2.setLetterSpacing(0.30f);
        heroText.addView(title2);
        hero.addView(heroText);
        root.addView(hero);
        TextView sub = KeelTheme.body(this,
                "Your phone, your thumb, your call. Give your agent eyes "
                + "and hands, with a pause button it cannot tap. Port "
                + BridgeServer.PORT + ".");
        sub.setPadding(0, KeelTheme.dp(this, 6), 0, KeelTheme.dp(this, 4));
        root.addView(sub);

        // Status core gauges + state chips + device strip.
        core = new StatusCoreView(this);
        root.addView(core, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.VERTICAL);
        chips.setGravity(android.view.Gravity.CENTER);
        root.addView(chips);
        deviceStrip = KeelTheme.label(this, "", 12, KeelTheme.MUTED, true);
        deviceStrip.setGravity(android.view.Gravity.CENTER);
        deviceStrip.setPadding(0, KeelTheme.dp(this, 8), 0, KeelTheme.dp(this, 4));
        root.addView(deviceStrip);

        // Terminal readout.
        status = KeelTheme.label(this, "", 13, KeelTheme.BONE, true);
        status.setLineSpacing(0, 1.3f);
        status.setPadding(KeelTheme.dp(this, 14), KeelTheme.dp(this, 12),
                KeelTheme.dp(this, 14), KeelTheme.dp(this, 12));
        status.setBackground(KeelTheme.panel(this, KeelTheme.INSET,
                KeelTheme.LINE, 14));
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        statusLp.topMargin = KeelTheme.dp(this, 10);
        statusLp.bottomMargin = KeelTheme.dp(this, 6);
        root.addView(status, statusLp);

        // First-run onboarding: skippable, resumable, no account/telemetry.
        onboardingBox = new LinearLayout(this);
        onboardingBox.setOrientation(LinearLayout.VERTICAL);
        onboardingBox.setPadding(KeelTheme.dp(this, 16), KeelTheme.dp(this, 14),
                KeelTheme.dp(this, 16), KeelTheme.dp(this, 14));
        onboardingBox.setBackground(KeelTheme.panel(this, KeelTheme.PANEL,
                KeelTheme.TEAL, 16));
        onboardingTitle = KeelTheme.label(this, "", 18, KeelTheme.TEAL, true);
        onboardingBox.addView(onboardingTitle);
        onboardingBody = KeelTheme.body(this, "");
        onboardingBox.addView(onboardingBody);
        onboardingAction = panelButton("", KeelTheme.TEAL);
        onboardingBox.addView(onboardingAction);
        LinearLayout onboardingNav = new LinearLayout(this);
        onboardingNav.setOrientation(LinearLayout.HORIZONTAL);
        Button onboardingBack = panelButton("Back", KeelTheme.OFF_GREY);
        onboardingBack.setOnClickListener(v -> moveOnboarding(-1));
        onboardingNav.addView(onboardingBack, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Button onboardingSkip = panelButton("Skip setup", KeelTheme.OFF_GREY);
        onboardingSkip.setOnClickListener(v -> finishOnboarding());
        onboardingNav.addView(onboardingSkip, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        onboardingNext = panelButton("Next", KeelTheme.GREEN);
        onboardingNext.setOnClickListener(v -> moveOnboarding(1));
        onboardingNav.addView(onboardingNext, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        onboardingBox.addView(onboardingNav);
        LinearLayout.LayoutParams onboardingLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        onboardingLp.topMargin = KeelTheme.dp(this, 10);
        root.addView(onboardingBox, onboardingLp);
        renderOnboarding();

        // Free / Pro panel. Free is complete for manual agent work.
        root.addView(KeelTheme.sectionHeader(this, "FREE + PRO"));
        proStatus = KeelTheme.body(this, "");
        root.addView(proStatus);
        root.addView(KeelTheme.body(this,
                "Free: pairing, eyes, basic hands, touch guard, owner "
                + "interrupt, notifications, SDKs, MCP, and the mock.\n"
                + "Pro ($30 one-time): autonomy lease, elevated categories, "
                + "event-loop hooks, macros, advanced multitouch, and file "
                + "sync/write operations. A monthly plan may be offered later; "
                + "one-time Pro keys remain perpetual."));
        licenseInput = new EditText(this);
        licenseInput.setHint("Paste Pro license key (KB1...)");
        licenseInput.setSingleLine(false);
        licenseInput.setTextColor(KeelTheme.BONE);
        licenseInput.setHintTextColor(KeelTheme.MUTED);
        licenseInput.setBackground(KeelTheme.panel(this, KeelTheme.INSET,
                KeelTheme.LINE, 14));
        licenseInput.setPadding(KeelTheme.dp(this, 14), KeelTheme.dp(this, 12),
                KeelTheme.dp(this, 14), KeelTheme.dp(this, 12));
        root.addView(licenseInput);
        Button activateBtn = panelButton("Activate Pro license", KeelTheme.AMBER);
        activateBtn.setOnClickListener(v -> {
            License.Result r = License.activate(this,
                    licenseInput.getText().toString());
            Toast.makeText(this, r.pro ? "Pro activated"
                    : r.valid ? r.error : "License rejected: " + r.error,
                    Toast.LENGTH_LONG).show();
            if (r.valid) licenseInput.setText("");
            refresh();
        });
        root.addView(activateBtn);
        Button removeLicenseBtn = panelButton("Remove Pro license from this phone", KeelTheme.OFF_GREY);
        removeLicenseBtn.setOnClickListener(v -> {
            License.remove(this);
            Autonomy.turnOff(this);
            Elevated.turnOff(this);
            Toast.makeText(this, "Pro removed; Free features unchanged",
                    Toast.LENGTH_LONG).show();
            refresh();
        });
        root.addView(removeLicenseBtn);
        Button setupBtn = panelButton("Reopen setup guide", KeelTheme.TEAL);
        setupBtn.setOnClickListener(v -> {
            getSharedPreferences("keelbridge", MODE_PRIVATE).edit()
                    .putBoolean("onboarding_done", false)
                    .putInt("onboarding_step", 0).apply();
            renderOnboarding();
            Toast.makeText(this, "Setup guide reopened at the top",
                    Toast.LENGTH_SHORT).show();
        });
        root.addView(setupBtn);

        
        root.addView(KeelTheme.sectionHeader(this, "CONSOLE WINDOWS"));
        root.addView(KeelTheme.body(this,
                "Firewall (optional, off by default), workflow builder, "
                + "Black Box recorder, and device network — each its own "
                + "window, bottom-nav selectable."));
        String[][] consoleTabs = {{"Firewall", "FIREWALL"},
                {"Builder", "BUILDER"}, {"Black Box", "BLACK BOX"},
                {"Devices", "DEVICES"}};
        for (int i = 0; i < consoleTabs.length; i += 2) {
            LinearLayout crow = new LinearLayout(this);
            crow.setOrientation(LinearLayout.HORIZONTAL);
            for (int j = i; j < Math.min(i + 2, consoleTabs.length); j++) {
                final String tabName = consoleTabs[j][1];
                Button cb = panelButton(consoleTabs[j][0], KeelTheme.AMBER);
                cb.setOnClickListener(v -> {
                    Intent ci = new Intent(this, ConsoleActivity.class);
                    ci.putExtra(ConsoleActivity.EXTRA_TAB, tabName);
                    startActivity(ci);
                });
                crow.addView(cb, new LinearLayout.LayoutParams(0,
                        LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            }
            root.addView(crow);
        }

        root.addView(KeelTheme.sectionHeader(this, "BRIDGE CORE"));
        Button start = panelButton("Start bridge", KeelTheme.GREEN);
        start.setOnClickListener(v -> {
            Intent i = new Intent(this, BridgeService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
            refreshSoon();
        });
        root.addView(start);

        Button stop = panelButton("Stop bridge", KeelTheme.OFF_GREY);
        stop.setOnClickListener(v -> { stopService(new Intent(this, BridgeService.class)); refreshSoon(); });
        root.addView(stop);

        Button grant = panelButton("Grant all-files access (shared storage)", KeelTheme.AMBER);
        grant.setOnClickListener(v -> {
            if (Build.VERSION.SDK_INT >= 30) {
                try {
                    Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                } catch (Exception e) {
                    startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                }
            }
        });
        root.addView(grant);

        root.addView(KeelTheme.sectionHeader(this, "EYES + HANDS"));
        Button screenBtn = panelButton("Enable screen share (system will ask)", KeelTheme.GOLD);
        screenBtn.setOnClickListener(v -> {
            android.media.projection.MediaProjectionManager mpm =
                    (android.media.projection.MediaProjectionManager)
                            getSystemService(MEDIA_PROJECTION_SERVICE);
            startActivityForResult(mpm.createScreenCaptureIntent(), 42);
        });
        root.addView(screenBtn);

        Button screenStopBtn = panelButton("Stop screen share", KeelTheme.OFF_GREY);
        screenStopBtn.setOnClickListener(v -> {
            Intent i = new Intent(this, BridgeService.class);
            i.setAction(BridgeService.ACTION_SCREEN_STOP);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
            refresh();
        });
        root.addView(screenStopBtn);

        Button handsBtn = panelButton("Enable hands (Accessibility settings)", KeelTheme.TEAL);
        handsBtn.setOnClickListener(v ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        root.addView(handsBtn);

        root.addView(KeelTheme.sectionHeader(this, "TOUCH GUARD"));
        root.addView(KeelTheme.body(this,
                "While your agent drives, a shield eats your touches so "
                + "you cannot fight the hands. The floating pill is the one "
                + "hole: tap it to Pause and take control, tap Start to hand "
                + "it back, drag to move it, long-press to turn the guard off. "
                + "Your agent can arm/disarm over the bridge, but once you Pause, "
                + "only your finger can resume. 5 idle minutes auto-pauses. "
                + "Mic button = hold to talk. Keyboard button = text your agent "
                + "mid-session."));
        Button guardBtn = panelButton("Touch guard: arm / pause / start / off", KeelTheme.GREEN);
        guardBtn.setOnClickListener(v -> {
            TouchGuard g = TouchGuard.get();
            if (g == null || HandsService.instance == null) {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                return;
            }
            if (g.state() == TouchGuard.OFF) g.arm(true);
            else if (g.state() == TouchGuard.GUARDING) g.pause(true);
            else g.resume(true);
            refresh();
        });
        root.addView(guardBtn);
        Button guardOffBtn = panelButton("Touch guard OFF (remove shield + pill)", KeelTheme.OFF_GREY);
        guardOffBtn.setOnClickListener(v -> {
            TouchGuard g = TouchGuard.get();
            if (g != null) g.disarm(true);
            refresh();
        });
        root.addView(guardOffBtn);

        root.addView(KeelTheme.sectionHeader(this, "AUTONOMY"));
        root.addView(KeelTheme.body(this,
                "Off by default. When ON, Your agent may monitor and act "
                + "inside the allowlisted apps/scope until the lease expires. "
                + "Only this switch can turn it on; Your agent can only stop it. "
                + "Monitor mode = watch and draft only, no sends."));

        Switch autoSwitch = new Switch(this);
        autoSwitch.setText("Autonomy");
        KeelTheme.styleSwitch(this, autoSwitch, KeelTheme.AMBER);
        autoSwitch.setChecked(Autonomy.active(this));
        autoSwitch.setOnCheckedChangeListener((v, on) -> {
            if (updatingSwitches) return;
            if (on && !License.isPro(this)) {
                updatingSwitches = true; autoSwitch.setChecked(false); updatingSwitches = false;
                Toast.makeText(this, "Autonomy is a Pro feature ($30 one-time). Free manual control is unchanged.", Toast.LENGTH_LONG).show();
                return;
            }
            if (on) {
                Autonomy.turnOn(this);
                // Touch guard auto-arms with autonomy (v0.10.0): if
                // Your agent may drive, the shield goes up with the lease.
                TouchGuard g = TouchGuard.get();
                if (g != null && HandsService.instance != null
                        && g.state() == TouchGuard.OFF) g.arm(true);
            } else Autonomy.turnOff(this);
            refresh();
        });
        root.addView(autoSwitch);
        this.autoSwitch = autoSwitch;
        root.addView(KeelTheme.consequence(this,
                "ON means Your agent can act on its own inside the allowlist "
                + "until the lease runs out. Your finger is the only "
                + "thing that can turn this on.", KeelTheme.AMBER));

        Button leaseBtn = panelButton("", KeelTheme.AMBER);
        leaseBtn.setOnClickListener(v -> showLeasePicker());
        root.addView(leaseBtn);
        this.leaseBtn = leaseBtn;

        Button modeBtn = panelButton("", KeelTheme.AMBER);
        modeBtn.setOnClickListener(v -> {
            String cur = Autonomy.mode(this);
            String next = Autonomy.MODE_MONITOR.equals(cur) ? Autonomy.MODE_REPLY
                    : Autonomy.MODE_REPLY.equals(cur) ? Autonomy.MODE_EXECUTE
                    : Autonomy.MODE_MONITOR;
            Autonomy.setMode(this, next);
            refresh();
        });
        root.addView(modeBtn);
        this.modeBtn = modeBtn;

        Button allowBtn = panelButton("", KeelTheme.AMBER);
        allowBtn.setOnClickListener(v ->
                startActivity(new Intent(this, AllowlistActivity.class)));
        root.addView(allowBtn);
        this.allowBtn = allowBtn;

        root.addView(KeelTheme.sectionHeader(this, "ELEVATED RISK"));
        root.addView(KeelTheme.body(this,
                "Separate switch, OFF by default, short lease (default 30m, max 2h). "
                + "Autonomy ON never implies elevated. Only this switch turns it on; Your agent can only stop it. "
                + "Tick each category yourself. Apps on your blocked list stay blocked even elevated. "
                + "Account creation: Your agent cannot register Google/Facebook accounts (platform limit); "
                + "this only allows preparing/filling non-credential fields while you complete identity/password steps."));
        Switch elevatedSwitch = new Switch(this);
        elevatedSwitch.setText("Elevated risk");
        KeelTheme.styleSwitch(this, elevatedSwitch, KeelTheme.RED);
        elevatedSwitch.setChecked(Elevated.active(this));
        elevatedSwitch.setOnCheckedChangeListener((v, on) -> {
            if (updatingSwitches) return;
            if (on && !License.isPro(this)) {
                updatingSwitches = true; elevatedSwitch.setChecked(false); updatingSwitches = false;
                Toast.makeText(this, "Elevated categories are a Pro feature ($30 one-time).", Toast.LENGTH_LONG).show();
                return;
            }
            if (on) Elevated.turnOn(this); else Elevated.turnOff(this);
            refresh();
        });
        root.addView(elevatedSwitch);
        this.elevatedSwitch = elevatedSwitch;
        Switch emergencySwitch = new Switch(this);
        emergencySwitch.setText("Emergency stop");
        KeelTheme.styleSwitch(this, emergencySwitch, KeelTheme.RED);
        emergencySwitch.setChecked(EmergencyStopAndroid.isOn(this));
        emergencySwitch.setOnCheckedChangeListener((v, on) -> {
            if (on) EmergencyStopAndroid.turnOn(this, "owner-toggle", "");
            else EmergencyStopAndroid.clearPhysical(this);
        });
        root.addView(emergencySwitch);
        root.addView(KeelTheme.body(this,"Emergency stop blocks every agent action and overrides all leases. "
                + "It can be turned ON remotely, but only this physical switch turns it OFF."));
        root.addView(KeelTheme.consequence(this,
                "ON unlocks only the categories ticked below, only "
                + "until the elevated lease expires. Purchases still "
                + "need per-purchase approval. Blocked apps stay blocked.",
                KeelTheme.RED));
        Button elevatedLeaseBtn = panelButton("", KeelTheme.RED);
        elevatedLeaseBtn.setOnClickListener(v -> showElevatedLeasePicker());
        root.addView(elevatedLeaseBtn);
        this.elevatedLeaseBtn = elevatedLeaseBtn;
        elevatedBoxes = new CheckBox[Elevated.CATEGORIES.length];
        for (int i = 0; i < Elevated.CATEGORIES.length; i++) {
            final String cat = Elevated.CATEGORIES[i];
            CheckBox box = new CheckBox(this);
            box.setText(Elevated.LABELS[i]);
            KeelTheme.styleCheckBox(this, box);
            box.setChecked(Elevated.categoryEnabled(this, cat));
            box.setOnCheckedChangeListener((v, on) -> { Elevated.setCategory(this, cat, on); refresh(); });
            root.addView(box);
            elevatedBoxes[i] = box;
        }

        root.addView(KeelTheme.sectionHeader(this, "SENSES + INPUT"));
        Button notifyBtn = panelButton("Notification inbox (Notification access settings)", KeelTheme.TEAL);
        notifyBtn.setOnClickListener(v -> startActivity(
                new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)));
        root.addView(notifyBtn);
        Button imeBtn = panelButton("KEEL Bridge keyboard (input method settings)", KeelTheme.TEAL);
        imeBtn.setOnClickListener(v -> startActivity(
                new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)));
        root.addView(imeBtn);

        root.addView(KeelTheme.sectionHeader(this, "RELIABILITY + SECURITY"));
        Switch bootSwitch = new Switch(this);
        bootSwitch.setText("Auto-start bridge after reboot");
        KeelTheme.styleSwitch(this, bootSwitch, KeelTheme.TEAL);
        bootSwitch.setChecked(BootReceiver.enabled(this));
        bootSwitch.setOnCheckedChangeListener((v, on) -> {
            BootReceiver.setEnabled(this, on); refresh();
        });
        root.addView(bootSwitch);
        Switch signSwitch = new Switch(this);
        signSwitch.setText("Require signed requests (HMAC + nonce)");
        KeelTheme.styleSwitch(this, signSwitch, KeelTheme.TEAL);
        signSwitch.setChecked(getSharedPreferences("keelbridge", MODE_PRIVATE)
                .getBoolean("require_signing", false));
        signSwitch.setOnCheckedChangeListener((v, on) -> {
            getSharedPreferences("keelbridge", MODE_PRIVATE).edit()
                    .putBoolean("require_signing", on).apply(); refresh();
        });
        root.addView(signSwitch);
        Button homeBtn = panelButton("Geofence: OFF permanently (autonomy runs anywhere)", KeelTheme.OFF_GREY);
        homeBtn.setOnClickListener(v -> {
            android.location.Location loc = Sensors.start(this).lastLocation();
            android.content.SharedPreferences prefs =
                    getSharedPreferences("keelbridge", MODE_PRIVATE);
            prefs.edit().putBoolean("geofence_on", false).apply();
            Toast.makeText(this, "No geofence. Autonomy runs anywhere.",
                    Toast.LENGTH_SHORT).show();
            refresh();
        });
        root.addView(homeBtn);
        Button pttBtn = panelButton("Push-to-talk: record 5s to agent inbox", KeelTheme.TEAL);
        pttBtn.setOnClickListener(v -> new Thread(() -> {
            try {
                org.json.JSONObject o = BridgeExtras.recordAudio(this, 5);
                runOnUiThread(() -> Toast.makeText(this,
                        o.optBoolean("ok") ? "Voice note in inbox"
                                : "Record failed: " + o.optString("error"),
                        Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this,
                        "Record failed: " + e, Toast.LENGTH_LONG).show());
            }
        }, "keel-ptt").start());
        root.addView(pttBtn);
        Button permBtn = panelButton("Grant mic / camera / location (system will ask)", KeelTheme.AMBER);
        permBtn.setOnClickListener(v -> requestPermissions(new String[]{
                android.Manifest.permission.RECORD_AUDIO,
                android.Manifest.permission.CAMERA,
                android.Manifest.permission.ACCESS_FINE_LOCATION}, 77));
        root.addView(permBtn);

        root.addView(KeelTheme.sectionHeader(this, "PAIRING"));
        android.widget.ImageView qrView = new android.widget.ImageView(this);
        qrView.setImageBitmap(pairingQr());
        qrView.setBackground(KeelTheme.panel(this,
                android.graphics.Color.WHITE, KeelTheme.AMBER, 14));
        qrView.setPadding(KeelTheme.dp(this, 10), KeelTheme.dp(this, 10),
                KeelTheme.dp(this, 10), KeelTheme.dp(this, 10));
        root.addView(qrView);
        root.addView(KeelTheme.body(this,
                "Pairing QR (admin token). Scoped tokens in the readout "
                + "above: hands = drive, read = observe only."));

        root.addView(KeelTheme.sectionHeader(this, "ABOUT"));
        root.addView(KeelTheme.body(this,
                "KEEL Bridge v1.0.0-beta.2. No account, no telemetry, no "
                + "phone-home. Your agent connects only to this phone, over "
                + "your network, with tokens you control.\n\n"
                + "Small print for the curious: error 418 means the server "
                + "is a teapot. This one takes notes anyway."));
        Button refreshBtn = panelButton("Refresh status", KeelTheme.AMBER);
        refreshBtn.setOnClickListener(v -> refresh());
        root.addView(refreshBtn);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(KeelTheme.OBSIDIAN);
        scroll.addView(root);
        // WindowInsets: keep content clear of status + nav bars.
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            root.setPadding(pad, pad + insets.getSystemWindowInsetTop(),
                    pad, KeelTheme.dp(this, 32)
                            + insets.getSystemWindowInsetBottom());
            return insets;
        });
        setContentView(scroll);
        refresh();
    }


    private int onboardingStep() {
        return Math.max(0, Math.min(6, getSharedPreferences("keelbridge", MODE_PRIVATE)
                .getInt("onboarding_step", 0)));
    }

    private void moveOnboarding(int delta) {
        int step = onboardingStep() + delta;
        if (step >= 7) { finishOnboarding(); return; }
        getSharedPreferences("keelbridge", MODE_PRIVATE).edit()
                .putInt("onboarding_step", Math.max(0, step)).apply();
        renderOnboarding();
    }

    private void finishOnboarding() {
        getSharedPreferences("keelbridge", MODE_PRIVATE).edit()
                .putBoolean("onboarding_done", true).apply();
        renderOnboarding();
    }

    private void renderOnboarding() {
        if (onboardingBox == null) return;
        boolean done = getSharedPreferences("keelbridge", MODE_PRIVATE)
                .getBoolean("onboarding_done", false);
        onboardingBox.setVisibility(done ? android.view.View.GONE
                : android.view.View.VISIBLE);
        if (done) return;
        int step = onboardingStep();
        String[] titles = {
            "1/7  Welcome to KEEL Bridge",
            "2/7  Start the bridge",
            "3/7  Hands permission",
            "4/7  Screen sharing",
            "5/7  Pair your agent",
            "6/7  Safety tour",
            "7/7  Optional grants + Pro"
        };
        String[] bodies = {
            "Your AI agent runs elsewhere and connects to this phone. "
                + "KEEL Bridge gives it eyes and hands only with your consent. "
                + "Android only. Tailscale or your LAN. No account, no cloud "
                + "relay, no telemetry.",
            "Start the foreground bridge service. Android keeps a visible "
                + "notification while it runs: that is your reminder and a "
                + "stop path. Nothing connects without a token.",
            "Accessibility lets your agent read labeled UI nodes and perform "
                + "taps/typing. Enable KEEL Bridge hands in Settings. You can "
                + "revoke it there instantly. The guard pill cannot be tapped "
                + "by agent hands.",
            "Screen share lets the agent request frames or a stream. Android "
                + "asks for consent each session; locking the phone or updating "
                + "the app can end it. Frames are on demand, not recorded by "
                + "KEEL Bridge.",
            "Use the pairing QR or address + token in the Pairing section. "
                + "Read = look only. Hands = tap/type. Admin = manage the bridge. "
                + "Start with read, treat tokens like passwords, and rotate them "
                + "if one leaks.",
            "The floating pill pauses the agent with your real finger. Voice "
                + "and text buttons interrupt mid-task. Autonomy and Elevated "
                + "are Pro, physical-toggle only, and expire. The API can stop "
                + "them, never start them.",
            "Notification access, all-files access, and the optional keyboard "
                + "are separate grants; enable only what you need. Free covers "
                + "manual agent work. Pro ($30 one-time) adds autonomy, elevated "
                + "categories, event hooks, macros, advanced multitouch, and "
                + "file sync."
        };
        onboardingTitle.setText(titles[step]);
        onboardingBody.setText(bodies[step]);
        onboardingNext.setText(step == 6 ? "Finish" : "Next");
        onboardingAction.setVisibility(android.view.View.VISIBLE);
        switch (step) {
            case 1:
                onboardingAction.setText("Start bridge");
                onboardingAction.setOnClickListener(v -> {
                    Intent i = new Intent(this, BridgeService.class);
                    if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
                    else startService(i);
                    refreshSoon();
                    refresh();
                });
                break;
            case 2:
                onboardingAction.setText("Open Accessibility settings");
                onboardingAction.setOnClickListener(v -> startActivity(
                        new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
                break;
            case 3:
                onboardingAction.setText("Request screen-share consent");
                onboardingAction.setOnClickListener(v -> {
                    android.media.projection.MediaProjectionManager mpm =
                            (android.media.projection.MediaProjectionManager)
                                    getSystemService(MEDIA_PROJECTION_SERVICE);
                    startActivityForResult(mpm.createScreenCaptureIntent(), 42);
                });
                break;
            case 5:
                onboardingAction.setText("Choose autonomy apps / blocked apps");
                onboardingAction.setOnClickListener(v -> startActivity(
                        new Intent(this, AllowlistActivity.class)));
                break;
            case 6:
                onboardingAction.setText("Open notification access settings");
                onboardingAction.setOnClickListener(v -> startActivity(
                        new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)));
                break;
            default:
                onboardingAction.setVisibility(android.view.View.GONE);
                onboardingAction.setOnClickListener(null);
                break;
        }
    }

    private Button panelButton(String text, int accent) {
        Button b = new Button(this);
        b.setText(text);
        KeelTheme.styleButton(this, b, accent);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = KeelTheme.dp(this, 8);
        b.setLayoutParams(lp);
        return b;
    }

    private TextView chip(String text, int color) {
        TextView t = KeelTheme.label(this, text, 11, color, true);
        t.setBackground(KeelTheme.panel(this, KeelTheme.PANEL, color, 20));
        t.setPadding(KeelTheme.dp(this, 10), KeelTheme.dp(this, 5),
                KeelTheme.dp(this, 10), KeelTheme.dp(this, 5));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(KeelTheme.dp(this, 3), 0, KeelTheme.dp(this, 3), 0);
        t.setLayoutParams(lp);
        return t;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 42) {
            ScreenCapture.lastConsentResult = "activity resultCode=" + resultCode
                    + (resultCode == RESULT_OK ? " (OK)" : " (not OK)")
                    + " data=" + (data != null);
            ScreenCapture.lastConsentMs = System.currentTimeMillis();
            ScreenCapture.diag("consent activity result " + ScreenCapture.lastConsentResult);
            if (resultCode != RESULT_OK || data == null) {
                ScreenCapture.stage = "consent_canceled";
                ScreenCapture.state = "consent not granted (resultCode=" + resultCode
                        + "): tap Enable screen share and choose Share entire screen";
            }
        }
        if (requestCode == 42 && resultCode == RESULT_OK && data != null) {
            Intent i = new Intent(this, BridgeService.class);
            i.setAction(BridgeService.ACTION_SCREEN_START);
            i.putExtra("resultCode", resultCode);
            i.putExtra("data", data);
            ScreenCapture.state = "consent granted, starting share…";
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
        }
        refreshSoon();
    }

    @Override
    protected void onResume() { super.onResume(); refresh(); }

    private void applyLease(int minutes, boolean custom) {
        if (custom) Autonomy.setCustomLeaseMinutes(this, minutes);
        else Autonomy.setLeaseMinutes(this, minutes);
        // Changing the lease while ON restarts it from now (existing rule).
        if (Autonomy.active(this)) Autonomy.turnOn(this);
        Toast.makeText(this, "Autonomy lease: "
                + Autonomy.leaseLabel(Autonomy.leaseMinutes(this))
                + (custom ? " (custom)" : ""), Toast.LENGTH_SHORT).show();
        refresh();
    }

    private void showLeasePicker() {
        String[] options = {
                "30 minutes",
                "2 hours (default)",
                "8 hours",
                "Custom timer..."};
        new AlertDialog.Builder(this)
                .setTitle("Autonomy lease")
                .setItems(options, (d, which) -> {
                    if (which == 0) applyLease(30, false);
                    else if (which == 1) applyLease(Autonomy.DEFAULT_LEASE_MIN, false);
                    else if (which == 2) applyLease(480, false);
                    else showCustomLeaseInput();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showCustomLeaseInput() {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setHint("Minutes (" + Autonomy.MIN_LEASE_MIN
                + "-" + Autonomy.MAX_LEASE_MIN + ")");
        input.setText(String.valueOf(Autonomy.customLeaseMinutes(this)));
        input.setSelectAllOnFocus(true);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Custom lease (minutes)")
                .setMessage("Between " + Autonomy.MIN_LEASE_MIN + " minutes and "
                        + Autonomy.MAX_LEASE_MIN + " minutes (24h). "
                        + "Lease still auto-expires; only the switch turns autonomy on.")
                .setView(input)
                .setPositiveButton("Set lease", null)
                .setNegativeButton("Cancel", null)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String raw = input.getText().toString().trim();
                    int minutes;
                    try {
                        minutes = Integer.parseInt(raw);
                    } catch (NumberFormatException e) {
                        input.setError("Enter a whole number of minutes");
                        return;
                    }
                    if (minutes < Autonomy.MIN_LEASE_MIN
                            || minutes > Autonomy.MAX_LEASE_MIN) {
                        input.setError("Must be " + Autonomy.MIN_LEASE_MIN
                                + "-" + Autonomy.MAX_LEASE_MIN + " minutes");
                        Toast.makeText(this, "Lease must be "
                                + Autonomy.MIN_LEASE_MIN + "-"
                                + Autonomy.MAX_LEASE_MIN + " minutes",
                                Toast.LENGTH_SHORT).show();
                        return;
                    }
                    dialog.dismiss();
                    applyLease(minutes, true);
                }));
        dialog.show();
    }

    private void applyElevatedLease(int minutes, boolean custom) {
        if (custom) Elevated.setCustomLeaseMinutes(this, minutes);
        else Elevated.setLeaseMinutes(this, minutes);
        if (Elevated.active(this)) Elevated.turnOn(this);
        Toast.makeText(this, "Elevated lease: " + Autonomy.leaseLabel(Elevated.leaseMinutes(this)), Toast.LENGTH_SHORT).show();
        refresh();
    }
    private void showElevatedLeasePicker() {
        String[] options = {"15 minutes", "30 minutes (default)", "1 hour", "2 hours (max)", "Custom timer..."};
        new AlertDialog.Builder(this).setTitle("Elevated lease (max 2h)")
                .setItems(options, (d, which) -> {
                    if (which == 0) applyElevatedLease(15, false);
                    else if (which == 1) applyElevatedLease(Elevated.DEFAULT_LEASE_MIN, false);
                    else if (which == 2) applyElevatedLease(60, false);
                    else if (which == 3) applyElevatedLease(Elevated.MAX_LEASE_MIN, false);
                    else showElevatedCustomLeaseInput();
                }).setNegativeButton("Cancel", null).show();
    }
    private void showElevatedCustomLeaseInput() {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setHint("Minutes (" + Elevated.MIN_LEASE_MIN + "-" + Elevated.MAX_LEASE_MIN + ")");
        input.setText(String.valueOf(Elevated.customLeaseMinutes(this)));
        input.setSelectAllOnFocus(true);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Custom elevated lease (minutes)")
                .setMessage("Between " + Elevated.MIN_LEASE_MIN + " and " + Elevated.MAX_LEASE_MIN + " minutes (2h max).")
                .setView(input).setPositiveButton("Set lease", null)
                .setNegativeButton("Cancel", null).create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    int minutes;
                    try { minutes = Integer.parseInt(input.getText().toString().trim()); }
                    catch (NumberFormatException e) { input.setError("Enter a whole number of minutes"); return; }
                    if (minutes < Elevated.MIN_LEASE_MIN || minutes > Elevated.MAX_LEASE_MIN) {
                        input.setError("Must be " + Elevated.MIN_LEASE_MIN + "-" + Elevated.MAX_LEASE_MIN + " minutes");
                        return;
                    }
                    dialog.dismiss(); applyElevatedLease(minutes, true);
                }));
        dialog.show();
    }

    private android.graphics.Bitmap pairingQr() {
        try {
            String payload = "keelbridge://pair?port=" + BridgeServer.PORT
                    + "&token=" + BridgeService.token(this);
            com.google.zxing.common.BitMatrix m =
                    new com.google.zxing.qrcode.QRCodeWriter().encode(
                            payload, com.google.zxing.BarcodeFormat.QR_CODE, 512, 512);
            android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(
                    512, 512, android.graphics.Bitmap.Config.RGB_565);
            for (int y = 0; y < 512; y++)
                for (int x = 0; x < 512; x++)
                    bmp.setPixel(x, y, m.get(x, y)
                            ? android.graphics.Color.BLACK
                            : android.graphics.Color.WHITE);
            return bmp;
        } catch (Exception e) { return null; }
    }

    /** Service start + screen consent complete asynchronously; an
     *  immediate refresh() reads stale state and looks like the tap
     *  did nothing (2026-12-16: "hit enable twice, verify twice").
     *  Re-refresh on a short ladder until state settles. */
    private void refreshSoon() {
        refresh();
        if (status == null) return;
        for (long d : new long[]{250, 700, 1500, 3000})
            status.postDelayed(this::refresh, d);
    }

    private void refresh() {
        if (status == null) return;
        boolean running = BridgeService.server != null && BridgeService.server.isRunning();
        boolean allFiles = Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager();
        StringBuilder sb = new StringBuilder();
        sb.append("State: ").append(running ? "RUNNING" : "stopped").append("\n");
        sb.append("All-files access: ").append(allFiles ? "granted" : "NOT granted (app folders only)").append("\n");
        sb.append("Screen share: ").append(ScreenCapture.state).append("\n");
        if (!ScreenCapture.lastError.isEmpty()) {
            sb.append("Screen last error: ").append(ScreenCapture.lastError)
              .append(" (stage ").append(ScreenCapture.stage).append(")\n");
        }
        sb.append("Hands: ").append(HandsService.state).append("\n");
        TouchGuard tg = TouchGuard.get();
        sb.append("Touch guard: ").append(tg == null ? "off (hands off)" : tg.summary()).append("\n");
        sb.append("Edition: ").append(License.summary(this)).append("\n");
        sb.append("Autonomy: ").append(Autonomy.summary(this)).append("\n");
        sb.append("Elevated: ").append(Elevated.summary(this)).append("\n\n");
        sb.append("Addresses (use the Tailscale 100.x one from your agent):\n");
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address) {
                        sb.append("  ").append(a.getHostAddress())
                          .append(":").append(BridgeServer.PORT)
                          .append("  (").append(ni.getName()).append(")\n");
                    }
                }
            }
        } catch (Exception e) {
            sb.append("  (address lookup failed)\n");
        }
        sb.append("\nToken (give this to your agent once, then never again):\n");
        sb.append(BridgeService.token(this)).append("\n");
        sb.append("Hands token: ").append(BridgeService.scopedToken(this, "hands")).append("\n");
        sb.append("Read token: ").append(BridgeService.scopedToken(this, "read")).append("\n");
        sb.append("Boot auto-start: ").append(BootReceiver.enabled(this) ? "ON" : "off")
          .append(" | Signing required: ")
          .append(getSharedPreferences("keelbridge", MODE_PRIVATE)
                  .getBoolean("require_signing", false) ? "ON" : "off")
          .append(" | Geofence: ")
          .append(getSharedPreferences("keelbridge", MODE_PRIVATE)
                  .getBoolean("geofence_on", false)
                  ? "removed (runs anywhere)" : "off")
          .append("\n");
        if (BridgeService.server != null) {
            sb.append("\nLast event: ").append(BridgeService.server.lastEvent).append("\n");
        }
        if (proStatus != null) {
            License.Result lr = License.current(this);
            proStatus.setText("Current edition: " + License.summary(this)
                    + (lr.valid && lr.expiresAtSeconds > 0
                        ? " (expires " + new java.util.Date(lr.expiresAtSeconds * 1000L) + ")" : "")
                    + (!lr.error.isEmpty() ? "\n" + lr.error : ""));
        }
        if (autoSwitch != null) {
            boolean on = Autonomy.active(this);
            updatingSwitches = true;
            if (autoSwitch.isChecked() != on) autoSwitch.setChecked(on);
            updatingSwitches = false;
            leaseBtn.setText("Lease: " + Autonomy.leaseLabel(Autonomy.leaseMinutes(this))
                    + (Autonomy.leaseIsCustom(this) ? " (custom)" : "")
                    + " (tap: 30m / 2h / 8h / custom)");
            modeBtn.setText("Mode: " + Autonomy.mode(this)
                    + " (tap: monitor > reply > execute)");
            allowBtn.setText("Autonomy allowlist (apps): "
                    + Allowlist.summary(this));
            if (elevatedSwitch != null) {
                boolean eon = Elevated.active(this);
                updatingSwitches = true;
                if (elevatedSwitch.isChecked() != eon) elevatedSwitch.setChecked(eon);
                updatingSwitches = false;
                elevatedLeaseBtn.setText("Elevated lease: " + Autonomy.leaseLabel(Elevated.leaseMinutes(this))
                        + (Elevated.leaseIsCustom(this) ? " (custom)" : "") + " (tap: 15m / 30m / 1h / 2h / custom)");
                for (int i = 0; i < elevatedBoxes.length; i++) {
                    boolean c = Elevated.categoryEnabled(this, Elevated.CATEGORIES[i]);
                    if (elevatedBoxes[i].isChecked() != c) elevatedBoxes[i].setChecked(c);
                }
            }
        }
        status.setText(sb.toString());
        status.setTextIsSelectable(true);
        updateCore(running);
    }

    /** Feed the status core + chips + device strip (public beta).
     *  Read-only presentation of the same state refresh() prints. */
    private void updateCore(boolean running) {
        if (core == null) return;
        boolean handsOn = HandsService.instance != null;
        boolean screenOn = ScreenCapture.state != null
                && ScreenCapture.state.startsWith("sharing");
        TouchGuard tg = TouchGuard.get();
        int guard = tg == null ? TouchGuard.OFF : tg.state();
        boolean auto = Autonomy.active(this);
        boolean elev = Elevated.active(this);
        float leaseFrac = 0f;
        if (auto) {
            long total = Math.max(1L, Autonomy.leaseMinutes(this) * 60000L);
            long left = Math.max(0L,
                    Autonomy.expiryMs(this) - System.currentTimeMillis());
            leaseFrac = Math.min(1f, (float) left / (float) total);
        }
        core.setState(running, handsOn, screenOn, guard, elev, leaseFrac,
                running ? "BRIDGE LIVE" : "OFFLINE");
        chips.removeAllViews();
        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.setGravity(android.view.Gravity.CENTER);
        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setGravity(android.view.Gravity.CENTER);
        row2.setPadding(0, KeelTheme.dp(this, 6), 0, 0);
        row1.addView(chip(running ? "BRIDGE ON" : "BRIDGE OFF",
                running ? KeelTheme.GREEN : KeelTheme.OFF_GREY));
        row1.addView(chip(handsOn ? "HANDS ON" : "HANDS OFF",
                handsOn ? KeelTheme.TEAL : KeelTheme.OFF_GREY));
        row1.addView(chip(screenOn ? "EYES ON" : "EYES OFF",
                screenOn ? KeelTheme.GOLD : KeelTheme.OFF_GREY));
        row2.addView(chip(guard == TouchGuard.GUARDING ? "GUARDING"
                : guard == TouchGuard.PAUSED ? "PAUSED" : "GUARD OFF",
                guard == TouchGuard.GUARDING ? KeelTheme.GREEN
                : guard == TouchGuard.PAUSED ? KeelTheme.AMBER
                : KeelTheme.OFF_GREY));
        if (auto) {
            long mins = Math.max(0, (Autonomy.expiryMs(this)
                    - System.currentTimeMillis()) / 60000);
            row2.addView(chip("AUTO " + Autonomy.mode(this).toUpperCase()
                    + " " + mins + "m", KeelTheme.AMBER));
        }
        if (elev) row2.addView(chip("ELEVATED", KeelTheme.RED));
        chips.addView(row1);
        chips.addView(row2);
        // Device strip: model, battery, free storage.
        String batt = "?";
        try {
            android.content.Intent bi = registerReceiver(null,
                    new android.content.IntentFilter(
                            android.content.Intent.ACTION_BATTERY_CHANGED));
            if (bi != null) {
                int lvl = bi.getIntExtra(
                        android.os.BatteryManager.EXTRA_LEVEL, -1);
                int scale = bi.getIntExtra(
                        android.os.BatteryManager.EXTRA_SCALE, 100);
                if (lvl >= 0 && scale > 0) batt = (lvl * 100 / scale) + "%";
            }
        } catch (Exception ignored) {}
        String free = "?";
        try {
            android.os.StatFs sf = new android.os.StatFs(
                    android.os.Environment.getDataDirectory().getPath());
            free = (sf.getAvailableBytes() / (1024L * 1024L)) + " MB free";
        } catch (Exception ignored) {}
        deviceStrip.setText(Build.MODEL + "  |  batt " + batt
                + "  |  " + free + "  |  port " + BridgeServer.PORT);
    }
}
