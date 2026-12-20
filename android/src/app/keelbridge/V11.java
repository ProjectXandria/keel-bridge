package app.keelbridge;

import android.content.Context;
import android.os.Build;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.util.*;

/**
 * v1.1 coordinator glue: single native authorization gate + new endpoints.
 * Every execution path (hands, macros, workflows, file API, keyboard,
 * remote) passes gate() before dispatch in BridgeServer; workflow action
 * steps re-enter through the same checks via the AuthGate callback.
 */
public class V11 {
    public static final boolean PUBLIC = true; // sed-flipped in public tree
    private static CapabilityFirewall firewall;
    private static final TransactionGuard guard = new TransactionGuard();
    private static final Confirmations confirmations = new Confirmations();
    private static DeviceIdentity identity;
    private static WorkflowStore wfStore;

    public static synchronized void init(Context ctx) {
        if (firewall != null) return;
        firewall = new CapabilityFirewall(new File(ctx.getFilesDir(), "capability-profiles.json"));
        if (PUBLIC && !isPro(ctx)) firewall.setMaxCustomProfiles(1);
        BlackBoxGlue.init(ctx);
        identity = new DeviceIdentity(new DeviceIdentity.FileStore(
                new File(ctx.getFilesDir(), "device-identity.properties")));
        try { wfStore = new WorkflowStore(new File(ctx.getFilesDir(), "workflows")); }
        catch (Exception e) { wfStore = null; }
        try { new DeviceIdentityNsd(ctx, identity, PUBLIC ? 8778 : 8777).advertise(); } catch (Exception ignored) {}
    }

    public static boolean isPro(Context ctx) {
        if (!PUBLIC) return true;
        try {
            Class<?> c = Class.forName("app.keelbridge.License");
            return (Boolean) c.getMethod("isPro", Context.class).invoke(null, ctx);
        } catch (Exception e) { return false; }
    }

    public static CapabilityFirewall firewall() { return firewall; }
    public static WorkflowStore workflowStore() { return wfStore; }
    public static DeviceIdentity identity() { return identity; }

    public static final class GateResult {
        public int code; public JSONObject body; public String capability;
        GateResult(int c, JSONObject b, String cap) { code = c; body = b; capability = cap; }
    }

    static String capabilityFor(String path, String method, Map<String,String> q) {
        switch (path) {
            case "/ping": case "/emergency-stop": case "/autonomy/stop":
            case "/elevated/stop": case "/guard/pause": case "/guard/resume":
            case "/guard/compose-close": case "/twin/stop": case "/builder":
                return null;
            case "/guard": case "/autonomy": case "/consent": case "/ui":
            case "/telemetry": case "/diag": case "/sensors": case "/apps":
            case "/usage": case "/wifi": case "/boot": case "/hands/info":
            case "/twin/info": case "/events": case "/wait": case "/macro/list":
            case "/compute/info": case "/compute/job": case "/semantic":
            case "/profiles": case "/confirmations": case "/recovery":
            case "/blackbox": case "/blackbox/export": case "/blackbox/playback":
            case "/blackbox/verify-key": case "/device/identity":
                return "eyes.read";
            case "/guard/arm": case "/guard/disarm": case "/notify":
            case "/notifications/clear": case "/audio/record": case "/tts":
            case "/volume": case "/apk/install": case "/apk/settings":
            case "/update/download": case "/update/install": case "/update/rollback":
            case "/tokens": case "/geofence/set": case "/compute/model":
            case "/sessions": case "/device/name": case "/recovery/resume":
                return "device.admin";
            case "/roots": case "/list": case "/stat": case "/hash":
            case "/search": case "/read": case "/files/manifest":
                return "files.read";
            case "/write": case "/mkdir": case "/files/move": case "/files/copy":
            case "/files/zip": case "/files/unzip":
                return "files.write";
            case "/delete": case "/files/trash": return "files.delete";
            case "/screen/info": case "/screen": case "/screen/stream":
            case "/screen/a11y": case "/scan": case "/pixel": case "/qr":
            case "/template": case "/watch-region": case "/camera/photo":
                return "eyes.screen";
            case "/launch": return "hands.launch";
            case "/owner-messages": case "/owner-messages/ack": return "messages.read";
            case "/consent/request": return "autonomy.run";
            case "/notifications": case "/inbox": return "notifications.read";
            case "/keyevent": case "/key": case "/node": case "/click":
            case "/tap": case "/longpress": case "/semantic/tap":
            case "/macro/record/start": case "/macro/record/stop":
                return "hands.tap";
            case "/swipe": case "/stroke": case "/drag": case "/multi":
            case "/pinch": case "/rotate": case "/twin/start": case "/twin/set":
                return "hands.swipe";
            case "/type": return "hands.type";
            case "/macro/replay": case "/compute/run": case "/workflows/run":
                return "workflows.run";
            case "/clipboard": return q.containsKey("set") ? "hands.type" : "eyes.read";
            case "/device": return q.isEmpty() ? "eyes.read" : "device.admin";
            case "/geofence": return "eyes.read";
            default:
                if (path.startsWith("/workflows")) return "workflows.run";
                if (path.startsWith("/tasks")) return "workflows.run";
                if (path.startsWith("/confirmations/")) return "device.admin";
                if (path.startsWith("/profiles/")) return "device.admin";
                if (path.startsWith("/sessions/")) return "device.admin";
                return null;
        }
    }

    static boolean isMutating(String path) {
        String cap = capabilityFor(path, "POST", Collections.emptyMap());
        return cap != null && !cap.equals("eyes.read") && !cap.equals("eyes.screen")
                && !cap.equals("files.read") && !cap.equals("notifications.read")
                && !cap.equals("messages.read");
    }

    /** Returns null to allow, else refusal to send. Records black box. */
    public static GateResult gate(Context ctx, String method, String path,
            Map<String,String> q, Map<String,String> headers, String scope) {
        init(ctx);
        String session = headers.getOrDefault("x-keel-session", q.getOrDefault("session", ""));
        String cap = capabilityFor(path, method, q);
        long t0 = System.currentTimeMillis();
        // 1. Emergency stop trumps everything.
        if (EmergencyStopAndroid.isOn(ctx) && EmergencyStop.blocksEndpoint(path, method)) {
            record(session, path, cap, q, "blocked", "fail", "pause", t0);
            try { return new GateResult(423,
                    new JSONObject(EmergencyStopAndroid.get(ctx).refusalJson(path)), cap); }
            catch (Exception e) { return new GateResult(423, errStage("emergency_stop"), cap); }
        }
        // Recovery auto-pause blocks mutating agent actions (owner resume only).
        RecoveryMode rec = BlackBoxGlue.recovery();
        if (rec != null && RecoveryMode.PAUSED.equals(rec.state())
                && isMutating(path) && !path.equals("/recovery/resume")) {
            record(session, path, cap, q, "blocked", "fail", "pause", t0);
            JSONObject o = errStage("recovery_paused");
            try { o.put("reason", rec.reason()); o.put("hint", "owner resume required"); } catch (Exception ignored) {}
            return new GateResult(423, o, cap);
        }
        // 2. Capability firewall (+ autonomy/elevated caps when flagged).
        List<String> caps = new ArrayList<>();
        if (cap != null) caps.add(cap);
        if ("1".equals(q.get("auto"))) {
            caps.add("autonomy.run");
            if (q.get("category") != null) caps.add("elevated.use");
        }
        for (String c : caps) {
            CapabilityFirewall.Decision d = firewall.check(
                    session.isEmpty() ? null : session, headers.get("x-keel-profile"), c);
            if (!d.allowed) {
                record(session, path, c, q, "denied", "fail", "none", t0);
                try { return new GateResult(403, new JSONObject(d.denialJson()), c); }
                catch (Exception e) { return new GateResult(403, errStage("capability_denied"), c); }
            }
        }
        // 3. Transaction guard on mutating paths.
        if (isMutating(path) && !path.startsWith("/confirmations")
                && !path.equals("/emergency-stop")) {
            boolean confirmed = false;
            String cid = headers.getOrDefault("x-keel-confirmation",
                    q.getOrDefault("confirmation_id", ""));
            if (!cid.isEmpty()) {
                Confirmations.ConsumeResult cr = confirmations.consumeApproved(
                        cid, session, path, cap == null ? "" : cap, System.currentTimeMillis());
                if (cr == Confirmations.ConsumeResult.OK) confirmed = true;
                else {
                    record(session, path, cap, q, "denied", "fail", "none", t0);
                    JSONObject o = errStage("confirmation_" + cr.name().toLowerCase(Locale.US));
                    return new GateResult(409, o, cap);
                }
            }
            TransactionGuard.Verdict v = guard.classify(new TransactionGuard.ActionContext.Builder()
                    .endpoint(path).method(method).capability(cap == null ? "" : cap)
                    .targetPackage(q.getOrDefault("package", HandsService.foregroundPackage))
                    .elementText(q.getOrDefault("text", q.getOrDefault("label", "")))
                    .autonomous("1".equals(q.get("auto")))
                    .alreadyConfirmed(confirmed).build());
            if (v.isBlock()) {
                record(session, path, cap, q, "blocked", "fail", "none", t0);
                JSONObject o = errStage("transaction_blocked");
                try { o.put("category", v.category); o.put("summary", v.summary); } catch (Exception ignored) {}
                return new GateResult(403, o, cap);
            }
            if (v.isConfirm()) {
                Confirmations.Confirmation conf = confirmations.create(
                        v.category, v.summary, session, path, cap == null ? "" : cap);
                record(session, path, cap, q, "blocked", "fail", "none", t0);
                JSONObject o = errStage("confirmation_required");
                try {
                    o.put("category", v.category); o.put("summary", v.summary);
                    o.put("confidence", v.confidence);
                    if (conf != null) o.put("confirmation_id", conf.id);
                    o.put("hint", "owner approves via POST /confirmations/{id} (admin) or in-app, then retry with confirmation_id");
                } catch (Exception ignored) {}
                return new GateResult(409, o, cap);
            }
        }
        return null;
    }

    public static void recordAllowed(Context ctx, String path, Map<String,String> q,
            Map<String,String> headers, int httpCode, long t0) {
        if (path.equals("/ping") || path.equals("/events")) return;
        String session = headers.getOrDefault("x-keel-session", q.getOrDefault("session", ""));
        String cap = capabilityFor(path, "POST", q);
        record(session, path, cap, q, "allowed", httpCode < 400 ? "ok" : "fail", "none", t0);
        // Recovery observation for mutating hands actions.
        RecoveryMode rec = BlackBoxGlue.recovery();
        if (rec != null && isMutating(path)) {
            try {
                rec.observe(new RecoveryMode.Observation(System.currentTimeMillis(),
                        cap == null ? path : cap, uiHash(), HandsService.foregroundPackage, "", true));
            } catch (Exception ignored) {}
        }
    }

    static String uiHash() {
        try {
            HandsService h = HandsService.instance;
            if (h == null) return "";
            return Integer.toHexString(h.uiTree().toString().hashCode());
        } catch (Exception e) { return ""; }
    }

    static void record(String session, String path, String cap, Map<String,String> q,
            String verdict, String result, String intervention, long t0) {
        try {
            BlackBox.Entry e = new BlackBox.Entry()
                    .session(session == null ? "" : session)
                    .actor("agent").action(cap == null ? path : cap)
                    .endpoint(path).targetPackage(q.getOrDefault("package", HandsService.foregroundPackage))
                    .capability(cap == null ? "" : cap)
                    .permissionBasis("1".equals(q.get("auto")) ? "autonomy" : "manual")
                    .verdict(verdict).result(result)
                    .durationMs(System.currentTimeMillis() - t0)
                    .ownerIntervention(intervention).uiHash(uiHash());
            if (q.containsKey("text")) e.typedText(q.get("text"));
            BlackBoxGlue.record(e);
        } catch (Exception ignored) {}
    }

    static JSONObject errStage(String stage) {
        JSONObject o = new JSONObject();
        try { o.put("ok", false); o.put("stage", stage); } catch (Exception ignored) {}
        return o;
    }
    static JSONObject ok() { JSONObject o = new JSONObject(); try { o.put("ok", true); } catch (Exception ignored) {} return o; }

    public static boolean handles(String path) {
        return path.equals("/emergency-stop") || path.equals("/semantic")
                || path.equals("/semantic/tap") || path.equals("/profiles")
                || path.startsWith("/profiles/") || path.equals("/sessions")
                || path.startsWith("/sessions/") || path.equals("/confirmations")
                || path.startsWith("/confirmations/") || path.equals("/blackbox")
                || path.startsWith("/blackbox/") || path.equals("/recovery")
                || path.equals("/recovery/resume") || path.equals("/device/identity")
                || path.equals("/device/name") || path.equals("/builder")
                || path.startsWith("/workflows") || path.startsWith("/tasks")
                || path.equals("/firewall");
    }

    static JSONObject proRequired(String feature) {
        JSONObject o = errStage("pro_required");
        try { o.put("feature", feature); o.put("edition", "free"); o.put("price_usd", 30); } catch (Exception ignored) {}
        return o;
    }

    /** New v1.1 endpoints. Returns [code, bodyString, contentType]. */
    public static Object[] handle(Context ctx, String method, String path,
            Map<String,String> q, String body, String scope) throws Exception {
        init(ctx);
        JSONObject in = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
        boolean pro = isPro(ctx);
        if (path.equals("/emergency-stop")) {
            if (method.equals("GET")) {
                JSONObject o = ok(); o.put("on", EmergencyStopAndroid.isOn(ctx));
                o.put("since_ms", EmergencyStopAndroid.get(ctx).sinceMs());
                return resp(200, o);
            }
            if (in.optBoolean("on", true)) {
                EmergencyStopAndroid.turnOn(ctx, "api", in.optString("reason", ""));
                JSONObject o = ok(); o.put("on", true); return resp(200, o);
            }
            return resp(403, new JSONObject(EmergencyStopAndroid.get(ctx).apiClearRefusalJson()));
        }
        if (path.equals("/device/identity")) {
            JSONObject o = ok();
            o.put("device_id", identity.deviceId());
            o.put("name", identity.name(Build.MODEL));
            o.put("model", Build.MODEL); o.put("api_version", 13);
            o.put("emergency_stop", EmergencyStopAndroid.isOn(ctx));
            o.put("capabilities", new JSONArray(DeviceIdentity.CAPABILITIES));
            return resp(200, o);
        }
        if (path.equals("/device/name")) {
            if (!"admin".equals(scope)) return resp(403, errStage("admin_only"));
            JSONObject o = ok(); o.put("name", identity.setName(in.optString("name", "")));
            return resp(200, o);
        }
        if (path.equals("/semantic")) {
            HandsService h = HandsService.instance;
            if (h == null) return resp(409, errStage("hands_off"));
            JSONObject o = SemanticGlue.semanticJson(h, q.getOrDefault("session", "default"), pro);
            return resp(o.optBoolean("ok") ? 200 : 409, o);
        }
        if (path.equals("/semantic/tap")) {
            HandsService h = HandsService.instance;
            if (h == null) return resp(409, errStage("hands_off"));
            JSONObject o = SemanticGlue.tapById(h, h::tap,
                    q.getOrDefault("session", in.optString("session", "default")),
                    in.optString("element_id", q.getOrDefault("element_id", "")));
            int code = o.optBoolean("ok") ? 200
                    : ("stale_element".equals(o.optString("stage"))
                       || "not_tappable".equals(o.optString("stage")) ? 409 : 403);
            return resp(code, o);
        }
        if (path.equals("/firewall")) {
            if (method.equals("POST")) {
                if (!"admin".equals(scope)) return resp(403, errStage("admin_only"));
                firewall.setEnabled(in.optBoolean("enabled", false));
            }
            JSONObject o = ok();
            o.put("enabled", firewall.enabled());
            o.put("optional", true);
            o.put("default_profile", "full");
            o.put("note", "per-session firewall; off = current settings govern");
            return resp(200, o);
        }
        if (path.equals("/profiles") && method.equals("GET"))
            return resp(200, new JSONObject(firewall.profilesJson()));
        if (path.equals("/profiles") && method.equals("POST")) {
            if (!"admin".equals(scope)) return resp(403, errStage("admin_only"));
            List<String> allow = jsonList(in.optJSONArray("allow"));
            List<String> deny = jsonList(in.optJSONArray("deny"));
            CapabilityFirewall.PutResult r = firewall.putProfile(in.optString("name", ""), new LinkedHashSet<>(allow), new LinkedHashSet<>(deny));
            if (r == CapabilityFirewall.PutResult.LIMIT_REACHED)
                return resp(402, proRequired("capability_profiles"));
            JSONObject o = ok(); o.put("result", r.name());
            return resp(r == CapabilityFirewall.PutResult.OK ? 200 : 400, o);
        }
        if (path.startsWith("/profiles/") && method.equals("DELETE")) {
            if (!"admin".equals(scope)) return resp(403, errStage("admin_only"));
            JSONObject o = ok(); o.put("deleted", firewall.deleteProfile(path.substring(10)));
            return resp(200, o);
        }
        if (path.equals("/sessions") && method.equals("POST")) {
            if (!"admin".equals(scope)) return resp(403, errStage("admin_only"));
            JSONObject o = ok();
            o.put("bound", firewall.bindSession(in.optString("id", ""), in.optString("profile", "")));
            return resp(200, o);
        }
        if (path.startsWith("/sessions/") && method.equals("DELETE")) {
            if (!"admin".equals(scope)) return resp(403, errStage("admin_only"));
            JSONObject o = ok(); o.put("unbound", firewall.unbindSession(path.substring(10)));
            return resp(200, o);
        }
        if (path.equals("/confirmations") && method.equals("GET")) {
            JSONArray arr = new JSONArray();
            for (Confirmations.Confirmation c : confirmations.pending(System.currentTimeMillis())) {
                JSONObject o = new JSONObject();
                o.put("id", c.id); o.put("category", c.category); o.put("summary", c.summary);
                o.put("endpoint", c.endpoint); o.put("expires_ms", c.expiresMs);
                arr.put(o);
            }
            JSONObject o = ok(); o.put("pending", arr); return resp(200, o);
        }
        if (path.startsWith("/confirmations/")) {
            String id = path.substring(15);
            if (method.equals("POST")) {
                if (!"admin".equals(scope)) return resp(403, errStage("admin_only"));
                Confirmations.DecideResult r = confirmations.decide(id,
                        "approve".equals(in.optString("decision", "")), "owner",
                        System.currentTimeMillis());
                JSONObject o = ok(); o.put("result", r.name());
                return resp(200, o);
            }
            Confirmations.Confirmation c = confirmations.get(id, System.currentTimeMillis());
            if (c == null) return resp(404, errStage("not_found"));
            JSONObject o = ok(); o.put("id", c.id); o.put("status", c.status());
            o.put("category", c.category); o.put("summary", c.summary);
            return resp(200, o);
        }
        if (path.startsWith("/blackbox")) {
            BlackBox bb = BlackBoxGlue.blackBox();
            if (bb == null) return resp(503, errStage("blackbox_unavailable"));
            if (path.equals("/blackbox/export")) {
                if (!pro) return resp(402, proRequired("blackbox_export"));
                return new Object[]{200, bb.exportJson(), "application/json"};
            }
            if (path.equals("/blackbox/playback")) {
                if (!pro) return resp(402, proRequired("blackbox_playback"));
                return new Object[]{200, bb.playbackJson(q.getOrDefault("session", "")), "application/json"};
            }
            if (path.equals("/blackbox/verify-key")) {
                JSONObject o = ok(); o.put("fingerprint", bb.keyFingerprint());
                o.put("algorithm", "HMAC-SHA256"); return resp(200, o);
            }
            List<BlackBox.Record> recs = bb.search(q.get("session"), q.get("action"),
                    parseLong(q.get("since")), parseLong(q.get("until")), q.get("verdict"),
                    (int) parseLong(q.getOrDefault("limit", "100")));
            JSONArray arr = new JSONArray();
            for (BlackBox.Record r : recs) arr.put(new JSONObject(r.toJson()));
            JSONObject o = ok(); o.put("records", arr); o.put("count", arr.length());
            return resp(200, o);
        }
        if (path.equals("/recovery")) {
            RecoveryMode rec = BlackBoxGlue.recovery();
            JSONObject o = ok();
            o.put("state", rec == null ? "normal" : rec.state());
            if (rec != null) { o.put("reason", rec.reason()); o.put("since", rec.since()); }
            return resp(200, o);
        }
        if (path.equals("/recovery/resume")) {
            if (!"admin".equals(scope)) return resp(403, errStage("admin_only"));
            RecoveryMode rec = BlackBoxGlue.recovery();
            boolean done = rec != null && RecoveryMode.NORMAL.equals(rec.resume(true));
            JSONObject o = ok(); o.put("resumed", done);
            return resp(done ? 200 : 409, o);
        }
        if (path.startsWith("/tasks")) {
            if (!pro) return resp(402, proRequired("task_checkpointing"));
            TaskCheckpoint.Store store = BlackBoxGlue.tasks();
            if (path.equals("/tasks") && method.equals("POST")) {
                TaskCheckpoint t = new TaskCheckpoint(in.optString("task_id", ""),
                        in.optString("session", ""), in.optString("title", ""),
                        in.optInt("steps_total", 0), in.optString("target_package", ""));
                store.save(t);
                return resp(200, new JSONObject(t.toJson()));
            }
            String rest = path.substring(7);
            String[] parts = rest.split("/");
            TaskCheckpoint t = store.load(parts[0]);
            if (t == null) return resp(404, errStage("not_found"));
            if (parts.length == 1) return resp(200, new JSONObject(t.toJson()));
            if (parts[1].equals("checkpoint")) {
                try {
                    t.markCompleted(in.optString("step", ""), in.optString("action", ""),
                            in.optString("result_hash", ""), in.optString("last_ui_hash", ""));
                } catch (TaskCheckpoint.CheckpointException e) {
                    JSONObject o = errStage(e.stage); o.put("error", e.getMessage());
                    return resp(409, o);
                }
                if (in.has("state")) t.state = in.optString("state");
                if (in.has("last_ui_hash")) t.lastUiHash = in.optString("last_ui_hash");
                store.save(t);
                return resp(200, new JSONObject(t.toJson()));
            }
            if (parts[1].equals("resume")) {
                TaskCheckpoint.ResumeInputs ri = new TaskCheckpoint.ResumeInputs();
                ri.emergencyStopOn = EmergencyStopAndroid.isOn(ctx);
                ri.leaseValid = Autonomy.active(ctx);
                ri.capabilityAllowed = firewall.check(t.session, null, "workflows.run").allowed;
                ri.foregroundPackage = HandsService.foregroundPackage;
                TaskCheckpoint.ResumeResult rr = t.resume(ri);
                store.save(t);
                return resp(rr.ok ? 200 : 409, new JSONObject(rr.toJson()));
            }
        }
        if (path.equals("/builder")) {
            String html = readAsset(ctx, "builder.html");
            if (html == null) return resp(404, errStage("builder_missing"));
            return new Object[]{200, html, "text/html; charset=utf-8"};
        }
        if (path.startsWith("/workflows")) {
            if (!pro) return resp(402, proRequired("workflows"));
            if (wfStore == null) return resp(503, errStage("workflow_store_unavailable"));
            return workflows(ctx, method, path, q, in);
        }
        return resp(404, errStage("unknown_verb"));
    }

    static Object[] workflows(Context ctx, String method, String path,
            Map<String,String> q, JSONObject in) throws Exception {
        if (path.equals("/workflows/templates")) {
            JSONArray arr = new JSONArray();
            for (String name : new String[]{"template-notification-approval-send.json",
                    "template-morning-briefing.json", "template-file-cleanup-approval.json"}) {
                String s = readAsset(ctx, name);
                if (s != null) arr.put(new JSONObject(s));
            }
            JSONObject o = ok(); o.put("templates", arr); return resp(200, o);
        }
        if (path.equals("/workflows") && method.equals("GET")) {
            JSONArray arr = new JSONArray();
            for (Map<String,Object> wf : wfStore.listWorkflows())
                arr.put(new JSONObject(WorkflowEngine.Json.write(wf)));
            JSONObject o = ok(); o.put("workflows", arr); return resp(200, o);
        }
        if (path.equals("/workflows") && method.equals("POST")) {
            Map<String,Object> wf = (Map<String,Object>) WorkflowEngine.Json.parse(in.toString());
            Map<String,Object> saved = wfStore.saveWorkflow(wf);
            return resp(200, new JSONObject(WorkflowEngine.Json.write(saved)));
        }
        if (path.startsWith("/workflows/runs/")) {
            Map<String,Object> run = wfStore.getRun(path.substring(16));
            if (run == null) return resp(404, errStage("not_found"));
            return resp(200, new JSONObject(WorkflowEngine.Json.write(run)));
        }
        if (path.equals("/workflows/runs")) {
            JSONArray arr = new JSONArray();
            for (Map<String,Object> r : wfStore.listRuns(q.get("workflow_id"), 50))
                arr.put(new JSONObject(WorkflowEngine.Json.write(r)));
            JSONObject o = ok(); o.put("runs", arr); return resp(200, o);
        }
        String rest = path.substring(11);
        String[] parts = rest.split("/");
        if (parts.length == 2 && parts[1].equals("run") && method.equals("POST")) {
            Map<String,Object> wf = wfStore.getWorkflow(parts[0]);
            if (wf == null) return resp(404, errStage("not_found"));
            if (!ConsoleModel.workflowEnabled(wf)) {
                JSONObject o = errStage("workflow_disabled");
                o.put("hint", "workflows are opt-in; owner enables in Builder window");
                return resp(409, o);
            }
            WorkflowEngine engine = new WorkflowEngine(
                req -> {
                    String cap = String.valueOf(req.getOrDefault("capability", "workflows.run"));
                    if (EmergencyStopAndroid.isOn(ctx))
                        return WorkflowEngine.GateDecision.block("emergency_stop","emergency stop on");
                    CapabilityFirewall.Decision d = firewall.check(
                            String.valueOf(req.getOrDefault("session", "")), null, cap);
                    if (!d.allowed) return WorkflowEngine.GateDecision.block("capability_denied", d.reason);
                    TransactionGuard.Verdict v = guard.classify(
                        new TransactionGuard.ActionContext.Builder()
                            .endpoint("/workflows/run").capability(cap)
                            .targetPackage(String.valueOf(req.getOrDefault("target_package", "")))
                            .autonomous(true).build());
                    if (v.isBlock()) return WorkflowEngine.GateDecision.block("transaction_blocked", v.summary);
                    if (v.isConfirm()) return WorkflowEngine.GateDecision.confirm(v.category, v.summary);
                    return WorkflowEngine.GateDecision.allow();
                },
                req -> {
                    Confirmations.Confirmation c = confirmations.create(
                            String.valueOf(req.getOrDefault("category", "workflow")),
                            String.valueOf(req.getOrDefault("summary",
                                    req.getOrDefault("prompt", "workflow approval"))),
                            "", "/workflows/run", "workflows.run");
                    if (c == null) return false;
                    long deadline = System.currentTimeMillis() + 120_000;
                    while (System.currentTimeMillis() < deadline) {
                        Confirmations.Confirmation cur = confirmations.get(c.id, System.currentTimeMillis());
                        if (cur == null) return false;
                        if (Confirmations.APPROVED.equals(cur.status())) return true;
                        if (!Confirmations.PENDING.equals(cur.status())) return false;
                        Thread.sleep(1000);
                    }
                    return false;
                },
                stepCtx -> {
                    Map<String,Object> step = (Map<String,Object>) stepCtx.get("step");
                    String type = String.valueOf(step.getOrDefault("type", ""));
                    if (!type.equals("action")) return null; // engine defaults
                    Map<String,Object> params = step.get("params") instanceof Map
                            ? (Map<String,Object>) step.get("params") : Collections.emptyMap();
                    String action = String.valueOf(step.getOrDefault("action", ""));
                    HandsService h = HandsService.instance;
                    Map<String,Object> out = new HashMap<>();
                    if (action.equals("tap") && h != null) {
                        boolean okTap = h.tap(num(params.get("x")), num(params.get("y")));
                        out.put("ok", okTap); return out;
                    }
                    if (action.equals("launch")) {
                        String pkg = String.valueOf(params.getOrDefault("package", ""));
                        android.content.Intent i = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
                        if (i == null) throw new Exception("no launch intent: " + pkg);
                        i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                        ctx.startActivity(i); out.put("ok", true); return out;
                    }
                    if (action.equals("notify_owner")) { out.put("ok", true); return out; }
                    throw new Exception("unsupported workflow action: " + action
                            + " (supported: tap, launch, notify_owner)");
                });
            engine.setHistorySink(rec -> { try { wfStore.saveRun(rec); } catch (Exception ignored) {} });
            Map<String,Object> trigger = in.has("trigger")
                    ? (Map<String,Object>) WorkflowEngine.Json.parse(in.optJSONObject("trigger").toString())
                    : new HashMap<>();
            Map<String,Object> run = engine.run(wf, trigger);
            return resp(200, new JSONObject(WorkflowEngine.Json.write(run)));
        }
        if (parts.length == 1 && method.equals("GET")) {
            Map<String,Object> wf = wfStore.getWorkflow(parts[0]);
            if (wf == null) return resp(404, errStage("not_found"));
            return resp(200, new JSONObject(WorkflowEngine.Json.write(wf)));
        }
        if (parts.length == 1 && method.equals("DELETE")) {
            JSONObject o = ok(); o.put("deleted", wfStore.deleteWorkflow(parts[0]));
            return resp(200, o);
        }
        return resp(404, errStage("unknown_verb"));
    }

    static double num(Object v) { return v instanceof Number ? ((Number) v).doubleValue() : 0; }
    static long parseLong(String s) { try { return s == null ? 0 : Long.parseLong(s); } catch (Exception e) { return 0; } }
    static List<String> jsonList(JSONArray a) {
        List<String> out = new ArrayList<>();
        if (a != null) for (int i = 0; i < a.length(); i++) out.add(a.optString(i));
        return out;
    }
    static Object[] resp(int code, JSONObject o) {
        return new Object[]{code, o.toString(), "application/json"};
    }
    static String readAsset(Context ctx, String name) {
        try (java.io.InputStream is = ctx.getAssets().open(name)) {
            return new String(is.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) { return null; }
    }
}
