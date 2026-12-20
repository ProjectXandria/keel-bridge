#!/usr/bin/env python3
"""Mock KEEL Bridge server (Python stdlib only) for offline development.

Implements the core KEEL Bridge verbs with the same paths, query params,
auth header, and JSON shapes as the real Android app, against a canned
sample app, so SDKs and agent loops can be built and tested with no phone:

    python3 mock/mock_bridge.py --port 8765
    BRIDGE_URL=http://127.0.0.1:8765 BRIDGE_TOKEN=test-token ...

Auth: requests must carry an ``X-Bridge-Token`` header. Any non-empty
token is accepted except the literal "bad-token" (401), so auth-failure
handling can be exercised. HMAC signature headers are accepted and
ignored. Pass --token SECRET to require one exact token instead.

Stateful bits, mirroring the real consent gates:
- Guard: off -> guarding (arm) -> off (disarm). While "paused"
  (mock-only toggle, see below) hands verbs refuse stage="paused".
- Pill zone: a fixed rect (x 0.82-0.98, y 0.42-0.58, zone "pill").
  Taps/swipes/clicks landing in it refuse stage="pill_zone" with
  pill_bounds, exactly like the phone refuses gestures that would hit
  the owner's Pause/mic/keyboard cluster.
- Owner compose: while open, hands verbs refuse
  stage="owner_compose_open"; reads and signals still work.
- Owner messages: a queue with ids; GET peeks, POST ack drains.
- Autonomy: starts ON (monitor, 120m lease) in mock Pro mode;
  /autonomy/stop turns it OFF. There is deliberately no way to turn it
  back on over HTTP -- same as the real app, where ON is physical only.
- Free/Pro: mock starts Pro so existing autonomy tests can run.
  /mock/pro?on=0 stages Free: autonomy/elevated/event/macros/advanced
  multitouch/file-sync verbs refuse 402 stage="pro_required", while
  manual eyes/basic hands/guard/owner interrupt keep working.
- The sample app's text field is stateful: /type edits it (replace by
  default, append splices at end), and /ui reflects the current text.
  Clicking "Send" clears the field and records a sent count, so tests
  can prove a send happened exactly once.

Mock-only control endpoints (NOT part of the real API; never call these
against a phone -- they exist so tests can stage owner-side events):
    GET /mock/reset                     reset all state
    GET /mock/owner-message?text=...    enqueue an owner message
    GET /mock/compose?open=1|0          toggle owner compose box
    GET /mock/guard-pause?paused=1|0    toggle guard paused state
    GET /mock/state                     dump internal state (sent count...)
    GET /mock/pro?on=1|0                stage Pro/Free entitlement
    GET /mock/blocked?package=...       add owner-blocked app (empty default)

Known divergences from the real bridge (documented, deliberate):
- /screen returns a 1x1 transparent PNG (image/png); a real phone
  returns a JPEG frame (image/jpeg) at half device resolution, and
  409s until the owner enables screen share. Clients must treat the
  frame as opaque image bytes either way.
- /ping's device/telemetry fields are canned; version is "1.0.0-beta.2-mock".
- Only the core verbs are implemented. File verbs, stroke/drag/multi,
  twin-stick, consent cards, notifications inbox, events stream, etc.
  return 404 {"ok": false, "error": "unknown verb: ..."} like the real
  server does for unknown paths.
- Token scopes (read/hands/admin) and HMAC-required mode are not
  enforced; any accepted token can use every verb.
- Timing is instant: gestures do not actually take ms, no deadman
  auto-pause, no lease countdown beyond a static remaining_s.
"""

from __future__ import annotations

import argparse
import base64
import json
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

# 1x1 transparent PNG.
_TINY_PNG = base64.b64decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8Xw8AAwMCAO+ip1sAAAAASUVORK5CYII=")

PILL_BOUNDS = [0.82, 0.42, 0.98, 0.58]  # x1, y1, x2, y2 normalized

SAMPLE_PACKAGE = "com.example.sampleapp"


class MockState:
    def __init__(self) -> None:
        self.lock = threading.RLock()  # reset() re-enters under _route
        self.reset()

    def reset(self) -> None:
        with self.lock:
            self.guard = "off"            # off | guarding | paused
            self.guard_packages = ""
            self.blocked_touches = 0
            self.compose_open = False
            self.autonomy_on = True
            self.field_text = ""
            self.sent_count = 0
            self.last_signal = None
            self.launched = []
            self.messages = []            # [{id, ts, text}]
            self.next_msg_id = 1
            self.acked_up_to = 0
            self.pro = True
            self.blocked_apps = []

    # -- helpers ---------------------------------------------------------

    def pill_bounds_json(self):
        return [{"name": "pill", "bounds": list(PILL_BOUNDS)}]

    def in_pill(self, x, y):
        x1, y1, x2, y2 = PILL_BOUNDS
        return x1 <= x <= x2 and y1 <= y <= y2

    def guard_json(self):
        return {
            "ok": True,
            "guard": self.guard,
            "blocked_touches": self.blocked_touches,
            "passthroughs": 0,
            "armed_ms": 0,
            "last_keel_action_ms": 0,
            "deadman_ms": 300000,
            "packages": self.guard_packages,
            "foreground": SAMPLE_PACKAGE,
            "last_blocked": "",
            "last_error": "",
            "pill_bounds": self.pill_bounds_json(),
            "owner_compose_open": self.compose_open,
            "owner_messages_pending": self.pending(),
        }

    def autonomy_json(self):
        return {
            "ok": True,
            "autonomy_on": self.autonomy_on,
            "mode": "monitor",
            "tier": 0,
            "lease_minutes": 120,
            "lease_custom": False,
            "expiry_ms": 0,
            "remaining_s": 7200 if self.autonomy_on else 0,
            "allowlist": {"observe": [SAMPLE_PACKAGE], "reply": [],
                          "execute": [], "blocked": list(self.blocked_apps)},
            "allowlist_summary": "observe: 1 app, blocked: "
                                 + str(len(self.blocked_apps)),
            "elevated": {"on": False,
                         "blocked_apps": list(self.blocked_apps)},
            "edition": "pro" if self.pro else "free",
            "license": self.license_json(),
        }

    def license_json(self):
        return {"edition": "pro" if self.pro else "free",
                "pro": self.pro, "license_valid": self.pro,
                "license_kind": "perpetual" if self.pro else "free",
                "license_expires_at": 0, "license_id": "mock" if self.pro else "",
                "price_usd": 30,
                "billing": "one_time_now_subscription_possible_later"}

    def pending(self):
        return sum(1 for m in self.messages if m["id"] > self.acked_up_to)

    def ui_json(self):
        nodes = [
            {"text": "Sample App", "class": "android.widget.TextView",
             "clickable": False, "editable": False, "focused": False,
             "bounds_norm": [0.05, 0.04, 0.95, 0.10]},
            {"text": self.field_text, "desc": "Message field",
             "id": SAMPLE_PACKAGE + ":id/message",
             "class": "android.widget.EditText",
             "clickable": True, "editable": True, "focused": True,
             "bounds_norm": [0.05, 0.78, 0.75, 0.86]},
            {"text": "Send", "class": "android.widget.Button",
             "clickable": True, "editable": False, "focused": False,
             "bounds_norm": [0.78, 0.78, 0.95, 0.86]},
            {"text": "Cancel", "class": "android.widget.Button",
             "clickable": True, "editable": False, "focused": False,
             "bounds_norm": [0.05, 0.88, 0.45, 0.94]},
            {"text": "Settings", "class": "android.widget.Button",
             "clickable": True, "editable": False, "focused": False,
             "bounds_norm": [0.55, 0.88, 0.95, 0.94]},
        ]
        return {"ok": True, "package": SAMPLE_PACKAGE,
                "nodes": nodes, "count": len(nodes)}


STATE = MockState()
REQUIRED_TOKEN = None  # set from --token


def err(message, stage=None):
    obj = {"ok": False, "error": message}
    if stage:
        obj["stage"] = stage
    return obj


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):  # keep test output clean
        pass

    # -- plumbing ---------------------------------------------------------

    def _send_json(self, status, obj):
        body = json.dumps(obj).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _send_bytes(self, status, data, content_type):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _auth_ok(self):
        token = self.headers.get("X-Bridge-Token", "")
        if REQUIRED_TOKEN is not None:
            return token == REQUIRED_TOKEN
        return bool(token) and token != "bad-token"

    def do_GET(self):
        self._handle("GET")

    def do_POST(self):
        self._handle("POST")

    # -- routing ------------------------------------------------------------

    def _handle(self, method):
        parsed = urlparse(self.path)
        path = parsed.path
        q = {k: v[0] for k, v in parse_qs(parsed.query).items()}
        length = int(self.headers.get("Content-Length") or 0)
        if length:
            self.rfile.read(length)  # drain; verbs take query params

        if not self._auth_ok():
            return self._send_json(401, err("bad token"))

        with STATE.lock:
            status, obj = self._route(method, path, q)
        if isinstance(obj, tuple):  # (bytes, content_type)
            return self._send_bytes(status, obj[0], obj[1])
        return self._send_json(status, obj)

    def _hands_gate(self):
        """Refusal dict if hands verbs must refuse right now, else None.
        Mirrors the phone: paused guard and open owner-compose refuse
        action verbs; reads (ui/screen/ping) and signals still work."""
        if STATE.guard == "paused":
            return 409, {"ok": False, "stage": "paused",
                         "error": "touch guard paused by owner",
                         "detail": "owner tapped Pause and has the screen; "
                                   "resume is physical-tap only, wait for Start"}
        if STATE.compose_open:
            return 409, {"ok": False, "stage": "owner_compose_open",
                         "error": "owner compose open",
                         "detail": "owner is typing a message to the agent; "
                                   "hands refused until it closes"}
        return None

    def _pill_refusal(self, x, y):
        if STATE.in_pill(x, y):
            return {"ok": False, "stage": "pill_zone",
                    "error": "gesture intersects guard pill zone",
                    "detail": "re-frame, pill moved? tap clear of pill",
                    "zone": "pill",
                    "pill_bounds": STATE.pill_bounds_json()}
        return None

    def _route(self, method, path, q):
        s = STATE

        # Mock-only controls (not part of the real API).
        if path == "/mock/reset":
            s.reset()
            return 200, {"ok": True, "mock": True}
        if path == "/mock/owner-message":
            msg = {"id": s.next_msg_id, "ts": int(time.time() * 1000),
                   "text": q.get("text", "")}
            s.next_msg_id += 1
            s.messages.append(msg)
            return 200, {"ok": True, "mock": True, "message": msg}
        if path == "/mock/compose":
            s.compose_open = q.get("open", "0") == "1"
            return 200, {"ok": True, "mock": True,
                         "owner_compose_open": s.compose_open}
        if path == "/mock/guard-pause":
            if q.get("paused", "0") == "1":
                s.guard = "paused"
            elif s.guard == "paused":
                s.guard = "guarding"
            return 200, {"ok": True, "mock": True, "guard": s.guard}
        if path == "/mock/pro":
            s.pro = q.get("on", "1") == "1"
            if not s.pro:
                s.autonomy_on = False
            return 200, {"ok": True, "mock": True, "license": s.license_json()}
        if path == "/mock/blocked":
            pkg = q.get("package", "")
            if pkg and pkg not in s.blocked_apps:
                s.blocked_apps.append(pkg)
            return 200, {"ok": True, "mock": True,
                         "blocked": list(s.blocked_apps)}
        if path == "/mock/state":
            return 200, {"ok": True, "mock": True,
                         "field_text": s.field_text,
                         "sent_count": s.sent_count,
                         "last_signal": s.last_signal,
                         "launched": list(s.launched),
                         "guard": s.guard,
                         "autonomy_on": s.autonomy_on,
                         "compose_open": s.compose_open,
                         "pending": s.pending(),
                         "pro": s.pro,
                         "blocked_apps": list(s.blocked_apps)}

        # Free/Pro gate mirrors the Android app.
        pro_feature = None
        if q.get("auto") == "1":
            pro_feature = "autonomy"
        elif q.get("category"):
            pro_feature = "elevated"
        elif path in ("/events", "/watch-region"):
            pro_feature = "event_loop"
        elif path.startswith("/macro/"):
            pro_feature = "macros"
        elif path in ("/multi", "/pinch", "/rotate", "/twin/start", "/twin/set"):
            pro_feature = "advanced_multitouch"
        elif path in ("/write", "/mkdir", "/delete") or path.startswith("/files/"):
            pro_feature = "file_sync"
        elif path.startswith("/apk/install") or path.startswith("/update/"):
            pro_feature = "app_management"
        if pro_feature and not s.pro:
            return 402, {"ok": False, "stage": "pro_required",
                         "feature": pro_feature, "edition": "free",
                         "price_usd": 30,
                         "error": "KEEL Bridge Pro required for " + pro_feature,
                         "hint": "Activate a Pro license in the app. Free manual bridge features remain available."}
        if q.get("auto") == "1" and q.get("package") in s.blocked_apps:
            return 403, {"ok": False, "stage": "blocked_app",
                         "package": q.get("package"),
                         "error": "app is on the owner blocked-apps list"}

        # Core verbs.
        if path == "/license":
            obj = s.license_json(); obj["ok"] = True
            return 200, obj
        if path == "/ping":
            return 200, {
                "ok": True, "app": "keel-bridge", "version": "1.0.0-beta.2-mock",
                "api_version": 12, "edition": "pro" if s.pro else "free",
                "license": s.license_json(), "screen": "mock", "hands": "mock",
                "device": "Mock Device", "all_files_access": False,
                "notify_permission": True,
                "autonomy": ("ON (monitor, 120m left)"
                             if s.autonomy_on else "OFF"),
                "elevated": "OFF",
                "guard": s.guard,
                "owner_messages_pending": s.pending(),
                "owner_compose_open": s.compose_open,
                "telemetry": {"battery_pct": 100, "charging": True},
                "notifications": "off", "ime": "off",
            }
        if path == "/ui":
            return 200, s.ui_json()
        if path == "/screen":
            return 200, (_TINY_PNG, "image/png")
        if path == "/screen/info":
            return 200, {"ok": True, "active": True, "state": "mock",
                         "width": 360, "height": 800, "last_frame_ms": 0,
                         "consent_needed": False, "stopped_reason": "",
                         "stage": "mock", "last_error": "",
                         "last_consent_result": "", "diag_log": []}
        if path == "/guard":
            return 200, s.guard_json()
        if path == "/guard/arm":
            s.guard = "guarding"
            s.guard_packages = q.get("packages", "")
            return 200, s.guard_json()
        if path == "/guard/disarm":
            if s.guard == "paused":
                obj = s.guard_json()
                obj.update(ok=False, stage="guard",
                           error="guard paused by owner; cannot disarm "
                                 "over the network")
                return 403, obj
            s.guard = "off"
            s.guard_packages = ""
            return 200, s.guard_json()
        if path == "/notify":
            s.last_signal = {"title": q.get("title", ""),
                             "text": q.get("text", ""),
                             "vibrate": q.get("vibrate", "1") != "0"}
            return 200, {"ok": True, "notify_permission": True}
        if path == "/autonomy":
            return 200, s.autonomy_json()
        if path == "/autonomy/stop":
            s.autonomy_on = False
            s.compose_open = False
            return 200, s.autonomy_json()
        if path == "/owner-messages":
            since = int(q.get("since", "0") or 0)
            msgs = [m for m in s.messages
                    if m["id"] > since and m["id"] > s.acked_up_to]
            latest = s.messages[-1]["id"] if s.messages else 0
            return 200, {"ok": True, "messages": msgs,
                         "pending": s.pending(), "latest_id": latest}
        if path == "/owner-messages/ack":
            if method != "POST":
                return 405, err("POST only")
            ack_id = int(q.get("id", "0") or 0)
            before = s.pending()
            s.acked_up_to = max(s.acked_up_to, ack_id)
            return 200, {"ok": True, "acked": ack_id,
                         "removed": before - s.pending(),
                         "pending": s.pending(),
                         "pro": s.pro,
                         "blocked_apps": list(s.blocked_apps)}
        if path == "/launch":
            gate = self._hands_gate()
            if gate:
                return gate
            pkg, url = q.get("package"), q.get("url")
            if not pkg and not url:
                return 400, err("need package= or url=", stage="parse")
            target = url or pkg
            s.launched.append(target)
            return 200, {"ok": True, "launched": target}

        if path in ("/events", "/watch-region", "/macro/list",
                    "/macro/record/start", "/macro/record/stop",
                    "/macro/replay", "/multi", "/pinch", "/rotate",
                    "/twin/start", "/twin/set", "/write", "/mkdir",
                    "/delete") or path.startswith("/files/"):
            return 200, {"ok": True, "mock": True, "pro": True}

        # Hands action verbs.
        if path in ("/tap", "/swipe", "/click", "/type"):
            gate = self._hands_gate()
            if gate:
                return gate
            if path == "/tap":
                refusal = self._pill_refusal(float(q.get("nx", 0)),
                                             float(q.get("ny", 0)))
                if refusal:
                    return 200, refusal
                return 200, {"ok": True}
            if path == "/swipe":
                for xkey, ykey in (("nx1", "ny1"), ("nx2", "ny2")):
                    refusal = self._pill_refusal(float(q.get(xkey, 0)),
                                                 float(q.get(ykey, 0)))
                    if refusal:
                        return 200, refusal
                return 200, {"ok": True}
            if path == "/click":
                text = q.get("text", "")
                for node in s.ui_json()["nodes"]:
                    label = node.get("text") or node.get("desc") or ""
                    if label == text and node["clickable"]:
                        b = node["bounds_norm"]
                        refusal = self._pill_refusal((b[0] + b[2]) / 2,
                                                     (b[1] + b[3]) / 2)
                        if refusal:
                            refusal["result"] = "pill_zone: " + text
                            return 200, refusal
                        if text == "Send":
                            s.sent_count += 1
                            s.field_text = ""
                        return 200, {"ok": True,
                                     "result": "clicked: " + text}
                return 200, {"ok": False, "result": "not found: " + text}
            if path == "/type":
                text = q.get("text", "")
                if q.get("mode", "replace") == "append":
                    s.field_text += text
                else:
                    s.field_text = text
                return 200, {"ok": True,
                             "result": f"typed {len(text)} chars"}

        return 404, err("unknown verb: " + path)


def main():
    global REQUIRED_TOKEN
    parser = argparse.ArgumentParser(description="Mock KEEL Bridge server")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--token", default=None,
                        help="require this exact X-Bridge-Token value")
    args = parser.parse_args()
    REQUIRED_TOKEN = args.token
    server = ThreadingHTTPServer((args.host, args.port), Handler)
    print(f"mock keel-bridge listening on http://{args.host}:{args.port}",
          flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
