package app.keelbridge;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * Owner message queue (v0.11.5): text the owner types to your agent from
 * the guard-pill keyboard button while hands are running. File-backed
 * so messages survive a service restart and wait until the agent polls
 * and acks them over the API.
 *
 * Pure Java (java.io / java.util only), harness-testable off-device.
 *
 * On-disk format, one message per line:
 *   #nextId=N                      (first line, always)
 *   id TAB tsMillis TAB base64utf8
 * nextId is persisted so ids stay monotonic even after ack-all plus
 * a restart (an acked id is never reused, so a client's since=
 * cursor can never silently skip or re-see a message).
 *
 * add() rejects rather than truncates: empty/blank text returns -1,
 * text over MAX_CHARS returns -2. A silently truncated owner message
 * is worse than a refused one the UI can buzz about.
 * Queue is capped at MAX_QUEUE; beyond that the oldest are dropped.
 * Every mutation rewrites the file via temp + rename.
 */
public class OwnerMessages {
    public static final int MAX_CHARS = 2000;
    public static final int MAX_QUEUE = 200;

    public static final class Msg {
        public final long id;
        public final long ts;
        public final String text;
        public Msg(long id, long ts, String text) {
            this.id = id; this.ts = ts; this.text = text;
        }
    }

    private final File file;
    private final List<Msg> queue = new ArrayList<>();
    private long nextId = 1;

    public OwnerMessages(File file) {
        this.file = file;
        load();
    }

    /** Queue a message. Returns its id, -1 for empty/blank,
     *  -2 for over MAX_CHARS. Rejected adds change nothing. */
    public synchronized long add(String text) {
        if (text == null || text.trim().isEmpty()) return -1;
        if (text.length() > MAX_CHARS) return -2;
        Msg m = new Msg(nextId++, System.currentTimeMillis(), text);
        queue.add(m);
        while (queue.size() > MAX_QUEUE) queue.remove(0);
        persist();
        return m.id;
    }

    /** Messages with id > sinceId, oldest first. */
    public synchronized List<Msg> listSince(long sinceId) {
        List<Msg> out = new ArrayList<>();
        for (Msg m : queue) if (m.id > sinceId) out.add(m);
        return out;
    }

    /** Remove every message with id <= id. Returns how many went. */
    public synchronized int ack(long id) {
        int before = queue.size();
        queue.removeIf(m -> m.id <= id);
        int removed = before - queue.size();
        if (removed > 0) persist();
        return removed;
    }

    public synchronized int pending() { return queue.size(); }

    /** Highest id ever assigned (0 if none), acked or not. */
    public synchronized long latestId() { return nextId - 1; }

    private void load() {
        if (file == null || !file.isFile()) return;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            long maxId = 0;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("#nextId=")) {
                    try {
                        nextId = Math.max(nextId,
                                Long.parseLong(line.substring(8).trim()));
                    } catch (NumberFormatException ignored) {}
                    continue;
                }
                String[] parts = line.split("\t", 3);
                if (parts.length < 3) continue;
                try {
                    long id = Long.parseLong(parts[0]);
                    long ts = Long.parseLong(parts[1]);
                    String text = new String(
                            Base64.getDecoder().decode(parts[2]),
                            StandardCharsets.UTF_8);
                    queue.add(new Msg(id, ts, text));
                    if (id > maxId) maxId = id;
                } catch (Exception ignored) {
                    // One corrupt line never loses the rest of the queue.
                }
            }
            // Belt and braces: never reuse an id still in the file,
            // even if the header was lost or hand-edited.
            if (nextId <= maxId) nextId = maxId + 1;
            while (queue.size() > MAX_QUEUE) queue.remove(0);
        } catch (Exception ignored) {}
    }

    private void persist() {
        if (file == null) return;
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            File tmp = new File(parent, file.getName() + ".tmp");
            StringBuilder sb = new StringBuilder();
            sb.append("#nextId=").append(nextId).append('\n');
            for (Msg m : queue) {
                sb.append(m.id).append('\t').append(m.ts).append('\t')
                        .append(Base64.getEncoder().encodeToString(
                                m.text.getBytes(StandardCharsets.UTF_8)))
                        .append('\n');
            }
            try (OutputStream os = new FileOutputStream(tmp)) {
                os.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(file)) {
                // Rename across filesystems can fail; fall back to a
                // direct rewrite so the queue is never silently lost.
                try (OutputStream os = new FileOutputStream(file)) {
                    os.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                }
                tmp.delete();
            }
        } catch (Exception ignored) {}
    }
}
