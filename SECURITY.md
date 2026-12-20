# KEEL Bridge — Security & Threat Model

KEEL Bridge gives an AI agent eyes and hands on the owner's Android phone.
That is powerful by design. This document states plainly what protects the
owner, what the owner must do, and what nothing here can protect against.

Public beta facts: v1.0.0-beta.2, package `app.keelbridge`, port 8778.
The beta can install and run beside a private or other build with
separate app data and separate tokens. First-run onboarding starts with
an empty per-app allowlist and an empty blocked-apps list.

## Trust model in one paragraph

The phone is the authority. Consent switches live in the app and respond
only to the owner's physical touch; the network API can read state and
stop things, never start autonomy or widen scope. The agent host is
trusted with whatever token scope it holds — a hands token can do roughly
what a finger can do. Transport security is the owner's network: Tailscale
(recommended) or a trusted LAN. There is no hosted relay and no third
party in the path.

## Free, Pro, and safety

Free and Pro are a feature split, not a safety split. Paying for Pro
($30 one-time) unlocks autonomy, elevated categories, macros, advanced
multitouch, file write-side verbs, and app install/update management. It
never weakens a safety gate: hard-nevers, allowlists, the blocked-apps
list, consent cards, and audit logging apply the same way in both tiers.

Stop verbs are always free. Pill Pause, `autonomy-stop`, and
`elevated-stop` work without a Pro key, including after a subscription
key (if subscriptions are offered later) has expired. An expired
subscription locks Pro features only; it never locks the owner out of
stopping the agent or using the free core.

## Assets and threats

| Asset | Threat | Mitigation in the app | Owner's job |
|---|---|---|---|
| Bridge tokens (read/hands/admin) | Token theft from agent host, logs, screenshots | Scoped tokens, in-app rotation, constant-time compare, optional HMAC signing | Store tokens like passwords; least scope; rotate on suspicion; never post screenshots showing them |
| Phone control (hands) | Compromised or prompt-injected agent taps through purchases, sends, deletes | Hard-nevers, elevated categories, consent card, pill pause, owner interrupt, audit log | Keep autonomy/elevated off unless needed; approve purchases individually; watch the pill |
| Screen contents / UI tree | Eavesdropping on LAN; over-broad read scope | Token auth on every verb; frames only on demand, no recording; notification inbox in-memory only | Use Tailscale; don't expose the port to the internet |
| Files (shared storage) | Agent reads/deletes owner files | Root allowlist, directory deletion refused, size caps, file-only delete; write-side verbs are Pro | Grant all-files access only if file verbs are needed |
| Autonomy scope | Agent or config widens its own permissions | Allowlist lives on-phone and starts empty; config can only narrow; physical toggle + expiring lease | Review allowlist picks; short leases; monitor mode first |
| Blocked apps | Agent acts in an app the owner wants untouched | Owner-configurable blocked-apps list, empty by default; listed apps stay blocked even when elevated | Add sensitive apps to the blocked-apps list during onboarding |
| License key | Key leakage or forgery | Offline ECDSA P-256 signature verified on-device; no phone-home to attack or spoof | Treat a Pro key like a receipt; do not post it publicly |
| Owner control | Agent fights owner for the screen, or taps its own pause button | Pill-zone refusal (hands cannot tap the pill cluster), paused state refuses hands verbs, pickup detection, deadman auto-pause | Tap Pause whenever you want the phone; long-press pill to kill the guard entirely |

## Controls, in detail

### Scoped tokens
Three scopes, shown and rotatable in the app:
- **read** — ping, UI tree, screen frames, notifications, telemetry,
  owner messages (peek). No gestures, no typing, no file writes.
- **hands** — read plus gestures, typing, launch, file verbs within the
  granted roots and tier, owner-message ack.
- **admin** — hands plus token rotation and bridge management verbs.

Give the agent the smallest scope that does the job. A monitoring agent
never needs hands. Tokens for the public beta (port 8778) are separate
from any other build's tokens; rotating one build's tokens does not
affect the other.

### HMAC request signing
Clients can sign every request (timestamp + nonce); the app verifies and
keeps a replay cache. The owner can require signing in-app, so a leaked
token alone is not enough without the signing key. Signing is defense in
depth — it does not replace transport security or token hygiene.

### Transport: Tailscale first
- **Recommended:** phone and agent host on the same tailnet. Traffic is
  WireGuard-encrypted, the phone is not reachable from the public
  internet, and no port forwarding exists to misconfigure.
- **Acceptable:** trusted home LAN, understanding that any device on that
  LAN can attempt connections (token auth still applies).
- **Never:** port-forward the bridge to the internet, or run it on
  untrusted/shared Wi-Fi with hands scope. The API is HTTP; confidentiality
  comes from the tunnel you put around it.

### Allowlist and blocked-apps list
- Both start empty at first run. Nothing is pre-allowed and nothing is
  pre-blocked; onboarding asks the owner to choose.
- The per-app allowlist (Observe / Reply / Execute) is picked on the
  phone. Client-side config may narrow it further, never widen it.
- The blocked-apps list is configurable by the owner at any time. Apps on
  it stay blocked even when autonomy and elevated categories are on.
  Because the default is empty, owners should add banking, health, and
  other sensitive apps themselves if they want them fenced off.

### Autonomy lease (Pro)
- Off by default. Only the owner's physical toggle turns it on; the API
  can read state and stop it (`autonomy-stop`, notification action),
  never start it. Stopping is always free.
- Lease auto-expires; expiry is checked on every read, so a forgotten ON
  cannot run forever.
- Modes: monitor (watch/log/draft, no sends) < reply (allowlisted apps
  only) < execute (scoped reversible tasks). The app mode is the ceiling.
- Event-loop hooks (`/events`, watch-region, `auto=1`) are Pro. Without
  Pro, the agent polls free read verbs instead.
- Foreground guard: if a non-allowlisted app comes to the foreground
  (the owner picked the phone up), autonomy pauses and signals blocked.

### Elevated categories (Pro)
A second physical switch, separate from autonomy, with its own shorter
lease. Categories — account changes, account-creation assist, public
posting, purchases/payments, deletes, permission/security dialogs — are
each individually ticked by the owner, all default off. Elevated requests
must name their category and are refused when the switch, lease, or
category is off. Autonomy alone never implies elevated, and Pro alone
never enables either switch.

### License verification (offline)
- Pro keys are `KB1...` strings carrying an ECDSA P-256 signature. The
  app verifies the signature on-device against the built-in public key.
- No phone-home, no license server, no account, no activation telemetry.
  The bridge makes no network call to check a license.
- One-time keys carry `exp=0` and are perpetual. If a monthly
  subscription is offered later, its keys will carry an expiry; expiry
  locks Pro only and leaves the free core and all stop verbs working.
- Tradeoff, stated plainly: an offline key cannot be remotely revoked if
  it leaks. Forgery still requires the private signing key.
- Signing-key loss: if the private signing key is lost, no new valid keys
  can be issued for builds that trust only the old public key. Recovery
  means shipping an app update that trusts a new public key (and, during
  transition, ideally both), then reissuing keys to buyers. Existing
  perpetual keys must keep working across such an update; that is a
  release requirement, not an afterthought. Protect and back up the
  signing key accordingly, and never ship it in the repo or the APK.

### Hard-nevers (no switch or tier overrides these)
- Completing a purchase without per-purchase owner approval. Elevated
  `purchases_payments` only allows reaching checkout.
- Credential entry outside a secure vault flow; passwords never travel in
  chat or agent context.
- Messaging people/apps outside the allowlist.
- Registering platform accounts. Assist with non-credential fields only;
  the human completes identity/password steps.
- Acting in apps on the owner's configurable blocked-apps list, even when
  elevated. The list starts empty, so this protects only apps the owner
  has added.

### Owner kill switches (any one works, all free)
1. **Pill Pause** — instant, physical, hands verbs refuse while paused.
   The agent cannot tap the pill (pill-zone refusal) and cannot resume
   over the API.
2. **Autonomy / Elevated toggles** in the app, plus notification "stop"
   actions.
3. **API stop verbs** (`autonomy-stop`, `elevated-stop`) — stop-class
   only; there is no API start. Always free, no Pro key required.
4. **Revoke in Settings** — turn off the accessibility service, screen
   share, notification access, or all-files access; each revokes instantly.
5. **Stop the bridge / uninstall** — the nuclear option, always available.

### Consent card
Sensitive one-off actions can require an on-phone Approve/Deny card:
owner finger only, timeout means deny, the API merely polls the result.

### Audit log
On-phone audit journal plus diagnostics bundle; Pro event-loop hooks
expose the event stream (foreground changes, notifications, guard/consent/
pickup events, heartbeats) to the agent. If it isn't in the audit, treat
it as not having happened — and if it is, you can see exactly which scope
and category authorized it.

## What this cannot protect against

- **A compromised agent host holding a hands/admin token.** That attacker
  effectively has a finger on the phone within the granted scopes. The
  mitigations are least-scope tokens, HMAC, Tailscale, short leases, and
  the pill — not magic.
- **Prompt injection into the agent.** Content the agent reads (messages,
  web pages, app UI) is data, not authorization; the reference system
  prompt and hard-nevers reduce, but cannot eliminate, the risk of a
  manipulated agent acting inside its allowed scope.
- **The owner approving something harmful.** Consent cards and purchase
  approvals assume the owner reads them.
- **Android platform compromise.** Malware with accessibility access, a
  rooted device, or a malicious OEM build is outside this threat model.
- **Shoulder-surfing and physical access.** Anyone holding the unlocked
  phone can flip the switches. Lock the phone.
- **Metadata exposure to the network operator.** Tailscale/LAN peers can
  see that traffic flows; content confidentiality depends on the tunnel.
- **A leaked Pro license key.** Offline verification means no remote
  revocation. The damage is limited to Pro features on someone else's
  phone; it grants no access to the owner's phone or tokens.

## Reporting a vulnerability

Please report privately to the maintainer contact listed in the release
notes (to be added at public launch) rather than opening a public issue
with exploit details. Never include live tokens, tailnet addresses,
license keys, or screenshots containing them in any report.
