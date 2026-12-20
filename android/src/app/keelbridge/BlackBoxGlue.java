package app.keelbridge;

import android.content.Context;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;

/**
 * Android glue for Lane B -- the ONLY file here with Android imports.
 * Coordinator wires this into BridgeServer; logic classes stay pure JVM.
 *
 * Owns: blackbox file location (filesDir/blackbox.jsonl, beside the
 * existing audit.jsonl), device HMAC key (32 random bytes, app-private
 * filesDir/blackbox.key, created once), checkpoint store dir
 * (filesDir/tasks/), and the RecoveryMode listener hookup points.
 * Key never leaves the device; only its fingerprint is exposed.
 */
public class BlackBoxGlue {
    private static BlackBox blackBox;
    private static TaskCheckpoint.Store taskStore;
    private static RecoveryMode recovery;

    public static synchronized void init(Context ctx) {
        if (blackBox != null) return;
        Context app = ctx.getApplicationContext();
        try {
            byte[] key = loadOrCreateKey(new File(app.getFilesDir(), "blackbox.key"));
            blackBox = new BlackBox(new File(app.getFilesDir(), "blackbox.jsonl"), key);
        } catch (Exception e) {
            // Corrupt chain or IO failure: recorder unavailable rather than
            // silently starting a fresh chain over evidence. Coordinator
            // surfaces this via /blackbox 503 stage:"blackbox_unavailable".
            blackBox = null;
            BridgeEvents.emit("blackbox", "init failed: " + e.getMessage());
        }
        taskStore = new TaskCheckpoint.Store(new File(app.getFilesDir(), "tasks"));
        recovery = new RecoveryMode();
        recovery.setListener((reason, since, lastSafe) -> {
            // Coordinator completes these three hookups in BridgeServer:
            //  1. guard pause + autonomy hold (TouchGuard/Autonomy)
            //  2. blackbox record (below, done here)
            //  3. owner notification (OwnerMessages / notification)
            record(new BlackBox.Entry()
                    .actor("recovery").action("recovery.auto_pause")
                    .endpoint("/recovery").capability("autonomy.run")
                    .permissionBasis("owner").verdict("blocked").result("ok")
                    .ownerIntervention("pause").ts(since));
            BridgeEvents.emit("recovery", "auto-pause: " + reason);
        });
    }

    private static byte[] loadOrCreateKey(File f) throws Exception {
        if (f.exists() && f.length() >= 16) {
            String hex = new String(Files.readAllBytes(f.toPath()),
                    StandardCharsets.UTF_8).trim();
            byte[] out = new byte[hex.length() / 2];
            for (int i = 0; i < out.length; i++)
                out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
            if (out.length >= 16) return out;
        }
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        StringBuilder hex = new StringBuilder();
        for (byte b : key) hex.append(String.format("%02x", b));
        Files.write(f.toPath(), hex.toString().getBytes(StandardCharsets.UTF_8));
        return key;
    }

    public static BlackBox blackBox() { return blackBox; }
    public static TaskCheckpoint.Store tasks() { return taskStore; }
    public static RecoveryMode recovery() { return recovery; }

    /**
     * Fire-and-forget audit hook for the BridgeServer action path.
     * Never throws into the action: a recorder failure is emitted as an
     * event, the action's own result stands.
     */
    public static void record(BlackBox.Entry e) {
        BlackBox bb = blackBox;
        if (bb == null) return;
        try { bb.append(e); }
        catch (Exception ex) { BridgeEvents.emit("blackbox", "append failed: " + ex.getMessage()); }
    }
}
