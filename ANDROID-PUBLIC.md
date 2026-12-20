# KEEL Bridge Android — Public Beta

> Staged build, not published. Name kept: **KEEL Bridge**.
> Tagline: *your phone, your thumb, your call.*

## Build identity

- Version: `1.0.0-beta.2`, versionCode `2` (fresh public lineage)
- Package: `app.keelbridge`
- Port: `8778`
- Source: `android/` in this repo, copied from the private v0.11.7
  source and de-personalized there. The private tree is not the public
  source of truth.
- APK: `dist/KEEL-Bridge-v1.0.0-beta.2.apk`
- Icon: canonical logo (`assets/keel-bridge-logo.png`) wired as adaptive
  launcher icon (foreground in safe zone + obsidian background +
  monochrome pin silhouette for themed icons), legacy/round mipmaps
  mdpi–xxxhdpi, pin-silhouette notification small icon, in-app header
  logo. Regenerate with `tools/make_icons.py`; mask proof in
  `previews/icon-mask-preview.png` (circle/squircle/rounded/monochrome).
- Build: `android/build.sh` (aapt2, javac JDK 17, d8, zipalign,
  apksigner; no Gradle)
- Signing: dedicated public release keystore outside this repo at
  `~/workspace/keel-bridge-public-signing/`. The keystore, its password
  file, and the license private key are mode 600 and must never be
  committed or published. Losing the release keystore means future APKs
  cannot update this install lineage; back it up offline.
- The different package and port let the public beta install and run
  beside a private build, with separate app data, tokens, allowlist,
  blocked list, and license state. That separation is intentional for
  beta testing.

## De-personalization decisions

- Brand kept, personal lore removed. The pin remains as a logo/status
  mark. Error 418 appears only as a small About easter egg.
- Agent-facing copy says "your agent" instead of naming a persona.
- Allowlist seeds nothing. Observe, Reply, Execute, and Blocked all
  start empty; the owner chooses every app.
- No app is hard-blocked by default. The owner can maintain a
  configurable blocked-apps list in the allowlist picker. Blocked apps
  are removed from autonomy tiers and autonomous requests naming them
  refuse with stage `blocked_app`.
- Default signal copy is product-neutral ("Agent done", "Agent
  blocked").
- No account, telemetry, analytics, or phone-home. License checks are
  offline.

## First-run onboarding

Implemented in `MainActivity` as a skippable, resumable seven-step panel
at the top of the main screen:

1. Welcome and plain-English purpose
2. Start bridge and foreground-notification explanation
3. Accessibility hands permission and revoke path
4. Screen-share consent and session limits
5. Pairing QR/tokens and read/hands/admin scope explanation
6. Safety tour: pill pause, owner interrupt, autonomy/elevated leases,
   allowlist and blocked apps
7. Optional grants and Free/Pro split

Progress persists in app preferences. "Skip setup" finishes it;
"Reopen setup guide" in the Free + Pro section restarts it. No grant is
bundled: each permission remains a separate owner action in Android
settings or a system consent dialog.

## Free and Pro

Free is a complete manual bridge: pairing, eyes, basic hands, touch
guard, owner interrupt, notifications, file read/list/search, and all
developer surfaces (SDKs, MCP, mock, schemas, prompts).

Pro is **$30 one-time** at launch and adds:

- autonomy lease and autonomous (`auto=1`) requests
- elevated categories
- event-loop hooks (`/events`, `/watch-region`)
- macros
- advanced multitouch (`/multi`, pinch, rotate, twin-stick)
- file sync/write/move/copy/zip/trash/delete
- app install/update management

A monthly subscription may be offered later. License keys already
support both shapes, and one-time keys remain perpetual.

Refusals are honest and machine-readable: HTTP 402,
`stage: "pro_required"`, feature name, price, and a hint. The app UI
shows a Free + Pro panel with license activation/removal. Turning on
Autonomy or Elevated without Pro reverts the switch and explains why.
Stop verbs always work, including after a subscription expires.

## Offline license keys

Format:

```text
KB1.<base64url(payload)>.<base64url(signature)>
```

Payload fields:

```text
v=1;plan=pro;kind=perpetual;exp=0;iat=<epoch>;id=<opaque-id>
v=1;plan=pro;kind=subscription;exp=<epoch>;iat=<epoch>;id=<opaque-id>
```

Signature: ECDSA P-256 with SHA-256. The app embeds only the public
verification key. The private key stays in the signing directory.

Generate a key for Gumroad fulfillment with:

```bash
python3 tools/generate_license.py --kind perpetual --id gumroad-ORDERID
```

Future subscription fulfillment uses `--kind subscription --days 35`
(or the chosen term plus grace). Gumroad can deliver a pre-generated
key, or the seller can generate one per order and send it through the
fulfillment flow. Do not put the private key in Gumroad, GitHub, the
APK, or support messages.

Expired subscription keys are signature-valid but do not unlock Pro.
Tampered keys are rejected. Removing a license turns Autonomy and
Elevated off and leaves Free unchanged.

## Play policy and distribution

The app uses the Accessibility API for agent control, outside Google
Play's core accessibility use cases. Play approval is uncertain and
must not be claimed. Sideload-first distribution is the staged route;
Play declaration research is parallel work, not a launch dependency.

Related review surfaces include foreground-service types, notification
listener access, all-files access, install-packages permission, and
Play Protect behavior for accessibility APKs.

## Release checklist

- [x] Dedicated public package, port, version lineage, and signing key
- [x] Empty allowlist/blocklist defaults
- [x] Configurable blocked-apps list
- [x] Onboarding implemented
- [x] Free/Pro gate and offline license verification implemented
- [x] Java harness: pill zone, owner messages, license
- [x] Mock/SDK tests include `pro_required` and `blocked_app`
- [ ] Owner installs beta beside private build and gives onboarding verdict
- [ ] Fresh-install test on a clean device/profile
- [ ] Pro activation with a real generated key on device
- [ ] Demo video recorded
- [ ] Listing copy approved exactly before any storefront action
- [ ] Signing keystore and license private key backed up offline
- [ ] Support/refund policy decided

Update behavior: installing an update can kill the bridge and unbind
hands. Reopen the app, re-enable Accessibility hands, and re-grant
screen share after updates.
