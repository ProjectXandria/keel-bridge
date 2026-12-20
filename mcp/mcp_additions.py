"""MCP multi-device additions for keel_bridge_mcp.py. Lane D, v1.1.

Designed to merge into mcp/keel_bridge_mcp.py with minimal surgery.
This file is importable and testable standalone (fake network in tests);
the merge steps are in MCP-ADDITIONS.md beside it. In short:

  1. Copy this file's contents into keel_bridge_mcp.py (or import it --
     but the MCP server is deliberately single-file/stdlib, so copy).
     It needs keel_network.py's KeelNetwork available; in the public
     tree that means vendoring the coordinator beside the MCP server
     or inlining the small client. INTEGRATION.md flags the choice.
  2. TOOLS = add_device_arg(TOOLS) + NEW_TOOLS
  3. call_tool(): route through McpNetworkAdapter when a registry is
     configured (KEEL_REGISTRY env), else today's single-device path.
     New tool names dispatch to handle_new_tool().
  4. Selftest: 11 tools -> 14; add the checks sketched in
     MCP-ADDITIONS.md.

Back-compat contract: with no registry configured, behavior is EXACTLY
today's (BRIDGE_URL/BRIDGE_TOKEN, one phone). The `device` argument is
optional on every existing tool; omitting it means the registry default
(or the single legacy phone). Passing `device` with no registry is a
clear error, never silently ignored -- silently driving the wrong (only)
phone when the model asked for another is the failure this prevents.

New tools (names per CONTRACTS.md; note existing tools carry a bridge_
prefix -- renaming these to bridge_list_devices etc. is a one-line
change here if the coordinator prefers consistency over contract text):
  list_devices    registry view, redacted, no network
  device_status   one device (arg) or aggregate across all (no arg)
  emergency_stop  engage on one device (arg) or ALL (no arg).
                  on=false is refused: clearing is the owner's
                  physical in-app toggle, no API path exists.
"""

from __future__ import annotations

import copy
import json
import os
from typing import Any, Callable, Dict, List, Mapping, Optional

# In the merged server these come from the vendored coordinator.
try:  # lane layout: ../python on sys.path in tests
    from keel_network import (  # type: ignore
        DeviceRefusal, DeviceUnreachable, KeelNetwork, NetworkError)
except ImportError:  # pragma: no cover - merged tree provides these
    KeelNetwork = None  # type: ignore

    class NetworkError(Exception):  # type: ignore
        def __init__(self, message, stage=None):
            super().__init__(message)
            self.stage = stage

    class DeviceRefusal(NetworkError):  # type: ignore
        pass

    class DeviceUnreachable(NetworkError):  # type: ignore
        pass


DEVICE_ARG: Dict[str, Any] = {
    "type": "string",
    "description": (
        "Which registered phone to use: alias, device_id, or display "
        "name (see list_devices). Omit for the default device. "
        "Multi-device only; with a single phone configured, omit it."),
}

NEW_TOOL_NAMES = ["list_devices", "device_status", "emergency_stop"]

NEW_TOOLS: List[Dict[str, Any]] = [
    {
        "name": "list_devices",
        "description": (
            "List every registered KEEL Bridge phone: alias, address, "
            "device_id, display name, capability profile, paired or "
            "merely discovered, and which one is the default. Tokens "
            "are never shown. No network call -- use device_status for "
            "live reachability. Call this first in a multi-device "
            "session so later calls can name their device."),
        "inputSchema": {"type": "object", "properties": {},
                        "additionalProperties": False},
    },
    {
        "name": "device_status",
        "description": (
            "Live status of one phone (device argument) or aggregated "
            "across all registered phones (no argument): reachable, "
            "model, api_version, emergency_stop, autonomy lease state, "
            "guard, pending owner messages. One phone being down is "
            "reported per-device, not as a whole-call failure. "
            "Read-only."),
        "inputSchema": {"type": "object",
                        "properties": {"device": DEVICE_ARG},
                        "additionalProperties": False},
    },
    {
        "name": "emergency_stop",
        "description": (
            "Engage the emergency stop: on one phone (device argument) "
            "or on ALL registered phones (no argument -- the safe "
            "default when something is wrong and you are not sure "
            "which phone). While stopped, that phone refuses all "
            "hands/autonomy/workflow/file-write calls (stage "
            "emergency_stop); reads still work. The result reports "
            "per-device confirmation; ok=true only if every targeted "
            "phone confirmed. There is NO way to clear it from here: "
            "clearing is the owner's physical in-app toggle, by "
            "design. Do not ask the owner to clear it unless the "
            "situation that caused the stop is resolved."),
        "inputSchema": {"type": "object",
                        "properties": {
                            "device": DEVICE_ARG,
                            "on": {"type": "boolean", "default": True,
                                   "description":
                                       "Only true is accepted; false "
                                       "(clear) is refused -- physical "
                                       "toggle only."},
                        },
                        "additionalProperties": False},
    },
]


def add_device_arg(tools: List[Dict[str, Any]]) -> List[Dict[str, Any]]:
    """Return copies of existing tool definitions with the optional
    `device` argument added to each inputSchema. Originals untouched
    (the selftest compares names/order; schemas stay valid JSON Schema).
    """
    out = []
    for tool in tools:
        tool = copy.deepcopy(tool)
        schema = tool.setdefault("inputSchema",
                                 {"type": "object", "properties": {}})
        schema.setdefault("properties", {})["device"] = dict(DEVICE_ARG)
        tool["description"] = (
            tool.get("description", "")
            + " Multi-device: pass device=<alias> to target a specific "
              "registered phone (see list_devices); omit for default.")
        out.append(tool)
    return out


def _json_content(data: Any) -> List[Dict[str, Any]]:
    return [{"type": "text",
             "text": json.dumps(data, indent=2, ensure_ascii=False)}]


class McpNetworkAdapter:
    """bridge_call-compatible routing over a KeelNetwork.

    The existing server calls bridge_call(path, params, method, raw).
    Merged call_tool() instead calls adapter.bridge_call(..., device=
    args.get("device")). Refusals keep the existing MCP convention:
    bridge-level refusals (ok:false + stage) are returned as DATA for
    the model to obey, transport failures raise (the server's
    BridgeError) with the device named. Pass raise_error=BridgeError
    from the host module so its except clause catches them.
    """

    def __init__(self, network, raise_error: Callable[..., Exception]
                 = NetworkError) -> None:
        self.network = network
        self._raise = raise_error

    def bridge_call(self, path, params=None, method="GET", raw=False,
                    device=None, body=None):
        if raw:
            # Screen frames: coordinator returns JSON only. The merged
            # server should fetch raw bytes via its existing per-device
            # HTTP path; flagged in MCP-ADDITIONS.md as merge work.
            raise self._raise(
                "raw (screen) calls are not routed by the coordinator "
                "adapter yet; merge must wire per-device raw fetch")
        try:
            return self.network.call(device, path, params=params,
                                     method=method, body=body)
        except DeviceRefusal as exc:
            # Structured refusal: hand it to the model, tagged by device.
            payload = dict(getattr(exc, "payload", {}) or {})
            payload.setdefault("ok", False)
            payload.setdefault("stage", getattr(exc, "stage", None))
            payload.setdefault("error", str(exc))
            payload["_device"] = getattr(exc, "device", device)
            return payload
        except DeviceUnreachable as exc:
            raise self._raise(str(exc)) from exc
        except NetworkError as exc:
            # unknown/ambiguous/unpaired device: model-fixable, say how.
            raise self._raise(str(exc)) from exc


def handle_new_tool(name: str, args: Mapping[str, Any], network,
                    raise_error: Callable[..., Exception] = NetworkError
                    ) -> List[Dict[str, Any]]:
    """Dispatch list_devices / device_status / emergency_stop.
    Returns MCP content list; raises raise_error for tool errors
    (matching call_tool's BridgeError convention in the host server)."""
    args = args or {}
    if network is None:
        raise raise_error(
            "multi-device tools need a device registry: set "
            "KEEL_REGISTRY to a devices.json (see keel_network.py) -- "
            "single-phone BRIDGE_URL mode has no device list")
    try:
        if name == "list_devices":
            return _json_content(network.list_devices())
        if name == "device_status":
            device = args.get("device")
            if device:
                return _json_content(network.device_status(device))
            return _json_content(network.status_all())
        if name == "emergency_stop":
            if args.get("on", True) is False:
                # Refused here AND in the coordinator AND on the phone.
                # Three layers, same answer: physical toggle only.
                return _json_content({
                    "ok": False,
                    "stage": "emergency_stop_physical_clear",
                    "error": "emergency stop cannot be cleared over "
                             "the API; the owner clears it with the "
                             "in-app physical toggle",
                })
            return _json_content(
                network.emergency_stop(args.get("device") or None))
    except NetworkError as exc:
        raise raise_error(str(exc)) from exc
    raise raise_error(f"unknown multi-device tool: {name}")


def network_from_env(registry_path: Optional[str] = None):
    """Build the coordinator from KEEL_REGISTRY, or None for legacy
    single-phone mode. A set-but-broken registry is a loud startup
    error (raise), never a silent fallback to one phone."""
    path = registry_path or os.environ.get("KEEL_REGISTRY", "").strip()
    if not path:
        return None
    if KeelNetwork is None:
        raise NetworkError(
            "KEEL_REGISTRY is set but keel_network is not importable; "
            "vendor the coordinator beside the MCP server")
    return KeelNetwork.from_registry(path)


def guard_device_arg(args: Mapping[str, Any], network,
                     raise_error: Callable[..., Exception] = NetworkError
                     ) -> Optional[str]:
    """Validate an existing tool's `device` argument. Returns the device
    to route to (None = default/legacy). Passing device= in legacy
    single-phone mode errors clearly instead of being ignored."""
    device = (args or {}).get("device")
    if device and network is None:
        raise raise_error(
            f"device={device!r} given but no device registry is "
            "configured (KEEL_REGISTRY unset); this server is in "
            "single-phone mode -- omit device or configure the registry")
    return device or None
