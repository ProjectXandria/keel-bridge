package app.keelbridge;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * KEEL Bridge v1.1 Lane E -- workflow + run-history persistence.
 *
 * Plain-file JSON store (no Android deps; coordinator passes
 * new File(ctx.getFilesDir(), "workflows")):
 *   &lt;dir&gt;/workflows/&lt;id&gt;.json          current workflow
 *   &lt;dir&gt;/versions/&lt;id&gt;/v&lt;n&gt;.json   archived prior versions
 *   &lt;dir&gt;/runs/&lt;run_id&gt;.json          execution history records
 *
 * Writes are atomic (tmp file + rename). Ids are validated against the
 * engine's id pattern before they ever touch a path, so a workflow id can
 * never traverse out of the store directory. Saving a workflow whose
 * content differs from the stored one archives the previous version
 * first; the caller decides version numbers (see
 * WorkflowEngine.bumpVersion) -- the store never silently renumbers.
 */
public final class WorkflowStore {

    private final File workflowsDir;
    private final File versionsDir;
    private final File runsDir;

    public WorkflowStore(File dir) throws IOException {
        this.workflowsDir = new File(dir, "workflows");
        this.versionsDir = new File(dir, "versions");
        this.runsDir = new File(dir, "runs");
        for (File d : new File[]{workflowsDir, versionsDir, runsDir})
            if (!d.exists() && !d.mkdirs())
                throw new IOException("cannot create " + d);
    }

    // ---------------- workflows ----------------

    /**
     * Validate + persist. If a different workflow with the same id exists,
     * archive it under versions/&lt;id&gt;/v&lt;oldVersion&gt;.json first.
     * Returns the stored workflow (with updated_at stamped if absent).
     */
    public synchronized Map<String, Object> saveWorkflow(Map<String, Object> wf)
            throws IOException {
        List<String> err = WorkflowEngine.validate(wf);
        if (!err.isEmpty())
            throw new IllegalArgumentException("invalid workflow: "
                    + String.join("; ", err));
        String id = safeId(WorkflowEngine.str(wf.get("id")));
        Map<String, Object> toStore = WorkflowEngine.Json.deepCopyMap(wf);
        if (toStore.get("updated_at") == null)
            toStore.put("updated_at", System.currentTimeMillis());
        if (toStore.get("created_at") == null) {
            Map<String, Object> existing = getWorkflow(id);
            toStore.put("created_at", existing != null
                    && existing.get("created_at") != null
                    ? existing.get("created_at") : System.currentTimeMillis());
        }
        File f = new File(workflowsDir, id + ".json");
        if (f.exists()) {
            Map<String, Object> old = readJson(f);
            if (old != null && !sameContent(old, toStore)) {
                File vdir = new File(versionsDir, id);
                if (!vdir.exists()) vdir.mkdirs();
                long oldVersion = WorkflowEngine.num(old.get("version"), 1);
                writeAtomic(new File(vdir, "v" + oldVersion + ".json"),
                        WorkflowEngine.Json.pretty(old));
            }
        }
        writeAtomic(f, WorkflowEngine.Json.pretty(toStore));
        return toStore;
    }

    public synchronized Map<String, Object> getWorkflow(String id) throws IOException {
        File f = new File(workflowsDir, safeId(id) + ".json");
        return f.exists() ? readJson(f) : null;
    }

    /** Summaries for GET /workflows: id, name, version, trigger, step count. */
    public synchronized List<Map<String, Object>> listWorkflows() throws IOException {
        List<Map<String, Object>> out = new ArrayList<>();
        File[] kids = workflowsDir.listFiles((d, n) -> n.endsWith(".json"));
        if (kids != null) {
            Arrays.sort(kids, Comparator.comparing(File::getName));
            for (File k : kids) {
                Map<String, Object> wf = readJson(k);
                if (wf == null) continue;
                Map<String, Object> s = new LinkedHashMap<>();
                s.put("id", wf.get("id"));
                s.put("name", wf.get("name"));
                s.put("description", wf.get("description"));
                s.put("version", WorkflowEngine.num(wf.get("version"), 1));
                s.put("trigger", WorkflowEngine.Json.deepCopy(wf.get("trigger")));
                List<Object> steps = WorkflowEngine.list(wf.get("steps"));
                s.put("steps", (long) (steps == null ? 0 : steps.size()));
                s.put("updated_at", wf.get("updated_at"));
                out.add(s);
            }
        }
        return out;
    }

    /** Full workflows (trigger matching needs steps+match). */
    public synchronized List<Map<String, Object>> allWorkflows() throws IOException {
        List<Map<String, Object>> out = new ArrayList<>();
        File[] kids = workflowsDir.listFiles((d, n) -> n.endsWith(".json"));
        if (kids != null) {
            Arrays.sort(kids, Comparator.comparing(File::getName));
            for (File k : kids) {
                Map<String, Object> wf = readJson(k);
                if (wf != null) out.add(wf);
            }
        }
        return out;
    }

    public synchronized boolean deleteWorkflow(String id) throws IOException {
        File f = new File(workflowsDir, safeId(id) + ".json");
        return f.exists() && f.delete();
        // Archived versions + run history are kept on purpose (audit trail).
    }

    /** Archived prior versions of a workflow, oldest first. */
    public synchronized List<Map<String, Object>> listVersions(String id)
            throws IOException {
        List<Map<String, Object>> out = new ArrayList<>();
        File vdir = new File(versionsDir, safeId(id));
        File[] kids = vdir.listFiles((d, n) -> n.endsWith(".json"));
        if (kids != null) {
            Arrays.sort(kids, Comparator.comparingLong(
                    k -> versionOfFile(k.getName())));
            for (File k : kids) {
                Map<String, Object> wf = readJson(k);
                if (wf != null) out.add(wf);
            }
        }
        return out;
    }

    // ---------------- runs / history ----------------

    /** Persist a finished run record (wire as engine HistorySink). */
    public synchronized void saveRun(Map<String, Object> runRecord) throws IOException {
        String runId = safeId(WorkflowEngine.str(runRecord.get("run_id")));
        writeAtomic(new File(runsDir, runId + ".json"),
                WorkflowEngine.Json.pretty(runRecord));
    }

    public synchronized Map<String, Object> getRun(String runId) throws IOException {
        File f = new File(runsDir, safeId(runId) + ".json");
        return f.exists() ? readJson(f) : null;
    }

    /**
     * Run history, newest first. workflowId null = all workflows.
     * limit &lt;= 0 means default 50; hard cap 500.
     */
    public synchronized List<Map<String, Object>> listRuns(String workflowId, int limit)
            throws IOException {
        if (limit <= 0) limit = 50;
        if (limit > 500) limit = 500;
        List<Map<String, Object>> out = new ArrayList<>();
        File[] kids = runsDir.listFiles((d, n) -> n.endsWith(".json"));
        if (kids != null) {
            for (File k : kids) {
                Map<String, Object> run = readJson(k);
                if (run == null) continue;
                if (workflowId != null
                        && !workflowId.equals(WorkflowEngine.str(run.get("workflow_id"))))
                    continue;
                out.add(run);
            }
        }
        out.sort((a, b) -> Long.compare(
                WorkflowEngine.num(b.get("started_at"), 0),
                WorkflowEngine.num(a.get("started_at"), 0)));
        if (out.size() > limit) out = new ArrayList<>(out.subList(0, limit));
        return out;
    }

    /** Delete oldest run records beyond keepNewest. Returns count deleted. */
    public synchronized int pruneRuns(int keepNewest) throws IOException {
        List<Map<String, Object>> all = listRuns(null, 500);
        // listRuns caps at 500; prune in passes if history is larger.
        int deleted = 0;
        if (all.size() <= keepNewest && countRuns() <= keepNewest) return 0;
        List<File> files = new ArrayList<>();
        File[] kids = runsDir.listFiles((d, n) -> n.endsWith(".json"));
        if (kids != null) files.addAll(Arrays.asList(kids));
        files.sort(Comparator.comparingLong(File::lastModified));
        int excess = files.size() - Math.max(0, keepNewest);
        for (int i = 0; i < excess && i < files.size(); i++)
            if (files.get(i).delete()) deleted++;
        return deleted;
    }

    public synchronized int countRuns() {
        File[] kids = runsDir.listFiles((d, n) -> n.endsWith(".json"));
        return kids == null ? 0 : kids.length;
    }

    /** HistorySink adapter: engine.setHistorySink(store.historySink()). */
    public WorkflowEngine.HistorySink historySink() {
        return run -> {
            try { saveRun(run); }
            catch (IOException e) { throw new RuntimeException(e); }
        };
    }

    // ---------------- internals ----------------

    private static String safeId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9._\\-]{1,80}")
                || id.contains(".."))
            throw new IllegalArgumentException("unsafe id: " + id);
        return id;
    }

    private static long versionOfFile(String name) {
        try {
            return Long.parseLong(name.replaceAll("[^0-9]", ""));
        } catch (Exception e) { return 0; }
    }

    private static boolean sameContent(Map<String, Object> a, Map<String, Object> b) {
        Map<String, Object> aa = WorkflowEngine.Json.deepCopyMap(a);
        Map<String, Object> bb = WorkflowEngine.Json.deepCopyMap(b);
        aa.remove("updated_at"); bb.remove("updated_at");
        return WorkflowEngine.Json.write(aa).equals(WorkflowEngine.Json.write(bb));
    }

    private static Map<String, Object> readJson(File f) throws IOException {
        String text = new String(Files.readAllBytes(f.toPath()),
                StandardCharsets.UTF_8);
        try {
            return WorkflowEngine.map(WorkflowEngine.Json.parse(text));
        } catch (IllegalArgumentException e) {
            return null; // corrupt file: skip rather than crash listing
        }
    }

    private static void writeAtomic(File target, String content) throws IOException {
        File tmp = new File(target.getParentFile(),
                target.getName() + ".tmp-" + System.nanoTime());
        Files.write(tmp.toPath(), content.getBytes(StandardCharsets.UTF_8));
        try {
            Files.move(tmp.toPath(), target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(tmp.toPath(), target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
