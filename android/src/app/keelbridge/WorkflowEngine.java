package app.keelbridge;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KEEL Bridge v1.1 Lane E -- workflow engine (visual automation builder core).
 *
 * Pure JVM logic: no Android, no org.json. JSON is handled by the small
 * self-contained {@link Json} codec below so the same source compiles in the
 * app (coordinator sed-renames the package for the public tree) and under a
 * plain javac harness.
 *
 * SAFETY CONTRACT (non-negotiable, per CONTRACTS.md "Workflows"):
 *  - Every {@code action} step MUST pass the host-supplied {@link AuthGate}
 *    before the host {@link StepRunner} is invoked. The coordinator wires
 *    that gate to capability firewall + transaction guard + black box.
 *  - The engine NEVER executes an action itself and NEVER bypasses the
 *    gate: a null gate, a gate exception, or a gate "block" verdict means
 *    the action does not run (fail closed).
 *  - A gate "confirm" verdict and every {@code approval} step go through
 *    the host {@link Approver} (owner confirmation flow). A null approver
 *    or a denial stops the run; denials are never retried and never
 *    downgraded by on_error handling.
 *  - inspect/classify/draft/notify/delay/condition are read-or-owner-only
 *    steps. notify is restricted to channel "owner" or "log" by validation;
 *    anything that leaves the device must be an action step behind the gate.
 *
 * Workflow JSON format (schema_version 1):
 * <pre>
 * { "id":"...", "name":"...", "version":1, "schema_version":1,
 *   "trigger":{"type":"manual|notification|schedule|event","match":{...}},
 *   "vars":{...},
 *   "steps":[ {"id":"s1","type":"inspect|classify|draft|approval|action|
 *               condition|delay|notify", ...type fields...,
 *               "retries":{"max":2,"backoff_ms":500},
 *               "on_error":"stop|continue", "next":"optionalStepId"} ],
 *   "on_error":"stop|continue" }
 * </pre>
 * Strings in step fields may embed {{trigger.title}},
 * {{steps.&lt;id&gt;.output.&lt;field&gt;}} and {{vars.&lt;name&gt;}} templates.
 * Condition steps: {"type":"condition","if":"&lt;expr&gt;","then":"id","else":"id"}
 * where expr supports ==, !=, &gt;, &gt;=, &lt;, &lt;=, contains, startsWith,
 * endsWith, exists(path), !, &amp;&amp;, || and parentheses over step outputs.
 */
public final class WorkflowEngine {

    public static final int SCHEMA_VERSION = 1;
    public static final int MAX_STEPS = 100;
    public static final int MAX_EXECUTIONS = 500;   // branch-loop guard
    public static final long MAX_DELAY_MS = 3_600_000L;
    public static final long MAX_BACKOFF_MS = 60_000L;

    public static final Set<String> TRIGGER_TYPES = new HashSet<>(Arrays.asList(
            "manual", "notification", "schedule", "event"));
    public static final Set<String> STEP_TYPES = new HashSet<>(Arrays.asList(
            "inspect", "classify", "draft", "approval", "action",
            "condition", "delay", "notify"));

    /** Capability names from CONTRACTS.md (firewall). */
    public static final Set<String> CAPABILITIES = new HashSet<>(Arrays.asList(
            "eyes.read", "eyes.screen", "hands.tap", "hands.type", "hands.swipe",
            "hands.launch", "messages.read", "messages.send", "files.read",
            "files.write", "files.delete", "browser.browse", "purchases.make",
            "account.change", "notifications.read", "autonomy.run",
            "elevated.use", "workflows.run", "device.admin"));

    /** Default capability per well-known action kind (explicit field wins). */
    private static final Map<String, String> ACTION_CAPABILITY = new LinkedHashMap<>();
    static {
        ACTION_CAPABILITY.put("message.send", "messages.send");
        ACTION_CAPABILITY.put("send_message", "messages.send");
        ACTION_CAPABILITY.put("file.delete", "files.delete");
        ACTION_CAPABILITY.put("delete_file", "files.delete");
        ACTION_CAPABILITY.put("file.trash", "files.delete");
        ACTION_CAPABILITY.put("file.write", "files.write");
        ACTION_CAPABILITY.put("tap", "hands.tap");
        ACTION_CAPABILITY.put("type", "hands.type");
        ACTION_CAPABILITY.put("swipe", "hands.swipe");
        ACTION_CAPABILITY.put("launch", "hands.launch");
        ACTION_CAPABILITY.put("browse", "browser.browse");
        ACTION_CAPABILITY.put("purchase", "purchases.make");
        ACTION_CAPABILITY.put("account.change", "account.change");
    }

    // ------------------------------------------------------------------
    // Host callbacks (coordinator wires these; engine never bypasses)
    // ------------------------------------------------------------------

    /** Verdict of the auth gate for one action step. */
    public static final class GateDecision {
        public final String verdict;       // allow | confirm | block
        public final String stage;         // e.g. capability_denied, emergency_stop
        public final String category;      // transaction-guard category or "none"
        public final List<String> reasons;
        public GateDecision(String verdict, String stage, String category,
                            List<String> reasons) {
            this.verdict = verdict; this.stage = stage; this.category = category;
            this.reasons = reasons == null ? new ArrayList<>() : reasons;
        }
        public static GateDecision allow() {
            return new GateDecision("allow", "ok", "none", null);
        }
        public static GateDecision confirm(String category, String reason) {
            return new GateDecision("confirm", "confirmation_required", category,
                    new ArrayList<>(Arrays.asList(reason)));
        }
        public static GateDecision block(String stage, String reason) {
            return new GateDecision("block", stage, "none",
                    new ArrayList<>(Arrays.asList(reason)));
        }
    }

    /**
     * THE auth gate. Coordinator implementation MUST run, in order:
     * emergency-stop check, capability firewall, transaction guard, and
     * write the black-box record (permission_basis="workflow").
     * Request map: {workflow_id, workflow_version, run_id, step_id, action,
     * capability, target_package, params, permission_basis, session}.
     */
    public interface AuthGate {
        GateDecision authorize(Map<String, Object> actionRequest) throws Exception;
    }

    /** Owner approval (existing ConsentCard / confirmation flow). */
    public interface Approver {
        /** Request: {workflow_id, run_id, step_id, kind: approval|gate_confirm,
         *  prompt, summary, category, draft}. Return true only on owner yes. */
        boolean approve(Map<String, Object> approvalRequest) throws Exception;
    }

    /**
     * Host execution of step payloads. For action steps this is called ONLY
     * after the gate allowed (and owner confirmed, if required).
     * Return the step output map, or null to use the engine default for
     * inspect/classify/draft/notify. Returning null for an action is an
     * error (the engine will not fake an action result).
     * Context: {workflow_id, run_id, step (rendered), trigger, outputs}.
     */
    public interface StepRunner {
        Map<String, Object> run(Map<String, Object> stepContext) throws Exception;
    }

    /** Sleep abstraction so delay/backoff are testable without real waits. */
    public interface Sleeper { void sleep(long ms) throws Exception; }

    /** Receives the finished run record (history persistence / black box link). */
    public interface HistorySink { void onRunFinished(Map<String, Object> runRecord); }

    private final AuthGate gate;
    private final Approver approver;
    private final StepRunner runner;
    private Sleeper sleeper = ms -> { if (ms > 0) Thread.sleep(ms); };
    private HistorySink historySink;
    private LongSupplier clock = System::currentTimeMillis;

    public WorkflowEngine(AuthGate gate, Approver approver, StepRunner runner) {
        this.gate = gate; this.approver = approver; this.runner = runner;
    }
    public WorkflowEngine setSleeper(Sleeper s) { this.sleeper = s; return this; }
    public WorkflowEngine setHistorySink(HistorySink h) { this.historySink = h; return this; }
    public WorkflowEngine setClock(LongSupplier c) { this.clock = c; return this; }

    // ------------------------------------------------------------------
    // Validation / versioning
    // ------------------------------------------------------------------

    /** Returns human-readable validation errors; empty list = valid. */
    public static List<String> validate(Map<String, Object> wf) {
        List<String> err = new ArrayList<>();
        if (wf == null) { err.add("workflow is null"); return err; }
        String id = str(wf.get("id"));
        if (id == null || !id.matches("[A-Za-z0-9._\\-]{1,80}"))
            err.add("id must match [A-Za-z0-9._-]{1,80}");
        if (str(wf.get("name")) == null) err.add("name is required");
        long schema = num(wf.get("schema_version"), SCHEMA_VERSION);
        if (schema > SCHEMA_VERSION)
            err.add("schema_version " + schema + " newer than supported " + SCHEMA_VERSION);
        if (num(wf.get("version"), 1) < 1) err.add("version must be >= 1");

        Map<String, Object> trig = map(wf.get("trigger"));
        String ttype = trig == null ? null : str(trig.get("type"));
        if (ttype == null || !TRIGGER_TYPES.contains(ttype))
            err.add("trigger.type must be one of " + TRIGGER_TYPES);
        if (trig != null && trig.get("match") != null && map(trig.get("match")) == null)
            err.add("trigger.match must be an object");
        if ("schedule".equals(ttype)) {
            Map<String, Object> m = trig == null ? null : map(trig.get("match"));
            if (m == null || (m.get("at") == null && m.get("every_minutes") == null
                    && m.get("cron") == null))
                err.add("schedule trigger needs match.at, match.every_minutes or match.cron");
        }
        if ("event".equals(ttype)) {
            Map<String, Object> m = trig == null ? null : map(trig.get("match"));
            if (m == null || str(m.get("name")) == null)
                err.add("event trigger needs match.name");
        }

        List<Object> steps = list(wf.get("steps"));
        if (steps == null || steps.isEmpty()) { err.add("steps must be a non-empty array"); return err; }
        if (steps.size() > MAX_STEPS) err.add("steps exceeds max " + MAX_STEPS);
        Set<String> ids = new HashSet<>();
        for (Object o : steps) {
            Map<String, Object> s = map(o);
            if (s == null) { err.add("each step must be an object"); continue; }
            String sid = str(s.get("id"));
            if (sid == null || !sid.matches("[A-Za-z0-9._\\-]{1,64}"))
                err.add("step id must match [A-Za-z0-9._-]{1,64}: " + sid);
            else if (!ids.add(sid)) err.add("duplicate step id: " + sid);
        }
        for (Object o : steps) {
            Map<String, Object> s = map(o);
            if (s == null) continue;
            String sid = str(s.get("id"));
            String type = str(s.get("type"));
            if (type == null || !STEP_TYPES.contains(type)) {
                err.add("step " + sid + ": type must be one of " + STEP_TYPES);
                continue;
            }
            switch (type) {
                case "action": {
                    String action = str(s.get("action"));
                    if (action == null) err.add("step " + sid + ": action is required");
                    String cap = capabilityOf(s);
                    if (cap == null)
                        err.add("step " + sid + ": capability required (no default for action '"
                                + action + "')");
                    else if (!CAPABILITIES.contains(cap))
                        err.add("step " + sid + ": unknown capability '" + cap + "'");
                    break;
                }
                case "approval":
                    if (str(s.get("prompt")) == null && str(s.get("summary")) == null)
                        err.add("step " + sid + ": approval needs prompt or summary");
                    break;
                case "condition": {
                    if (str(s.get("if")) == null)
                        err.add("step " + sid + ": condition needs 'if' expression");
                    else {
                        try { Expr.parse(str(s.get("if"))); }
                        catch (Exception e) {
                            err.add("step " + sid + ": bad expression: " + e.getMessage());
                        }
                    }
                    for (String k : new String[]{"then", "else"}) {
                        String target = str(s.get(k));
                        if (target != null && !ids.contains(target))
                            err.add("step " + sid + ": " + k + " target '" + target + "' not found");
                    }
                    if (s.get("then") == null && s.get("else") == null)
                        err.add("step " + sid + ": condition needs then and/or else");
                    break;
                }
                case "delay": {
                    long ms = num(s.get("ms"), -1);
                    if (ms < 0 || ms > MAX_DELAY_MS)
                        err.add("step " + sid + ": delay ms must be 0.." + MAX_DELAY_MS);
                    break;
                }
                case "notify": {
                    String ch = str(s.get("channel"));
                    if (ch != null && !"owner".equals(ch) && !"log".equals(ch))
                        err.add("step " + sid + ": notify channel must be owner|log "
                                + "(anything external is an action step)");
                    if (str(s.get("title")) == null && str(s.get("body")) == null)
                        err.add("step " + sid + ": notify needs title or body");
                    break;
                }
                case "draft":
                    if (str(s.get("template")) == null)
                        err.add("step " + sid + ": draft needs template");
                    break;
                case "classify":
                    if (s.get("rules") != null && list(s.get("rules")) == null)
                        err.add("step " + sid + ": classify rules must be an array");
                    break;
                default: break; // inspect: source optional
            }
            String next = str(s.get("next"));
            if (next != null && !ids.contains(next))
                err.add("step " + sid + ": next target '" + next + "' not found");
            Map<String, Object> r = map(s.get("retries"));
            if (r != null) {
                long max = num(r.get("max"), 0);
                if (max < 0 || max > 10) err.add("step " + sid + ": retries.max must be 0..10");
                long bo = num(r.get("backoff_ms"), 0);
                if (bo < 0 || bo > MAX_BACKOFF_MS)
                    err.add("step " + sid + ": retries.backoff_ms must be 0.." + MAX_BACKOFF_MS);
            }
            String oe = str(s.get("on_error"));
            if (oe != null && !"stop".equals(oe) && !"continue".equals(oe))
                err.add("step " + sid + ": on_error must be stop|continue");
        }
        String woe = str(wf.get("on_error"));
        if (woe != null && !"stop".equals(woe) && !"continue".equals(woe))
            err.add("workflow on_error must be stop|continue");
        return err;
    }

    public static Map<String, Object> parseWorkflow(String json) {
        Object v = Json.parse(json);
        Map<String, Object> wf = map(v);
        if (wf == null) throw new IllegalArgumentException("workflow JSON must be an object");
        List<String> err = validate(wf);
        if (!err.isEmpty())
            throw new IllegalArgumentException("invalid workflow: " + String.join("; ", err));
        return wf;
    }

    /** Copy with version+1 and updated_at stamped (store archives the old one). */
    public static Map<String, Object> bumpVersion(Map<String, Object> wf, long nowMs) {
        Map<String, Object> copy = Json.deepCopyMap(wf);
        copy.put("version", num(wf.get("version"), 1) + 1);
        copy.put("schema_version", (long) SCHEMA_VERSION);
        copy.put("updated_at", nowMs);
        return copy;
    }

    public static String capabilityOf(Map<String, Object> step) {
        String cap = str(step.get("capability"));
        if (cap != null) return cap;
        String action = str(step.get("action"));
        return action == null ? null : ACTION_CAPABILITY.get(action);
    }

    // ------------------------------------------------------------------
    // Trigger matching
    // ------------------------------------------------------------------

    /**
     * Does this workflow fire for the given event context?
     * notification event: {package, title, text}; match keys: package
     * (exact or prefix ending in *), title_contains, text_contains,
     * contains (title or text). schedule event: {at:"HH:MM", day:"mon"..}
     * or {every_minutes_tick:true}; match.at exact, match.days array.
     * event: {name}; match.name exact or prefix ending in *.
     * manual: only matches an explicit manual run ({manual:true} or empty).
     */
    public static boolean matchesTrigger(Map<String, Object> wf, Map<String, Object> event) {
        Map<String, Object> trig = map(wf.get("trigger"));
        if (trig == null) return false;
        String type = str(trig.get("type"));
        Map<String, Object> m = map(trig.get("match"));
        if (m == null) m = new LinkedHashMap<>();
        if (event == null) event = new LinkedHashMap<>();
        switch (type == null ? "" : type) {
            case "manual":
                return event.isEmpty() || Boolean.TRUE.equals(event.get("manual"));
            case "notification": {
                String pkg = str(m.get("package"));
                if (pkg != null && !wildcardMatch(pkg, str(event.get("package")))) return false;
                if (!containsCi(str(event.get("title")), str(m.get("title_contains")))) return false;
                if (!containsCi(str(event.get("text")), str(m.get("text_contains")))) return false;
                String any = str(m.get("contains"));
                if (any != null && !containsCi(str(event.get("title")), any)
                        && !containsCi(str(event.get("text")), any)) return false;
                return true;
            }
            case "schedule": {
                String at = str(m.get("at"));
                if (at != null && !at.equals(str(event.get("at")))) return false;
                List<Object> days = list(m.get("days"));
                if (days != null && !days.isEmpty()) {
                    String day = str(event.get("day"));
                    boolean ok = false;
                    for (Object d : days) if (String.valueOf(d).equalsIgnoreCase(day)) ok = true;
                    if (!ok) return false;
                }
                if (m.get("every_minutes") != null
                        && !Boolean.TRUE.equals(event.get("every_minutes_tick"))
                        && at == null) return false;
                return true;
            }
            case "event": {
                String name = str(m.get("name"));
                return name != null && wildcardMatch(name, str(event.get("name")));
            }
            default: return false;
        }
    }

    private static boolean wildcardMatch(String pattern, String value) {
        if (value == null) return false;
        if (pattern.endsWith("*"))
            return value.startsWith(pattern.substring(0, pattern.length() - 1));
        return pattern.equals(value);
    }
    private static boolean containsCi(String hay, String needle) {
        if (needle == null) return true;
        if (hay == null) return false;
        return hay.toLowerCase().contains(needle.toLowerCase());
    }

    // ------------------------------------------------------------------
    // Execution
    // ------------------------------------------------------------------

    /**
     * Run a workflow. Returns the run record (also sent to HistorySink):
     * {run_id, workflow_id, workflow_version, trigger, status:
     *  succeeded|failed|denied|blocked, started_at, finished_at,
     *  steps:[{id,type,status,attempts,started_at,finished_at,output,
     *          error,gate_verdict,attempt_errors}], outputs:{stepId:output}}
     * Never throws for step failures; throws only for an invalid workflow.
     */
    public Map<String, Object> run(Map<String, Object> wf, Map<String, Object> triggerCtx) {
        List<String> err = validate(wf);
        if (!err.isEmpty())
            throw new IllegalArgumentException("invalid workflow: " + String.join("; ", err));
        if (triggerCtx == null) triggerCtx = new LinkedHashMap<>();

        Map<String, Object> run = new LinkedHashMap<>();
        String runId = "run-" + UUID.randomUUID().toString().substring(0, 8)
                + "-" + clock.getAsLong();
        run.put("run_id", runId);
        run.put("workflow_id", wf.get("id"));
        run.put("workflow_version", num(wf.get("version"), 1));
        run.put("schema_version", (long) SCHEMA_VERSION);
        Map<String, Object> trigInfo = new LinkedHashMap<>();
        trigInfo.put("type", map(wf.get("trigger")).get("type"));
        trigInfo.put("context", Json.deepCopy(triggerCtx));
        run.put("trigger", trigInfo);
        run.put("started_at", clock.getAsLong());
        run.put("status", "running");
        List<Object> stepRecords = new ArrayList<>();
        run.put("steps", stepRecords);
        Map<String, Object> outputs = new LinkedHashMap<>();
        run.put("outputs", outputs);

        List<Object> steps = list(wf.get("steps"));
        Map<String, Integer> indexById = new LinkedHashMap<>();
        for (int i = 0; i < steps.size(); i++)
            indexById.put(str(map(steps.get(i)).get("id")), i);

        Map<String, Object> vars = new LinkedHashMap<>();
        Map<String, Object> wfVars = map(wf.get("vars"));
        if (wfVars != null) vars.putAll(Json.deepCopyMap(wfVars));
        Ctx ctx = new Ctx(wf, runId, triggerCtx, outputs, vars);

        String finalStatus = "succeeded";
        int pc = 0;
        int executions = 0;
        while (pc >= 0 && pc < steps.size()) {
            if (++executions > MAX_EXECUTIONS) {
                finalStatus = "failed";
                run.put("error", "execution limit " + MAX_EXECUTIONS
                        + " exceeded (branch loop?)");
                break;
            }
            Map<String, Object> step = map(steps.get(pc));
            StepOutcome out = executeStep(step, ctx);
            stepRecords.add(out.record);

            if ("denied".equals(out.status) || "blocked".equals(out.status)) {
                // Owner denial / gate block: always stops, never retried,
                // on_error cannot downgrade it.
                finalStatus = out.status;
                break;
            }
            if ("failed".equals(out.status)) {
                String policy = str(step.get("on_error"));
                if (policy == null) policy = str(wf.get("on_error"));
                if ("continue".equals(policy)) {
                    out.record.put("status", "failed_continued");
                    pc = nextPc(step, pc, indexById);
                    continue;
                }
                finalStatus = "failed";
                break;
            }
            // succeeded: condition may branch, else next / fall through
            if (out.jumpTo != null) {
                Integer target = indexById.get(out.jumpTo);
                if (target == null) { finalStatus = "failed"; break; }
                pc = target;
            } else if (out.endRun) {
                break;
            } else {
                pc = nextPc(step, pc, indexById);
            }
        }
        run.put("status", finalStatus);
        run.put("finished_at", clock.getAsLong());
        if (historySink != null) {
            try { historySink.onRunFinished(Json.deepCopyMap(run)); }
            catch (Exception ignored) { /* history failure never masks result */ }
        }
        return run;
    }

    private int nextPc(Map<String, Object> step, int pc, Map<String, Integer> indexById) {
        String next = str(step.get("next"));
        if (next != null) {
            Integer t = indexById.get(next);
            return t == null ? -1 : t;
        }
        return pc + 1;
    }

    private static final class Ctx {
        final Map<String, Object> wf; final String runId;
        final Map<String, Object> trigger; final Map<String, Object> outputs;
        final Map<String, Object> vars;
        Ctx(Map<String, Object> wf, String runId, Map<String, Object> trigger,
            Map<String, Object> outputs, Map<String, Object> vars) {
            this.wf = wf; this.runId = runId; this.trigger = trigger;
            this.outputs = outputs; this.vars = vars;
        }
        /** Expression/template root: trigger.*, steps.<id>.output.*, vars.* */
        Map<String, Object> root() {
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("trigger", trigger);
            root.put("vars", vars);
            Map<String, Object> stepsMap = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : outputs.entrySet()) {
                Map<String, Object> s = new LinkedHashMap<>();
                s.put("output", e.getValue());
                stepsMap.put(e.getKey(), s);
            }
            root.put("steps", stepsMap);
            return root;
        }
    }

    private static final class StepOutcome {
        String status;                 // succeeded|failed|denied|blocked
        Map<String, Object> record;
        String jumpTo; boolean endRun;
    }

    private StepOutcome executeStep(Map<String, Object> step, Ctx ctx) {
        String sid = str(step.get("id"));
        String type = str(step.get("type"));
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("id", sid); rec.put("type", type);
        rec.put("started_at", clock.getAsLong());
        List<Object> attemptErrors = new ArrayList<>();
        rec.put("attempt_errors", attemptErrors);

        Map<String, Object> retries = map(step.get("retries"));
        int maxRetries = retries == null ? 0 : (int) num(retries.get("max"), 0);
        long backoff = retries == null ? 0 : num(retries.get("backoff_ms"), 0);

        StepOutcome out = new StepOutcome();
        out.record = rec;
        int attempt = 0;
        while (true) {
            attempt++;
            try {
                Map<String, Object> output = executeOnce(step, ctx, rec, out);
                rec.put("attempts", (long) attempt);
                rec.put("finished_at", clock.getAsLong());
                if ("denied".equals(out.status) || "blocked".equals(out.status)) {
                    rec.put("status", out.status);
                    return out;
                }
                out.status = "succeeded";
                rec.put("status", "succeeded");
                rec.put("output", output);
                ctx.outputs.put(sid, output);
                String saveAs = str(step.get("save_as"));
                if (saveAs != null) ctx.vars.put(saveAs, output);
                return out;
            } catch (StepFailure f) {
                attemptErrors.add(f.getMessage());
                if (f.retryable && attempt <= maxRetries) {
                    long wait = Math.min(MAX_BACKOFF_MS,
                            backoff * (1L << Math.min(10, attempt - 1)));
                    try { sleeper.sleep(wait); }
                    catch (Exception e) {
                        rec.put("attempts", (long) attempt);
                        rec.put("status", "failed");
                        rec.put("error", "interrupted during backoff: " + e.getMessage());
                        rec.put("finished_at", clock.getAsLong());
                        out.status = "failed";
                        return out;
                    }
                    continue;
                }
                rec.put("attempts", (long) attempt);
                rec.put("status", "failed");
                rec.put("error", f.getMessage());
                rec.put("finished_at", clock.getAsLong());
                out.status = "failed";
                return out;
            }
        }
    }

    private static final class StepFailure extends Exception {
        final boolean retryable;
        StepFailure(String msg, boolean retryable) { super(msg); this.retryable = retryable; }
    }

    /** One attempt. Sets out.status/jumpTo/endRun for denial/block/branch. */
    private Map<String, Object> executeOnce(Map<String, Object> step, Ctx ctx,
                                            Map<String, Object> rec,
                                            StepOutcome out) throws StepFailure {
        String type = str(step.get("type"));
        String sid = str(step.get("id"));
        Map<String, Object> rendered = renderStep(step, ctx);
        try {
            switch (type) {
                case "delay": {
                    long ms = num(step.get("ms"), 0);
                    sleeper.sleep(ms);
                    Map<String, Object> o = new LinkedHashMap<>();
                    o.put("delayed_ms", ms);
                    return o;
                }
                case "condition": {
                    boolean result = Expr.eval(str(step.get("if")), ctx.root());
                    Map<String, Object> o = new LinkedHashMap<>();
                    o.put("result", result);
                    String target = str(step.get(result ? "then" : "else"));
                    o.put("branch", result ? "then" : "else");
                    o.put("target", target);
                    if (target == null) out.endRun = true; else out.jumpTo = target;
                    return o;
                }
                case "approval": {
                    Map<String, Object> req = new LinkedHashMap<>();
                    req.put("workflow_id", ctx.wf.get("id"));
                    req.put("run_id", ctx.runId);
                    req.put("step_id", sid);
                    req.put("kind", "approval");
                    req.put("prompt", rendered.get("prompt"));
                    req.put("summary", rendered.get("summary"));
                    req.put("category", rendered.getOrDefault("category", "messaging"));
                    Object draft = rendered.get("draft");
                    if (draft == null) draft = lastDraft(ctx);
                    if (draft != null) req.put("draft", draft);
                    boolean ok = approver != null && approver.approve(req);
                    Map<String, Object> o = new LinkedHashMap<>();
                    o.put("approved", ok);
                    if (!ok) {
                        out.status = "denied";
                        rec.put("error", approver == null
                                ? "no approver wired (fail closed)" : "owner denied approval");
                        rec.put("output", o);
                    }
                    return o;
                }
                case "action": {
                    return executeAction(step, rendered, ctx, rec, out);
                }
                default: { // inspect | classify | draft | notify
                    Map<String, Object> o = null;
                    if (runner != null) o = runner.run(stepContext(rendered, ctx));
                    if (o == null) o = defaultOutput(type, rendered, ctx);
                    return o;
                }
            }
        } catch (StepFailure f) {
            throw f;
        } catch (Exception e) {
            // Runner/host errors are retryable; gate/approval paths handle
            // their own fail-closed semantics inside executeAction/approval.
            throw new StepFailure(type + " step '" + sid + "' failed: "
                    + e.getMessage(), true);
        }
    }

    private Map<String, Object> executeAction(Map<String, Object> step,
                                              Map<String, Object> rendered, Ctx ctx,
                                              Map<String, Object> rec,
                                              StepOutcome out) throws Exception {
        String sid = str(step.get("id"));
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("workflow_id", ctx.wf.get("id"));
        req.put("workflow_version", num(ctx.wf.get("version"), 1));
        req.put("run_id", ctx.runId);
        req.put("step_id", sid);
        req.put("action", rendered.get("action"));
        req.put("capability", capabilityOf(step));
        req.put("target_package", rendered.get("target_package"));
        req.put("params", rendered.getOrDefault("params", new LinkedHashMap<>()));
        req.put("permission_basis", "workflow");
        if (ctx.trigger.get("session") != null) req.put("session", ctx.trigger.get("session"));

        // Fail closed: no gate wired = action never runs.
        if (gate == null) {
            out.status = "blocked";
            rec.put("gate_verdict", "block");
            rec.put("error", "no AuthGate wired (fail closed)");
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("blocked", true); o.put("stage", "no_gate");
            rec.put("output", o);
            return o;
        }
        GateDecision decision;
        try {
            decision = gate.authorize(Json.deepCopyMap(req));
        } catch (Exception e) {
            out.status = "blocked";
            rec.put("gate_verdict", "block");
            rec.put("error", "auth gate error (fail closed): " + e.getMessage());
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("blocked", true); o.put("stage", "gate_error");
            rec.put("output", o);
            return o;
        }
        if (decision == null) decision = GateDecision.block("gate_error", "null verdict");
        rec.put("gate_verdict", decision.verdict);
        rec.put("gate_stage", decision.stage);
        rec.put("gate_category", decision.category);

        if ("block".equals(decision.verdict)) {
            out.status = "blocked";
            rec.put("error", "auth gate blocked: " + decision.stage
                    + " " + decision.reasons);
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("blocked", true); o.put("stage", decision.stage);
            o.put("reasons", new ArrayList<>(decision.reasons));
            rec.put("output", o);
            return o;
        }
        if ("confirm".equals(decision.verdict)) {
            Map<String, Object> areq = new LinkedHashMap<>();
            areq.put("workflow_id", ctx.wf.get("id"));
            areq.put("run_id", ctx.runId);
            areq.put("step_id", sid);
            areq.put("kind", "gate_confirm");
            areq.put("category", decision.category);
            areq.put("summary", "Confirm " + rendered.get("action")
                    + " (" + capabilityOf(step) + "): " + decision.reasons);
            areq.put("prompt", areq.get("summary"));
            boolean ok = approver != null && approver.approve(areq);
            if (!ok) {
                out.status = "denied";
                rec.put("error", approver == null
                        ? "confirmation required but no approver wired (fail closed)"
                        : "owner denied gate confirmation");
                Map<String, Object> o = new LinkedHashMap<>();
                o.put("approved", false); o.put("category", decision.category);
                rec.put("output", o);
                return o;
            }
            rec.put("gate_confirmed", true);
        } else if (!"allow".equals(decision.verdict)) {
            out.status = "blocked";
            rec.put("error", "unknown gate verdict '" + decision.verdict + "' (fail closed)");
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("blocked", true); o.put("stage", "gate_error");
            rec.put("output", o);
            return o;
        }

        // Gate allowed (and owner confirmed if required): host executes.
        if (runner == null)
            throw new StepFailure("action step '" + sid
                    + "' passed gate but no StepRunner wired", false);
        Map<String, Object> result = runner.run(stepContext(rendered, ctx));
        if (result == null)
            throw new StepFailure("action step '" + sid
                    + "' runner returned null (engine will not fake action results)", false);
        return result;
    }

    private Map<String, Object> stepContext(Map<String, Object> renderedStep, Ctx ctx) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("workflow_id", ctx.wf.get("id"));
        c.put("run_id", ctx.runId);
        c.put("step", renderedStep);
        c.put("trigger", Json.deepCopy(ctx.trigger));
        c.put("outputs", Json.deepCopy(ctx.outputs));
        return c;
    }

    private Object lastDraft(Ctx ctx) {
        Object found = null;
        for (Map.Entry<String, Object> e : ctx.outputs.entrySet()) {
            Map<String, Object> o = map(e.getValue());
            if (o != null && o.get("text") != null) found = o.get("text");
        }
        return found;
    }

    /** Engine defaults when the host runner declines (returns null). */
    private Map<String, Object> defaultOutput(String type, Map<String, Object> step,
                                              Ctx ctx) {
        Map<String, Object> o = new LinkedHashMap<>();
        switch (type) {
            case "inspect":
                o.put("source", step.getOrDefault("source", "trigger"));
                o.put("trigger", Json.deepCopy(ctx.trigger));
                if (step.get("fields") != null) o.put("fields", step.get("fields"));
                return o;
            case "classify": {
                String input = str(step.get("input"));
                if (input == null) {
                    Object t = ctx.trigger.get("text");
                    Object ti = ctx.trigger.get("title");
                    input = ((ti == null ? "" : ti) + " " + (t == null ? "" : t)).trim();
                }
                String category = str(step.getOrDefault("default_category", "general"));
                double confidence = 0.5;
                List<Object> rules = list(step.get("rules"));
                if (rules != null) {
                    outer:
                    for (Object ro : rules) {
                        Map<String, Object> rule = map(ro);
                        if (rule == null) continue;
                        List<Object> needles = list(rule.get("contains"));
                        if (needles == null && str(rule.get("contains")) != null)
                            needles = Arrays.asList(rule.get("contains"));
                        if (needles == null) continue;
                        for (Object n : needles) {
                            if (containsCi(input, String.valueOf(n))) {
                                category = str(rule.getOrDefault("category", category));
                                confidence = dbl(rule.get("confidence"), 0.9);
                                break outer;
                            }
                        }
                    }
                }
                o.put("category", category);
                o.put("confidence", confidence);
                o.put("input", input);
                return o;
            }
            case "draft":
                o.put("text", step.get("template"));
                return o;
            case "notify":
                o.put("notified", true);
                o.put("channel", step.getOrDefault("channel", "owner"));
                o.put("title", step.get("title"));
                o.put("body", step.get("body"));
                return o;
            default:
                return o;
        }
    }

    // ------------------------------------------------------------------
    // Templating {{path.to.value}}
    // ------------------------------------------------------------------

    // Android regex is ICU, not desktop Java: ICU rejects the bare }}
    // in the old template pattern (syntax error offset 28, reproduced
    // in desktop ICU4C and on-device v0.12.3), which poisoned this
    // class at init -> NoClassDefFoundError on BUILDER. Braces via
    // character classes, hyphen escaped, compile guarded so a future
    // pattern typo degrades templating, never class loading.
    private static final Pattern TEMPLATE = safePattern(
            "[{][{]\\s*([A-Za-z0-9_.\\-]+)\\s*[}][}]",
            "[{][{]\\s*([A-Za-z0-9_.]+)\\s*[}][}]");

    private static Pattern safePattern(String primary, String fallback) {
        try { return Pattern.compile(primary); }
        catch (Throwable t) {
            try { return Pattern.compile(fallback); }
            catch (Throwable t2) { return Pattern.compile(".^"); } // never matches
        }
    }

    private Map<String, Object> renderStep(Map<String, Object> step, Ctx ctx) {
        return Json.deepCopyMap((Map<String, Object>) renderValue(step, ctx.root()));
    }

    @SuppressWarnings("unchecked")
    private Object renderValue(Object v, Map<String, Object> root) {
        if (v instanceof String) {
            String s = (String) v;
            Matcher m = TEMPLATE.matcher(s);
            StringBuffer sb = new StringBuffer();
            while (m.find()) {
                Object val = Expr.resolvePath(m.group(1), root);
                m.appendReplacement(sb, Matcher.quoteReplacement(
                        val == null ? "" : String.valueOf(val)));
            }
            m.appendTail(sb);
            return sb.toString();
        }
        if (v instanceof Map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : ((Map<String, Object>) v).entrySet())
                out.put(e.getKey(), renderValue(e.getValue(), root));
            return out;
        }
        if (v instanceof List) {
            List<Object> out = new ArrayList<>();
            for (Object e : (List<Object>) v) out.add(renderValue(e, root));
            return out;
        }
        return v;
    }

    // ------------------------------------------------------------------
    // Template registry
    // ------------------------------------------------------------------

    /** Named workflow templates the builder gallery / API can instantiate. */
    public static final class TemplateRegistry {
        private final Map<String, Map<String, Object>> templates = new LinkedHashMap<>();

        public void register(Map<String, Object> template) {
            List<String> err = validate(template);
            if (!err.isEmpty())
                throw new IllegalArgumentException("invalid template: "
                        + String.join("; ", err));
            templates.put(str(template.get("id")), Json.deepCopyMap(template));
        }
        public void registerJson(String json) { register(parseWorkflow(json)); }
        public List<Map<String, Object>> list() {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> t : templates.values()) {
                Map<String, Object> s = new LinkedHashMap<>();
                s.put("id", t.get("id")); s.put("name", t.get("name"));
                s.put("description", t.get("description"));
                s.put("version", num(t.get("version"), 1));
                s.put("trigger", Json.deepCopy(t.get("trigger")));
                s.put("steps", (long) WorkflowEngine.list(t.get("steps")).size());
                out.add(s);
            }
            return out;
        }
        public Map<String, Object> get(String templateId) {
            Map<String, Object> t = templates.get(templateId);
            return t == null ? null : Json.deepCopyMap(t);
        }
        /** Deep-copy a template into a fresh workflow (version resets to 1). */
        public Map<String, Object> instantiate(String templateId, String newId,
                                               String newName) {
            Map<String, Object> t = get(templateId);
            if (t == null) throw new IllegalArgumentException("no template: " + templateId);
            t.put("id", newId);
            if (newName != null) t.put("name", newName);
            t.put("version", 1L);
            t.put("template_id", templateId);
            List<String> err = validate(t);
            if (!err.isEmpty())
                throw new IllegalArgumentException("invalid instance: "
                        + String.join("; ", err));
            return t;
        }
        public int size() { return templates.size(); }
    }

    // ------------------------------------------------------------------
    // Condition expressions over step outputs
    // grammar: or := and (|| and)* ; and := unary (&& unary)* ;
    // unary := ! unary | '(' or ')' | comparison ;
    // comparison := operand (op operand)? ;
    // operand := path | 'string' | "string" | number | true|false|null
    //          | exists(path)
    // op := == != >= <= > < contains startsWith endsWith
    // ------------------------------------------------------------------
    static final class Expr {
        private final List<String> toks;
        private int pos;
        private Expr(List<String> toks) { this.toks = toks; }

        static void parse(String src) { new Expr(tokenize(src)).parseOr(); }

        static boolean eval(String src, Map<String, Object> root) {
            Expr e = new Expr(tokenize(src));
            Object v = e.parseOr(root);
            if (e.pos != e.toks.size())
                throw new IllegalArgumentException("trailing tokens in expression: " + src);
            return truthy(v);
        }

        private Object parseOr() { return parseOr(null); }
        private Object parseOr(Map<String, Object> root) {
            Object v = parseAnd(root);
            while (peekIs("||")) { pos++; Object r = parseAnd(root); v = truthy(v) || truthy(r); }
            return v;
        }
        private Object parseAnd(Map<String, Object> root) {
            Object v = parseUnary(root);
            while (peekIs("&&")) { pos++; Object r = parseUnary(root); v = truthy(v) && truthy(r); }
            return v;
        }
        private Object parseUnary(Map<String, Object> root) {
            if (peekIs("!")) { pos++; return !truthy(parseUnary(root)); }
            if (peekIs("(")) {
                pos++; Object v = parseOr(root);
                if (!peekIs(")")) throw new IllegalArgumentException("missing )");
                pos++; return v;
            }
            return parseComparison(root);
        }
        private Object parseComparison(Map<String, Object> root) {
            Object left = parseOperand(root);
            String op = peek();
            if (op == null || !isOp(op)) return left;
            pos++;
            Object right = parseOperand(root);
            return compare(left, op, right);
        }
        private Object parseOperand(Map<String, Object> root) {
            String t = next();
            if (t == null) throw new IllegalArgumentException("unexpected end of expression");
            if ("exists".equals(t)) {
                if (!peekIs("(")) throw new IllegalArgumentException("exists needs (path)");
                pos++;
                String path = next();
                if (!peekIs(")")) throw new IllegalArgumentException("exists missing )");
                pos++;
                return root == null ? Boolean.TRUE : resolvePath(path, root) != null;
            }
            if (t.startsWith("'") || t.startsWith("\""))
                return t.substring(1, t.length() - 1);
            if ("true".equals(t)) return Boolean.TRUE;
            if ("false".equals(t)) return Boolean.FALSE;
            if ("null".equals(t)) return null;
            try { return Double.parseDouble(t); } catch (NumberFormatException ignored) {}
            // path
            return root == null ? "path" : resolvePath(t, root);
        }
        private String peek() { return pos < toks.size() ? toks.get(pos) : null; }
        private boolean peekIs(String s) { return s.equals(peek()); }
        private String next() { return pos < toks.size() ? toks.get(pos++) : null; }
        private static boolean isOp(String t) {
            return Arrays.asList("==", "!=", ">=", "<=", ">", "<",
                    "contains", "startsWith", "endsWith").contains(t);
        }
        private static Object compare(Object l, String op, Object r) {
            switch (op) {
                case "==": return valuesEqual(l, r);
                case "!=": return !valuesEqual(l, r);
                case "contains":
                    return l != null && r != null
                            && String.valueOf(l).toLowerCase()
                                    .contains(String.valueOf(r).toLowerCase());
                case "startsWith":
                    return l != null && r != null
                            && String.valueOf(l).startsWith(String.valueOf(r));
                case "endsWith":
                    return l != null && r != null
                            && String.valueOf(l).endsWith(String.valueOf(r));
                default: {
                    double a = toDouble(l), b = toDouble(r);
                    switch (op) {
                        case ">": return a > b;
                        case ">=": return a >= b;
                        case "<": return a < b;
                        default: return a <= b;
                    }
                }
            }
        }
        private static boolean valuesEqual(Object l, Object r) {
            if (l == null || r == null) return l == r;
            if (l instanceof Number && r instanceof Number)
                return ((Number) l).doubleValue() == ((Number) r).doubleValue();
            if (l instanceof Boolean || r instanceof Boolean)
                return truthy(l) == truthy(r);
            return String.valueOf(l).equals(String.valueOf(r));
        }
        private static double toDouble(Object v) {
            if (v instanceof Number) return ((Number) v).doubleValue();
            try { return Double.parseDouble(String.valueOf(v)); }
            catch (Exception e) { return Double.NaN; }
        }
        static boolean truthy(Object v) {
            if (v == null) return false;
            if (v instanceof Boolean) return (Boolean) v;
            if (v instanceof Number) return ((Number) v).doubleValue() != 0;
            String s = String.valueOf(v);
            return !s.isEmpty() && !"false".equalsIgnoreCase(s);
        }
        static Object resolvePath(String path, Map<String, Object> root) {
            Object cur = root;
            for (String part : path.split("\\.")) {
                if (cur instanceof Map) cur = ((Map<?, ?>) cur).get(part);
                else return null;
                if (cur == null) return null;
            }
            return cur;
        }
        private static List<String> tokenize(String src) {
            List<String> out = new ArrayList<>();
            int i = 0, n = src.length();
            while (i < n) {
                char c = src.charAt(i);
                if (Character.isWhitespace(c)) { i++; continue; }
                if (src.startsWith("&&", i) || src.startsWith("||", i)
                        || src.startsWith("==", i) || src.startsWith("!=", i)
                        || src.startsWith(">=", i) || src.startsWith("<=", i)) {
                    out.add(src.substring(i, i + 2)); i += 2; continue;
                }
                if ("()!<>".indexOf(c) >= 0) { out.add(String.valueOf(c)); i++; continue; }
                if (c == '\'' || c == '"') {
                    int j = src.indexOf(c, i + 1);
                    if (j < 0) throw new IllegalArgumentException("unterminated string");
                    out.add(src.substring(i, j + 1)); i = j + 1; continue;
                }
                int j = i;
                while (j < n && (Character.isLetterOrDigit(src.charAt(j))
                        || "._-".indexOf(src.charAt(j)) >= 0)) j++;
                if (j == i) throw new IllegalArgumentException("bad character '" + c + "'");
                out.add(src.substring(i, j)); i = j;
            }
            return out;
        }
    }

    // ------------------------------------------------------------------
    // Small JSON codec (Map/List/String/Long/Double/Boolean/null)
    // ------------------------------------------------------------------
    public static final class Json {
        private Json() {}

        public static Object parse(String s) {
            Parser p = new Parser(s);
            Object v = p.value();
            p.ws();
            if (p.pos != s.length())
                throw new IllegalArgumentException("trailing JSON at " + p.pos);
            return v;
        }
        public static String write(Object v) { return write(v, false, 0); }
        public static String pretty(Object v) { return write(v, true, 0); }

        @SuppressWarnings("unchecked")
        private static String write(Object v, boolean pretty, int depth) {
            StringBuilder sb = new StringBuilder();
            writeInto(sb, v, pretty, depth);
            return sb.toString();
        }
        @SuppressWarnings("unchecked")
        private static String indent(int depth) {
            StringBuilder sb = new StringBuilder(depth * 2);
            for (int i = 0; i < depth; i++) sb.append("  ");
            return sb.toString();
        }

        private static void writeInto(StringBuilder sb, Object v, boolean pretty, int depth) {
            if (v == null) { sb.append("null"); return; }
            if (v instanceof String) { quote(sb, (String) v); return; }
            if (v instanceof Boolean) { sb.append(v); return; }
            if (v instanceof Number) {
                double d = ((Number) v).doubleValue();
                if (v instanceof Double || v instanceof Float) {
                    if (d == Math.rint(d) && Math.abs(d) < 1e15) sb.append((long) d);
                    else sb.append(d);
                } else sb.append(((Number) v).longValue());
                return;
            }
            String pad = pretty ? "\n" + indent(depth + 1) : "";
            String closePad = pretty ? "\n" + indent(depth) : "";
            String sep = pretty ? ": " : ":";
            if (v instanceof Map) {
                Map<String, Object> m = (Map<String, Object>) v;
                if (m.isEmpty()) { sb.append("{}"); return; }
                sb.append('{');
                boolean first = true;
                for (Map.Entry<String, Object> e : m.entrySet()) {
                    if (!first) sb.append(',');
                    first = false;
                    sb.append(pad); quote(sb, e.getKey()); sb.append(sep);
                    writeInto(sb, e.getValue(), pretty, depth + 1);
                }
                sb.append(closePad).append('}');
                return;
            }
            if (v instanceof List) {
                List<Object> l = (List<Object>) v;
                if (l.isEmpty()) { sb.append("[]"); return; }
                sb.append('[');
                boolean first = true;
                for (Object e : l) {
                    if (!first) sb.append(',');
                    first = false;
                    sb.append(pad);
                    writeInto(sb, e, pretty, depth + 1);
                }
                sb.append(closePad).append(']');
                return;
            }
            quote(sb, String.valueOf(v));
        }
        private static void quote(StringBuilder sb, String s) {
            sb.append('"');
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"': sb.append("\\\""); break;
                    case '\\': sb.append("\\\\"); break;
                    case '\n': sb.append("\\n"); break;
                    case '\r': sb.append("\\r"); break;
                    case '\t': sb.append("\\t"); break;
                    case '\b': sb.append("\\b"); break;
                    case '\f': sb.append("\\f"); break;
                    default:
                        if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                        else sb.append(c);
                }
            }
            sb.append('"');
        }
        @SuppressWarnings("unchecked")
        public static Object deepCopy(Object v) {
            if (v instanceof Map) {
                Map<String, Object> out = new LinkedHashMap<>();
                for (Map.Entry<String, Object> e : ((Map<String, Object>) v).entrySet())
                    out.put(e.getKey(), deepCopy(e.getValue()));
                return out;
            }
            if (v instanceof List) {
                List<Object> out = new ArrayList<>();
                for (Object e : (List<Object>) v) out.add(deepCopy(e));
                return out;
            }
            return v;
        }
        @SuppressWarnings("unchecked")
        public static Map<String, Object> deepCopyMap(Map<String, Object> m) {
            return (Map<String, Object>) deepCopy(m);
        }

        private static final class Parser {
            final String s; int pos;
            Parser(String s) { this.s = s == null ? "" : s; }
            void ws() { while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++; }
            Object value() {
                ws();
                if (pos >= s.length()) throw new IllegalArgumentException("empty JSON");
                char c = s.charAt(pos);
                switch (c) {
                    case '{': return object();
                    case '[': return array();
                    case '"': return string();
                    case 't': expect("true"); return Boolean.TRUE;
                    case 'f': expect("false"); return Boolean.FALSE;
                    case 'n': expect("null"); return null;
                    default: return number();
                }
            }
            void expect(String lit) {
                if (!s.startsWith(lit, pos))
                    throw new IllegalArgumentException("bad JSON at " + pos);
                pos += lit.length();
            }
            Map<String, Object> object() {
                Map<String, Object> m = new LinkedHashMap<>();
                pos++; ws();
                if (pos < s.length() && s.charAt(pos) == '}') { pos++; return m; }
                while (true) {
                    ws();
                    String k = string();
                    ws();
                    if (pos >= s.length() || s.charAt(pos) != ':')
                        throw new IllegalArgumentException("expected : at " + pos);
                    pos++;
                    m.put(k, value());
                    ws();
                    if (pos < s.length() && s.charAt(pos) == ',') { pos++; continue; }
                    if (pos < s.length() && s.charAt(pos) == '}') { pos++; return m; }
                    throw new IllegalArgumentException("expected , or } at " + pos);
                }
            }
            List<Object> array() {
                List<Object> l = new ArrayList<>();
                pos++; ws();
                if (pos < s.length() && s.charAt(pos) == ']') { pos++; return l; }
                while (true) {
                    l.add(value());
                    ws();
                    if (pos < s.length() && s.charAt(pos) == ',') { pos++; continue; }
                    if (pos < s.length() && s.charAt(pos) == ']') { pos++; return l; }
                    throw new IllegalArgumentException("expected , or ] at " + pos);
                }
            }
            String string() {
                if (s.charAt(pos) != '"')
                    throw new IllegalArgumentException("expected string at " + pos);
                pos++;
                StringBuilder sb = new StringBuilder();
                while (pos < s.length()) {
                    char c = s.charAt(pos++);
                    if (c == '"') return sb.toString();
                    if (c == '\\') {
                        if (pos >= s.length()) break;
                        char e = s.charAt(pos++);
                        switch (e) {
                            case '"': sb.append('"'); break;
                            case '\\': sb.append('\\'); break;
                            case '/': sb.append('/'); break;
                            case 'b': sb.append('\b'); break;
                            case 'f': sb.append('\f'); break;
                            case 'n': sb.append('\n'); break;
                            case 'r': sb.append('\r'); break;
                            case 't': sb.append('\t'); break;
                            case 'u':
                                sb.append((char) Integer.parseInt(
                                        s.substring(pos, pos + 4), 16));
                                pos += 4; break;
                            default:
                                throw new IllegalArgumentException("bad escape \\" + e);
                        }
                    } else sb.append(c);
                }
                throw new IllegalArgumentException("unterminated string");
            }
            Object number() {
                int start = pos;
                while (pos < s.length() && "-+0123456789.eE".indexOf(s.charAt(pos)) >= 0) pos++;
                if (start == pos)
                    throw new IllegalArgumentException("bad JSON value at " + pos);
                String n = s.substring(start, pos);
                try {
                    if (n.contains(".") || n.contains("e") || n.contains("E"))
                        return Double.parseDouble(n);
                    return Long.parseLong(n);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("bad number " + n);
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Typed accessors over generic JSON maps
    // ------------------------------------------------------------------
    @SuppressWarnings("unchecked")
    public static Map<String, Object> map(Object v) {
        return v instanceof Map ? (Map<String, Object>) v : null;
    }
    @SuppressWarnings("unchecked")
    public static List<Object> list(Object v) {
        return v instanceof List ? (List<Object>) v : null;
    }
    public static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }
    public static long num(Object v, long dflt) {
        return v instanceof Number ? ((Number) v).longValue() : dflt;
    }
    public static double dbl(Object v, double dflt) {
        return v instanceof Number ? ((Number) v).doubleValue() : dflt;
    }
}
