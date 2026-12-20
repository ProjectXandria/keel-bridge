# KEEL Bridge — Product Brief (public beta, staged)

> Status: public beta v1.0.0-beta.2 is staged, not yet published or listed.
> Name, pricing, feature split, and licensing below are decided. Release
> still waits on a real-phone beta install verdict, demo capture, and exact
> listing approval.

## One line

KEEL Bridge gives any AI agent eyes, hands, and ears on the owner's own
Android phone — no root, no USB cable, no cloud phone — with a consent
architecture designed so the owner can always take the phone back.

## Identity and beta facts

- **Name:** KEEL Bridge. The pin mascot is kept as the logo mark.
- **Public beta:** v1.0.0-beta.2, Android package `app.keelbridge`.
- **Port:** 8778. The public beta can install and run beside a private or
  other build, with separate app data and separate tokens.
- **First run:** onboarding walks through pairing and each Android grant.
  The per-app allowlist and the blocked-apps list both start empty. The
  blocked-apps list is configurable by the owner; no app is hard-blocked
  by default.
- **About screen:** an "Error 418" line appears only as an About easter
  egg. It is not part of the product surface, listing, or support flow.

## What it is

An Android app plus a small HTTP API. The agent runs wherever the owner
wants (laptop, home server, cloud sandbox) and reaches the phone over
Tailscale or LAN. The phone stays the owner's phone: real apps, real
accounts, real notifications, real files.

- **Eyes** — accessibility UI tree (labeled nodes, normalized bounds),
  screen-share frames and stream, accessibility screenshots, notification
  inbox, foreground-app state, telemetry (battery, storage, lock state),
  clipboard, sensors.
- **Hands** — tap, long-press, swipe, true drag-and-drop, draw strokes,
  click-by-text, typing, app launch, system keys, and (Pro) simultaneous
  multitouch, pinch/rotate, and macros.
- **Ears** — the owner can interrupt the agent mid-task: a push-to-talk
  voice button and a text compose button ride on the guard pill. An owner
  message stops a running client-side batch before its next step.
- **Files** — free read/list/search within granted storage; Pro adds sync,
  write, move, copy, zip, trash, and delete.
- **Agent surfaces** — Python SDK (`python/keel_bridge.py`), JavaScript SDK
  (`js/keel-bridge.mjs`), an MCP server (`mcp/`), OpenAI-style tool schemas
  (`schemas/openai-tools.json`), a reference system prompt
  (`prompts/system-prompt.md`), and a mock bridge
  (`mock/mock_bridge.py`) so developers can build and test with no phone.

There are no server batch endpoints. The SDK batch helper is a free
client-side helper that sends ordinary requests over one keep-alive
connection. App-controlled macro replay is Pro.

## Pricing and feature split (decided)

**Free core, and Pro at $30 one-time.** A monthly subscription may be
offered later as an additional way to buy Pro. One-time keys remain
perpetual: if a subscription is introduced later, existing one-time buyers
keep Pro without converting, and no feature already unlocked by a
perpetual key moves behind a subscription for those buyers.

| Capability | Free | Pro ($30 one-time) |
|---|---|---|
| Pairing | Yes | Yes |
| Ping, UI tree, screen frames, screen stream | Yes | Yes |
| Basic hands: tap, swipe, type, click, launch, long-press, drag, stroke, system key | Yes | Yes |
| Guard pill and owner interrupt (voice and text) | Yes | Yes |
| Notifications read | Yes | Yes |
| File read, list, search | Yes | Yes |
| SDKs, MCP server, mock, schemas, prompts | Yes | Yes |
| SDK batch helper (client-side; no server batch endpoint) | Yes | Yes |
| Stop verbs (pause, autonomy-stop, elevated-stop) | Always free | Always free |
| Autonomy lease and event-loop hooks (`/events`, watch-region, `auto=1`) | No | Yes |
| Elevated categories | No | Yes |
| Macros, including app-controlled macro replay | No | Yes |
| Advanced multitouch: multi, pinch, rotate, twin | No | Yes |
| File sync, write, move, copy, zip, trash, delete | No | Yes |
| App install and update management | No | Yes |

Safety is not a paid tier. The guard pill, owner interrupt, and every
stop verb work in Free, and paying for Pro never weakens a safety gate.

## License keys (decided)

Pro is unlocked by an offline signed key in `KB1...` form: an ECDSA
P-256 signature the app verifies on-device. There is no phone-home and
no license server. A one-time key carries `exp=0` and is perpetual. A
future subscription key would carry an expiry; if a subscription lapses,
only Pro features lock and the free core keeps working. Gumroad
fulfillment is staged around `tools/generate_license.py`, run manually at
first and automated later if volume justifies it.

## Licensing of the code (decided)

- **MIT:** SDKs, MCP server, mock, schemas, prompts, and tools. See
  `LICENSE-MIT`.
- **Source-available staged terms:** the Android app. See `LICENSE-APP.md`.
  Those terms are a staged summary for review, not legal advice, and need
  lawyer review before publication.
- **Name:** KEEL Bridge and the pin logo mark are reserved; forks and
  redistributions must not present themselves as KEEL Bridge.

## The consent architecture (the actual product)

Plenty of tools can tap a phone. The differentiator is that this one is
built around the owner being able to say no, physically, at any moment:

- **Touch-guard pill.** While the agent drives, a shield eats stray owner
  touches so a thumb can't fight the hands. The floating pill is the one
  hole: tap to Pause (owner takes control), tap to Start (hand it back).
  Pause/Start respond only to a real finger. The hands *physically cannot*
  tap the pill — any gesture whose path intersects the pill cluster is
  refused on-phone before dispatch (`pill_zone`).
- **Autonomy lease (Pro).** Extended autonomous operation is off by
  default and can only be turned on by the owner's physical toggle in the
  app — the network API can read state and stop it, never start it. The
  lease auto-expires. Modes tier upward: monitor (watch, log, draft — no
  sends) < reply (send only in allowlisted apps) < execute (scoped
  reversible tasks). The per-app allowlist lives on the phone, starts
  empty, and client config can only narrow it, never widen it.
- **Elevated categories (Pro).** Riskier classes (account changes, public
  posting, purchases/payments, deletes, permission/security dialogs) sit
  behind a second, separate physical switch with its own shorter lease,
  each category individually ticked by the owner.
- **Configurable blocked apps.** The owner can maintain a blocked-apps
  list. It starts empty, and apps on it stay blocked even when elevated
  categories are on.
- **Hard-nevers.** Regardless of switches or tier: no completing a
  purchase without per-purchase approval, no credential entry outside a
  secure vault flow, no messaging outside the allowlist, no platform
  account registration (assist only — the human does identity/password
  steps).
- **Owner interrupt.** Voice or text from the pill cluster stops
  client-side batches cleanly; while the owner is composing, hands verbs
  refuse.
- **Scoped tokens + HMAC.** Separate read / hands / admin tokens, rotatable
  in-app, with optional HMAC request signing (timestamp + nonce, replay
  cache).
- **Audit.** On-phone audit journal and diagnostics bundle; Pro event-loop
  hooks expose the event stream to the agent.

## Receipts (anonymized, from daily-driver use)

- SDK batch helper over one keep-alive connection: **13 requests / 1
  connection, ~0.5–0.7 s per step**, vs a 0.94 s single-verb baseline
  (fresh process + fresh tunnel per verb).
- Pill-zone refusal and owner-compose interrupt verified in the failure
  mode they were built for: agent taps aimed at a moved pill are refused
  with a re-frame hint instead of looping; an owner text stops a
  multi-step batch before the next step.
- Autonomy lease used for extended monitoring/reply sessions, with the
  owner able to pause from the pill at any time and the lease expiring on
  its own.
- Screen-logic guard: the agent-side layer classifies each action's result
  (progress / no-change / end-of-list / wrong-place) and blocks repeating
  an identical no-change action.

## Who this is for

1. **Agent builders** who want their agent to operate real mobile apps,
   not a demo environment. The MCP server and tool schemas drop into an
   existing agent stack.
2. **Indie developers** automating their own phone: QA on a real device,
   posting/syncing chores, game testing with true multitouch (Pro).
3. **Automation tinkerers** who outgrew rule-based automation and want an
   LLM in the loop with guardrails.
4. **Researchers** studying phone-use agents who need a consent-first
   testbed on hardware they own, with audit logs.

## Differentiators

| Alternative | What it gives you | What KEEL Bridge does differently |
|---|---|---|
| ADB / scrcpy wrappers | Shell-level control over USB/Wi-Fi debugging | No USB, no developer-options debugging session; works over Tailscale from anywhere; consent UI on the phone |
| Appium | Test automation against instrumented/known apps | Drives arbitrary installed apps as the owner sees them; built for agents, not test suites |
| Maestro | YAML UI-test flows | Free-form agent control with UI tree + vision, not pre-written flows |
| Cloud device farms | Rented phones in a datacenter | The owner's own phone, accounts, and data; no per-minute rental; nothing leaves the tailnet |
| Computer-use agents | Desktop screen control | The phone is where the apps, messages, and 2FA actually live; touch-native gestures incl. multitouch |

The honest summary: others optimize for testing or renting. This optimizes
for *an agent living on your phone with your permission, revocable by
thumb*.

## Honest limits

- **Android only.** No iOS version; iOS does not expose equivalent
  accessibility control to third-party apps.
- **Beta.** v1.0.0-beta.2 is a public beta. Expect rough edges, OEM
  quirks, and changes before a stable release. A real-phone install
  verdict is still owed before any listing goes live.
- **Consent surfaces are real friction.** Accessibility service must be
  enabled by the owner in Settings; screen share needs a system consent
  tap per session (Android 14+ consent is single-use; locking the phone or
  updating the app ends the session). Notification access, the optional
  keyboard, and all-files access are separate owner grants. This is by
  design, but it is not zero-setup.
- **Transport is Tailscale or LAN.** No hosted relay. If the phone is
  asleep, off the tailnet, or the bridge is stopped, the agent gets a
  connection failure and must say so — there is no cloud fallback.
- **Play policy risk.** The app uses the Accessibility API for agent
  control, which is outside Google Play's core accessibility-use cases.
  Play requires an accessibility declaration and review; approval is
  uncertain and must not be assumed. Distribution is sideload-first.
- **Not a security product.** See `SECURITY.md` for what it cannot protect
  against (a compromised agent host with a hands token is powerful).
- **Single-owner design.** One owner, their phones. No multi-tenant,
  team, or fleet management.
- **Offline license tradeoff.** Because keys verify offline with no
  phone-home, a leaked key cannot be remotely revoked. That is the price
  of no license server, stated plainly.

## Route to market (staged)

- **Free core** (app free tier plus MIT SDKs/MCP/mock/schemas/prompts) for
  adoption and trust.
- **Pro $30 one-time** via Gumroad: the buyer gets the free APK plus a
  perpetual `KB1...` license key that unlocks Pro in the same app. Draft
  listing copy is staged at `listing/GUMROAD-DRAFT.md` and must not be
  published without exact approval.
- **Demo** script staged at `listing/DEMO-SCRIPT.md`; preview renders in
  `previews/` are labeled renders, not screenshots.
- A monthly subscription may be added later. It would be an additional
  option; perpetual one-time keys keep working as described above.

## Remaining before release

1. Real-phone beta install verdict for v1.0.0-beta.2 (package
   `app.keelbridge`, port 8778, beside any other build).
2. Demo recorded from `listing/DEMO-SCRIPT.md` on a real phone.
3. Exact approval of the Gumroad draft, including refund and support
   terms marked as decision owed in that draft.
4. Lawyer review of `LICENSE-APP.md` before publication.

## v1.1 feature wave

Capability firewall (per-session profiles: read-not-send,
edit-not-delete), transaction guard with owner confirmation, persisted
emergency stop, lease countdown notification, recovery mode
auto-pause, task checkpointing/resume, semantic eyes (structured UI,
stable element IDs, redaction, change detection), multi-device
network coordinator (Python/JS SDKs + MCP list_devices/device_status/
emergency_stop), visual workflow builder at `/builder` with templates
(notification -> inspect -> classify -> draft -> approval -> send),
KEEL Black Box (hash-chained action recorder, search, signed export).
Free/Pro split in PROTOCOL.md v1.1 section.

## Console windows (v1.1.0-beta.2)

Bottom-nav in-app windows: HOME, FIREWALL, BUILDER, BLACK BOX, DEVICES.

- **Per-session firewall is optional and OFF by default.** Off means your
  current settings govern exactly as before: autonomy lease, elevated
  categories, allowlist, hard-nevers, transaction guard, and emergency
  stop all stay on. Profiles only take effect when you turn the firewall
  on and bind a profile to an agent session. Default profile is your
  current behavior (`full`). Free: 1 custom profile when enabled;
  Pro: unlimited.
- **Builder is optional too.** Workflows and step chains only run when
  you create and enable them; new and template workflows start disabled,
  templates are starting points, never armed automations. Approval gates
  default ON for send/irreversible steps.
- **Black Box** timeline with search, chain verification, session
  playback (Pro), and signed audit export (Pro).
- **Devices** shows this phone, paired devices with per-device profile
  and emergency stop, mDNS discovery, and stop-all fan-out (Pro).
