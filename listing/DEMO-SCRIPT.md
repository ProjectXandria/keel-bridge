# KEEL Bridge — Demo Video Script (5 minutes, staged)

> Final script for recording on a real phone. Not yet recorded. No
> private data on screen: use a clean demo profile or demo apps, hide
> notifications, and never show tokens, tailnet addresses, or license
> keys. Preview renders in `previews/` are not a substitute for this
> footage.

**Format:** phone screen capture plus a terminal window. Captions on.
Version visible in-app: v1.0.0-beta.2. Port shown only as 8778 if shown
at all; token values blurred.

## 0:00–0:30 — Hook: the pause button the agent cannot tap

- **Shot:** Phone in hand, agent mid-task in a demo app, guard pill
  visible. Owner thumb taps Pause. Agent halts. Owner scrolls normally.
- **Narration:** "My AI agent can drive my phone. I can stop it with my
  thumb, and it physically cannot stop me stopping it. This is KEEL
  Bridge."
- **Proof point:** Pause lands instantly; hands verbs refuse while
  paused. On-screen caption: "Guard pill: owner finger only."

## 0:30–1:15 — Mock quickstart: build before you touch a phone

- **Shot:** Terminal. Start the mock bridge on port 8765, run one Python
  SDK call (`ping`, then `ui`), then one MCP tool call.
- **Narration:** "Developers start here. The mock bridge simulates the
  phone API on your computer. The SDKs, the MCP server, the schemas, and
  the mock are all free. The mock uses port 8765 locally; the real app
  listens on 8778."
- **Proof point:** Real JSON responses on screen, first call in under a
  minute from a clean terminal.

## 1:15–2:15 — Real phone: eyes and basic hands (Free)

- **Shot:** Split view, terminal beside phone. Pair over Tailscale
  (address blurred). Agent reads the UI tree, launches a demo app,
  click-by-text opens an item, types a short note, swipes back.
- **Narration:** "Now the real phone, free tier. The agent sees labeled
  UI nodes and screen frames. It taps, types, and launches apps over
  Tailscale. No root, no cable, no cloud phone. This is my phone, with
  my apps, and I am holding the pause button the whole time."
- **Proof point:** UI tree nodes highlight the element about to be
  tapped; each action verified on screen before the next.

## 2:15–2:45 — The Free/Pro line, stated plainly

- **Shot:** In-app Pro panel (preview render may be shown as a labeled
  still if the live panel is not camera-ready; say so on screen). Free
  column and Pro column visible. Paste a demo key (value blurred),
  Pro unlocks.
- **Narration:** "The free core covers pairing, eyes, basic hands, the
  guard pill, owner interrupt, notification reading, and file reading.
  Pro is thirty dollars, one time. It unlocks autonomy, elevated
  categories, macros, advanced multitouch, file writing, and app
  management. The key verifies offline on the phone. No account, no
  license server, no phone-home. Safety is never the paid tier."
- **Proof point:** Key activation succeeds with the phone in airplane
  mode for the activation moment, then connectivity restored. Caption:
  "Offline ECDSA key. One-time keys are perpetual."

## 2:45–3:30 — Pill pause and the pill-zone refusal

- **Shot:** Agent driving again. Owner taps Pause, uses the phone,
  taps Start, agent resumes. Then instruct the agent to tap the pill
  itself; show the `pill_zone` refusal in the terminal.
- **Narration:** "Pause is mine. Start is mine. And when the agent is
  told to tap the pill itself, the phone refuses the gesture before it
  runs. That refusal is enforced in the app, not left to agent
  discipline."
- **Proof point:** `pill_zone` error visible; pill does not move or
  toggle under agent gestures.

## 3:30–4:15 — Owner interrupt mid-batch

- **Shot:** Client-side SDK batch running a multi-step task (step list
  visible in terminal). Owner holds push-to-talk on the pill cluster:
  "Stop. Do the other thing instead." Batch stops before the next step.
  Repeat briefly with the text compose button.
- **Narration:** "I can interrupt mid-task by voice or text from the
  pill. The batch stops cleanly before its next step, and while I am
  composing, hands verbs refuse. The batch helper runs on my computer;
  there is no batch endpoint on the phone to abuse."
- **Proof point:** Batch log shows the stop between steps, with the
  owner message recorded as the reason.

## 4:15–4:45 — Autonomy lease (Pro), with an expiry

- **Shot:** Owner flips the physical autonomy toggle in the app, picks a
  short lease and monitor mode, allowlist shows one demo app (list
  started empty; owner added it). Agent observes and drafts, sends
  nothing. Lease timer counts down and expires; autonomy turns itself
  off. Show `autonomy-stop` from the terminal working without any Pro
  prompt.
- **Narration:** "Pro autonomy still starts with my finger, never from
  the network. The allowlist started empty; I chose what goes on it.
  The lease expires on its own. And stopping is always free."
- **Proof point:** Monitor mode drafts without sending; expiry visibly
  ends the session; stop verb succeeds.

## 4:45–5:00 — End card

- **Shot:** Pin logo mark on obsidian. Text card, held for a full read.
- **On-screen text:**
  - "KEEL Bridge — public beta v1.0.0-beta.2"
  - "Free core. Pro $30 one-time. One-time keys stay perpetual."
  - "Android only. Sideload install. Tailscale or LAN."
  - "Your phone. Your thumb. Your call."
  - Link placeholder: `[listing URL — add only after exact approval]`
- **Narration:** "Free core, Pro thirty dollars one time, Android only.
  Your phone, your thumb, your call."

## Recording checklist

- [ ] Real phone, beta v1.0.0-beta.2, port 8778, version visible
- [ ] Demo apps and demo data only; notifications silenced
- [ ] Tokens, addresses, and license key values blurred or off screen
- [ ] Captions burned in or uploaded; narration matches this script
- [ ] Airplane-mode activation moment rehearsed so it reads clearly
- [ ] End card link added only after the listing is approved exactly
