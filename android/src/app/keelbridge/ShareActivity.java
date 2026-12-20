package app.keelbridge;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

/**
 * Share-to-KEEL (v0.10.0): KEEL Bridge in the Android share sheet.
 * Shared text/files land in filesDir/inbox/ with a timestamped name;
 * KEEL reads them through the normal file verbs (filesDir is an
 * allowed root) or the /inbox endpoint. Owner-initiated only: this
 * activity exists because the owner tapped Share.
 */
public class ShareActivity extends Activity {
    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        String result;
        try {
            result = handle(getIntent());
        } catch (Exception e) {
            result = "agent inbox failed: " + e.getMessage();
        }
        Toast.makeText(this, result, Toast.LENGTH_LONG).show();
        finish();
    }

    private String handle(Intent intent) throws Exception {
        File inbox = new File(getFilesDir(), "inbox");
        if (!inbox.exists()) inbox.mkdirs();
        String stamp = String.valueOf(System.currentTimeMillis());
        int saved = 0;
        String action = intent.getAction();
        String text = intent.getStringExtra(Intent.EXTRA_TEXT);
        String subject = intent.getStringExtra(Intent.EXTRA_SUBJECT);
        if (text != null && !text.isEmpty()) {
            String body = (subject != null ? subject + "\n" : "") + text;
            File f = new File(inbox, stamp + "-shared.txt");
            try (OutputStream os = new FileOutputStream(f)) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
            saved++;
        }
        ArrayList<Uri> streams = new ArrayList<>();
        if (Intent.ACTION_SEND.equals(action)) {
            Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) streams.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) streams.addAll(list);
        }
        int i = 0;
        for (Uri u : streams) {
            String name = displayName(u);
            if (name == null || name.isEmpty()) name = "shared-" + (i++);
            name = name.replaceAll("[^A-Za-z0-9._\\-]", "_");
            File f = new File(inbox, stamp + "-" + name);
            try (InputStream in = getContentResolver().openInputStream(u);
                 OutputStream os = new FileOutputStream(f)) {
                if (in == null) continue;
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            }
            saved++;
        }
        return saved > 0 ? "Sent to agent inbox (" + saved + " item"
                + (saved == 1 ? "" : "s") + ")" : "Nothing shared to your agent";
    }

    private String displayName(Uri u) {
        try (Cursor c = getContentResolver().query(u, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return c.getString(idx);
            }
        } catch (Exception ignored) {}
        return u.getLastPathSegment();
    }
}
