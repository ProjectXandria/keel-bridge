# KEEL Bridge — Market & Launch Notes (staged)

> Internal staging notes for the public edition. Not published. Competitor
> characterizations are positioning summaries, not audited claims — verify
> current pricing/features before using any of this publicly.
>
> Decided 2026-12-16: name KEEL Bridge; free core; Pro $30 one-time, with
> a monthly subscription possibly offered later and one-time keys
> remaining perpetual; public beta v1.0.0-beta.2 (package
> `app.keelbridge`, port 8778); MIT for SDKs/MCP/mock/schemas/prompts/tools
> and staged source-available terms for the Android app; sideload-first
> because Play accessibility approval is uncertain.

## Comparable landscape

| Category | Examples (representative) | Model | Strength | Gap KEEL Bridge fills |
|---|---|---|---|---|
| ADB wrappers / mirroring | scrcpy, ADB shell scripts, uiautomator drivers | Free, USB/Wi-Fi debugging | Raw power, zero cost | Needs a debugging session and a cable-or-LAN pairing; no consent UI, no agent guardrails, no owner interrupt |
| Mobile test automation | Appium, Maestro, Detox | Free/OSS, CI-oriented | Mature, deterministic flows | Built for testing known apps with pre-written flows, not an LLM agent improvising on the owner's real phone |
| Cloud device farms | BrowserStack, Sauce Labs, Firebase Test Lab | Per-minute/per-seat rental | Real devices at scale, no hardware | Rented phones with none of the owner's accounts/data; recurring cost; data leaves the owner's network |
| Computer-use agents | Desktop screen-control agents | API/subscription | General GUI control | Desktop only; the phone (messages, banking, 2FA, mobile-only apps) is out of reach |
| Phone-agent research | Academic Android-agent benchmarks/environments | Research code, emulators | Published methods, benchmarks | Emulator-first, not a daily-driver product; consent/owner-control rarely the focus |
| On-phone automation | Tasker, MacroDroid, accessibility macro apps | One-time/freemium | Runs on-device, no server | Rule-based, no LLM agent loop, no remote agent surfaces (MCP/SDK) |

## Where the wedge is

- **Owner's own phone, agent anywhere.** Tailscale transport means the
  agent can live in a cloud sandbox while the phone is in the owner's
  pocket. Cloud farms rent you a stranger's phone; ADB ties you to a desk.
- **Consent as a feature, not a disclaimer.** Pill pause the hands cannot
  tap, physical-only autonomy switch, expiring lease, per-app allowlist,
  elevated categories, hard-nevers. No comparable tool leads with "the
  owner can always take it back by thumb."
- **Agent-native surfaces.** MCP server, Python/JS SDKs, OpenAI-style tool
  schemas, reference system prompt, and a mock bridge for phone-free
  development. Test-automation tools speak YAML; this speaks agent.
- **True multitouch + drag semantics (Pro multitouch).** Twin-stick
  sustained thumbs, drag-and-drop with pickup hold, draw strokes —
  game-capable hands, not just tap/swipe.
- **Interrupt channel.** Owner voice/text from the pill stops the agent
  mid-batch. The human is in the loop by design, not by exception.
- **Free core that proves trust.** Pairing, eyes, basic hands, guard pill,
  owner interrupt, notification read, file read/list/search, and the full
  SDK/MCP/mock surface are free. Pro ($30 one-time) sells autonomy and
  power features, never safety.

## Pricing (locked)

- **Free core:** pairing; ping/ui/screen/stream; basic hands (tap, swipe,
  type, click, launch, long-press, drag, stroke, key); guard pill and
  owner interrupt; notifications read; file read/list/search; SDKs, MCP,
  mock, schemas, prompts; free client-side SDK batch helper. Stop verbs
  are always free.
- **Pro: $30 one-time.** Autonomy lease and event-loop hooks (`/events`,
  watch-region, `auto=1`); elevated categories; macros including
  app-controlled replay; advanced multitouch (multi/pinch/rotate/twin);
  file sync/write/move/copy/zip/trash/delete; app install/update
  management. There are no server batch endpoints.
- **Later subscription, if offered:** monthly, as an additional option.
  One-time keys (`KB1...`, `exp=0`) remain perpetual and keep unlocking
  Pro. An expired subscription key would lock Pro only; the free core
  keeps working. License verification is offline ECDSA P-256 with no
  phone-home and no license server.
- **Fulfillment:** Gumroad sale, key generated with
  `tools/generate_license.py`, manually at first and automated later if
  volume justifies it. Buyer receives the free APK plus a perpetual key;
  Pro unlocks inside the same app.

## Honest gaps

- **Android only**, and accessibility/screen-share consent friction is
  real (see `PRODUCT.md`). iOS users are simply not served.
- **Play Store accessibility policy** approval is uncertain; sideload-first
  limits mainstream discovery and adds install friction (unknown-sources
  prompts, Play Protect warnings possible). Do not claim Play approval.
- **No hosted anything.** No relay, no dashboard, no team features —
  buyers who want turnkey SaaS will bounce.
- **Support surface is wide.** Android OEM skins, battery killers, and
  accessibility quirks vary by device; "works on my phone" bugs will be
  the top support cost.
- **Trust barrier.** Asking users to grant accessibility + screen share to
  an indie tool is a big ask; the security story (`SECURITY.md`), MIT
  developer surfaces, and source-available app terms (`LICENSE-APP.md`)
  carry that weight.
- **Incumbents could copy the consent UX.** The moat is execution,
  receipts, and community, not a patent.

## Launch checklist

### Done
- [x] Name decided: KEEL Bridge, pin mascot kept as logo mark.
- [x] Pricing and split decided: free core, Pro $30 one-time, possible
      monthly subscription later, perpetual one-time keys.
- [x] Licensing decided: MIT for SDKs/MCP/mock/schemas/prompts/tools
      (`LICENSE-MIT`); staged source-available terms for the Android app
      (`LICENSE-APP.md`, lawyer review still owed before publication).
- [x] Public Android variant built: v1.0.0-beta.2, package
      `app.keelbridge`, port 8778, installs beside another build with
      separate data and tokens; first-run onboarding; allowlist and
      blocked-apps list empty by default; blocked-apps list configurable.
- [x] Offline license design decided: ECDSA P-256 `KB1...` keys, no
      phone-home, expired subscription locks Pro only.
- [x] Staged Gumroad draft written (`listing/GUMROAD-DRAFT.md`).
- [x] Demo script written (`listing/DEMO-SCRIPT.md`).
- [x] Preview renders created in `previews/` and labeled as renders.

### Remaining before any listing goes live
- [ ] Real-phone beta install verdict for v1.0.0-beta.2 beside another
      build (port 8778, separate data/tokens confirmed on hardware).
- [ ] Mock bridge + SDKs + MCP server pass their selftests from a clean
      checkout; README quickstart timed by a fresh tester (< 5 min to
      first mock call).
- [ ] Demo recorded on a real phone from `listing/DEMO-SCRIPT.md`.
- [ ] Exact approval of `listing/GUMROAD-DRAFT.md`, including the refund
      and support placeholders marked decision owed in that draft.
- [ ] Lawyer review of `LICENSE-APP.md`.
- [ ] SECURITY.md final review; token/HMAC defaults sane for first run.
- [ ] Changelog started; upgrade path documented (update kills bridge +
      unbinds hands — re-enable steps in README).

### Launch sequence (staged, not started)
1. Free core published for adoption; announcement aimed at agent builders
   (MCP angle first).
2. Pro $30 one-time on Gumroad once the beta install verdict and demo are
   in hand and the draft is approved exactly as written.
3. Optional later channels and a possible monthly subscription are
   evaluated only after the one-time launch is stable. Perpetual keys are
   honored regardless.
4. Play declaration research in parallel; list only if approved.
   Sideload-first remains the plan until then.

## Demo video

The final 5-minute script lives at `listing/DEMO-SCRIPT.md` (timestamps,
shots, narration, proof points, Free/Pro moment, pill pause, owner
interrupt, autonomy lease, $30/free-core end card). Record on a real
phone; no staged emulator footage for the phone segments, and no private
data on screen.

## First-sale path

1. **Audience first:** agent builders already wiring MCP tools — they feel
   the "agent can't touch my phone" gap daily and tolerate sideloading.
2. **Free core as the demo:** eyes, basic hands, and the consent
   architecture are visible in the free tier so trust builds before money.
3. **Pro unlock = autonomy and power:** lease, event-loop hooks, elevated,
   macros, advanced multitouch, file write-side verbs, app management —
   $30 one-time via Gumroad, key delivered for offline activation.
4. **Proof loop:** demo video plus anonymized receipts (batch timings,
   pill-zone refusal, interrupt) in every listing; no inflated claims.
5. **Feedback gate:** early buyers get direct support; their device quirks
   become the compatibility list before any wider push. The exact support
   promise is still marked decision owed in the Gumroad draft.
