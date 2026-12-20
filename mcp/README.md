# KEEL Bridge MCP server

Drive a KEEL Bridge phone from any MCP client — Claude Code, Claude
Desktop, Cursor, or anything else that speaks Model Context Protocol
over stdio. The server is a thin, model-agnostic client for the HTTP
protocol in [`../PROTOCOL.md`](../PROTOCOL.md); every consent gate
lives on the phone and cannot be bypassed from here.

**Zero dependencies.** `keel_bridge_mcp.py` is Python standard
library only (JSON-RPC 2.0 / MCP framing implemented directly,
`urllib` for HTTP). It runs on a stock `python3` ≥ 3.8 — no `pip
install`, no SDK.

## Quick start

1. On the phone: install/open KEEL Bridge, start the bridge, enable
   hands (Accessibility) and, if you want screenshots, screen share.
   Copy a token from the app — the **hands** token for driving, the
   **read** token for observe-only.
2. Make the phone reachable from this machine: same LAN, VPN, or a
   tunnel/port-forward. The bridge listens on port **8778** (plain
   HTTP — trusted network or tunnel only, never the public internet).
3. Point your MCP client at the server (examples in
   [`examples/`](examples/)):

```json
{
  "mcpServers": {
    "keel-bridge": {
      "command": "python3",
      "args": ["/absolute/path/to/keel-bridge-public/mcp/keel_bridge_mcp.py"],
      "env": {
        "BRIDGE_URL": "http://PHONE_IP:8778",
        "BRIDGE_TOKEN": "<your-bridge-token>"
      }
    }
  }
}
```

4. Ask the model to call `bridge_ping`. If it answers with the phone
   model and version, you are paired.

## Configuration (environment only)

| Variable | Default | Meaning |
|----------|---------|---------|
| `BRIDGE_URL` | `http://127.0.0.1:8778` | Bridge base URL. The default suits a USB/tunnel forward to localhost. |
| `BRIDGE_TOKEN` | *(unset)* | Token copied from the app. Sent as `X-Bridge-Token`; never logged. Unset = the phone refuses calls (except in synthetic mock mode). |
| `BRIDGE_SIGN` | `0` | `1` adds HMAC-SHA256 signing headers (`X-Bridge-Ts/Nonce/Sig`), for phones where the owner required signing. |
| `BRIDGE_MOCK` | `0` | `1` = mock mode (below). |
| `BRIDGE_TIMEOUT` | `30` | Per-request HTTP timeout, seconds. |

Secrets come from the environment only. Never hardcode a token in
the server or commit one in a config file you share.

## Try it without a phone (mock mode)

```sh
# Synthetic responses, no network at all:
BRIDGE_MOCK=1 python3 keel_bridge_mcp.py

# Or run the built-in mock bridge over HTTP and point at it:
python3 keel_bridge_mcp.py --mock-http          # 127.0.0.1:8765
BRIDGE_MOCK=1 BRIDGE_URL=http://127.0.0.1:8765 python3 keel_bridge_mcp.py
```

Mock semantics: with `BRIDGE_MOCK=1` and `BRIDGE_URL` set, calls go
to that URL (your mock). With `BRIDGE_MOCK=1` and no `BRIDGE_URL`,
the server answers synthetically in-process (the nominal mock
address is `http://127.0.0.1:8765`). Either way no real phone is
driven, and mock answers are tagged `"mock": true` where JSON.

Offline protocol check (no phone, no network):

```sh
python3 keel_bridge_mcp.py --selftest
```

## Tools

| Tool | What it does | Scope needed |
|------|--------------|--------------|
| `bridge_ping` | Version, hands/screen/guard/autonomy state, telemetry. Call first. | read |
| `bridge_ui` | Accessibility UI tree with normalized bounds. Prefer over screenshots. | read |
| `bridge_screen` | JPEG screenshot (image content). Screen share, else accessibility fallback. `quality`, `crop`. | read |
| `bridge_tap` | Tap normalized `nx,ny` (`ms` dwell). | hands |
| `bridge_swipe` | Straight swipe `nx1,ny1 → nx2,ny2` (`ms`). | hands |
| `bridge_type` | Type into the focused field; `mode` replace/insert/append. | hands |
| `bridge_click_text` | Click first node containing text. Preferred over coordinates. | hands |
| `bridge_launch` | Launch `package` and/or open `url`. | hands |
| `bridge_signal` | Notify + buzz the owner (working/done/blocked). | hands |
| `bridge_owner_messages` | Poll owner-typed messages (`since`); optional `ack` after acting. Interrupts — check between actions. | read (ack: hands) |
| `bridge_guard_status` | Guard + autonomy/elevated state, pill bounds, allowlist. | read |

Coordinates are normalized `0..1`, origin top-left, everywhere.

Free core covers manual eyes/basic hands/guard/owner interrupt. Pro
($30 one-time) covers autonomy/elevated/events/macros/advanced
multitouch/file-sync; refusals carry stage `pro_required`.

Resources: `bridge://protocol` (condensed spec) and
`bridge://safety` (the consent invariants). Read the safety one
before driving; tool descriptions also embed the relevant rule.

## Safety, briefly

This server cannot start autonomy or elevated mode (owner's finger
only, inside a lease), cannot tap the owner's pause pill (refused
on-phone, stage `pill_zone`), and cannot act while the owner has
paused (`paused`) or is typing to the agent
(`owner_compose_open`). When a tool result carries one of those
stages: stop, wait, re-frame — never retry the same action in a
loop. Signal the owner when you take the screen, hand it back, or
get blocked. Full invariants: [`../PROTOCOL.md`](../PROTOCOL.md) §10.

## Client config examples

- [`examples/claude-code.json`](examples/claude-code.json) — merge
  into `.mcp.json`.
- [`examples/claude-desktop.json`](examples/claude-desktop.json) —
  merge into `claude_desktop_config.json`, restart the app.
- [`examples/cursor.json`](examples/cursor.json) — `.cursor/mcp.json`.
- [`examples/generic.json`](examples/generic.json) — any stdio MCP
  client, plus the mock-mode env variant.

Replace `/absolute/path/to/...`, `PHONE_IP`, and the token
placeholder in whichever you use.
