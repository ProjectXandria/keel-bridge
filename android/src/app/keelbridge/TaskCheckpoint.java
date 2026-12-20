package app.keelbridge;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Task checkpointing (KEEL Bridge v1.1, Lane B).
 *
 * Schema per CONTRACTS.md:
 * {task_id, session, title, step_index, steps_total,
 *  completed:[{step, action, result_hash, ts}], pending_approval,
 *  target_package, last_ui_hash,
 *  state: running|paused|awaiting_approval|done|failed, created, updated}
 *
 * step is the caller-chosen step id (string). step_index is the index of
 * the NEXT step to run and always equals completed.size() in this
 * implementation (steps complete in order; out-of-order completion is
 * refused so resume can trust the prefix).
 *
 * Replay refusal is the load-bearing rule: a completed step id can never
 * be completed or re-executed again -- {@link #markCompleted} and
 * {@link #assertStepRunnable} refuse with stage step_already_completed
 * (coordinator maps to HTTP 409). This is what makes resume-after-crash
 * safe for non-idempotent actions (send, purchase, delete).
 *
 * Resume revalidation inputs are explicit ({@link ResumeInputs}) so the
 * coordinator wires live checks (emergency stop flag, autonomy lease,
 * capability profile, foreground package) and this class stays pure JVM.
 * Resume never auto-approves: a task awaiting approval stays refused
 * until the owner resolves the confirmation through the normal flow.
 *
 * Persistence: one JSON file per task under a directory, atomic
 * tmp+rename writes. Task ids are sanitized to a safe filename alphabet
 * (same approach as Macro.sanitize).
 */
public class TaskCheckpoint {

    public static final String RUNNING = "running";
    public static final String PAUSED = "paused";
    public static final String AWAITING_APPROVAL = "awaiting_approval";
    public static final String DONE = "done";
    public static final String FAILED = "failed";

    public static final class CompletedStep {
        public final String step, action, resultHash;
        public final long ts;
        CompletedStep(String step, String action, String resultHash, long ts) {
            this.step = step; this.action = action;
            this.resultHash = resultHash; this.ts = ts;
        }
        String toJson() {
            return new MiniJson.Obj().str("step", step).str("action", action)
                    .str("result_hash", resultHash).num("ts", ts).toString();
        }
    }

    /** Refusal carrying the contract stage string for HTTP mapping. */
    public static final class CheckpointException extends Exception {
        public final String stage;
        CheckpointException(String stage, String msg) { super(msg); this.stage = stage; }
    }

    public final String taskId;
    public String session, title, targetPackage, lastUiHash, state;
    public int stepsTotal;
    public String pendingApproval; // confirmation id, or null
    public final long created;
    public long updated;
    private final List<CompletedStep> completed = new ArrayList<>();

    public TaskCheckpoint(String taskId, String session, String title,
                          int stepsTotal, String targetPackage) {
        if (taskId == null || taskId.trim().isEmpty())
            throw new IllegalArgumentException("task_id required");
        if (stepsTotal < 0) throw new IllegalArgumentException("steps_total < 0");
        this.taskId = taskId.trim();
        this.session = session == null ? "" : session;
        this.title = title == null ? "" : title;
        this.stepsTotal = stepsTotal;
        this.targetPackage = targetPackage == null ? "" : targetPackage;
        this.lastUiHash = "";
        this.state = RUNNING;
        this.pendingApproval = null;
        this.created = this.updated = System.currentTimeMillis();
    }

    private TaskCheckpoint(String taskId, long created) {
        this.taskId = taskId; this.created = created;
        this.session = ""; this.title = ""; this.targetPackage = "";
        this.lastUiHash = ""; this.state = RUNNING;
    }

    /** Index of the next step to run. */
    public int stepIndex() { return completed.size(); }
    public List<CompletedStep> completed() {
        return Collections.unmodifiableList(new ArrayList<>(completed));
    }
    public boolean isCompleted(String stepId) {
        for (CompletedStep c : completed) if (c.step.equals(stepId)) return true;
        return false;
    }

    /**
     * Gate before executing a step. Completed ids refuse forever, in any
     * state -- this is the replay refusal, checked before the action runs,
     * not after.
     */
    public void assertStepRunnable(String stepId) throws CheckpointException {
        if (stepId == null || stepId.trim().isEmpty())
            throw new CheckpointException("bad_step", "step id required");
        if (isCompleted(stepId))
            throw new CheckpointException("step_already_completed",
                    "step " + stepId + " already completed for task " + taskId);
        if (DONE.equals(state))
            throw new CheckpointException("task_done", "task " + taskId + " is done");
        if (FAILED.equals(state))
            throw new CheckpointException("task_failed", "task " + taskId + " failed");
    }

    /**
     * Records a finished step. resultHash should be a hash of the outcome
     * (e.g. SHA256 of result JSON / ui_hash after) -- never raw contents.
     * Re-completing the same id refuses; completing past steps_total
     * refuses; reaching steps_total flips state to done.
     */
    public synchronized CompletedStep markCompleted(String stepId, String action,
            String resultHash, String uiHashAfter) throws CheckpointException {
        assertStepRunnable(stepId);
        if (stepsTotal > 0 && completed.size() >= stepsTotal)
            throw new CheckpointException("task_done",
                    "all " + stepsTotal + " steps already completed");
        CompletedStep c = new CompletedStep(stepId.trim(),
                action == null ? "" : action,
                resultHash == null ? "" : resultHash,
                System.currentTimeMillis());
        completed.add(c);
        if (uiHashAfter != null && !uiHashAfter.isEmpty()) lastUiHash = uiHashAfter;
        if (stepsTotal > 0 && completed.size() >= stepsTotal) {
            state = DONE;
            pendingApproval = null;
        } else if (AWAITING_APPROVAL.equals(state)) {
            state = RUNNING;
            pendingApproval = null;
        }
        touch();
        return c;
    }

    public synchronized void setPaused(boolean paused) {
        if (DONE.equals(state) || FAILED.equals(state)) return;
        state = paused ? PAUSED : RUNNING;
        touch();
    }

    public synchronized void setAwaitingApproval(String confirmationId) {
        if (DONE.equals(state) || FAILED.equals(state)) return;
        pendingApproval = confirmationId;
        state = confirmationId == null ? RUNNING : AWAITING_APPROVAL;
        touch();
    }

    public synchronized void setFailed() { state = FAILED; pendingApproval = null; touch(); }
    public synchronized void setLastUiHash(String h) {
        if (h != null) { lastUiHash = h; touch(); }
    }
    private void touch() { updated = System.currentTimeMillis(); }

    // ---------------- resume ----------------

    /** Live facts the coordinator supplies at resume time. */
    public static final class ResumeInputs {
        public boolean emergencyStopOn;
        public boolean leaseValid = true;
        public boolean capabilityAllowed = true;
        public String foregroundPackage = ""; // actual foreground now
        public ResumeInputs emergencyStopOn(boolean v) { emergencyStopOn = v; return this; }
        public ResumeInputs leaseValid(boolean v) { leaseValid = v; return this; }
        public ResumeInputs capabilityAllowed(boolean v) { capabilityAllowed = v; return this; }
        public ResumeInputs foregroundPackage(String v) { foregroundPackage = v; return this; }
    }

    public static final class ResumeResult {
        public final boolean ok;
        public final String stage;      // "ok" or refusal stage for HTTP mapping
        public final int nextStep;      // step_index to resume from
        public final List<String> completedStepIds;
        public final List<String> reasons;
        ResumeResult(boolean ok, String stage, int nextStep,
                     List<String> done, List<String> reasons) {
            this.ok = ok; this.stage = stage; this.nextStep = nextStep;
            this.completedStepIds = done; this.reasons = reasons;
        }
        public String toJson() {
            StringBuilder d = new StringBuilder("[");
            for (int i = 0; i < completedStepIds.size(); i++) {
                if (i > 0) d.append(',');
                d.append(MiniJson.esc(completedStepIds.get(i)));
            }
            d.append(']');
            StringBuilder r = new StringBuilder("[");
            for (int i = 0; i < reasons.size(); i++) {
                if (i > 0) r.append(',');
                r.append(MiniJson.esc(reasons.get(i)));
            }
            r.append(']');
            return new MiniJson.Obj().bool("ok", ok).str("stage", stage)
                    .num("next_step", nextStep)
                    .json("completed", d.toString())
                    .json("reasons", r.toString()).toString();
        }
    }

    /**
     * POST /tasks/{id}/resume logic. Revalidates, in order: task state,
     * pending approval, emergency stop, lease, capability, foreground.
     * All failing reasons are collected (owner sees the full list), stage
     * is the first failure. On success state flips to running and the
     * caller executes from nextStep, with completed ids refused by
     * {@link #assertStepRunnable} if anything tries to replay them.
     */
    public synchronized ResumeResult resume(ResumeInputs in) {
        List<String> done = new ArrayList<>();
        for (CompletedStep c : completed) done.add(c.step);
        List<String> reasons = new ArrayList<>();
        String stage = "ok";
        if (DONE.equals(state)) { stage = "task_done"; reasons.add("task already done"); }
        else if (FAILED.equals(state)) { stage = "task_failed"; reasons.add("task failed; start a new task"); }
        else if (AWAITING_APPROVAL.equals(state) || pendingApproval != null) {
            stage = "awaiting_approval";
            reasons.add("confirmation " + pendingApproval + " still pending owner decision");
        }
        if (in != null && in.emergencyStopOn) {
            if ("ok".equals(stage)) stage = "emergency_stop";
            reasons.add("emergency stop is on");
        }
        if (in != null && !in.leaseValid) {
            if ("ok".equals(stage)) stage = "lease_expired";
            reasons.add("autonomy lease not valid");
        }
        if (in != null && !in.capabilityAllowed) {
            if ("ok".equals(stage)) stage = "capability_denied";
            reasons.add("capability profile no longer allows this task");
        }
        if (in != null && targetPackage != null && !targetPackage.isEmpty()
                && in.foregroundPackage != null && !in.foregroundPackage.isEmpty()
                && !targetPackage.equals(in.foregroundPackage)) {
            if ("ok".equals(stage)) stage = "wrong_foreground";
            reasons.add("foreground is " + in.foregroundPackage
                    + ", task expects " + targetPackage);
        }
        boolean ok = reasons.isEmpty();
        if (ok) { state = RUNNING; touch(); }
        return new ResumeResult(ok, stage, stepIndex(), done, reasons);
    }

    // ---------------- JSON ----------------

    public synchronized String toJson() {
        StringBuilder comp = new StringBuilder("[");
        for (int i = 0; i < completed.size(); i++) {
            if (i > 0) comp.append(',');
            comp.append(completed.get(i).toJson());
        }
        comp.append(']');
        MiniJson.Obj o = new MiniJson.Obj()
                .str("task_id", taskId).str("session", session).str("title", title)
                .num("step_index", stepIndex()).num("steps_total", stepsTotal)
                .json("completed", comp.toString());
        if (pendingApproval == null) o.nul("pending_approval");
        else o.str("pending_approval", pendingApproval);
        return o.str("target_package", targetPackage)
                .str("last_ui_hash", lastUiHash).str("state", state)
                .num("created", created).num("updated", updated).toString();
    }

    public static TaskCheckpoint fromJson(String json) {
        Map<String, Object> m = MiniJson.parseObj(json);
        String id = MiniJson.str(m, "task_id", "");
        if (id.isEmpty()) throw new IllegalArgumentException("checkpoint missing task_id");
        TaskCheckpoint t = new TaskCheckpoint(id, MiniJson.lng(m, "created", 0));
        t.session = MiniJson.str(m, "session", "");
        t.title = MiniJson.str(m, "title", "");
        t.stepsTotal = (int) MiniJson.lng(m, "steps_total", 0);
        Object pa = m.get("pending_approval");
        t.pendingApproval = pa instanceof String ? (String) pa : null;
        t.targetPackage = MiniJson.str(m, "target_package", "");
        t.lastUiHash = MiniJson.str(m, "last_ui_hash", "");
        String st = MiniJson.str(m, "state", RUNNING);
        if (!st.equals(RUNNING) && !st.equals(PAUSED) && !st.equals(AWAITING_APPROVAL)
                && !st.equals(DONE) && !st.equals(FAILED))
            throw new IllegalArgumentException("bad checkpoint state: " + st);
        t.state = st;
        t.updated = MiniJson.lng(m, "updated", t.created);
        Object comp = m.get("completed");
        if (comp instanceof List) {
            for (Object o : (List<?>) comp) {
                if (!(o instanceof Map)) throw new IllegalArgumentException("bad completed entry");
                @SuppressWarnings("unchecked")
                Map<String, Object> c = (Map<String, Object>) o;
                String step = MiniJson.str(c, "step", "");
                if (step.isEmpty()) throw new IllegalArgumentException("completed entry missing step");
                if (t.isCompleted(step))
                    throw new IllegalArgumentException("duplicate completed step in file: " + step);
                t.completed.add(new CompletedStep(step,
                        MiniJson.str(c, "action", ""),
                        MiniJson.str(c, "result_hash", ""),
                        MiniJson.lng(c, "ts", 0)));
            }
        }
        // step_index in file is advisory; completed list is the truth.
        return t;
    }

    // ---------------- store ----------------

    /** Directory-backed persistence: <dir>/<sanitized task_id>.json */
    public static final class Store {
        private final File dir;
        private final Map<String, TaskCheckpoint> cache = new LinkedHashMap<>();

        public Store(File dir) { this.dir = dir; }

        static String sanitize(String id) {
            String n = id == null ? "task" : id.replaceAll("[^A-Za-z0-9._\\-]", "_");
            if (n.isEmpty() || n.equals(".") || n.equals("..")) n = "task";
            return n.length() > 80 ? n.substring(0, 80) : n;
        }

        private File fileFor(String taskId) {
            return new File(dir, sanitize(taskId) + ".json");
        }

        public synchronized void save(TaskCheckpoint t) throws IOException {
            if (!dir.exists()) dir.mkdirs();
            File f = fileFor(t.taskId);
            File tmp = new File(dir, sanitize(t.taskId) + ".json.tmp");
            Files.write(tmp.toPath(), t.toJson().getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp.toPath(), f.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException atomicUnsupported) {
                Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            cache.put(t.taskId, t);
        }

        /** Cache first, then disk (post-restart resume path). Null if absent. */
        public synchronized TaskCheckpoint load(String taskId) throws IOException {
            TaskCheckpoint t = cache.get(taskId);
            if (t != null) return t;
            File f = fileFor(taskId);
            if (!f.exists()) return null;
            t = fromJson(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            cache.put(t.taskId, t);
            return t;
        }

        public synchronized List<TaskCheckpoint> list() throws IOException {
            if (dir.exists()) {
                File[] kids = dir.listFiles((d, n) -> n.endsWith(".json"));
                if (kids != null) for (File k : kids) {
                    String name = k.getName();
                    String id = name.substring(0, name.length() - 5);
                    boolean cached = false;
                    for (String key : cache.keySet())
                        if (sanitize(key).equals(id)) { cached = true; break; }
                    if (!cached) {
                        try {
                            TaskCheckpoint t = fromJson(new String(
                                    Files.readAllBytes(k.toPath()), StandardCharsets.UTF_8));
                            cache.put(t.taskId, t);
                        } catch (RuntimeException corrupt) {
                            // Skip unreadable checkpoint; never crash listing.
                        }
                    }
                }
            }
            return new ArrayList<>(cache.values());
        }

        public synchronized boolean delete(String taskId) {
            cache.remove(taskId);
            File f = fileFor(taskId);
            return f.exists() && f.delete();
        }
    }
}
