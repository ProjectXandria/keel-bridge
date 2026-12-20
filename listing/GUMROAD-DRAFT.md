# Gumroad listing draft: KEEL Bridge Pro

> DO NOT PUBLISH without exact approval of this text as written.
> Status: staged draft. Nothing is listed, priced live, or for sale yet.
> Price in this draft: $30 one-time. Refund and support terms below are
> marked decision owed and must be settled before publication.

## Title

KEEL Bridge Pro: give your AI agent eyes and hands on your own Android phone

## Subtitle

Free core app with a $30 one-time Pro unlock. Offline license key. No
account and no license server. Android only, sideload install.

## Price

$30 one-time. This is not a subscription. A monthly subscription may be
offered later as another way to buy Pro. If that happens, keys bought at
the one-time price stay perpetual and keep unlocking Pro.

## Description

KEEL Bridge is an Android app plus a small HTTP API. Your AI agent runs
where you choose to run it. It reaches your phone over Tailscale or your
local network. The phone keeps your real apps and your real accounts.
There is no cloud phone and no hosted relay.

The part that matters most is consent. While the agent drives, a guard
pill floats on the screen. You tap Pause and the phone is yours again.
The agent cannot tap that pill. Any gesture that crosses the pill area
is refused on the phone before it runs. You can also send the agent a
voice note or a text message from the pill area, and a running batch
stops before its next step.

The free core is genuinely useful on its own. It covers pairing, screen
viewing, basic touch control, notification reading, and file reading.
The developer surfaces are free as well. That includes the Python SDK,
the JavaScript SDK, the MCP server, a mock bridge for testing without a
phone, tool schemas, and a reference system prompt.

Pro adds the features for longer autonomous runs. The autonomy lease is
the center of it. You turn it on with a physical toggle in the app. The
network API can read its state and stop it. The API cannot start it. The
lease expires on its own. A per-app allowlist on the phone decides where
the agent may act, and that list starts empty.

This is a public beta, version 1.0.0-beta.2. Expect rough edges on some
devices. Please read the requirements and limits below before buying.

## Free vs Pro

| Capability | Free | Pro ($30 one-time) |
|---|---|---|
| Pairing | Yes | Yes |
| Ping, UI tree, screen frames, screen stream | Yes | Yes |
| Basic hands: tap, swipe, type, click, launch, long-press, drag, stroke, system key | Yes | Yes |
| Guard pill and owner interrupt | Yes | Yes |
| Notifications read | Yes | Yes |
| File read, list, search | Yes | Yes |
| SDKs, MCP server, mock, schemas, prompts | Yes | Yes |
| SDK batch helper, running on your computer | Yes | Yes |
| Stop controls: pause, autonomy-stop, elevated-stop | Always free | Always free |
| Autonomy lease and event-loop hooks (`/events`, watch-region, `auto=1`) | No | Yes |
| Elevated categories for riskier actions | No | Yes |
| Macros, including replay controlled by the app | No | Yes |
| Advanced multitouch: multi, pinch, rotate, twin | No | Yes |
| File sync, write, move, copy, zip, trash, delete | No | Yes |
| App install and update management | No | Yes |

Safety is not a paid tier. The guard pill works in the free core. The
owner interrupt works in the free core. Every stop control works without
a Pro key. Paying for Pro does not weaken any safety gate.

There are no batch endpoints on the phone server. The batch helper in
the SDK runs on your computer and sends normal requests. Macro replay
controlled by the app itself is a Pro feature.

## What you receive

You receive the free KEEL Bridge APK plus a Pro license key. There is no
separate Pro APK. The key unlocks Pro inside the same app.

Staged bundle contents, to be confirmed at publication:

- `KEEL-Bridge-v1.0.0-beta.2.apk`, the free app, package `app.keelbridge`
- Your Pro license key, delivered as described below
- A short install and activation guide
- Links or copies of the free developer surfaces: SDKs, MCP server, mock
  bridge, schemas, and reference prompt

## License delivery and activation

After purchase, you receive a license key that starts with `KB1`. Open
the app, go to the Pro panel, and paste the key in. The app checks the
key signature on the phone itself. Activation works offline. The app
does not phone home, and there is no license server to go down.

A one-time key does not expire. Keep a copy of your key with your
purchase receipt. If you reinstall the app, paste the same key again to
restore Pro.

Fulfillment note for the seller, not part of the public copy: keys are
generated with `tools/generate_license.py`, manually at first. Automated
delivery may be added later.

## Requirements

- An Android phone you own or control. There is no iOS version.
- Permission to sideload an APK on that phone. Install uses the unknown
  sources flow in Android settings.
- Tailscale on the phone and on the computer running your agent, or a
  trusted local network that both devices share.
- Willingness to grant Android permissions in the app. Hands control uses
  the accessibility service. Screen viewing uses screen share consent.
  Notification reading and file access are separate grants. You enable
  only what you need.
- An agent or script that can make HTTP requests, or an MCP client if you
  use the MCP server.

The public beta listens on port 8778. It can install beside another
build of the app. Data and tokens stay separate between builds.

First-run onboarding walks through pairing and each permission grant.
The per-app allowlist starts empty. The blocked-apps list starts empty
and you can edit it at any time. Add sensitive apps to that list if you
want them fenced off, because nothing is blocked until you add it.

## Honest limits

- Android only. iOS does not offer equivalent control to apps like this.
- Sideload first. This app uses the accessibility API for agent control.
  Google Play approval for that use is uncertain, so no Play listing is
  promised. Expect install prompts from Android.
- Beta software. Version 1.0.0-beta.2 may behave differently across phone
  makers. Battery settings and accessibility quirks vary by device.
- No hosted relay. If the phone is asleep or off your network, your agent
  gets a connection failure. There is no cloud fallback.
- Consent takes taps. Android asks for fresh screen share consent for
  each session. Updating the app stops the bridge and unbinds hands
  control. You reopen the app and grant access again.
- A hands token is powerful. Anyone holding it can act on your phone
  within the scope you granted. Store tokens like passwords. Use
  Tailscale, and never forward the bridge port to the public internet.
- Offline keys cannot be revoked remotely. If you publish your key, other
  people could use it. Keep it private.
- Single owner design. There are no team accounts and no fleet tools.

## Refund policy

DECISION OWED. Placeholder text, not approved: refund window, refund
conditions for a delivered license key, and how beta status affects
refunds all need a decision before this listing can publish.

## Support

DECISION OWED. Placeholder text, not approved: support channel, expected
response time, supported Android versions, and update cadence all need a
decision before this listing can publish.

## FAQ

**Is the free core really free?**
Yes. Pairing, screen viewing, basic hands, the guard pill, owner
interrupt, notification reading, and file reading cost nothing. The SDKs
and MCP server cost nothing either.

**What does the $30 buy?**
It buys a perpetual Pro license key for the same app. Pro adds the
autonomy lease, event-loop hooks, elevated categories, macros, advanced
multitouch, file writing features, and app install management.

**Is this a subscription?**
No. The $30 price is one-time. A monthly subscription may be offered
later. One-time keys stay perpetual if that happens.

**Does the app phone home to check my license?**
No. The key signature is checked on the phone. There is no license
server and no activation account.

**What happens if a future subscription expires?**
Only Pro features lock. The free core keeps working. Stop controls keep
working. One-time keys are not affected.

**Can the agent start autonomy by itself?**
No. Autonomy starts only from the physical toggle in the app. The API
can stop autonomy. It cannot start it.

**Can the agent tap the pause pill?**
No. Gestures that cross the pill area are refused on the phone. Pause
and Start respond to your finger only.

**Do I need Tailscale?**
You need Tailscale or a trusted local network. Tailscale is the
recommended option because traffic stays encrypted and the phone stays
off the public internet.

**Why is this not on Google Play?**
The app uses the accessibility API to let an agent operate the phone.
Play approval for that use is uncertain. Sideload install is the current
route, and no Play release is promised.

**Which apps can the agent use?**
Only apps you allow. The allowlist starts empty. You can also keep a
blocked-apps list, and listed apps stay blocked even with elevated
categories turned on.

**Can I test without a phone?**
Yes. The free mock bridge simulates the API on your computer. Build
against the mock first, then point the same code at your phone.

## Seller checklist before publishing

- [ ] Exact approval of this draft as written
- [ ] Refund policy decided and placeholder replaced
- [ ] Support terms decided and placeholder replaced
- [ ] Bundle contents confirmed
- [ ] Beta install verdict on a real phone
- [ ] Demo video recorded and linked
