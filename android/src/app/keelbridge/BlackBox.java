package app.keelbridge;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Black Box flight recorder (KEEL Bridge v1.1, Lane B).
 *
 * Append-only JSONL, hash-chained: every record carries prev_hash and
 * hash = SHA256(prev_hash + canonical record sans hash), canonical being
 * the fixed field order emitted by {@link Record#canonicalSansHash()}.
 * Editing, deleting, or reordering any record breaks every later link.
 *
 * Redaction is structural, not best-effort: the record schema has no field
 * that can hold message contents, typed text, tokens, or screenshots.
 * Typed text enters only through {@link Entry#typedText(String)} and is
 * reduced immediately to {text_len, text_sha256_prefix}; the string itself
 * is never stored. Free-form fields (endpoint, action, session, actor)
 * additionally pass {@link #redact(String)} which strips credential-shaped
 * substrings (token=..., Bearer ..., password=...) before they can land
 * in the file, and caps field length.
 *
 * Rotation: one archive generation (blackbox.1.jsonl), cap default 2MB --
 * same shape as the existing BridgeEvents audit rotation. The chain does
 * NOT reset at rotation: the first record of the new file chains from the
 * last hash of the archived file, and exports carry that anchor as
 * chain_anchor so a single-file export still verifies end to end.
 *
 * Export is HMAC-SHA256 signed with a device key held in app-private
 * storage (glue owns key storage; this class only takes the bytes).
 * The signature binds chain_head + record count + every record hash, so
 * an attacker who recomputes the whole chain still cannot forge an
 * export without the key. {@link #verifyExport} checks chain linkage,
 * per-record hashes, chain head, and signature (constant-time compare).
 *
 * Pure JVM: no Android imports. Thread-safe; appends are synchronized and
 * flushed per record (open-append-close, like BridgeEvents.audit).
 */
public class BlackBox {

    public static final long DEFAULT_MAX_BYTES = 2L * 1024 * 1024;
    public static final String GENESIS_HASH = repeat('0', 64);

    private static final Set<String> BASES = set("manual", "autonomy", "elevated", "workflow", "owner");
    private static final Set<String> VERDICTS = set("allowed", "denied", "confirmed", "blocked", "error");
    private static final Set<String> RESULTS = set("ok", "fail", "timeout");
    private static final Set<String> INTERVENTIONS = set("none", "pause", "stop", "approve", "deny", "message");
    private static final int FIELD_CAP = 256;
    private static final Set<String> RECORD_KEYS = set(
            "seq", "ts", "session", "actor", "action", "endpoint", "target_package",
            "capability", "permission_basis", "verdict", "result", "duration_ms",
            "owner_intervention", "ui_hash", "text_len", "text_sha256_prefix",
            "prev_hash", "hash");

    private final File file;
    private final long maxBytes;
    private final byte[] hmacKey; // may be null: record/search work, export unsigned-refused
    private final List<Record> records = new ArrayList<>();
    private long nextSeq = 1;
    private String headHash = GENESIS_HASH;
    private int droppedTailLines = 0;

    /**
     * Opens (creating on first append) the JSONL at {@code file}. Existing
     * records are loaded and chain-verified; a torn final line (crash
     * mid-append) is dropped and counted in {@link #droppedTailLines()},
     * corruption anywhere else throws -- fail closed, never silently
     * continue a broken chain.
     */
    public BlackBox(File file, long maxBytes, byte[] hmacKey) throws IOException {
        this.file = file;
        this.maxBytes = maxBytes > 0 ? maxBytes : DEFAULT_MAX_BYTES;
        this.hmacKey = hmacKey == null ? null : hmacKey.clone();
        if (file.exists() && file.length() > 0) load();
    }

    public BlackBox(File file, byte[] hmacKey) throws IOException {
        this(file, DEFAULT_MAX_BYTES, hmacKey);
    }

    private void load() throws IOException {
        String all = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        String[] lines = all.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) continue;
            Record r;
            try {
                r = Record.fromJson(line);
            } catch (RuntimeException e) {
                boolean onlyTailLeft = true;
                for (int j = i + 1; j < lines.length; j++)
                    if (!lines[j].trim().isEmpty()) { onlyTailLeft = false; break; }
                if (onlyTailLeft) { droppedTailLines++; break; }
                throw new IOException("blackbox corrupt at line " + (i + 1) + ": " + e.getMessage());
            }
            records.add(r);
        }
        VerifyResult v = verifyChain(records);
        if (!v.ok) throw new IOException("blackbox chain broken: " + v.detail);
        if (droppedTailLines > 0) {
            // Truncate the torn tail so the next append starts on a clean
            // line boundary instead of gluing onto crash debris.
            StringBuilder clean = new StringBuilder();
            for (Record r : records) clean.append(r.toJson()).append('\n');
            Files.write(file.toPath(), clean.toString().getBytes(StandardCharsets.UTF_8));
        }
        if (!records.isEmpty()) {
            Record last = records.get(records.size() - 1);
            nextSeq = last.seq + 1;
            headHash = last.hash;
        }
    }

    // ---------------- entry / record ----------------

    /** What the coordinator hands in. Typed text is reduced, never kept. */
    public static final class Entry {
        String session = "", actor = "", action = "", endpoint = "";
        String targetPackage = "", capability = "";
        String permissionBasis = "manual", verdict = "allowed", result = "ok";
        long durationMs = 0;
        String ownerIntervention = "none";
        String uiHash = "";            // screen-state hash for playback (not an image)
        long ts = 0;                   // 0 = now; settable for tests/imports
        int textLen = -1;              // -1 = no typed text on this action
        String textSha256Prefix = "";

        public Entry session(String v) { session = v; return this; }
        public Entry actor(String v) { actor = v; return this; }
        public Entry action(String v) { action = v; return this; }
        public Entry endpoint(String v) { endpoint = v; return this; }
        public Entry targetPackage(String v) { targetPackage = v; return this; }
        public Entry capability(String v) { capability = v; return this; }
        public Entry permissionBasis(String v) { permissionBasis = v; return this; }
        public Entry verdict(String v) { verdict = v; return this; }
        public Entry result(String v) { result = v; return this; }
        public Entry durationMs(long v) { durationMs = v; return this; }
        public Entry ownerIntervention(String v) { ownerIntervention = v; return this; }
        public Entry uiHash(String v) { uiHash = v; return this; }
        public Entry ts(long v) { ts = v; return this; }
        /** Records ONLY length + hash prefix. The text itself is dropped here. */
        public Entry typedText(String text) {
            if (text == null) { textLen = -1; textSha256Prefix = ""; return this; }
            textLen = text.length();
            textSha256Prefix = sha256Hex(text).substring(0, 16);
            return this;
        }
    }

    /** One immutable chained record, schema per CONTRACTS.md (+ ui_hash). */
    public static final class Record {
        public final long seq, ts, durationMs;
        public final String session, actor, action, endpoint, targetPackage;
        public final String capability, permissionBasis, verdict, result;
        public final String ownerIntervention, uiHash;
        public final int textLen;               // -1 when absent
        public final String textSha256Prefix;   // "" when absent
        public final String prevHash, hash;

        Record(long seq, long ts, String session, String actor, String action,
               String endpoint, String targetPackage, String capability,
               String permissionBasis, String verdict, String result,
               long durationMs, String ownerIntervention, String uiHash,
               int textLen, String textSha256Prefix, String prevHash, String hash) {
            this.seq = seq; this.ts = ts; this.session = session; this.actor = actor;
            this.action = action; this.endpoint = endpoint;
            this.targetPackage = targetPackage; this.capability = capability;
            this.permissionBasis = permissionBasis; this.verdict = verdict;
            this.result = result; this.durationMs = durationMs;
            this.ownerIntervention = ownerIntervention; this.uiHash = uiHash;
            this.textLen = textLen; this.textSha256Prefix = textSha256Prefix;
            this.prevHash = prevHash; this.hash = hash;
        }

        /** Canonical form the hash commits to: fixed order, sans hash. */
        String canonicalSansHash() {
            MiniJson.Obj o = new MiniJson.Obj()
                    .num("seq", seq).num("ts", ts)
                    .str("session", session).str("actor", actor)
                    .str("action", action).str("endpoint", endpoint)
                    .str("target_package", targetPackage)
                    .str("capability", capability)
                    .str("permission_basis", permissionBasis)
                    .str("verdict", verdict).str("result", result)
                    .num("duration_ms", durationMs)
                    .str("owner_intervention", ownerIntervention)
                    .str("ui_hash", uiHash);
            if (textLen >= 0) o.num("text_len", textLen).str("text_sha256_prefix", textSha256Prefix);
            o.str("prev_hash", prevHash);
            return o.toString();
        }

        public String toJson() {
            String c = canonicalSansHash();
            return c.substring(0, c.length() - 1) + ",\"hash\":" + MiniJson.esc(hash) + "}";
        }

        static Record fromJson(String json) {
            Map<String, Object> m = MiniJson.parseObj(json);
            Record r = new Record(
                    MiniJson.lng(m, "seq", -1), MiniJson.lng(m, "ts", 0),
                    MiniJson.str(m, "session", ""), MiniJson.str(m, "actor", ""),
                    MiniJson.str(m, "action", ""), MiniJson.str(m, "endpoint", ""),
                    MiniJson.str(m, "target_package", ""), MiniJson.str(m, "capability", ""),
                    MiniJson.str(m, "permission_basis", ""), MiniJson.str(m, "verdict", ""),
                    MiniJson.str(m, "result", ""), MiniJson.lng(m, "duration_ms", 0),
                    MiniJson.str(m, "owner_intervention", ""), MiniJson.str(m, "ui_hash", ""),
                    (int) MiniJson.lng(m, "text_len", -1),
                    MiniJson.str(m, "text_sha256_prefix", ""),
                    MiniJson.str(m, "prev_hash", ""), MiniJson.str(m, "hash", ""));
            if (r.seq < 0 || r.hash.isEmpty() || r.prevHash.isEmpty())
                throw new IllegalArgumentException("record missing seq/hash/prev_hash");
            return r;
        }

        String computeHash() { return sha256Hex(prevHash + canonicalSansHash()); }
    }

    // ---------------- append ----------------

    /**
     * Validates enums (fail closed on coordinator bugs -- glue catches so an
     * audit failure never breaks the action itself), redacts free-form
     * fields, chains, appends one JSONL line, rotates past the cap.
     */
    public synchronized Record append(Entry e) throws IOException {
        require(BASES, e.permissionBasis, "permission_basis");
        require(VERDICTS, e.verdict, "verdict");
        require(RESULTS, e.result, "result");
        require(INTERVENTIONS, e.ownerIntervention, "owner_intervention");
        long ts = e.ts > 0 ? e.ts : System.currentTimeMillis();
        Record draft = new Record(nextSeq, ts,
                clean(e.session), clean(e.actor), clean(e.action), clean(e.endpoint),
                clean(e.targetPackage), clean(e.capability),
                e.permissionBasis, e.verdict, e.result,
                Math.max(0, e.durationMs), e.ownerIntervention,
                clean(e.uiHash), e.textLen, e.textSha256Prefix, headHash, "");
        Record r = new Record(draft.seq, draft.ts, draft.session, draft.actor,
                draft.action, draft.endpoint, draft.targetPackage, draft.capability,
                draft.permissionBasis, draft.verdict, draft.result, draft.durationMs,
                draft.ownerIntervention, draft.uiHash, draft.textLen,
                draft.textSha256Prefix, draft.prevHash, draft.computeHash());
        rotateIfNeeded();
        File parent = file.getAbsoluteFile().getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        try (OutputStream os = new FileOutputStream(file, true)) {
            os.write((r.toJson() + "\n").getBytes(StandardCharsets.UTF_8));
            os.flush();
        }
        records.add(r);
        nextSeq++;
        headHash = r.hash;
        return r;
    }

    private void rotateIfNeeded() {
        if (!file.exists() || file.length() <= maxBytes) return;
        File old = new File(file.getParentFile(), archiveName(file.getName()));
        if (old.exists()) old.delete();
        file.renameTo(old);
        // Chain continues across rotation: headHash/nextSeq are kept, and
        // in-memory records are dropped so search/export describe the
        // current file; its first record's prev_hash is the anchor.
        records.clear();
    }

    static String archiveName(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) + ".1" + name.substring(dot) : name + ".1";
    }

    // ---------------- search / playback ----------------

    /**
     * Contract filters: session, action, since, until, verdict, limit.
     * Empty string / 0 = unbounded. Chronological; when matches exceed
     * limit the most recent {@code limit} are returned (NotifyInbox shape).
     */
    public synchronized List<Record> search(String session, String action,
            long since, long until, String verdict, int limit) {
        List<Record> out = new ArrayList<>();
        for (Record r : records) {
            if (session != null && !session.isEmpty() && !session.equals(r.session)) continue;
            if (action != null && !action.isEmpty() && !action.equals(r.action)) continue;
            if (verdict != null && !verdict.isEmpty() && !verdict.equals(r.verdict)) continue;
            if (since > 0 && r.ts < since) continue;
            if (until > 0 && r.ts > until) continue;
            out.add(r);
        }
        if (limit > 0 && out.size() > limit)
            out = new ArrayList<>(out.subList(out.size() - limit, out.size()));
        return out;
    }

    /** One playback step: what happened + the screen-state hash after it. */
    public static final class PlaybackStep {
        public final long seq, ts, durationMs;
        public final String action, endpoint, targetPackage, verdict, result, uiHash;
        PlaybackStep(Record r) {
            seq = r.seq; ts = r.ts; durationMs = r.durationMs;
            action = r.action; endpoint = r.endpoint;
            targetPackage = r.targetPackage; verdict = r.verdict;
            result = r.result; uiHash = r.uiHash;
        }
        public String toJson() {
            return new MiniJson.Obj().num("seq", seq).num("ts", ts)
                    .str("action", action).str("endpoint", endpoint)
                    .str("target_package", targetPackage)
                    .str("verdict", verdict).str("result", result)
                    .num("duration_ms", durationMs).str("ui_hash", uiHash)
                    .toString();
        }
    }

    /** Ordered steps for one session, for reconstruction (hashes, no images). */
    public synchronized List<PlaybackStep> playback(String session) {
        List<PlaybackStep> out = new ArrayList<>();
        for (Record r : records)
            if (session == null || session.isEmpty() || session.equals(r.session))
                out.add(new PlaybackStep(r));
        return out;
    }

    public String playbackJson(String session) {
        StringBuilder b = new StringBuilder("{\"ok\":true,\"session\":")
                .append(MiniJson.esc(session == null ? "" : session))
                .append(",\"steps\":[");
        List<PlaybackStep> steps = playback(session);
        for (int i = 0; i < steps.size(); i++) {
            if (i > 0) b.append(',');
            b.append(steps.get(i).toJson());
        }
        return b.append("]}").toString();
    }

    // ---------------- verify / export ----------------

    public static final class VerifyResult {
        public final boolean ok;
        public final String detail;
        public final long badSeq; // -1 when ok / not record-specific
        VerifyResult(boolean ok, String detail, long badSeq) {
            this.ok = ok; this.detail = detail; this.badSeq = badSeq;
        }
        @Override public String toString() {
            return ok ? "ok" : "FAIL seq=" + badSeq + " " + detail;
        }
    }

    /**
     * Checks seq monotonicity, prev_hash linkage (first record may anchor
     * to a rotated-away predecessor), and every record hash.
     */
    public static VerifyResult verifyChain(List<Record> rs) {
        String prev = null;
        long prevSeq = -1;
        for (Record r : rs) {
            if (prev != null && !prev.equals(r.prevHash))
                return new VerifyResult(false, "prev_hash link broken", r.seq);
            if (prevSeq >= 0 && r.seq != prevSeq + 1)
                return new VerifyResult(false, "seq gap/reorder", r.seq);
            if (!r.computeHash().equals(r.hash))
                return new VerifyResult(false, "record hash mismatch (tampered)", r.seq);
            prev = r.hash;
            prevSeq = r.seq;
        }
        return new VerifyResult(true, rs.size() + " records", -1);
    }

    public synchronized VerifyResult verify() { return verifyChain(records); }
    public synchronized String chainHead() { return headHash; }
    public synchronized int size() { return records.size(); }
    public int droppedTailLines() { return droppedTailLines; }
    public synchronized List<Record> records() {
        return Collections.unmodifiableList(new ArrayList<>(records));
    }

    /** Fingerprint for GET /blackbox/verify-key: identifies key, reveals nothing. */
    public String keyFingerprint() {
        if (hmacKey == null) return "";
        return sha256Hex(hmacKey).substring(0, 16);
    }

    private String sign(List<Record> rs, String head) {
        StringBuilder msg = new StringBuilder(head).append('.').append(rs.size());
        for (Record r : rs) msg.append('.').append(r.hash);
        return hmacHex(hmacKey, msg.toString());
    }

    /**
     * GET /blackbox/export body: {records, chain_head, signature, ...}.
     * Refuses when no device key is configured -- an unsigned export that
     * looks signed is worse than none.
     */
    public synchronized String exportJson() {
        if (hmacKey == null || hmacKey.length == 0)
            throw new IllegalStateException("no device key: signed export unavailable");
        StringBuilder recs = new StringBuilder("[");
        for (int i = 0; i < records.size(); i++) {
            if (i > 0) recs.append(',');
            recs.append(records.get(i).toJson());
        }
        recs.append(']');
        String anchor = records.isEmpty() ? GENESIS_HASH : records.get(0).prevHash;
        return new MiniJson.Obj()
                .bool("ok", true)
                .num("exported_ts", System.currentTimeMillis())
                .num("count", records.size())
                .str("chain_anchor", anchor)
                .str("chain_head", headHash)
                .str("sig_alg", "HMAC-SHA256")
                .str("key_fingerprint", keyFingerprint())
                .json("records", recs.toString())
                .str("signature", sign(records, headHash))
                .toString();
    }

    /** Full export verification: parse, chain, head, count, signature. */
    public static VerifyResult verifyExport(String exportJson, byte[] key) {
        if (key == null || key.length == 0)
            return new VerifyResult(false, "no key supplied", -1);
        Map<String, Object> m;
        try { m = MiniJson.parseObj(exportJson); }
        catch (RuntimeException e) { return new VerifyResult(false, "unparseable export", -1); }
        Object recsObj = m.get("records");
        if (!(recsObj instanceof List))
            return new VerifyResult(false, "records missing", -1);
        List<Record> rs = new ArrayList<>();
        try {
            for (Object o : (List<?>) recsObj) {
                if (!(o instanceof Map)) return new VerifyResult(false, "record not object", -1);
                Map<?, ?> rec = (Map<?, ?>) o;
                // Unknown keys refuse: canonical hashing would otherwise
                // let an export smuggle extra fields past verification.
                for (Object k : rec.keySet())
                    if (!RECORD_KEYS.contains(String.valueOf(k)))
                        return new VerifyResult(false, "unknown record field: " + k, -1);
                rs.add(Record.fromJson(mapToJson(rec)));
            }
        } catch (RuntimeException e) {
            return new VerifyResult(false, "bad record: " + e.getMessage(), -1);
        }
        VerifyResult chain = verifyChain(rs);
        if (!chain.ok) return chain;
        String head = rs.isEmpty() ? GENESIS_HASH : rs.get(rs.size() - 1).hash;
        if (!head.equals(MiniJson.str(m, "chain_head", "")))
            return new VerifyResult(false, "chain_head mismatch", -1);
        if (MiniJson.lng(m, "count", -1) != rs.size())
            return new VerifyResult(false, "count mismatch", -1);
        String anchor = rs.isEmpty() ? GENESIS_HASH : rs.get(0).prevHash;
        if (!anchor.equals(MiniJson.str(m, "chain_anchor", "")))
            return new VerifyResult(false, "chain_anchor mismatch", -1);
        StringBuilder msg = new StringBuilder(head).append('.').append(rs.size());
        for (Record r : rs) msg.append('.').append(r.hash);
        String expected = hmacHex(key, msg.toString());
        String given = MiniJson.str(m, "signature", "");
        boolean sigOk = MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                given.getBytes(StandardCharsets.UTF_8));
        if (!sigOk) return new VerifyResult(false, "signature mismatch", -1);
        return new VerifyResult(true, rs.size() + " records, signature ok", -1);
    }

    /** Re-serializes a parsed record map in canonical field order. */
    private static String mapToJson(Map<?, ?> raw) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        for (Map.Entry<?, ?> e : raw.entrySet())
            m.put(String.valueOf(e.getKey()), e.getValue());
        Record r = new Record(
                MiniJson.lng(m, "seq", -1), MiniJson.lng(m, "ts", 0),
                MiniJson.str(m, "session", ""), MiniJson.str(m, "actor", ""),
                MiniJson.str(m, "action", ""), MiniJson.str(m, "endpoint", ""),
                MiniJson.str(m, "target_package", ""), MiniJson.str(m, "capability", ""),
                MiniJson.str(m, "permission_basis", ""), MiniJson.str(m, "verdict", ""),
                MiniJson.str(m, "result", ""), MiniJson.lng(m, "duration_ms", 0),
                MiniJson.str(m, "owner_intervention", ""), MiniJson.str(m, "ui_hash", ""),
                (int) MiniJson.lng(m, "text_len", -1),
                MiniJson.str(m, "text_sha256_prefix", ""),
                MiniJson.str(m, "prev_hash", ""), MiniJson.str(m, "hash", ""));
        return r.toJson();
    }

    // ---------------- redaction ----------------

    // Android ICU regex: escape hyphens in character classes and guard
    // every compile. A pattern failure must never poison this class, and
    // fallbacks over-redact (fail closed for secrets), never under-redact.
    private static Pattern safePattern(String primary, String fallback) {
        try { return Pattern.compile(primary); }
        catch (Throwable t) {
            try { return Pattern.compile(fallback); }
            catch (Throwable t2) { return Pattern.compile("\\S+"); } // redact everything
        }
    }

    private static final Pattern CRED_KV = safePattern(
            "(?i)\\b(token|access_token|refresh_token|api[_\\-]?key|secret|password|passwd|pwd|"
            + "authorization|auth|credential|session[_\\-]?key|private[_\\-]?key)\\b\\s*[:=]\\s*[^\\s&,;\"']+",
            "(?i)\\b(token|secret|password|auth|credential|key)\\b\\s*[:=]\\s*\\S+");
    private static final Pattern BEARER = safePattern("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=\\-]+", "(?i)\\bBearer\\s+\\S+");
    private static final Pattern LONG_SECRET = safePattern("\\b[A-Za-z0-9_\\-]{40,}\\b", "\\S{32,}");

    /**
     * Strips credential-shaped substrings from a free-form field. Defense
     * in depth behind the schema (which has nowhere to put contents):
     * catches a coordinator bug like logging "/tap?token=..." as endpoint.
     * Hash-shaped values (ui_hash, 64 hex) are exempt from the long-token
     * rule so playback hashes survive.
     */
    public static String redact(String s) {
        if (s == null) return "";
        String out = BEARER.matcher(s).replaceAll("Bearer [redacted]");
        out = CRED_KV.matcher(out).replaceAll("$1=[redacted]");
        java.util.regex.Matcher m = LONG_SECRET.matcher(out);
        StringBuilder b = new StringBuilder();
        while (m.find()) {
            String tok = m.group();
            boolean hexHash = tok.matches("[0-9a-fA-F]{40,64}");
            m.appendReplacement(b, hexHash ? tok : "[redacted]");
        }
        m.appendTail(b);
        return b.toString();
    }

    private static String clean(String s) {
        String out = redact(s == null ? "" : s.trim());
        return out.length() > FIELD_CAP ? out.substring(0, FIELD_CAP) : out;
    }

    // ---------------- crypto helpers ----------------

    static String sha256Hex(String s) {
        return sha256Hex(s.getBytes(StandardCharsets.UTF_8));
    }

    static String sha256Hex(byte[] data) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder b = new StringBuilder(d.length * 2);
            for (byte x : d) b.append(String.format("%02x", x));
            return b.toString();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    static String hmacHex(byte[] key, String msg) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            byte[] d = mac.doFinal(msg.getBytes(StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder(d.length * 2);
            for (byte x : d) b.append(String.format("%02x", x));
            return b.toString();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static void require(Set<String> allowed, String v, String field) {
        if (v == null || !allowed.contains(v))
            throw new IllegalArgumentException("blackbox " + field + " not in " + allowed + ": " + v);
    }

    private static Set<String> set(String... v) {
        return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(v)));
    }

    private static String repeat(char c, int n) {
        char[] a = new char[n];
        Arrays.fill(a, c);
        return new String(a);
    }
}
