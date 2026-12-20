#!/usr/bin/env python3
"""Mock KEEL Bridge v1.1 endpoints (api_version 13) -- handler additions.

Lane D deliverable: importable additions designed to splice into
mock/mock_bridge.py, plus a standalone server for tests:

    # splice into mock_bridge.py (see INTEGRATION.md for exact lines):
    from mock_v11 import MockV11State, route_v11, gate_v11
    V11 = MockV11State()
    # in Handler._route, before the core verbs:
    #   gated = gate_v11(V11, path)
    #   if gated: return gated
    #   handled = route_v11(V11, method, path, q, body, headers)
    #   if handled is not None: return handled
    # (the base mock currently drains and DISCARDS request bodies;
    #  v1.1 POSTs carry JSON bodies, so _handle must pass the body --
    #  that one-line change is called out in INTEGRATION.md.)

    python3 mock_v11.py --port 8766     # standalone, v1.1 endpoints only

Covered (CONTRACTS.md): device identity, emergency stop, semantic eyes
+ tap-by-id, black box search/export/playback/verify-key, tasks +
checkpoint/resume, workflows CRUD + run stub, confirmations,
sessions/profiles (capability firewall shapes), recovery mode.

Fidelity rules:
- Shapes, stages and HTTP codes follow CONTRACTS.md exactly where it
  pins them (403 capability_denied, 409 confirmation_required /
  stale_element / step_already_completed, 423 emergency_stop,
  403 emergency_stop_physical_clear, 402 pro_required).
- Free/Pro split follows the contract: workflows, signed blackbox
  export + playback, recovery, checkpoint/resume, semantic change
  detection are Pro; emergency stop, semantic basic + tap-by-id,
  blackbox search, 1 custom profile, confirmations are Free.
  State.pro defaults True (like the base mock) so existing tests keep
  running; /mock/v11/pro?on=0 stages Free.
- Black box records are really hash-chained (SHA256 over prev_hash +
  canonical JSON) and exports really HMAC-signed with a fake mock key,
  so client verification code can be tested honestly. No message
  contents / typed text / tokens in records, per contract.
- Everything is canned/fake: fake device UUID, fake key, sample app.
  No secrets, nothing real to leak.

Known divergences (deliberate, documented):
- Confirmation decision (POST /confirmations/{id}) is owner-side only
  on a real phone (admin scope / in-app). The mock accepts it from any
  token so tests can drive the flow; /mock/v11/* controls stage the
  owner side. Do not copy this leniency into the app.
- Workflow run is a stub: steps are recorded, approval steps park the
  run in awaiting_approval with a confirmation, other steps succeed
  instantly. No real gestures are dispatched.
- Semantic elements are a canned screen (incl. a redacted password
  field); ids are stable hashes like the real thing.
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import re
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

API_VERSION = 13
MOCK_DEVICE_ID = "123e4567-e89b-12d3-a456-426614174000"  # fake, fixed
MOCK_MODEL = "Mock Device"
SAMPLE_PACKAGE = "com.example.sampleapp"
# Fake signing key for blackbox export. Mock-only, published on purpose
# so tests can verify signatures. NEVER a real device key.
MOCK_BLACKBOX_KEY = b"mock-blackbox-key-not-a-secret"

CAPABILITIES = [
    "eyes.read", "eyes.screen", "hands.tap", "hands.type", "hands.swipe",
    "hands.launch", "messages.read", "messages.send", "files.read",
    "files.write", "files.delete", "browser.browse", "purchases.make",
    "account.change", "notifications.read", "autonomy.run",
    "elevated.use", "workflows.run", "device.admin",
]

# Paths refused while emergency stop is on (contract: hands/autonomy/
# workflow/file-write). Reads (ping/ui/blackbox/semantic) stay allowed.
EMERGENCY_STOP_BLOCKED_PREFIXES = (
    "/tap", "/swipe", "/click", "/type", "/launch", "/stroke", "/drag",
    "/multi", "/pinch", "/rotate", "/twin/start", "/twin/set", "/key",
    "/node", "/keyevent", "/longpress", "/macro/replay",
    "/semantic/tap", "/workflows", "/write", "/delete", "/mkdir",
    "/files/", "/apk/install",
)


def _now_ms() -> int:
    return int(time.time() * 1000)


def _err(message, stage=None, **extra):
    obj = {"ok": False, "error": message}
    if stage:
        obj["stage"] = stage
    obj.update(extra)
    return obj


def _pro_refusal(feature):
    return 402, {"ok": False, "stage": "pro_required", "feature": feature,
                 "edition": "free", "price_usd": 30,
                 "error": f"KEEL Bridge Pro required for {feature}",
                 "hint": "Activate a Pro license in the app. Free "
                         "features (emergency stop, semantic basic, "
                         "blackbox search) remain available."}


# ------------------------------------------------------------------ state

class MockV11State:
    def __init__(self, pro: bool = True) -> None:
        self.lock = threading.RLock()
        self.pro = pro
        self.reset()

    def reset(self) -> None:
        with self.lock:
            self.device_name = "Mock Phone"
            self.emergency_stop = False
            self.lease_state = "off"
            self.sessions = {}       # id -> {id, profile, created_ms}
            self.profiles = {        # name -> {name, allow, deny}
                "full": {"name": "full", "allow": list(CAPABILITIES),
                         "deny": []},
            }
            self.confirmations = {}  # id -> {..., status}
            self._next_confirmation = 1
            self.tasks = {}          # id -> checkpoint dict
            self.workflows = {}      # id -> workflow dict
            self.workflow_runs = {}  # run_id -> run dict
            self._next_run = 1
            self.recovery = {"state": "ok", "reason": None,
                             "since": None, "last_safe": None}
            self._semantic_prev = {}  # session -> {element_id: fingerprint}
            self.blackbox = []
            self._seed_blackbox()

    # -- black box --------------------------------------------------------

    def _seed_blackbox(self) -> None:
        self.blackbox = []
        seed = [
            ("agent-1", "tap", "/tap", "hands.tap", "allowed", "ok"),
            ("agent-1", "ui", "/ui", "eyes.read", "allowed", "ok"),
            ("agent-1", "type", "/type", "hands.type", "allowed", "ok"),
            ("agent-2", "click", "/click", "hands.tap", "denied", "fail"),
            ("agent-1", "launch", "/launch", "hands.launch", "allowed", "ok"),
        ]
        for i, (session, action, endpoint, cap, verdict, result) in \
                enumerate(seed):
            self.record_blackbox(
                session=session, actor="agent", action=action,
                endpoint=endpoint, target_package=SAMPLE_PACKAGE,
                capability=cap, permission_basis="manual",
                verdict=verdict, result=result, duration_ms=12 + i,
                owner_intervention="none",
                ts=_now_ms() - (len(seed) - i) * 60_000)

    def record_blackbox(self, *, session="default", actor="agent",
                        action="", endpoint="", target_package="",
                        capability="", permission_basis="manual",
                        verdict="allowed", result="ok", duration_ms=0,
                        owner_intervention="none", ts=None) -> dict:
        """Append one hash-chained record. Contract: NO message contents,
        NO typed text, NO tokens, NO screenshots -- callers pass only
        the schema fields; typed text would be {text_len,
        text_sha256_prefix}, never the text."""
        with self.lock:
            prev_hash = self.blackbox[-1]["hash"] if self.blackbox else "0" * 64
            record = {
                "seq": len(self.blackbox) + 1,
                "ts": ts if ts is not None else _now_ms(),
                "session": session, "actor": actor, "action": action,
                "endpoint": endpoint, "target_package": target_package,
                "capability": capability,
                "permission_basis": permission_basis,
                "verdict": verdict, "result": result,
                "duration_ms": duration_ms,
                "owner_intervention": owner_intervention,
                "prev_hash": prev_hash,
            }
            canonical = json.dumps(record, sort_keys=True,
                                   separators=(",", ":")).encode()
            record["hash"] = hashlib.sha256(
                prev_hash.encode() + canonical).hexdigest()
            self.blackbox.append(record)
            return record

    def blackbox_chain_head(self) -> str:
        return self.blackbox[-1]["hash"] if self.blackbox else "0" * 64

    # -- capability firewall (shapes; lane A owns the real one) ------------

    def profile_for(self, headers) -> dict:
        """Resolve the effective profile from X-Keel-Session (bound via
        POST /sessions) or X-Keel-Profile. Default: full (back-compat)."""
        headers = {k.lower(): v for k, v in (headers or {}).items()}
        session_id = headers.get("x-keel-session", "")
        if session_id and session_id in self.sessions:
            name = self.sessions[session_id]["profile"]
            return self.profiles.get(name, self.profiles["full"])
        name = headers.get("x-keel-profile", "")
        if name and name in self.profiles:
            return self.profiles[name]
        return self.profiles["full"]

    def capability_denial(self, capability, headers):
        """None if allowed, else the contract 403 tuple. Deny wins;
        custom profiles deny-by-default; 'full' allows all."""
        profile = self.profile_for(headers)
        if capability in profile["deny"]:
            allowed = False
        elif profile["name"] == "full":
            allowed = True
        else:
            allowed = capability in profile["allow"]
        if allowed:
            return None
        return 403, {"ok": False, "stage": "capability_denied",
                     "capability": capability, "profile": profile["name"],
                     "error": f"capability {capability} denied by "
                              f"profile {profile['name']}",
                     "hint": "owner can widen the profile in the app; "
                             "do not retry around it"}


# ------------------------------------------------------------------ gate

def gate_v11(state: MockV11State, path: str):
    """Emergency-stop gate for integration into the base mock's _route:
    call before core verbs. Returns a refusal tuple or None."""
    if not state.emergency_stop:
        return None
    if path == "/emergency-stop":
        return None  # engaging again / reading state stays allowed
    if any(path == p or path.startswith(p + "/")
           for p in EMERGENCY_STOP_BLOCKED_PREFIXES):
        return 423, {"ok": False, "stage": "emergency_stop",
                     "error": "emergency stop is on; hands/autonomy/"
                              "workflow/file-write refused",
                     "hint": "reads still work; only the owner can "
                             "clear the stop (in-app physical toggle)"}
    return None


# ------------------------------------------------------------------ semantic

def _element_id(package, cls, text, bounds) -> str:
    bucket = ",".join(str(round(b, 1)) for b in bounds)
    raw = f"{package}|{cls}|{text}|{bucket}".encode()
    return hashlib.sha256(raw).hexdigest()[:16]


def _semantic_elements():
    raw = [
        # role, text, desc, class, bounds, clickable, editable, redacted
        ("heading", "Sample App", "", "android.widget.TextView",
         [0.05, 0.04, 0.95, 0.10], False, False, False),
        ("textbox", "", "Message field", "android.widget.EditText",
         [0.05, 0.78, 0.75, 0.86], True, True, False),
        ("button", "Send", "", "android.widget.Button",
         [0.78, 0.78, 0.95, 0.86], True, False, False),
        ("button", "Settings", "", "android.widget.Button",
         [0.55, 0.88, 0.95, 0.94], True, False, False),
        # Sensitive field: contract says text replaced "[redacted]".
        ("textbox", "[redacted]", "Password",
         "android.widget.EditText",
         [0.05, 0.60, 0.95, 0.68], True, True, True),
    ]
    elements = []
    for role, text, desc, cls, bounds, clickable, editable, redacted in raw:
        elements.append({
            "id": _element_id(SAMPLE_PACKAGE, cls, desc or text, bounds),
            "role": role, "text": text, "desc": desc, "bounds": bounds,
            "clickable": clickable, "editable": editable,
            "scrollable": False, "enabled": True,
            "confidence": 0.98, "redacted": redacted,
        })
    return elements


# ------------------------------------------------------------------ routing

def route_v11(state: MockV11State, method: str, path: str,
              query: dict, body=None, headers=None):
    """Handle one v1.1 request. Returns (status, obj) or None when the
    path is not a v1.1 endpoint (caller falls through to core verbs).
    query: flat {k: v}; body: parsed JSON dict or None; headers: dict."""
    body = body if isinstance(body, dict) else {}
    q = query or {}
    with state.lock:
        return _route(state, method.upper(), path, q, body, headers or {})


def _route(s, method, path, q, body, headers):
    # ---- mock-only controls (NOT part of the real API) ------------------
    if path == "/mock/v11/reset":
        pro = s.pro
        s.reset()
        s.pro = pro
        return 200, {"ok": True, "mock": True}
    if path == "/mock/v11/pro":
        s.pro = q.get("on", "1") == "1"
        return 200, {"ok": True, "mock": True, "pro": s.pro}
    if path == "/mock/v11/confirmation":
        conf = _new_confirmation(
            s, category=q.get("category", "financial"),
            summary=q.get("summary", "Mock confirmation"))
        return 200, {"ok": True, "mock": True, "confirmation": conf}
    if path == "/mock/v11/recovery-trigger":
        s.recovery = {"state": "paused",
                      "reason": q.get("reason", "repeated_action"),
                      "since": _now_ms(),
                      "last_safe": {"endpoint": "/ui", "ts": _now_ms()}}
        s.record_blackbox(action="recovery_trigger", endpoint=path,
                          verdict="blocked", result="ok",
                          owner_intervention="stop")
        return 200, {"ok": True, "mock": True, "recovery": s.recovery}
    if path == "/mock/v11/emergency-clear":
        # Owner-side physical clear, staged by tests only.
        s.emergency_stop = False
        return 200, {"ok": True, "mock": True, "emergency_stop": False}

    # ---- device identity --------------------------------------------------
    if path == "/device":
        # COLLISION with api_version 12 /device actions (brightness etc):
        # action params present -> not ours, fall through to core verb.
        if any(k in q for k in ("brightness", "rotation", "dnd",
                                "flashlight", "keep_awake_ms")):
            return None
        return 200, {
            "ok": True, "device_id": MOCK_DEVICE_ID,
            "name": s.device_name, "model": MOCK_MODEL,
            "api_version": API_VERSION, "capabilities": list(CAPABILITIES),
            "emergency_stop": s.emergency_stop,
            "lease_state": s.lease_state,
        }
    if path == "/device/name":
        name = str(body.get("name") or q.get("name") or "").strip()
        if not name:
            return 400, _err("need name", stage="parse")
        s.device_name = name[:48]
        return 200, {"ok": True, "name": s.device_name,
                     "device_id": MOCK_DEVICE_ID}

    # ---- emergency stop -----------------------------------------------------
    if path == "/emergency-stop":
        if method == "GET":
            return 200, {"ok": True, "emergency_stop": s.emergency_stop}
        on = body.get("on", q.get("on"))
        if isinstance(on, str):
            on = on.lower() in ("1", "true", "yes")
        if on is True:
            s.emergency_stop = True
            s.record_blackbox(action="emergency_stop", endpoint=path,
                              verdict="allowed", result="ok",
                              owner_intervention="stop")
            return 200, {"ok": True, "emergency_stop": True}
        if on is False:
            # Clearing via API is refused even for admin: physical only.
            return 403, {"ok": False,
                         "stage": "emergency_stop_physical_clear",
                         "error": "emergency stop can only be cleared "
                                  "with the in-app physical toggle",
                         "emergency_stop": s.emergency_stop}
        return 400, _err("need {on: true}", stage="parse")

    # ---- semantic eyes --------------------------------------------------------
    if path == "/semantic":
        denial = s.capability_denial("eyes.read", headers)
        if denial:
            return denial
        elements = _semantic_elements()
        session = {k.lower(): v for k, v in headers.items()}.get(
            "x-keel-session", "default")
        structure = "|".join(sorted(e["id"] for e in elements))
        screen_id = hashlib.sha256(structure.encode()).hexdigest()[:16]
        obj = {"ok": True, "package": SAMPLE_PACKAGE,
               "screen_id": screen_id, "ts": _now_ms(),
               "elements": elements}
        if s.pro:
            # Change detection + confidence are Pro (contract decision:
            # tap-by-id stays Free as a safety feature).
            prev = s._semantic_prev.get(session, {})
            current = {e["id"]: json.dumps(e, sort_keys=True)
                       for e in elements}
            obj["changes"] = {
                "added": sorted(set(current) - set(prev)),
                "removed": sorted(set(prev) - set(current)),
                "changed": sorted(i for i in current
                                  if i in prev and current[i] != prev[i]),
            }
            s._semantic_prev[session] = current
        else:
            for e in elements:
                e.pop("confidence", None)
            obj["changes"] = None
            obj["pro_hint"] = "change detection + confidence are Pro"
        return 200, obj
    if path == "/semantic/tap":
        gated = gate_v11(s, path)
        if gated:
            return gated
        denial = s.capability_denial("hands.tap", headers)
        if denial:
            return denial
        element_id = str(body.get("element_id") or q.get("element_id") or "")
        match = next((e for e in _semantic_elements()
                      if e["id"] == element_id), None)
        if match is None:
            return 409, {"ok": False, "stage": "stale_element",
                         "error": "element_id no longer on screen; "
                                  "re-read /semantic and re-plan",
                         "element_id": element_id}
        b = match["bounds"]
        return 200, {"ok": True, "element_id": element_id,
                     "tapped": [(b[0] + b[2]) / 2, (b[1] + b[3]) / 2],
                     "text": match["text"]}

    # ---- black box ------------------------------------------------------------
    if path == "/blackbox":
        records = list(s.blackbox)
        if q.get("session"):
            records = [r for r in records if r["session"] == q["session"]]
        if q.get("action"):
            records = [r for r in records if r["action"] == q["action"]]
        if q.get("verdict"):
            records = [r for r in records if r["verdict"] == q["verdict"]]
        if q.get("since"):
            records = [r for r in records if r["ts"] >= int(q["since"])]
        if q.get("until"):
            records = [r for r in records if r["ts"] <= int(q["until"])]
        limit = max(1, min(int(q.get("limit", 100) or 100), 1000))
        return 200, {"ok": True, "count": len(records),
                     "records": records[-limit:],
                     "chain_head": s.blackbox_chain_head()}
    if path == "/blackbox/export":
        if not s.pro:
            return _pro_refusal("blackbox_export")
        payload = {"records": list(s.blackbox),
                   "chain_head": s.blackbox_chain_head(),
                   "device_id": MOCK_DEVICE_ID, "exported_ms": _now_ms()}
        canonical = json.dumps(payload, sort_keys=True,
                               separators=(",", ":")).encode()
        payload["signature"] = hmac.new(
            MOCK_BLACKBOX_KEY, canonical, hashlib.sha256).hexdigest()
        payload["ok"] = True
        return 200, payload
    if path == "/blackbox/verify-key":
        fingerprint = hashlib.sha256(MOCK_BLACKBOX_KEY).hexdigest()[:32]
        return 200, {"ok": True, "device_id": MOCK_DEVICE_ID,
                     "fingerprint": fingerprint,
                     "algorithm": "HMAC-SHA256 (mock; real device key "
                                  "never leaves app-private storage)"}
    if path == "/blackbox/playback":
        if not s.pro:
            return _pro_refusal("blackbox_playback")
        session = q.get("session", "")
        records = [r for r in s.blackbox
                   if not session or r["session"] == session]
        steps = [{"seq": r["seq"], "ts": r["ts"], "action": r["action"],
                  "endpoint": r["endpoint"], "verdict": r["verdict"],
                  "result": r["result"],
                  # Screen-state hash, never an image (contract).
                  "screen_state_hash": r["hash"][:16]} for r in records]
        return 200, {"ok": True, "session": session or None,
                     "steps": steps, "count": len(steps)}

    # ---- confirmations ----------------------------------------------------------
    if path == "/confirmations":
        pending = [c for c in s.confirmations.values()
                   if c["status"] == "pending"]
        return 200, {"ok": True, "confirmations": pending,
                     "count": len(pending)}
    m = re.fullmatch(r"/confirmations/([^/]+)", path)
    if m:
        conf = s.confirmations.get(m.group(1))
        if conf is None:
            return 404, _err("unknown confirmation", stage="not_found")
        decision = str(body.get("decision") or q.get("decision") or "")
        if decision not in ("approve", "deny"):
            return 400, _err("need decision approve|deny", stage="parse")
        if conf["status"] != "pending":
            return 409, _err("confirmation already decided",
                             stage="confirmation_decided",
                             status=conf["status"])
        conf["status"] = "approved" if decision == "approve" else "denied"
        conf["decided_ms"] = _now_ms()
        s.record_blackbox(action="confirmation", endpoint=path,
                          verdict="confirmed" if decision == "approve"
                          else "blocked",
                          result="ok",
                          owner_intervention="approve"
                          if decision == "approve" else "deny")
        return 200, {"ok": True, "confirmation": conf}

    # ---- sessions / profiles ------------------------------------------------------
    if path == "/sessions":
        if method == "POST":
            session_id = str(body.get("id") or q.get("id") or "")
            profile = str(body.get("profile") or q.get("profile") or "full")
            if not session_id:
                return 400, _err("need session id", stage="parse")
            if profile not in s.profiles:
                return 404, _err(f"unknown profile {profile!r}",
                                 stage="not_found")
            s.sessions[session_id] = {"id": session_id, "profile": profile,
                                      "created_ms": _now_ms()}
            return 200, {"ok": True, "session": s.sessions[session_id]}
        return 200, {"ok": True, "sessions": list(s.sessions.values())}
    if path == "/profiles":
        if method == "POST":
            name = str(body.get("name") or "")
            if not name or name == "full":
                return 400, _err("need a custom profile name",
                                 stage="parse")
            custom = [p for p in s.profiles if p != "full"]
            if not s.pro and name not in s.profiles and len(custom) >= 1:
                return _pro_refusal("unlimited_profiles")
            allow = [c for c in body.get("allow", []) if c in CAPABILITIES]
            deny = [c for c in body.get("deny", []) if c in CAPABILITIES]
            s.profiles[name] = {"name": name, "allow": allow, "deny": deny}
            return 200, {"ok": True, "profile": s.profiles[name]}
        return 200, {"ok": True, "profiles": list(s.profiles.values())}

    # ---- tasks / checkpoints -------------------------------------------------------
    if path == "/tasks":
        if method == "POST":
            if not s.pro:
                return _pro_refusal("checkpoint_resume")
            task_id = str(body.get("task_id") or uuid.uuid4().hex[:12])
            task = {
                "task_id": task_id,
                "session": body.get("session", "default"),
                "title": body.get("title", ""),
                "step_index": 0,
                "steps_total": int(body.get("steps_total", 0) or 0),
                "completed": [], "pending_approval": None,
                "target_package": body.get("target_package", ""),
                "last_ui_hash": body.get("last_ui_hash", ""),
                "state": "running",
                "created": _now_ms(), "updated": _now_ms(),
            }
            s.tasks[task_id] = task
            return 200, {"ok": True, "task": task}
        return 200, {"ok": True, "tasks": list(s.tasks.values())}
    m = re.fullmatch(r"/tasks/([^/]+)(?:/(checkpoint|resume))?", path)
    if m:
        task = s.tasks.get(m.group(1))
        if task is None:
            return 404, _err("unknown task", stage="not_found")
        action = m.group(2)
        if action is None:
            return 200, {"ok": True, "task": task}
        if not s.pro:
            return _pro_refusal("checkpoint_resume")
        if action == "checkpoint":
            step = body.get("step")
            if step is None:
                return 400, _err("need step", stage="parse")
            if any(c["step"] == step for c in task["completed"]):
                return 409, {"ok": False,
                             "stage": "step_already_completed",
                             "error": f"step {step!r} already completed; "
                                      "refusing replay"}
            task["completed"].append({
                "step": step, "action": body.get("action", ""),
                "result_hash": body.get("result_hash", ""),
                "ts": _now_ms()})
            task["step_index"] = len(task["completed"])
            if body.get("state"):
                task["state"] = body["state"]
            if body.get("last_ui_hash"):
                task["last_ui_hash"] = body["last_ui_hash"]
            task["updated"] = _now_ms()
            return 200, {"ok": True, "task": task}
        # resume: revalidate emergency stop / lease / capability first
        if s.emergency_stop:
            return 423, {"ok": False, "stage": "emergency_stop",
                         "error": "cannot resume while emergency stop "
                                  "is on"}
        if s.recovery["state"] != "ok":
            return 409, {"ok": False, "stage": "recovery_paused",
                         "error": "recovery mode is holding this device",
                         "recovery": s.recovery}
        task["state"] = "running"
        task["updated"] = _now_ms()
        return 200, {"ok": True, "task": task,
                     "next_step": task["step_index"],
                     "completed": task["completed"],
                     "revalidated": ["emergency_stop", "lease",
                                     "capability", "foreground"]}

    # ---- workflows -------------------------------------------------------------------
    if path == "/workflows" or path.startswith("/workflows/"):
        return _workflows(s, method, path, q, body, headers)

    # ---- recovery -----------------------------------------------------------------------
    if path == "/recovery":
        return 200, {"ok": True, **s.recovery}
    if path == "/recovery/resume":
        if not s.pro:
            return _pro_refusal("recovery_mode")
        if s.emergency_stop:
            return 423, {"ok": False, "stage": "emergency_stop",
                         "error": "clear the emergency stop first "
                                  "(physical toggle)"}
        s.recovery = {"state": "ok", "reason": None, "since": None,
                      "last_safe": s.recovery.get("last_safe")}
        return 200, {"ok": True, **s.recovery}

    # ---- builder UI (contract: GET /builder, token-gated, single file) ---------------
    if path == "/builder":
        if not s.pro:
            return _pro_refusal("workflows")
        return 200, {"ok": True, "mock": True,
                     "note": "real bridge serves single-file HTML/JS "
                             "builder here (lane E); mock returns JSON"}

    return None


def _new_confirmation(s, category, summary):
    conf_id = f"conf-{s._next_confirmation}"
    s._next_confirmation += 1
    conf = {"id": conf_id, "category": category, "summary": summary,
            "status": "pending", "created_ms": _now_ms(),
            "decided_ms": None}
    s.confirmations[conf_id] = conf
    return conf


def _workflows(s, method, path, q, body, headers):
    # All workflow surface is Pro (contract). Run additionally goes
    # through the emergency-stop gate.
    if not s.pro:
        return _pro_refusal("workflows")

    if path == "/workflows":
        if method == "POST":
            wf_id = str(body.get("id") or uuid.uuid4().hex[:12])
            workflow = {
                "id": wf_id,
                "name": body.get("name", ""),
                "version": int(body.get("version", 1) or 1),
                "trigger": body.get("trigger",
                                    {"type": "manual", "match": {}}),
                "steps": body.get("steps", []),
                "on_error": body.get("on_error", "stop"),
                "history": [],
            }
            s.workflows[wf_id] = workflow
            return 200, {"ok": True, "workflow": workflow}
        return 200, {"ok": True, "workflows": list(s.workflows.values())}

    m = re.fullmatch(r"/workflows/runs/([^/]+)", path)
    if m:
        run = s.workflow_runs.get(m.group(1))
        if run is None:
            return 404, _err("unknown workflow run", stage="not_found")
        return 200, {"ok": True, "run": run}

    m = re.fullmatch(r"/workflows/([^/]+)/run", path)
    if m:
        gated = gate_v11(s, path)
        if gated:
            return gated
        denial = s.capability_denial("workflows.run", headers)
        if denial:
            return denial
        workflow = s.workflows.get(m.group(1))
        if workflow is None:
            return 404, _err("unknown workflow", stage="not_found")
        run_id = f"run-{s._next_run}"
        s._next_run += 1
        run = {"run_id": run_id, "workflow_id": workflow["id"],
               "state": "running", "started_ms": _now_ms(),
               "steps": [], "confirmation_id": None}
        for step in workflow["steps"]:
            entry = {"id": step.get("id"), "type": step.get("type"),
                     "result": "ok", "ts": _now_ms()}
            run["steps"].append(entry)
            if step.get("type") == "approval":
                conf = _new_confirmation(
                    s, category="messaging",
                    summary=f"workflow {workflow['name']!r} approval step")
                run["state"] = "awaiting_approval"
                run["confirmation_id"] = conf["id"]
                entry["result"] = "awaiting_approval"
                break
        else:
            run["state"] = "done"
        run["finished_ms"] = _now_ms() if run["state"] == "done" else None
        s.workflow_runs[run_id] = run
        workflow["history"].append({"run_id": run_id,
                                    "state": run["state"],
                                    "ts": run["started_ms"]})
        s.record_blackbox(action="workflow_run", endpoint=path,
                          capability="workflows.run",
                          permission_basis="workflow",
                          verdict="allowed", result="ok")
        if run["state"] == "awaiting_approval":
            return 409, {"ok": False, "stage": "confirmation_required",
                         "confirmation_id": run["confirmation_id"],
                         "category": "messaging",
                         "summary": "workflow approval step",
                         "run": run}
        return 200, {"ok": True, "run": run}

    m = re.fullmatch(r"/workflows/([^/]+)", path)
    if m:
        wf_id = m.group(1)
        if method == "DELETE":
            if s.workflows.pop(wf_id, None) is None:
                return 404, _err("unknown workflow", stage="not_found")
            return 200, {"ok": True, "deleted": wf_id}
        if method in ("PUT", "POST"):
            workflow = s.workflows.get(wf_id)
            if workflow is None:
                return 404, _err("unknown workflow", stage="not_found")
            for key in ("name", "version", "trigger", "steps", "on_error"):
                if key in body:
                    workflow[key] = body[key]
            return 200, {"ok": True, "workflow": workflow}
        workflow = s.workflows.get(wf_id)
        if workflow is None:
            return 404, _err("unknown workflow", stage="not_found")
        return 200, {"ok": True, "workflow": workflow}

    return 404, _err("unknown verb: " + path)


# ------------------------------------------------------------------ standalone

def make_server(host="127.0.0.1", port=8766, state=None):
    """Standalone v1.1-only mock server (tests + coordinator dev).
    Auth mirrors the base mock: any non-empty token except "bad-token"."""
    state = state or MockV11State()

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt, *args):
            pass

        def _handle(self, method):
            parsed = urlparse(self.path)
            q = {k: v[0] for k, v in parse_qs(parsed.query).items()}
            length = int(self.headers.get("Content-Length") or 0)
            raw = self.rfile.read(length) if length else b""
            body = None
            if raw:
                try:
                    body = json.loads(raw.decode("utf-8"))
                except ValueError:
                    body = None
            token = self.headers.get("X-Bridge-Token", "")
            if not token or token == "bad-token":
                return self._send(401, _err("bad token"))
            if parsed.path == "/ping":
                return self._send(200, {
                    "ok": True, "app": "keel-bridge",
                    "version": "1.1.0-beta.1-mock",
                    "api_version": API_VERSION,
                    "edition": "pro" if state.pro else "free",
                    "guard": "off", "autonomy": "OFF",
                    "owner_messages_pending": 0,
                    "owner_compose_open": False,
                    "emergency_stop": state.emergency_stop})
            gated = gate_v11(state, parsed.path)
            if gated is not None:
                return self._send(gated[0], gated[1])
            handled = route_v11(state, method, parsed.path, q, body,
                                dict(self.headers.items()))
            if handled is None:
                return self._send(404, _err("unknown verb: " + parsed.path))
            return self._send(handled[0], handled[1])

        def _send(self, status, obj):
            data = json.dumps(obj).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_GET(self):
            self._handle("GET")

        def do_POST(self):
            self._handle("POST")

        def do_PUT(self):
            self._handle("PUT")

        def do_DELETE(self):
            self._handle("DELETE")

    return ThreadingHTTPServer((host, port), Handler), state


def main():
    parser = argparse.ArgumentParser(
        description="Mock KEEL Bridge v1.1 endpoints (standalone)")
    parser.add_argument("--port", type=int, default=8766)
    parser.add_argument("--host", default="127.0.0.1")
    args = parser.parse_args()
    server, _state = make_server(args.host, args.port)
    print(f"mock keel-bridge v1.1 listening on "
          f"http://{args.host}:{args.port}", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
