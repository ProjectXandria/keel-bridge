"""KEEL Bridge multi-device coordinator (Python, stdlib only). Lane D, v1.1.

One agent, several phones. Each phone runs its own KEEL Bridge with its
own token, capability profile, autonomy lease and emergency stop; this
coordinator holds the device list, routes calls to a named device,
aggregates status, and fans an emergency stop out to every device.

It adds NO authority of its own. Every consent gate still lives on each
phone; the coordinator only chooses WHICH phone a call goes to and
carries that phone's own token/profile. A refusal from a phone surfaces
verbatim (stage preserved), tagged with the device it came from.

Registry file (JSON, default ~/.keel-bridge/devices.json, mode 0600):

    {
      "version": 1,
      "default_device": "pixel",
      "devices": [
        {"alias": "pixel",  "base_url": "http://192.168.1.20:8778",
         "token_env": "KEEL_TOKEN_PIXEL", "profile": "full",
         "device_id": "123e4567-..."},
        {"alias": "moto",   "base_url": "http://192.168.1.21:8778",
         "token_env": "KEEL_TOKEN_MOTO", "profile": "observe-only",
         "session": "agent-1"}
      ]
    }

Token handling: prefer "token_env" (name of an environment variable) so
secrets stay out of the registry file. A literal "token" is accepted for
local/dev use but is never printed, logged, or returned by list/status
APIs -- those redact it. The registry file is written atomically with
0600 permissions either way.

Routing: every call takes device=<alias | device_id | display name>;
omitted means the registry default (or the only device). Unknown or
ambiguous names raise NetworkError(stage="unknown_device" /
"ambiguous_device") listing the known aliases -- never a silent guess,
because driving the wrong phone is worse than not driving any.

Emergency stop: emergency_stop() with no device fans out to ALL devices
(stop is the safe direction; an omitted device must never mean "stop
only one"). One unreachable phone does not block the others; the result
reports per-device outcomes and ok=True only if every device confirmed.
Clearing is refused client-side without any network call: per contract,
clearing requires admin scope AND the in-app physical toggle, and the
API clear is refused by the phone (stage emergency_stop_physical_clear).
The coordinator does not even ask.

Discovery: phones advertise _keelbridge._tcp over mDNS/NSD with TXT
{id, name, api, mdl} (see DeviceIdentity.java). This module ships the
registry side plus merge_discovered() for candidates an mDNS browser
found; it deliberately does not browse mDNS itself (no stdlib mDNS, and
a discovered phone is NOT trusted: it has no token until the owner
pairs it, so it cannot be routed to). See INTEGRATION.md.

Example:
    from keel_network import KeelNetwork
    net = KeelNetwork.from_registry()          # ~/.keel-bridge/devices.json
    print(net.list_devices())                  # redacted, safe to log
    print(net.status_all())                    # one phone down != failure
    net.call("pixel", "/ui")
    net.tap("moto", 0.5, 0.5)
    net.emergency_stop()                       # ALL devices, fan-out
"""

from __future__ import annotations

import hashlib
import hmac
import json
import os
import secrets
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field
from typing import Any, Callable, Dict, List, Mapping, Optional, Sequence

__all__ = [
    "KeelNetwork",
    "DeviceEntry",
    "BridgeClient",
    "NetworkError",
    "DeviceRefusal",
    "DeviceUnreachable",
    "default_registry_path",
    "API_VERSION",
    "SERVICE_TYPE",
]

API_VERSION = 13
SERVICE_TYPE = "_keelbridge._tcp"
REGISTRY_VERSION = 1


def default_registry_path() -> str:
    env = os.environ.get("KEEL_REGISTRY", "").strip()
    if env:
        return env
    return os.path.join(os.path.expanduser("~"), ".keel-bridge", "devices.json")


# ------------------------------------------------------------------ errors

class NetworkError(Exception):
    """Coordinator-side failure (bad registry, unknown device, ...)."""

    def __init__(self, message: str, *, stage: Optional[str] = None) -> None:
        super().__init__(message)
        self.stage = stage


class DeviceRefusal(NetworkError):
    """A phone answered and refused. ``stage``/``payload`` are the phone's,
    verbatim; ``device`` is the alias it came from."""

    def __init__(self, message: str, *, device: str,
                 stage: Optional[str] = None,
                 http_status: Optional[int] = None,
                 payload: Optional[Mapping[str, Any]] = None) -> None:
        super().__init__(message, stage=stage)
        self.device = device
        self.http_status = http_status
        self.payload = dict(payload) if payload is not None else {}


class DeviceUnreachable(NetworkError):
    """No usable answer from a phone (asleep, bridge stopped, wrong URL,
    non-JSON). Ambiguous for action verbs: the gesture may have landed.
    Never blind-retry a tap/type/send after one."""

    def __init__(self, message: str, *, device: str) -> None:
        super().__init__(message, stage="transport")
        self.device = device


# ------------------------------------------------------------------ registry

@dataclass
class DeviceEntry:
    """One registered phone. ``token`` is resolved lazily from token_env
    when set, so listing/serializing an entry never needs the secret."""

    alias: str
    base_url: str
    token: str = ""
    token_env: str = ""
    profile: str = ""        # capability profile name (X-Keel-Profile)
    session: str = ""        # session id (X-Keel-Session)
    device_id: str = ""      # pinned at enrollment; mismatch = warning
    name: str = ""           # display name as last seen (GET /device)
    scope: str = ""          # informational: read|hands|admin
    source: str = "registry"  # registry | mdns (discovered, unpaired)

    def __post_init__(self) -> None:
        self.alias = str(self.alias).strip()
        self.base_url = str(self.base_url).rstrip("/")
        if not self.alias:
            raise NetworkError("device alias must not be empty", stage="parse")
        if not (self.base_url.startswith("http://")
                or self.base_url.startswith("https://")):
            raise NetworkError(
                f"device {self.alias!r}: base_url must be http(s)://..., "
                f"got {self.base_url!r}", stage="parse")

    def resolved_token(self) -> str:
        if self.token_env:
            return os.environ.get(self.token_env, "")
        return self.token

    @property
    def paired(self) -> bool:
        """A device can be routed to only once the owner paired a token.
        Discovered-but-unpaired devices are listable, never drivable."""
        return bool(self.resolved_token())

    def public_dict(self) -> Dict[str, Any]:
        """Redacted view: safe to log/show an agent. Never the token."""
        return {
            "alias": self.alias,
            "base_url": self.base_url,
            "device_id": self.device_id or None,
            "name": self.name or None,
            "profile": self.profile or None,
            "session": self.session or None,
            "scope": self.scope or None,
            "source": self.source,
            "paired": self.paired,
            "token": "<redacted>" if self.paired else None,
            "token_env": self.token_env or None,
        }

    def registry_dict(self) -> Dict[str, Any]:
        """On-disk form. token_env preferred; literal token only if that
        is how the entry was created (file is 0600 regardless)."""
        out: Dict[str, Any] = {"alias": self.alias, "base_url": self.base_url}
        if self.token_env:
            out["token_env"] = self.token_env
        elif self.token:
            out["token"] = self.token
        for key in ("profile", "session", "device_id", "name", "scope"):
            value = getattr(self, key)
            if value:
                out[key] = value
        return out

    @classmethod
    def from_dict(cls, obj: Mapping[str, Any]) -> "DeviceEntry":
        known = {"alias", "base_url", "token", "token_env", "profile",
                 "session", "device_id", "name", "scope", "source"}
        unknown = set(obj) - known
        if unknown:
            raise NetworkError(
                f"device entry {obj.get('alias')!r}: unknown keys "
                f"{sorted(unknown)} (typo in registry?)", stage="parse")
        return cls(
            alias=str(obj.get("alias", "")),
            base_url=str(obj.get("base_url", "")),
            token=str(obj.get("token", "") or ""),
            token_env=str(obj.get("token_env", "") or ""),
            profile=str(obj.get("profile", "") or ""),
            session=str(obj.get("session", "") or ""),
            device_id=str(obj.get("device_id", "") or ""),
            name=str(obj.get("name", "") or ""),
            scope=str(obj.get("scope", "") or ""),
            source=str(obj.get("source", "registry") or "registry"),
        )


# ------------------------------------------------------------------ transport

class BridgeClient:
    """Minimal signed HTTP client for ONE phone (mirrors the Python SDK's
    auth: X-Bridge-Token + HMAC X-Bridge-Ts/Nonce/Sig, plus the v1.1
    X-Keel-Session / X-Keel-Profile headers when configured).

    Kept inside the coordinator so keel_network.py is standalone; tests
    inject fake clients with the same call() signature instead.
    """

    def __init__(self, entry: DeviceEntry, timeout: float = 15.0) -> None:
        self.entry = entry
        self.timeout = timeout

    def _headers(self, method: str, path: str) -> Dict[str, str]:
        token = self.entry.resolved_token()
        headers = {"X-Bridge-Token": token}
        if self.entry.session:
            headers["X-Keel-Session"] = self.entry.session
        if self.entry.profile:
            headers["X-Keel-Profile"] = self.entry.profile
        if token:
            ts = str(int(time.time() * 1000))
            nonce = secrets.token_hex(12)
            bare = path.split("?", 1)[0]
            sig = hmac.new(token.encode(),
                           f"{ts}.{nonce}.{method}.{bare}".encode(),
                           hashlib.sha256).hexdigest()
            headers["X-Bridge-Ts"] = ts
            headers["X-Bridge-Nonce"] = nonce
            headers["X-Bridge-Sig"] = sig
        return headers

    def call(self, path: str, params: Optional[Mapping[str, Any]] = None,
             method: str = "GET",
             body: Optional[Mapping[str, Any]] = None) -> Dict[str, Any]:
        """One JSON call. Returns the parsed object on ok; raises
        DeviceRefusal (phone said no, stage preserved) or
        DeviceUnreachable (no usable answer)."""
        qs = ""
        if params:
            clean = {k: v for k, v in params.items() if v is not None}
            if clean:
                qs = "?" + urllib.parse.urlencode(clean)
        url = self.entry.base_url + path + qs
        data = None
        headers = self._headers(method, path)
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            headers["Content-Type"] = "application/json"
        req = urllib.request.Request(url, data=data, method=method,
                                     headers=headers)
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                status, payload = resp.status, resp.read()
        except urllib.error.HTTPError as exc:
            status, payload = exc.code, exc.read()
        except (urllib.error.URLError, TimeoutError, OSError) as exc:
            raise DeviceUnreachable(
                f"cannot reach device {self.entry.alias!r} at "
                f"{self.entry.base_url} ({exc}); phone asleep, bridge "
                "stopped, or wrong base_url?",
                device=self.entry.alias) from exc
        try:
            obj = json.loads(payload.decode("utf-8"))
        except (ValueError, UnicodeDecodeError) as exc:
            raise DeviceUnreachable(
                f"non-JSON response from device {self.entry.alias!r} "
                f"{path} (HTTP {status})",
                device=self.entry.alias) from exc
        if not isinstance(obj, dict):
            raise DeviceUnreachable(
                f"unexpected response shape from device "
                f"{self.entry.alias!r} {path} (HTTP {status})",
                device=self.entry.alias)
        if obj.get("ok") is False or status >= 400:
            message = obj.get("error") or obj.get("result") or (
                f"{path} failed on {self.entry.alias!r} (HTTP {status})")
            if obj.get("detail"):
                message = f"{message} -- {obj['detail']}"
            raise DeviceRefusal(str(message), device=self.entry.alias,
                                stage=obj.get("stage"),
                                http_status=status, payload=obj)
        return obj


ClientFactory = Callable[[DeviceEntry], Any]


# ------------------------------------------------------------------ coordinator

class KeelNetwork:
    """Routes calls across registered KEEL Bridge devices."""

    def __init__(self, devices: Sequence[DeviceEntry] = (),
                 default_device: Optional[str] = None,
                 client_factory: Optional[ClientFactory] = None,
                 timeout: float = 15.0) -> None:
        self._devices: Dict[str, DeviceEntry] = {}
        self._clients: Dict[str, Any] = {}
        self.timeout = timeout
        self._factory: ClientFactory = client_factory or (
            lambda entry: BridgeClient(entry, timeout=self.timeout))
        for entry in devices:
            self.add(entry, replace=False)
        self.default_device = default_device
        if default_device is not None and default_device not in self._devices:
            raise NetworkError(
                f"default_device {default_device!r} is not registered "
                f"(have: {self.aliases()})", stage="unknown_device")

    # -- registry -------------------------------------------------------

    @classmethod
    def from_registry(cls, path: Optional[str] = None, **kwargs) -> "KeelNetwork":
        path = path or default_registry_path()
        try:
            with open(path, "r", encoding="utf-8") as fh:
                obj = json.load(fh)
        except FileNotFoundError:
            raise NetworkError(
                f"no device registry at {path}; create one (see "
                "keel_network module docstring) or set KEEL_REGISTRY",
                stage="registry_missing") from None
        except (ValueError, OSError) as exc:
            raise NetworkError(f"cannot read registry {path}: {exc}",
                               stage="parse") from exc
        return cls.from_registry_obj(obj, **kwargs)

    @classmethod
    def from_registry_obj(cls, obj: Mapping[str, Any], **kwargs) -> "KeelNetwork":
        if not isinstance(obj, dict) or not isinstance(obj.get("devices"), list):
            raise NetworkError(
                "registry must be an object with a 'devices' list",
                stage="parse")
        devices = [DeviceEntry.from_dict(d) for d in obj["devices"]]
        return cls(devices, default_device=obj.get("default_device"),
                   **kwargs)

    def registry_obj(self) -> Dict[str, Any]:
        obj: Dict[str, Any] = {
            "version": REGISTRY_VERSION,
            "devices": [e.registry_dict() for e in self._devices.values()
                        if e.source == "registry"],
        }
        if self.default_device:
            obj["default_device"] = self.default_device
        return obj

    def save_registry(self, path: Optional[str] = None) -> str:
        """Atomic write, 0600 (the file may carry literal tokens)."""
        path = path or default_registry_path()
        directory = os.path.dirname(os.path.abspath(path))
        os.makedirs(directory, exist_ok=True)
        fd, tmp = tempfile.mkstemp(dir=directory, prefix=".devices-",
                                   suffix=".tmp")
        try:
            os.fchmod(fd, 0o600)
            with os.fdopen(fd, "w", encoding="utf-8") as fh:
                json.dump(self.registry_obj(), fh, indent=2)
                fh.write("\n")
            os.replace(tmp, path)
        except BaseException:
            try:
                os.unlink(tmp)
            except OSError:
                pass
            raise
        return path

    def aliases(self) -> List[str]:
        return sorted(self._devices)

    def add(self, entry: DeviceEntry, replace: bool = False) -> DeviceEntry:
        if entry.alias in self._devices and not replace:
            raise NetworkError(
                f"duplicate device alias {entry.alias!r}", stage="parse")
        if entry.device_id:
            for other in self._devices.values():
                if (other.alias != entry.alias
                        and other.device_id == entry.device_id):
                    raise NetworkError(
                        f"device_id {entry.device_id} already registered "
                        f"as {other.alias!r}; one phone, one alias",
                        stage="parse")
        self._devices[entry.alias] = entry
        self._clients.pop(entry.alias, None)
        return entry

    def remove(self, alias: str) -> DeviceEntry:
        entry = self._devices.pop(alias, None)
        if entry is None:
            raise NetworkError(f"unknown device {alias!r} "
                               f"(have: {self.aliases()})",
                               stage="unknown_device")
        self._clients.pop(alias, None)
        if self.default_device == alias:
            self.default_device = None
        return entry

    def set_default(self, alias: Optional[str]) -> None:
        if alias is not None and alias not in self._devices:
            raise NetworkError(f"unknown device {alias!r} "
                               f"(have: {self.aliases()})",
                               stage="unknown_device")
        self.default_device = alias

    # -- resolution -------------------------------------------------------

    def resolve(self, device: Optional[str] = None) -> DeviceEntry:
        """alias | device_id | display name -> entry. Omitted -> default,
        else the only device, else an error (never guess a phone)."""
        if device is None or device == "":
            if self.default_device:
                return self._devices[self.default_device]
            if len(self._devices) == 1:
                return next(iter(self._devices.values()))
            raise NetworkError(
                "no device given and no default set "
                f"(have: {self.aliases()}); pass device=<alias>",
                stage="unknown_device")
        if device in self._devices:
            return self._devices[device]
        by_id = [e for e in self._devices.values()
                 if e.device_id and e.device_id == device]
        if len(by_id) == 1:
            return by_id[0]
        by_name = [e for e in self._devices.values()
                   if e.name and e.name.lower() == str(device).lower()]
        if len(by_name) == 1:
            return by_name[0]
        if len(by_name) > 1:
            raise NetworkError(
                f"device name {device!r} is ambiguous "
                f"({[e.alias for e in by_name]}); use an alias",
                stage="ambiguous_device")
        raise NetworkError(
            f"unknown device {device!r} (have: {self.aliases()})",
            stage="unknown_device")

    def client(self, device: Optional[str] = None):
        entry = self.resolve(device)
        if not entry.paired:
            raise NetworkError(
                f"device {entry.alias!r} is discovered but not paired "
                "(no token); the owner must pair it before it can be "
                "driven", stage="unpaired_device")
        cached = self._clients.get(entry.alias)
        if cached is None:
            cached = self._factory(entry)
            self._clients[entry.alias] = cached
        return cached

    # -- routing ------------------------------------------------------------

    def call(self, device: Optional[str], path: str,
             params: Optional[Mapping[str, Any]] = None,
             method: str = "GET",
             body: Optional[Mapping[str, Any]] = None) -> Dict[str, Any]:
        """Route one endpoint call to one device. The result is tagged
        with _device=<alias> so aggregated logs keep provenance; the
        phone's own fields are otherwise untouched."""
        entry = self.resolve(device)
        result = self.client(entry.alias).call(path, params=params,
                                               method=method, body=body)
        if isinstance(result, dict):
            result = dict(result)
            result.setdefault("_device", entry.alias)
        return result

    # Convenience verbs (core surface; anything else goes through call()).
    def ping(self, device: Optional[str] = None) -> Dict[str, Any]:
        return self.call(device, "/ping")

    def ui(self, device: Optional[str] = None) -> Dict[str, Any]:
        return self.call(device, "/ui")

    def device_info(self, device: Optional[str] = None) -> Dict[str, Any]:
        """GET /device identity. Also refreshes the entry's pinned
        device_id/name and flags an identity mismatch (same address,
        different phone than enrolled -- impostor or reinstall)."""
        entry = self.resolve(device)
        info = self.call(entry.alias, "/device")
        seen_id = str(info.get("device_id") or "")
        if seen_id:
            if entry.device_id and entry.device_id != seen_id:
                info = dict(info)
                info["identity_mismatch"] = {
                    "pinned_device_id": entry.device_id,
                    "seen_device_id": seen_id,
                    "hint": "address now answers as a different device "
                            "than enrolled; re-pair deliberately, do "
                            "not just update the pin",
                }
            elif not entry.device_id:
                entry.device_id = seen_id
        if info.get("name"):
            entry.name = str(info["name"])
        return info

    def tap(self, device: Optional[str], nx: float, ny: float,
            ms: int = 60) -> Dict[str, Any]:
        return self.call(device, "/tap", {"nx": nx, "ny": ny, "ms": ms})

    def click_text(self, device: Optional[str], text: str) -> Dict[str, Any]:
        return self.call(device, "/click", {"text": text})

    def type_text(self, device: Optional[str], text: str,
                  mode: str = "replace") -> Dict[str, Any]:
        return self.call(device, "/type", {"text": text, "mode": mode})

    def launch(self, device: Optional[str],
               package: Optional[str] = None,
               url: Optional[str] = None) -> Dict[str, Any]:
        if not package and not url:
            raise ValueError("launch needs package= or url=")
        return self.call(device, "/launch",
                         {"package": package, "url": url})

    def signal(self, device: Optional[str], title: str, text: str = "",
               vibrate: bool = True) -> Dict[str, Any]:
        return self.call(device, "/notify",
                         {"title": title, "text": text,
                          "vibrate": "1" if vibrate else "0"})

    # -- listing / status -----------------------------------------------------

    def list_devices(self) -> Dict[str, Any]:
        """Registry view, redacted. No network: reachable is status_all's
        job. Safe to show an agent or write to a log."""
        return {
            "ok": True,
            "default_device": self.default_device,
            "count": len(self._devices),
            "devices": [self._devices[a].public_dict()
                        for a in self.aliases()],
        }

    def _status_one(self, entry: DeviceEntry) -> Dict[str, Any]:
        base = entry.public_dict()
        if not entry.paired:
            base.update(reachable=False, stage="unpaired_device",
                        error="discovered but not paired (no token)")
            return base
        try:
            info = self.device_info(entry.alias)
            ping = self.ping(entry.alias)
        except DeviceUnreachable as exc:
            base.update(reachable=False, stage="transport", error=str(exc))
            return base
        except DeviceRefusal as exc:
            base.update(reachable=True, ok=False, stage=exc.stage,
                        error=str(exc))
            return base
        base.update(
            reachable=True,
            ok=True,
            device_id=info.get("device_id") or entry.device_id or None,
            name=info.get("name") or entry.name or None,
            model=info.get("model"),
            api_version=info.get("api_version"),
            emergency_stop=bool(info.get("emergency_stop")),
            lease_state=info.get("lease_state"),
            version=ping.get("version"),
            guard=ping.get("guard"),
            autonomy=ping.get("autonomy"),
            owner_messages_pending=ping.get("owner_messages_pending"),
            owner_compose_open=ping.get("owner_compose_open"),
        )
        if info.get("identity_mismatch"):
            base["identity_mismatch"] = info["identity_mismatch"]
        if (isinstance(info.get("api_version"), int)
                and info["api_version"] != API_VERSION):
            base["api_version_warning"] = (
                f"device speaks api_version {info['api_version']}, "
                f"coordinator expects {API_VERSION}; v1.1 endpoints "
                "may 404 on this phone")
        return base

    def status_all(self) -> Dict[str, Any]:
        """Aggregate status across every device, in parallel. One phone
        down is a per-device entry, never a whole-call failure."""
        entries = [self._devices[a] for a in self.aliases()]
        if entries:
            with ThreadPoolExecutor(max_workers=min(8, len(entries))) as pool:
                results = list(pool.map(self._status_one, entries))
        else:
            results = []
        reachable = [r for r in results if r.get("reachable")]
        return {
            "ok": True,
            "default_device": self.default_device,
            "count": len(results),
            "reachable": len(reachable),
            "unreachable": len(results) - len(reachable),
            "any_emergency_stop": any(r.get("emergency_stop")
                                      for r in reachable),
            "devices": results,
        }

    def device_status(self, device: Optional[str] = None) -> Dict[str, Any]:
        """Status for one device (default when omitted)."""
        entry = self.resolve(device)
        return {"ok": True, "device": self._status_one(entry)}

    # -- emergency stop ---------------------------------------------------------

    def emergency_stop(self, device: Optional[str] = None,
                       on: bool = True) -> Dict[str, Any]:
        """Engage the emergency stop on one device, or ALL when device is
        omitted / "*". Fan-out attempts every device even if some fail;
        ok=True only when every targeted device confirmed the stop.

        on=False is refused locally with no network call: clearing needs
        the owner's physical in-app toggle (contract). There is no API
        path around that, here or on the phone."""
        if not on:
            raise NetworkError(
                "emergency stop cannot be cleared over the API; the "
                "owner clears it with the in-app physical toggle",
                stage="emergency_stop_physical_clear")
        if device is None or device == "*":
            targets = [self._devices[a] for a in self.aliases()]
        else:
            targets = [self.resolve(device)]

        def stop_one(entry: DeviceEntry) -> Dict[str, Any]:
            if not entry.paired:
                return {"alias": entry.alias, "ok": False,
                        "stage": "unpaired_device",
                        "error": "discovered but not paired (no token)"}
            try:
                result = self.client(entry.alias).call(
                    "/emergency-stop", method="POST", body={"on": True})
                return {"alias": entry.alias, "ok": True,
                        "emergency_stop": bool(
                            result.get("emergency_stop", True))}
            except DeviceUnreachable as exc:
                return {"alias": entry.alias, "ok": False,
                        "stage": "transport", "error": str(exc)}
            except DeviceRefusal as exc:
                return {"alias": entry.alias, "ok": False,
                        "stage": exc.stage, "error": str(exc)}

        if targets:
            with ThreadPoolExecutor(max_workers=min(8, len(targets))) as pool:
                results = list(pool.map(stop_one, targets))
        else:
            results = []
        stopped = [r["alias"] for r in results if r["ok"]]
        failed = [r["alias"] for r in results if not r["ok"]]
        return {
            "ok": bool(results) and not failed,
            "emergency_stop": True,
            "targeted": [e.alias for e in targets],
            "stopped": stopped,
            "failed": failed,
            "results": results,
        }

    # -- enrollment / discovery ---------------------------------------------------

    def enroll(self, alias: str, base_url: str, token: str = "",
               token_env: str = "", profile: str = "",
               session: str = "") -> Dict[str, Any]:
        """Pair a phone: fetch GET /device with the owner-supplied token,
        pin its device_id/name into a new registry entry. The token comes
        from the owner copying it out of the app -- discovery alone can
        never enroll (see merge_discovered)."""
        entry = DeviceEntry(alias=alias, base_url=base_url, token=token,
                            token_env=token_env, profile=profile,
                            session=session)
        if not entry.paired:
            raise NetworkError(
                "enroll needs a token (token= or token_env=) copied "
                "from the app by the owner", stage="unpaired_device")
        self.add(entry, replace=True)
        try:
            info = self.device_info(alias)
        except BaseException:
            self.remove(alias)
            raise
        return {"ok": True, "device": entry.public_dict(),
                "identity": {k: info.get(k) for k in
                             ("device_id", "name", "model", "api_version")}}

    def discover(self) -> Dict[str, Any]:
        """Discovery stub: the registry is the source of truth today.

        Phones advertise _keelbridge._tcp (TXT id/name/api/mdl). A real
        mDNS browse needs a non-stdlib dependency (e.g. zeroconf) or an
        OS tool (dns-sd / avahi-browse); feed its results to
        merge_discovered() as [{device_id, name, base_url}, ...]. Until
        then this returns registered devices plus that note, so callers
        can code against the shape now."""
        return {
            "ok": True,
            "service_type": SERVICE_TYPE,
            "source": "registry",
            "devices": self.list_devices()["devices"],
            "note": "mDNS browse not bundled (stdlib has none); phones "
                    "advertise _keelbridge._tcp TXT {id,name,api,mdl}. "
                    "Pass browse results to merge_discovered(); "
                    "discovered devices stay unpaired until the owner "
                    "supplies a token via enroll().",
        }

    def merge_discovered(self, candidates: Sequence[Mapping[str, Any]]
                         ) -> Dict[str, Any]:
        """Fold mDNS candidates into the device list WITHOUT trusting
        them: known device_ids just refresh name/base_url hints (never
        token/profile/session -- a LAN advertiser must not be able to
        re-point a paired alias at itself... base_url refresh is also
        skipped for paired devices for exactly that reason; it is
        reported as a hint instead). Unknown ids are added as
        source="mdns", unpaired, unroutable until enroll()."""
        added, refreshed, hints = [], [], []
        for cand in candidates:
            device_id = str(cand.get("device_id") or cand.get("id") or "")
            base_url = str(cand.get("base_url") or "")
            name = str(cand.get("name") or "")
            if not device_id or not base_url:
                continue
            known = next((e for e in self._devices.values()
                          if e.device_id == device_id), None)
            if known is not None:
                if known.paired and known.base_url != base_url:
                    hints.append({"alias": known.alias,
                                  "registered_base_url": known.base_url,
                                  "discovered_base_url": base_url,
                                  "hint": "paired device seen at a new "
                                          "address; not auto-updated "
                                          "(spoofing guard) -- owner "
                                          "confirms before re-pointing"})
                else:
                    known.base_url = base_url
                    self._clients.pop(known.alias, None)
                if name and not known.name:
                    known.name = name
                refreshed.append(known.alias)
                continue
            alias = self._fresh_alias(name or device_id[:8])
            entry = DeviceEntry(alias=alias, base_url=base_url,
                                device_id=device_id, name=name,
                                source="mdns")
            self._devices[alias] = entry
            added.append(alias)
        return {"ok": True, "added_unpaired": added,
                "refreshed": refreshed, "hints": hints,
                "devices": self.list_devices()["devices"]}

    def _fresh_alias(self, seed: str) -> str:
        base = "".join(ch if ch.isalnum() or ch in "-_" else "-"
                       for ch in seed.strip().lower()).strip("-") or "device"
        alias, n = base, 2
        while alias in self._devices:
            alias = f"{base}-{n}"
            n += 1
        return alias
