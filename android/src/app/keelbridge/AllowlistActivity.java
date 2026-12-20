package app.keelbridge;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * In-app autonomy allowlist picker. Lists installed launchable apps
 * with Observe / Reply / Execute-source tiers and an owner-controlled
 * Block option. Nothing is preselected in the public edition. Picks
 * persist immediately; narrowing while autonomy is ON applies at once.
 * This screen is an authorization surface: only owner taps widen scope.
 */
public class AllowlistActivity extends Activity {
    private LinearLayout listBox;
    private TextView summary;
    private boolean updating = false;

    private static class AppEntry {
        String pkg;
        String label;
        Drawable icon;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(40, 40, 40, 40);
        root.setBackgroundColor(KeelTheme.OBSIDIAN);

        TextView title = new TextView(this);
        title.setText("Autonomy allowlist");
        title.setTextSize(24);
        title.setTextColor(KeelTheme.AMBER);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Pick which apps Your agent may use while Autonomy is ON. "
                + "Observe = watch/read. Reply = may send replies there "
                + "(reply mode or higher). Execute = its output may drive "
                + "scoped tasks (execute mode). Reply/Execute imply "
                + "Observe. Changes apply next poll; narrowing is immediate.");
        root.addView(sub);

        summary = new TextView(this);
        summary.setTextSize(16);
        summary.setTextColor(KeelTheme.BONE);
        summary.setPadding(0, 24, 0, 8);
        root.addView(summary);

        EditText search = new EditText(this);
        search.setHint("Search apps");
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) {
                render(s.toString().trim().toLowerCase(Locale.US));
            }
        });
        root.addView(search);

        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(listBox);
        root.addView(scroll);
        setContentView(root);
        render("");
    }

    private List<AppEntry> launchableApps() {
        PackageManager pm = getPackageManager();
        Intent intent = new Intent(Intent.ACTION_MAIN);
        intent.addCategory(Intent.CATEGORY_LAUNCHER);
        Map<String, AppEntry> byPkg = new LinkedHashMap<>();
        for (ResolveInfo ri : pm.queryIntentActivities(intent, 0)) {
            String pkg = ri.activityInfo.packageName;
            if (pkg.equals(getPackageName())) continue; // not ourselves
            if (byPkg.containsKey(pkg)) continue;
            AppEntry e = new AppEntry();
            e.pkg = pkg;
            CharSequence label = ri.loadLabel(pm);
            e.label = label != null ? label.toString() : pkg;
            try { e.icon = ri.loadIcon(pm); } catch (Exception ignored) {}
            byPkg.put(pkg, e);
        }
        List<AppEntry> apps = new ArrayList<>(byPkg.values());
        Set<String> observe = Allowlist.observe(this);
        Collections.sort(apps, (a, b) -> {
            boolean ao = observe.contains(a.pkg), bo = observe.contains(b.pkg);
            if (ao != bo) return ao ? -1 : 1; // picked apps first
            return a.label.compareToIgnoreCase(b.label);
        });
        return apps;
    }

    private void render(String filter) {
        summary.setText(Allowlist.summary(this));
        listBox.removeAllViews();
        Set<String> observe = Allowlist.observe(this);
        Set<String> reply = Allowlist.reply(this);
        Set<String> execute = Allowlist.execute(this);
        for (AppEntry e : launchableApps()) {
            if (!filter.isEmpty()
                    && !e.label.toLowerCase(Locale.US).contains(filter)
                    && !e.pkg.toLowerCase(Locale.US).contains(filter)) {
                continue;
            }
            listBox.addView(row(e, observe, reply, execute));
        }
        if (listBox.getChildCount() == 0) {
            TextView none = new TextView(this);
            none.setText("No apps match.");
            listBox.addView(none);
        }
    }

    private LinearLayout row(AppEntry e, Set<String> observe,
                             Set<String> reply, Set<String> execute) {
        boolean blocked = Allowlist.isBlocked(this, e.pkg);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(0, 20, 0, 20);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        if (e.icon != null) {
            ImageView iv = new ImageView(this);
            iv.setImageDrawable(e.icon);
            int size = (int) (44 * getResources().getDisplayMetrics().density);
            iv.setLayoutParams(new LinearLayout.LayoutParams(size, size));
            head.addView(iv);
        }
        LinearLayout names = new LinearLayout(this);
        names.setOrientation(LinearLayout.VERTICAL);
        names.setPadding(24, 0, 0, 0);
        TextView name = new TextView(this);
        name.setText(e.label);
        name.setTextSize(17);
        name.setTextColor(KeelTheme.BONE);
        names.addView(name);
        TextView pkg = new TextView(this);
        pkg.setText(blocked ? e.pkg + " -- blocked by you" : e.pkg);
        pkg.setTextSize(12);
        pkg.setTextColor(KeelTheme.MUTED);
        names.addView(pkg);
        head.addView(names);
        row.addView(head);

        LinearLayout checks = new LinearLayout(this);
        checks.setOrientation(LinearLayout.HORIZONTAL);
        CheckBox obs = check("Observe", observe.contains(e.pkg), blocked);
        CheckBox rep = check("Reply", reply.contains(e.pkg), blocked);
        CheckBox exe = check("Execute", execute.contains(e.pkg), blocked);
        obs.setOnCheckedChangeListener((v, on) -> {
            if (updating) return;
            Allowlist.setTier(this, e.pkg, "observe", on);
            if (!on) { // unchecking Observe clears the others
                updating = true;
                rep.setChecked(false);
                exe.setChecked(false);
                updating = false;
            }
            summary.setText(Allowlist.summary(this));
        });
        rep.setOnCheckedChangeListener((v, on) -> {
            if (updating) return;
            Allowlist.setTier(this, e.pkg, "reply", on);
            if (on) { // Reply implies Observe
                updating = true;
                obs.setChecked(true);
                updating = false;
            }
            summary.setText(Allowlist.summary(this));
        });
        exe.setOnCheckedChangeListener((v, on) -> {
            if (updating) return;
            Allowlist.setTier(this, e.pkg, "execute", on);
            if (on) { // Execute implies Observe
                updating = true;
                obs.setChecked(true);
                updating = false;
            }
            summary.setText(Allowlist.summary(this));
        });
        CheckBox blk = new CheckBox(this);
        blk.setText("Block");
        blk.setTextColor(KeelTheme.RED);
        blk.setChecked(blocked);
        blk.setOnCheckedChangeListener((v, on) -> {
            if (updating) return;
            Allowlist.setBlocked(this, e.pkg, on);
            updating = true;
            obs.setEnabled(!on); rep.setEnabled(!on); exe.setEnabled(!on);
            if (on) { obs.setChecked(false); rep.setChecked(false); exe.setChecked(false); }
            updating = false;
            pkg.setText(on ? e.pkg + " -- blocked by you" : e.pkg);
            summary.setText(Allowlist.summary(this));
        });
        checks.addView(obs);
        checks.addView(rep);
        checks.addView(exe);
        checks.addView(blk);
        row.addView(checks);
        return row;
    }

    private CheckBox check(String label, boolean checked, boolean blocked) {
        CheckBox cb = new CheckBox(this);
        cb.setText(label);
        cb.setChecked(checked && !blocked);
        cb.setEnabled(!blocked);
        cb.setTextColor(KeelTheme.BONE);
        return cb;
    }
}
