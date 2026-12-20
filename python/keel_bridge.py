"""KEEL Bridge client SDK (Python, stdlib only).

KEEL Bridge is an Android app that gives an AI agent eyes and hands on the
phone owner's device over a token-authenticated HTTP API, behind consent
gates the owner controls physically (touch guard, autonomy switch/lease,
owner interrupt messages). This module is a thin, synchronous client for
the core verbs. It adds no authority of its own: every safety gate is
enforced on the phone, and refusals surface here as typed exceptions that
carry the server's ``stage`` field verbatim.

Configuration (constructor args win over environment):
    BRIDGE_URL    base URL of the bridge, e.g. "http://127.0.0.1:8765"
                  (default; point it at your phone's bridge address).
    BRIDGE_TOKEN  the token shown in the app. Sent as the
                  ``X-Bridge-Token`` header, plus an HMAC-SHA256 request
                  signature (``X-Bridge-Ts`` / ``X-Bridge-Nonce`` /
                  ``X-Bridge-Sig``) exactly as the reference client does;
                  the phone verifies the signature when present and the
                  owner can require it.

Coordinates are normalized 0..1 fractions of the screen (nx, ny), matching
the UI tree's ``bounds_norm`` and screen frames, so they survive differing
device resolutions.

Example:
    from keel_bridge import KeelBridge
    bridge = KeelBridge()                 # reads BRIDGE_URL/BRIDGE_TOKEN
    print(bridge.ping()["version"])
    tree = bridge.ui()                    # look before you touch
    bridge.click_text("Settings")
    bridge.signal("done", "opened Settings")
"""

from __future__ import annotations

import hashlib
import hmac
import json
import os
import secrets
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass, field
from typing import Any, Dict, List, Mapping, Optional, Sequence

__all__ = [
    "KeelBridge",
    "BridgeError",
    "BridgeTransportError",
    "PillZoneError",
    "OwnerComposeOpenError",
    "GuardPausedError",
    "ScreenFrame",
    "BatchResult",
    "DEFAULT_BRIDGE_URL",
    "STOP_STAGES",
]

DEFAULT_BRIDGE_URL = "http://127.0.0.1:8765"

#: Refusal stages that must stop any multi-step plan immediately, even if
#: the step was marked optional, and must never be retried blindly.
#: - pill_zone: the gesture would hit the owner's guard pill cluster
#:   (Pause / mic / keyboard). Re-frame; the pill may have moved.
#: - owner_compose_open: the owner is typing a message to the agent.
#:   Hands are refused until they close the compose box.
#: - paused: the owner tapped Pause and has the screen. Wait for Start;
#:   resume is a physical tap only, never an API call.
STOP_STAGES = frozenset({"pill_zone", "owner_compose_open", "paused", "pro_required", "blocked_app"})


class BridgeError(Exception):
    """The bridge answered, but refused or failed the verb.

    ``stage`` is the server's machine-readable refusal stage when present
    (e.g. "pill_zone", "owner_compose_open", "paused", "parse", "launch"),
    else None. ``http_status`` and the full parsed ``payload`` are kept so
    callers can log receipts instead of guessing.
    """

    def __init__(self, message: str, *, stage: Optional[str] = None,
                 http_status: Optional[int] = None,
                 payload: Optional[Mapping[str, Any]] = None) -> None:
        super().__init__(message)
        self.stage = stage
        self.http_status = http_status
        self.payload = dict(payload) if payload is not None else {}


class BridgeTransportError(BridgeError):
    """No usable answer at all (connection refused, timeout, non-JSON).

    Usually means: phone asleep, bridge stopped, wrong BRIDGE_URL, or a
    network path (VPN/LAN) that is down. Say so plainly; do not retry-loop.
    A transport failure on an action verb is ambiguous -- the gesture may
    still have landed -- so never blind-retry a tap/type/send after one.
    """


class PillZoneError(BridgeError):
    """Gesture refused before dispatch: it intersects the guard pill."""


class OwnerComposeOpenError(BridgeError):
    """Hands refused: the owner compose box is open (owner is typing)."""


class GuardPausedError(BridgeError):
    """Hands refused: the owner paused the guard and has the screen."""


class ProRequiredError(BridgeError):
    """Feature requires KEEL Bridge Pro; Free features remain available."""


class BlockedAppError(BridgeError):
    """Autonomous request refused: app is on the owner blocked list."""


_STAGE_EXCEPTIONS = {
    "pill_zone": PillZoneError,
    "owner_compose_open": OwnerComposeOpenError,
    "paused": GuardPausedError,
    "pro_required": ProRequiredError,
    "blocked_app": BlockedAppError,
}


@dataclass
class ScreenFrame:
    """One screen frame. ``data`` is image bytes (JPEG from a real phone)."""
    data: bytes
    content_type: str = "image/jpeg"

    def save(self, path: str) -> str:
        with open(path, "wb") as fh:
            fh.write(self.data)
        return path


@dataclass
class BatchResult:
    """Outcome of KeelBridge.batch(). ``ok`` is True only if every
    non-optional step ran. On an early stop, ``stopped_stage`` names why
    ("pill_zone" / "owner_compose_open" / "paused" / "owner_message" /
    the failing stage) and ``owner_message`` carries the owner's text
    when the stop was an owner interrupt."""
    ok: bool
    results: List[Dict[str, Any]] = field(default_factory=list)
    stopped_stage: Optional[str] = None
    owner_message: Optional[str] = None
    error: Optional[str] = None


class KeelBridge:
    """Synchronous client for the KEEL Bridge core verbs."""

    def __init__(self, base_url: Optional[str] = None,
                 token: Optional[str] = None,
                 timeout: float = 30.0) -> None:
        self.base_url = (base_url or os.environ.get("BRIDGE_URL")
                         or DEFAULT_BRIDGE_URL).rstrip("/")
        self.token = token if token is not None else os.environ.get(
            "BRIDGE_TOKEN", "")
        self.timeout = timeout

    # -- transport -----------------------------------------------------

    def _headers(self, method: str, path: str) -> Dict[str, str]:
        headers = {"X-Bridge-Token": self.token}
        if self.token:
            ts = str(int(time.time() * 1000))
            nonce = secrets.token_hex(12)
            bare = path.split("?", 1)[0]
            sig = hmac.new(self.token.encode(),
                           f"{ts}.{nonce}.{method}.{bare}".encode(),
                           hashlib.sha256).hexdigest()
            headers["X-Bridge-Ts"] = ts
            headers["X-Bridge-Nonce"] = nonce
            headers["X-Bridge-Sig"] = sig
        return headers

    def _request(self, method: str, path: str,
                 params: Optional[Mapping[str, Any]] = None
                 ) -> "tuple[int, Dict[str, str], bytes]":
        qs = ""
        if params:
            clean = {k: v for k, v in params.items() if v is not None}
            if clean:
                qs = "?" + urllib.parse.urlencode(clean)
        url = self.base_url + path + qs
        req = urllib.request.Request(url, method=method,
                                     headers=self._headers(method, path))
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                return resp.status, dict(resp.headers.items()), resp.read()
        except urllib.error.HTTPError as exc:
            # An HTTP error status still carries a JSON refusal body.
            return exc.code, dict(exc.headers.items()), exc.read()
        except (urllib.error.URLError, TimeoutError, OSError) as exc:
            raise BridgeTransportError(
                f"cannot reach bridge at {self.base_url} ({exc}); "
                "phone asleep, bridge stopped, or wrong BRIDGE_URL?",
                stage="transport") from exc

    def _call(self, path: str, params: Optional[Mapping[str, Any]] = None,
              method: str = "GET") -> Dict[str, Any]:
        status, _headers, payload = self._request(method, path, params)
        try:
            obj = json.loads(payload.decode("utf-8"))
        except (ValueError, UnicodeDecodeError) as exc:
            raise BridgeTransportError(
                f"non-JSON response from {path} (HTTP {status})",
                stage="transport", http_status=status) from exc
        if not isinstance(obj, dict):
            raise BridgeTransportError(
                f"unexpected response shape from {path} (HTTP {status})",
                stage="transport", http_status=status)
        if obj.get("ok") is False or status >= 400:
            stage = obj.get("stage")
            message = obj.get("error") or obj.get("result") or (
                f"{path} failed (HTTP {status})")
            if obj.get("detail"):
                message = f"{message} -- {obj['detail']}"
            exc_type = _STAGE_EXCEPTIONS.get(stage, BridgeError)
            raise exc_type(str(message), stage=stage,
                           http_status=status, payload=obj)
        return obj

    # -- eyes (reads) ----------------------------------------------------

    def ping(self) -> Dict[str, Any]:
        """Health + state summary: version, screen/hands state, guard,
        autonomy summary, owner_messages_pending, owner_compose_open."""
        return self._call("/ping")

    def ui(self) -> Dict[str, Any]:
        """Accessibility UI tree of the foreground app:
        {ok, package, count, nodes:[{text?, desc?, id?, class, clickable,
        editable, focused, bounds_norm:[x1,y1,x2,y2]}]}.
        Always look (ui and/or screen) before touching anything."""
        return self._call("/ui")

    def screen(self, quality: int = 72,
               crop: Optional[str] = None) -> ScreenFrame:
        """One screen frame as image bytes (JPEG on a real phone).
        Requires the owner to have enabled screen share on the phone;
        otherwise raises BridgeError (HTTP 409). ``crop`` is "x,y,w,h"
        in frame pixels."""
        status, headers, payload = self._request(
            "GET", "/screen", {"quality": quality, "crop": crop})
        content_type = headers.get("Content-Type", "")
        if status >= 400 or not content_type.startswith("image/"):
            try:
                obj = json.loads(payload.decode("utf-8"))
            except (ValueError, UnicodeDecodeError):
                obj = {}
            raise BridgeError(
                str(obj.get("error")
                    or f"screen failed (HTTP {status})"),
                stage=obj.get("stage"), http_status=status, payload=obj)
        return ScreenFrame(data=payload, content_type=content_type)

    def screen_info(self) -> Dict[str, Any]:
        """Screen-share state (active, width/height, consent_needed...)."""
        return self._call("/screen/info")

    # -- hands (writes; owner consent gates apply) ------------------------

    def tap(self, nx: float, ny: float, ms: int = 60) -> Dict[str, Any]:
        """Tap at normalized coords. ``ms`` is dwell; some games ignore
        60 ms taps -- use 120-200 there. Refused pre-dispatch with
        PillZoneError if the point hits the guard pill cluster."""
        return self._call("/tap", {"nx": nx, "ny": ny, "ms": ms})

    def swipe(self, nx1: float, ny1: float, nx2: float, ny2: float,
              ms: int = 300) -> Dict[str, Any]:
        """Swipe from (nx1, ny1) to (nx2, ny2) over ``ms`` milliseconds."""
        return self._call("/swipe", {"nx1": nx1, "ny1": ny1,
                                     "nx2": nx2, "ny2": ny2, "ms": ms})

    def type_text(self, text: str, mode: str = "replace") -> Dict[str, Any]:
        """Type into the focused editable field. Default mode "replace"
        REPLACES the whole field (it does not append) -- send the complete
        field text in one call, or read-modify-write. mode="append"
        splices at the cursor instead. Tap the field first if unfocused.
        Never type credentials unless the human explicitly approved that
        exact entry."""
        if mode not in ("replace", "append"):
            raise ValueError(f"mode must be 'replace' or 'append', got {mode!r}")
        return self._call("/type", {"text": text, "mode": mode})

    def click_text(self, text: str) -> Dict[str, Any]:
        """Click the UI node whose text/description matches ``text``.
        Preferred over raw coordinates: it targets what you actually saw
        in ui(). Raises BridgeError if no such node is on screen."""
        return self._call("/click", {"text": text})

    def launch(self, package: Optional[str] = None,
               url: Optional[str] = None) -> Dict[str, Any]:
        """Launch an app by Android package name, or open a URL
        (optionally pinned to a package). Exactly one of package/url."""
        if not package and not url:
            raise ValueError("launch needs package= or url=")
        return self._call("/launch", {"package": package, "url": url})

    # -- signals (sparse; never per-step) ---------------------------------

    def notify(self, title: str, text: str = "",
               vibrate: bool = True) -> Dict[str, Any]:
        """Post a high-visibility notification (+ optional double-buzz)
        on the phone so the owner knows the agent's state."""
        return self._call("/notify", {"title": title, "text": text,
                                      "vibrate": "1" if vibrate else "0"})

    def signal(self, kind: str, text: str = "") -> Dict[str, Any]:
        """Standard hands-session signals:
        - "working": long task starting, hands on (no buzz).
        - "done": task finished, phone is the owner's again (buzz).
        - "blocked": needs the human -- consent dialog, guard pause,
          ambiguity (buzz). Say exactly what is needed.
        Every hands task should end with done or blocked."""
        titles = {
            "done": ("Agent done - phone is yours", True),
            "working": ("Agent working - hands on", False),
            "blocked": ("Agent blocked - needs you", True),
        }
        if kind not in titles:
            raise ValueError(
                f"kind must be one of {sorted(titles)}, got {kind!r}")
        title, vibrate = titles[kind]
        return self.notify(title, text, vibrate=vibrate)

    # -- owner interrupt channel ------------------------------------------

    def owner_messages(self, since: int = 0) -> Dict[str, Any]:
        """Peek at messages the owner typed to the agent from the pill
        keyboard: {ok, messages:[{id, ts, text}], pending, latest_id}.
        Does not drain; see drain_owner_messages()."""
        return self._call("/owner-messages", {"since": since})

    def ack_owner_messages(self, ack_id: int) -> Dict[str, Any]:
        """Drain owner messages up to and including id ``ack_id``."""
        return self._call("/owner-messages/ack", {"id": ack_id},
                          method="POST")

    def drain_owner_messages(self, since: int = 0) -> List[Dict[str, Any]]:
        """Fetch pending owner messages and ack them. Check this before
        driving, and between steps of any long plan: an owner message is
        an interrupt that outranks the plan."""
        obj = self.owner_messages(since=since)
        messages = obj.get("messages") or []
        if messages:
            self.ack_owner_messages(int(obj.get("latest_id")
                                        or messages[-1]["id"]))
        return messages

    # -- guard + autonomy (owner's switches; API can only stop) ------------

    def guard_status(self) -> Dict[str, Any]:
        """Touch-guard state: guard (off/guarding/paused...), pill_bounds,
        owner_compose_open, blocked_touches, packages, foreground."""
        return self._call("/guard")

    def guard_arm(self, packages: Optional[Sequence[str]] = None
                  ) -> Dict[str, Any]:
        """Arm the touch guard for a hands session (optionally only while
        the listed packages are foreground). While guarding, stray owner
        touches are eaten; the pill stays live as the owner's exit."""
        params = {"packages": ",".join(packages)} if packages else None
        return self._call("/guard/arm", params)

    def guard_disarm(self) -> Dict[str, Any]:
        """Disarm the guard at session end (only while guarding; a paused
        guard cannot be changed over the network at all)."""
        return self._call("/guard/disarm")

    def license_status(self) -> Dict[str, Any]:
        """Free/Pro edition and offline license status."""
        return self._call("/license")

    def autonomy_status(self) -> Dict[str, Any]:
        """Autonomy switch state: autonomy_on, mode, lease/remaining,
        allowlist. Turning autonomy ON is a physical toggle in the app;
        the network can never start it."""
        return self._call("/autonomy")

    def autonomy_stop(self) -> Dict[str, Any]:
        """Kill switch: stop autonomy over the network (always allowed).
        Also clears any stuck owner-compose box."""
        return self._call("/autonomy/stop")

    # -- batch --------------------------------------------------------------

    def batch(self, steps: Sequence[Mapping[str, Any]],
              check_owner_messages: bool = True) -> BatchResult:
        """Run a known multi-step flow in order, stopping safely.

        Each step is a dict like {"do": "tap", "x": 0.5, "y": 0.5},
        {"do": "click", "text": "Send"}, {"do": "type", "text": "..."},
        {"do": "swipe", "x1": .., "y1": .., "x2": .., "y2": .., "ms": 300},
        {"do": "launch", "target": "com.example.app"} (or a URL),
        {"do": "ui"}, {"do": "ping"},
        {"do": "signal", "kind": "done", "text": "..."},
        {"do": "sleep", "ms": 500}.
        A step may carry "optional": True to continue past its failure --
        except pill_zone / owner_compose_open / paused, which always stop
        the batch (owner interrupt outranks the plan), and are never
        retried. Before every step, pending owner messages are drained;
        if one arrives the batch stops cleanly before that step with
        stopped_stage="owner_message". Nothing here retries a step:
        after an ambiguous failure, re-frame (ui/screen) and re-plan,
        especially around Send/Post -- a blind retry can double-send.
        """
        result = BatchResult(ok=True)
        for index, step in enumerate(steps):
            if check_owner_messages:
                try:
                    messages = self.drain_owner_messages()
                except BridgeError:
                    messages = []  # old app without the endpoint: proceed
                if messages:
                    result.ok = False
                    result.stopped_stage = "owner_message"
                    result.owner_message = str(messages[-1].get("text", ""))
                    return result
            try:
                outcome = self._run_step(step)
            except BridgeError as exc:
                result.results.append(
                    {"step": index, "do": step.get("do"), "ok": False,
                     "stage": exc.stage, "error": str(exc)})
                if exc.stage in STOP_STAGES or not step.get("optional"):
                    result.ok = False
                    result.stopped_stage = exc.stage or "error"
                    result.error = str(exc)
                    return result
                continue
            result.results.append(
                {"step": index, "do": step.get("do"), "ok": True,
                 "result": outcome})
        return result

    def _run_step(self, step: Mapping[str, Any]) -> Any:
        do = step.get("do")
        if do == "ping":
            return self.ping()
        if do == "ui":
            return self.ui()
        if do == "tap":
            return self.tap(float(step["x"]), float(step["y"]),
                            ms=int(step.get("ms", 60)))
        if do == "swipe":
            return self.swipe(float(step["x1"]), float(step["y1"]),
                              float(step["x2"]), float(step["y2"]),
                              ms=int(step.get("ms", 300)))
        if do == "click":
            return self.click_text(str(step["text"]))
        if do == "type":
            return self.type_text(str(step["text"]),
                                  mode=str(step.get("mode", "replace")))
        if do == "launch":
            target = str(step["target"])
            if "://" in target:
                return self.launch(url=target)
            return self.launch(package=target)
        if do == "signal":
            return self.signal(str(step.get("kind", "done")),
                               str(step.get("text", "")))
        if do == "sleep":
            time.sleep(max(0, int(step.get("ms", 0))) / 1000.0)
            return {"ok": True, "slept_ms": int(step.get("ms", 0))}
        raise BridgeError(f"unknown batch step do={do!r}", stage="parse")
