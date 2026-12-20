# KEEL Bridge

**Give your AI agent eyes, hands, and ears on your own Android phone —
with a pause button it physically cannot tap.**

KEEL Bridge is an Android app plus a small HTTP API. Your agent runs
wherever you want (laptop, home server, cloud sandbox) and reaches your
phone over [Tailscale](https://tailscale.com) or LAN. No root, no USB
cable, no cloud phone, no hosted relay. Your phone stays your phone:
real apps, real accounts, real notifications.

> **Status: public beta staged, not yet published.** v1.0.0-beta.2
> (package `app.keelbridge`, port 8778) is built and staged for release.
> There is no live listing yet. The free core is free; Pro is $30
> one-time, unlocked by an offline license key in the same app. A monthly
> subscription may be offered later, and one-time keys will remain
> perpetual if it is.

## Why this exists

Plenty of tools can tap a phone. Almost none are built around the owner
being able to say no. KEEL Bridge is:

- **Touch-guard pill** — while the agent drives, a shield eats stray
  touches; the floating pill is the one hole. Tap Pause, you have your
  phone back. The agent's hands *cannot* tap the pill: any gesture
  crossing it is refused on-phone before dispatch.
- **Owner interrupt** — push-to-talk voice and a text button ride on the
  pill. Message the agent mid-task and a running client-side batch stops
  before its next step.
- **Autonomy lease (Pro)** — extended autonomous operation is off by
  default, turned on only by your physical toggle in the app (the API can
  stop it, never start it), and auto-expires. Monitor < reply < execute
  modes, per-app allowlist picked on the phone.
- **Elevated categories + hard-nevers** — account changes, public posts,
  purchases, deletes, and permission dialogs sit behind a second physical
  switch (Pro); completing a purchase always needs your per-purchase
  approval, in every tier.

## Free and Pro

| Capability | Free | Pro ($30 one-time) |
|---|---|---|
| Pairing | Yes | Yes |
| Ping, UI tree, screen frames, screen stream | Yes | Yes |
| Basic hands: tap, swipe, type, click, launch, long-press, drag, stroke, system key | Yes | Yes |
| Guard pill and owner interrupt | Yes | Yes |
| Notifications read | Yes | Yes |
| File read, list, search | Yes | Yes |
| SDKs, MCP server, mock, schemas, prompts | Yes | Yes |
| SDK batch helper (client-side only) | Yes | Yes |
| Stop verbs (pause, autonomy-stop, elevated-stop) | Always free | Always free |
| Autonomy lease and event-loop hooks (`/events`, watch-region, `auto=1`) | — | Yes |
| Elevated categories | — | Yes |
| Macros, including app-controlled macro replay | — | Yes |
| Advanced multitouch: multi, pinch, rotate, twin | — | Yes |
| File sync, write, move, copy, zip, trash, delete | — | Yes |
| App install and update management | — | Yes |

There are no server batch endpoints. The SDK batch helper runs on the
client and sends ordinary requests over one keep-alive connection
(~0.5–0.7 s/step measured). App-controlled macro replay is Pro.

Safety is not a paid tier: the pill, owner interrupt, and stop verbs work
in Free, and Pro never weakens a safety gate.

## Features in brief

- **Eyes:** accessibility UI tree (labeled nodes, normalized bounds),
  screen-share frames/stream, accessibility screenshots, notification
  inbox, telemetry, clipboard, sensors, OCR-friendly crops.
- **Hands:** basic gestures free; advanced multitouch and macros in Pro.
- **Ears:** owner voice notes and text messages from the pill cluster.
- **Files:** read/list/search free within storage you grant; write-side
  verbs in Pro. Directory deletion is refused.
- **Agent surfaces:** Python SDK, JavaScript SDK, MCP server, OpenAI-style
  tool schemas, reference system prompt, and a mock bridge for
  phone-free development.
- **Look:** amber-on-obsidian instrument panel with the pin mascot as logo
  mark, status core, state chips, and plain-English consequence lines
  under every dangerous toggle.

## 5-minute quickstart (mock first — no phone needed)

You need Python 3. Clone the repo, then:

```bash
# 1. Start the mock bridge (simulates the phone API on localhost)
python3 mock/mock_bridge.py --port 8765
```

In a second terminal:

```bash
# 2. Python SDK against the mock
python3 - <<'EOF'
from python.keel_bridge import KeelBridge

bridge = KeelBridge("http://127.0.0.1:8765", token="mock-token")
print(bridge.ping())          # version, hands/screen/autonomy state
print(bridge.ui())            # accessibility UI tree (mock data)
bridge.tap(0.5, 0.5)          # normalized 0..1 coordinates
EOF
```

```js
// 3. …or the JavaScript SDK
import { KeelBridge } from "./js/keel-bridge.mjs";

const bridge = new KeelBridge("http://127.0.0.1:8765", "mock-token");
console.log(await bridge.ping());
```

```bash
# 4. …or point your agent framework at the tool schemas
cat schemas/openai-tools.json
# 5. …or run the MCP server and connect your MCP client
BRIDGE_URL=http://127.0.0.1:8765 BRIDGE_TOKEN=mock-token python3 mcp/keel_bridge_mcp.py
```

The mock example uses port 8765 on localhost. That is only the mock; the
real public-beta app listens on port 8778.

Start your agent from `prompts/system-prompt.md` — it encodes the safety
rules (verify after acting, honor owner interrupts, never fight the
owner for the screen) that the API alone can't enforce.

### Then, a real phone (public beta)

1. Install the beta APK by sideloading `dist/KEEL-Bridge-v1.0.0-beta.2.apk`
   (package `app.keelbridge`). It can install and run beside a private or
   other build: the beta uses port 8778 and keeps separate app data and
   separate tokens, so neither build disturbs the other.
2. Open the app and follow first-run onboarding. It walks through pairing
   and each grant in order. The per-app allowlist and the blocked-apps
   list both start empty; you pick what goes on each, and the blocked-apps
   list stays configurable in settings.
3. Enable **hands** in Settings → Accessibility, and grant screen share
   when prompted. Notification access, all-files access, and the optional
   keyboard are separate grants — enable only what you need.
4. Put the phone and your agent host on the same tailnet (recommended)
   or LAN. Read the address (port 8778) and token off the app screen.
5. Point the SDK/MCP server at that address with your token. Start with a
   **read** token; graduate to **hands** when you trust your agent's loop.

Heads-up, honestly: Android requires a fresh screen-share consent tap per
session, and updating the app kills the bridge and unbinds hands — reopen
the app, re-enable hands, re-grant share. That's Android's consent model
working as intended, not a bug we can patch around.

### Activating Pro

Pro is $30 one-time. You receive a license key in `KB1...` form and paste
it into the app's Pro panel. The app verifies the key offline (ECDSA
P-256 signature checked on-device): no phone-home, no license server, no
account. A one-time key is perpetual (`exp=0`). If a monthly subscription
is offered later, subscription keys will carry an expiry, an expired
subscription will lock Pro only (the free core keeps working), and
one-time keys will keep working unchanged.

## Safety summary

- Autonomy and elevated modes (Pro): physical toggles only, expiring
  leases, per-app allowlists starting empty, configurable blocked-apps
  list starting empty, audit log. The network can only ever stop them.
- Scoped tokens (read / hands / admin), rotatable in-app; optional HMAC
  request signing with replay protection.
- Hard-nevers regardless of switches or tier: no purchase completion
  without your approval, no credential entry outside a secure vault flow,
  no messages outside your allowlist.
- Stop verbs are always free. Pausing never requires Pro.
- Full threat model, including what this cannot protect against:
  [`SECURITY.md`](SECURITY.md).

## Honest limits

- **Android only.** No iOS version is possible with equivalent control.
- **Beta.** v1.0.0-beta.2 may have rough edges on some devices. Report
  what you hit; do not treat beta behavior as a stable contract.
- **Tailscale or LAN required.** No hosted relay; if the phone is asleep
  or off-network, the agent gets a connection failure.
- **Sideload-first.** The app uses the Accessibility API for agent
  control; Google Play approval for that use is uncertain and is not
  claimed. Expect unknown-sources prompts on install.
- **A hands token is powerful.** Treat it like a password; see
  `SECURITY.md` before exposing anything beyond your tailnet.

## Repository layout

```
android/                   Android app source (package app.keelbridge)
dist/                      staged beta APK (v1.0.0-beta.2)
tools/                     license key generator and release tools
listing/                   staged storefront draft and demo script
previews/                  labeled preview renders (not screenshots)
mock/mock_bridge.py        phone-free mock of the bridge API
python/keel_bridge.py      Python SDK
js/keel-bridge.mjs         JavaScript SDK
mcp/                       MCP server
schemas/openai-tools.json  OpenAI-style tool definitions
prompts/system-prompt.md   reference agent system prompt
PRODUCT.md                 product brief, pricing, and feature split
MARKET.md                  landscape and launch notes
SECURITY.md                threat model
LICENSE-MIT                MIT terms for SDKs/MCP/mock/schemas/prompts/tools
LICENSE-APP.md             staged source-available terms for the Android app
ANDROID-PUBLIC.md          public Android variant notes
PROTOCOL.md                wire protocol reference
```

## License

Decided split licensing:

- **MIT** for the SDKs, MCP server, mock, schemas, prompts, and tools —
  see [`LICENSE-MIT`](LICENSE-MIT).
- **Source-available staged terms** for the Android app — see
  [`LICENSE-APP.md`](LICENSE-APP.md). That file is a staged summary
  pending lawyer review before publication, not legal advice.
- The KEEL Bridge name and pin logo mark are reserved.

## Contributing

Issues and discussion welcome once the public beta is published. Security
reports: please use a private channel if one is listed in `SECURITY.md`;
never post tokens, addresses, or screenshots containing them.
