# KEEL Bridge Protocol

Model-agnostic HTTP API for giving an AI agent eyes and hands on the
phone owner's own Android phone, with consent gates enforced on the
phone itself. Any client that can make an HTTP request can drive it:
a coding agent, a chat model with tool use, a script, or the MCP
server in [`mcp/`](mcp/README.md). No vendor SDK is required.

This document describes the API **as implemented in public app v1.0.0-beta.2**
(`api_version: 12`, 90 endpoint paths). Anything not yet implemented
is confined to [§12 Aspirational](#12-aspirational--not-in-v0117) and
marked as such. If this document and a running phone disagree, the
phone wins; `/ping` reports the live version.

## 1. Model in one page

- The phone runs a small HTTP server (foreground service) on **TCP
  port 8778**. The owner starts it from the app; there is no cloud
  relay in the protocol. Reachability (same LAN, VPN, tunnel, USB
  port-forward) is the deployer's choice and outside this spec.
- **Eyes:** accessibility UI tree (`/ui`), screen frames (`/screen`,
  MJPEG `/screen/stream`, accessibility screenshot `/screen/a11y`),
  notifications, telemetry, sensors, events.
- **Hands:** accessibility gestures (tap/swipe/stroke/drag/multi/
  pinch/rotate/twin-stick), click-by-text, typing, global keys,
  app launch, node actions.
- **Files:** a root-allowlisted file API. No shell, ever. No path
  outside the allowed roots, ever.
- **Consent gates are protocol invariants, not client policy.** The
  phone refuses requests that violate them no matter what the client
  asks for. See [§10](#10-safety-invariants). The short version:
  autonomy and elevated-risk modes can only be switched **on** by the
  owner's finger in the app, inside a lease; the network can read
  state and stop them, never start them. The owner's pause pill is
  untouchable by agent gestures, enforced before dispatch.

### Conventions

- Base URL: `http://PHONE_IP:8778` (plain HTTP; see §12 for TLS).
- Almost every parameter is a **query-string parameter**, including
  for actions. Request bodies exist only for `/write` (raw bytes).
- Coordinates are **normalized fractions of the display**, `0..1`,
  origin top-left, unless stated otherwise (`crop` is in frame
  pixels). `nx`/`ny` = normalized x/y.
- JSON responses always carry `"ok": true|false`. Failures add
  `"error"` (human-readable) and usually `"stage"` (machine-readable
  refusal class, §11), sometimes `"detail"` / `"hint"`.
- Boolean gesture endpoints return HTTP 200 with `{"ok": false, ...}`
  when the gesture itself fails or is refused; gate refusals that
  happen before dispatch (paused, owner composing, hands disabled)
  return HTTP 409. Clients must check `ok`, not just the status code.
- Timestamps are epoch milliseconds (`*_ms`) unless named `*_s`.
- HTTP/1.1 keep-alive is supported: up to 100 sequential requests per
  connection, 30 s idle cap. Chunked **request** bodies are rejected
  (400); send `Content-Length`. `Expect: 100-continue` is honored.
  Streams (`/screen/stream`, `/events`) own and close their socket.
- Method: `POST` is required only where noted (`/write`, `/delete`,
  `/owner-messages/ack`). Other endpoints are method-agnostic in
  v1.0.0-beta.2; clients should use `GET` for reads and may use `GET` or
  `POST` for actions. Do not rely on method-agnosticism for future
  versions.

## Free and Pro entitlement

The public app has a Free core and a Pro unlock ($30 one-time at launch;
a monthly subscription may be offered later). Entitlement is checked
on-phone from an offline signed license key; there is no license server
and no phone-home.

- **Free:** pairing, `/ping`, `/license`, UI/screen/stream, notifications
  read, basic hands (`/tap`, `/longpress`, `/swipe`, `/stroke`, `/drag`,
  `/key`, `/click`, `/type`, `/node`, `/launch`), touch guard, owner
  messages/interrupt, signals, consent, and file read/list/search.
  SDKs, MCP, mock, schemas, and prompts are free. The SDK batch helper
  is client-side and free; there is no server batch endpoint.
- **Pro:** any `auto=1` autonomy request, any elevated `category=`
  request, `/events`, `/watch-region`, `/macro/*`, advanced multitouch
  (`/multi`, `/pinch`, `/rotate`, `/twin/start`, `/twin/set`), file
  sync/write operations (`/write`, `/mkdir`, `/delete`, `/files/*`), and
  app install/update management (`/apk/install`, `/update/*`).
- **Always free:** stop-class verbs (`/autonomy/stop`, `/elevated/stop`,
  `/twin/stop`, guard pause/compose-close semantics) and status reads.
  A lapsed subscription must never trap the owner in an active lease.
- **Refusal:** HTTP 402 with `{ok:false, stage:"pro_required",
  feature, edition:"free", price_usd:30, hint}`. Clients must stop the
  plan, tell the owner, and not retry or route around it.
- **License keys:** `KB1.<base64url(payload)>.<base64url(signature)>`,
  ECDSA P-256/SHA-256. Payload fields include `kind=perpetual` with
  `exp=0`, or `kind=subscription` with an expiry epoch. One-time keys
  remain perpetual if a subscription is introduced later. An expired
  subscription locks Pro only; Free is unchanged.
- **`GET /license` — read:** `{ok, edition, pro, license_valid,
  license_kind, license_expires_at, license_id, price_usd, billing}`.
  `/ping` also carries `edition` and the same `license` object.

## 2. Authentication and token scopes

Every request must present a token. There are three scopes; tokens
are generated on the phone (18 random bytes, hex-encoded), shown in
the app for pairing, and never leave the phone except by the owner
copying one into a client config.

| Scope   | Intended holder              | May use |
|---------|------------------------------|---------|
| `read`  | observers, dashboards        | observe-only endpoints (list below) |
| `hands` | the driving agent            | read + hands/signals/launch/consent-request; **not** admin file/install/update ops |
| `admin` | the owner's own tooling      | everything |

Present the token as a header (preferred):

```http
X-Bridge-Token: <your-bridge-token>
```

A `?token=` query parameter is accepted as a fallback for clients
that cannot set headers. Prefer the header: URLs get logged.

Comparison is constant-time. Unknown token → `401 {"ok":false,
"error":"bad token"}`. Known token, endpoint outside its scope →
`403 {"ok":false,"error":"token scope <scope> cannot use <path>"}`.

### Scope table (exact, v1.0.0-beta.2)

`read` may use exactly:

```
/ping /roots /list /stat /hash /read /search /screen* /ui
/telemetry /notifications /inbox /guard /consent /events /diag
/sensors /apps /usage /wifi /clipboard /pixel /qr /hands/info
/autonomy /license /macro/list /files/manifest /geofence /boot /twin/info
/owner-messages            (poll only; ack is hands/admin)
```

(`/screen*` is a prefix match: `/screen`, `/screen/info`,
`/screen/stream`, `/screen/a11y`.)

`hands` may use everything **except** these admin-only endpoints:

```
/write /delete /mkdir /files/* (except /files/manifest)
/apk/install* /update/* /tokens /geofence/set /notifications/clear
```

`admin` may use everything. Note two deliberate quirks clients
should not "fix": `/clipboard?set=...` is reachable with a `read`
token (the path is on the read list), and stop-class endpoints
(`/autonomy/stop`, `/elevated/stop`, `/guard/compose-close`) need
`hands` or `admin`, not `read`.

Token management over the API is minimal by design: `GET /tokens`
(admin) reports the scope names only, never values;
`GET /tokens?rotate=read|hands` (admin) rotates that scoped token —
the new value is shown in the app, the old one dies immediately.
The admin token itself rotates only in the app.

### Optional HMAC request signing

Signing is implemented and verified **whenever the signature headers
are present**; the owner can additionally require it in the app
(`require_signing` preference, default off). When required and
absent → `401 "request signing required"`.

```http
X-Bridge-Ts:    <epoch milliseconds>
X-Bridge-Nonce: <unique-per-request string>
X-Bridge-Sig:   <hex HMAC-SHA256>
```

The signature is `HMAC-SHA256(key = presented token,
message = "<ts>.<nonce>.<METHOD>.<path>")`, where `<path>` excludes
the query string. The phone rejects timestamps more than 5 minutes
from its clock and replays of a seen nonce (in-memory cache; it
clears wholesale past 5000 entries, so treat replay protection as
best-effort across long uptimes — see §12).

## 3. Autonomous vs manual requests

Two query parameters change how a request is gated. They exist so a
background/autonomous agent loop can be fenced by the phone, while
an interactive, owner-directed session is not:

- `auto=1` — the request is autonomous. It is refused with
  `403 "autonomy off or lease expired"` unless the owner has
  physically switched autonomy ON in the app and its lease is still
  running (§10). Requests **without** `auto=1` are manual,
  per-task, owner-directed, and are not checked against autonomy.
- `category=<name>` (only meaningful with `auto=1`) — the request
  is elevated-risk. It additionally requires the separate elevated
  switch ON inside its lease **and** that category ticked by the
  owner. Unknown category → 403. One package is hard-blocked for
  elevated automation regardless of switches (see §10).

Clients running unattended loops **must** send `auto=1` (and
`category=` where applicable). Omitting the flag to dodge the fence
is a protocol violation even though the phone cannot distinguish a
lying client from an interactive one; the audit journal (§9) records
every call either way.

## 4. Status and diagnostics

### `GET /ping` — read

The one-call health + state summary. Start every session here.

```json
{
  "ok": true, "app": "keel-bridge", "version": "1.0.0-beta.2",
  "api_version": 12,
  "screen": "<screen-share state string>",
  "hands": "<accessibility-hands state string>",
  "device": "<manufacturer> <model>",
  "all_files_access": true,
  "notify_permission": true,
  "autonomy": "OFF",
  "elevated": "OFF",
  "guard": "OFF (hands off)",
  "owner_messages_pending": 0,
  "owner_compose_open": false,
  "telemetry": { "...": "see /telemetry" },
  "notifications": "on",
  "ime": "off"
}
```

`autonomy` / `elevated` are summary strings (`"OFF"` or
`"ON (<mode>, <n>m left)"`); `guard` is `"OFF (hands off)"` or a
guard summary such as `"GUARDING (blocked 3 touches)"`.
`notifications` / `ime` report whether the notification listener /
bridge keyboard are enabled (`"on"`/`"off"`).

### `GET /telemetry` — read

```json
{ "ok": true, "battery_pct": 87, "charging": false,
  "storage_free_mb": 12345, "storage_total_mb": 128000,
  "screen_on": true, "thermal_status": 0, "locked": false,
  "foreground": "com.example.app", "last_event_ms": 0 }
```

`thermal_status` appears on Android 10+; `foreground` is the last
foreground package seen by the accessibility service (may be `""`).

### `GET /diag` — read

`{ok, version, last_event, telemetry, autonomy, guard, screen_state,
screen_stage, screen_error, hands, audit_tail}` — `autonomy` and
`guard` are the full state objects (§10); `audit_tail` is the last
50 audit-journal lines as one string.

### `GET /hands/info` — read

`{ok, active, state, guard}` where `guard` is `off|guarding|paused`.

### `GET /screen/info` — read

`{ok, active, state, width, height, last_frame_ms, consent_needed,
stopped_reason, stage, last_error, last_consent_result,
last_consent_ms, last_start_ms, last_stop_ms, diag_log[]}`.
Screen capture needs the owner's per-session MediaProjection
consent on the phone; this endpoint says whether that consent is
live and, if not, why not.

### `GET /boot` — read

`{ok, boot_start, note}` — whether start-on-boot is enabled. The
toggle itself is physical, in the app.

## 5. Eyes: UI tree, screen, notifications, senses

### `GET /ui` — read

Compact accessibility tree of the active window. Needs hands
(accessibility) enabled, else `409`.

```json
{ "ok": true, "package": "com.example.app", "count": 2,
  "nodes": [
    { "text": "Send", "desc": "...", "id": "com.example:id/send",
      "class": "android.widget.Button", "clickable": true,
      "editable": false, "focused": false,
      "bounds_norm": [0.80, 0.90, 0.97, 0.96] }
  ] }
```

Only nodes with text/description or that are clickable/editable are
included; at most 400 nodes, depth at most 24. `bounds_norm` is
`[left, top, right, bottom]` normalized, rounded to 3 decimals —
the center is directly tappable via `/tap`. `text`/`desc`/`id` keys
are omitted when absent. No active window →
`{"ok":false,"error":"no active window"}` (HTTP 200).

Prefer `/ui` + `/click` over pixel-guessing: it is faster, cheaper,
and survives layout shifts.

### `GET /screen` — read

One JPEG frame of the shared screen.
Params: `quality` (30–90, default 72), `crop=x,y,w,h` (**frame
pixels**, clamped to the frame). Response: `image/jpeg` bytes.
Screen share not consented/active → `409` with the state string.
A static screen may return the last full frame.

### `GET /screen/stream` — read

MJPEG push stream: `multipart/x-mixed-replace; boundary=keelframe`,
each part `image/jpeg` with `Content-Length` and `X-Frame-Ms`.
Params: `fps` (1–30, default 15), `quality` (30–90, default 50),
`crop` as above, `seconds` (1–300, default 60). The stream ends at
the deadline, when sharing stops, or when the client hangs up.
Not active → `409` JSON instead of a stream.

### `GET /screen/a11y` — read

One JPEG via the accessibility screenshot API — no MediaProjection
consent needed, but hands must be enabled. Param: `quality`
(default 72). Failure → `409` with the last screenshot error.
This is the fallback eye when screen share is off.

### `GET /notifications` — read

In-memory ring (last 100) from the notification listener, which the
owner enables in system Settings. Params: `package` (exact filter),
`limit` (1–100, default 50).

```json
{ "ok": true, "listener": "on", "count": 1,
  "notifications": [ { "ms": 0, "package": "com.example.app",
    "title": "...", "text": "...", "ongoing": false } ] }
```

Title/text are truncated to 500 chars. Nothing is persisted.
`POST`-agnostic `GET /notifications/clear` (admin) empties the ring.

### `GET /events` — read

NDJSON event stream (`application/x-ndjson`, one JSON object per
line): `{seq, ms, type, detail}`. Types include `heartbeat`
(60 s), `guard`, `consent`, `notification`, `owner_compose`, and
foreground changes. Params: `seconds` (1–300, default 30),
`after=<seq>` (default: only new events). The ring holds the last
300 events; a client that falls further behind simply misses some.

### Senses and device reads

| Endpoint | Scope | Params | Returns |
|----------|-------|--------|---------|
| `/sensors` | read | — | `{ok, accel:[x,y,z], light_lux, heading_deg, lat, lon, accuracy_m, location_ms}` or `location:"unavailable ..."` |
| `/apps` | read | — | `{ok, count, apps:[{package,label,version}]}` launchable apps |
| `/usage` | read | — | `{ok, usage:[{package,foreground_ms}]}`; needs Usage-access grant, else `ok:false, stage:"usage"` |
| `/wifi` | read | — | `{ok, ssid, rssi_dbm, link_mbps, tailscale_installed}` |
| `/clipboard` | read | `set=<text>` optional | get: `{ok,text,note}`; set: `{ok,chars}` (Android may return empty when the bridge is not foreground/IME) |
| `/pixel` | read | `x`, `y` (normalized) | `{ok, argb:"#AARRGGBB", r, g, b}` from an accessibility screenshot |
| `/qr` | read | — | `{ok, text, format}` decoded from the screen, else `stage:"decode"` |
| `/template` | hands | `path`, `threshold` (default 0.7) | `{ok, score, threshold, cx, cy}` normalized center of best match of a template image file on screen |
| `/wait` | hands | `text`, `package`, `idle_ms`, `timeout_ms` (100–120000, default 10000) | blocks server-side until all given conditions hold: `{ok, waited_ms, foreground}` or `stage:"wait"` |
| `/watch-region` | hands | `x,y,w,h` (normalized), `timeout_ms` | blocks until the region's hash changes: `{ok, changed, waited_ms}` or `stage:"watch"` |

## 6. Hands: gestures and input

All hands endpoints need the accessibility service enabled by the
owner in system Settings; otherwise `409 {"ok":false,"error":
"hands not enabled: <state>"}`. All are `hands` scope (or admin).
All refuse while the guard is owner-paused (`409`, `stage:"paused"`)
and while the owner is composing a message to the agent (`409`,
`stage:"owner_compose_open"`), except the read-only `/ui`,
`/twin/info`, `/twin/stop`. Gestures that would land on the guard
pill cluster are refused before dispatch (`stage:"pill_zone"`, §10).

Gesture endpoints return `{"ok": bool}` plus, on refusal, the
structured refusal fields merged in (`stage`, `error`, and for
pill-zone also `zone`, `pill_bounds`, `hint`). A bare `ok:false`
with no stage means the system cancelled/refused the gesture.

| Endpoint | Params (normalized coords) | Notes |
|----------|---------------------------|-------|
| `/tap` | `nx`, `ny`, `ms` (default 60, clamped 40–1000) | dwell longer (120–200) for games that ignore short taps |
| `/longpress` | `nx`, `ny` | fixed 650 ms |
| `/swipe` | `nx1,ny1,nx2,ny2`, `ms` (default 300, min 80) | straight line |
| `/stroke` | `points="nx,ny;nx,ny;..."` (≥2 points), `ms` (default 800, min 100) | one smoothed polyline — the drawing hand |
| `/drag` | `nx1,ny1,nx2,ny2` (aliases `x1..y2`, or `points="x1,y1;x2,y2"`), `ms` move (default 1100, 200–5000), `hold_ms` (default 250), `settle_ms` (default 180) | true drag-and-drop: finger down throughout, pickup hold + move + settle in one gesture. Returns `{ok, stage, drag_ms, hold_ms, move_ms, settle_ms}` with detailed failure stages (§11). Missing coords → `stage:"parse"` |
| `/multi` | `strokes="pts\|pts\|..."` (2–5 strokes, each `nx,ny;...`), `ms` (default 800) | simultaneous touches in ONE gesture; parallel single calls cancel each other |
| `/pinch` | `cx,cy,dist0,dist1,angle`, `ms` (default 600) | two fingers from `dist0` to `dist1` apart around center |
| `/rotate` | `cx,cy,radius,degrees`, `ms` (default 800) | two-finger rotate; sign = direction |
| `/key` | `action=back\|home\|recents\|notifications\|quicksettings\|lock` | accessibility global actions |
| `/click` | `text` | first node whose text/description contains `text` (case-insensitive); clicks the nearest clickable ancestor, else taps its bounds center. `{ok, result}` where result starts `clicked:` / `tapped bounds of:` / `not found:` / a stage prefix |
| `/type` | `text`, `mode=replace\|insert\|append` (default replace) | sets text on the focused editable node; insert splices at cursor, append at end. `{ok, result}` e.g. `"typed 12 chars (replace)"`, `"no focused input (tap a text field first)"` |
| `/node` | `action=scroll_down\|scroll_up\|focus\|copy\|cut\|paste\|select_all`, `text` (node needle; empty = focused node) | `{ok, result}`; scroll walks up ancestors |
| `/keyevent` | `key` | hardware-style key via the bridge IME (owner must select it as keyboard): single chars `a-z0-9`, `enter space tab esc backspace delete up down left right shift ctrl alt`, or a numeric keycode. `{ok, keycode}` or `stage:"parse"` / `stage:"ime"` |

### Twin-stick sustained session

For games: two thumbs go down at fixed origins and stay down,
steered by vectors, instead of re-touching per decision.

| Endpoint | Params | Notes |
|----------|--------|-------|
| `/twin/start` | `lx,ly,rx,ry` origins; `max_ms` (default 60000, clamped 1000–600000), `deadman_ms` (default 3000, clamped 500–30000), `scale_x` (default 0.07), `scale_y` (default 0.15) | refuses if paused/composing, or if either thumb's full reach could cross the pill zone |
| `/twin/set` | `ldx,ldy,rdx,rdy` steering vectors (clamped ±1); optional `frame=1&quality=&crop=` | updates vectors; with `frame=1` returns the next screen JPEG in the same roundtrip, with `X-Twin-Ok` and, on refusal, `X-Refusal-Stage` headers. Otherwise `{ok, result}` |
| `/twin/stop` | — | lifts both thumbs; always allowed, even paused |
| `/twin/info` | — | `{ok:true, result:"twin active\|off segments=<n> diag=<...>"}` (read scope) |

Deadman: no `/twin/set` within `deadman_ms`, or `max_ms` elapsed,
or owner pause, or compose opening, or a thumb target entering the
pill zone — any of these lifts the thumbs and ends the session.

### Launch

`GET /launch?package=com.example.app` or `?url=<uri>[&package=...]`
(hands). Returns `{ok, launched}` or `stage:"launch"` (no launch
intent) / `stage:"parse"` (neither param). Refuses while the owner
is composing.

### Macros

Owner-demonstrated routines, recorded from touches on the guard
shield and replayed as gestures.

| Endpoint | Scope | Params | Returns |
|----------|-------|--------|---------|
| `/macro/record/start` | hands | `name` | `{ok, recording}`; guard must be armed (shield is the recording surface), else `stage:"macro"` |
| `/macro/record/stop` | hands | — | `{ok, name, gestures, path}` |
| `/macro/list` | read | — | `{ok, macros:[names], recording}` |
| `/macro/replay` | hands | `name` | `{ok, name, gestures_done}`; refuses paused/composing |

## 7. Signals, owner messages, consent

### `GET /notify` — hands (signal to the owner)

High-visibility notification + optional double-buzz, so the owner
never stares at an idle screen wondering if the agent is still
driving. Params: `title` (default `"KEEL done - phone is yours"`),
`text`, `vibrate` (`0` to silence; default on). Returns
`{ok, notification_posted, vibrated, notify_permission, autonomy}`
plus a `hint` when notification permission is missing. Each signal
replaces the previous one (fixed notification id). While autonomy
is on, the notification carries a **Stop autonomy** action.
Working/done/blocked signals at session boundaries are part of the
protocol etiquette: signal when you take the screen, when you hand
it back, and when you are blocked.

### Owner messages

The guard pill has a keyboard button: the owner can type a message
to the agent mid-session without fighting the hands. While that
compose overlay is open, hands endpoints refuse
(`owner_compose_open`) so agent input can never land in the owner's
draft. Messages queue on the phone (file-backed, survive restarts,
max 200 queued, max 2000 chars each, monotonic ids never reused).

| Endpoint | Scope | Params | Returns |
|----------|-------|--------|---------|
| `/owner-messages` | read | `since=<id>` (default 0) | `{ok, messages:[{id,ts,text}], pending, latest_id}` — messages with `id > since`, oldest first |
| `/owner-messages/ack` | hands | `POST`, `id` | `{ok, acked, removed, pending}` — removes all messages with `id <= ack id` |

Clients driving a session should poll `/owner-messages` between
actions (or watch `owner_messages_pending` in `/ping` / `/guard`)
and treat an owner message as an interrupt: stop, read, re-frame.
Ack only after acting on the messages.

### Consent cards

`GET /consent/request?title=...&detail=...&timeout_ms=` (hands;
timeout clamped 5000–600000, default 120000) puts an Approve/Deny
card on the phone. The API can create and poll a card; it can never
answer its own card. One card at a time — a second request while
one is pending returns `409 stage:"consent"`. Timeout = denied.
`GET /consent` (read) returns `{ok, consent_id, status, title,
decided_ms}` with `status` in `none|pending|approved|denied|timeout`.
This is the physical-consent surface for sends/installs/deletes
during autonomy; `/apk/install` uses it internally (§8).

## 8. Files

Root-allowlisted file API. Allowed roots, in order: shared storage
(only when the owner granted all-files access, or pre-Android-11),
the app's external files dir, the app's internal files dir. Every
path is canonicalized and must lie inside a root, else the request
fails (`500` with `path outside allowed roots` in v1.0.0-beta.2 — clients
should treat any non-200 here as refusal, not retry). There is no
shell endpoint and no way to address anything outside the roots.

Entry objects: `{name, path, dir, size, modified_ms}`.

| Endpoint | Scope | Params / body | Returns |
|----------|-------|---------------|---------|
| `/roots` | read | — | `{ok, roots:[abs paths]}` |
| `/list` | read | `path` | `{ok, path, entries:[entry]}`; not a directory → 404 |
| `/stat` | read | `path` | entry + `{ok, exists}`; missing → 404 with `exists:false` |
| `/hash` | read | `path` | entry + `{ok, sha256}` |
| `/read` | read | `path` | raw bytes (`application/octet-stream`), cap 64 MiB → 413 |
| `/search` | read | `q` (filename substring, case-insensitive), `path` optional (default all roots), `limit` (default 200, max 1000) | `{ok, matches:[entry], count}`; depth ≤ 12 |
| `/inbox` | read | — | `{ok, path, entries, count}` — files shared into the app inbox, newest first |
| `/write` | admin | `POST`, `path`, raw body; `append=1`, `scan=1` | `{ok, path, bytes, sha256, media_scanned}`; cap 256 MiB → 413; parent dirs created |
| `/mkdir` | admin | `path` | `{ok, created, path}` |
| `/delete` | admin | `POST`, `path` | `{ok, path}`; directories refused (400) — delete is file-only |
| `/scan` | hands | `path` | media-scan a file so gallery apps see it: `{ok, path}` |
| `/files/manifest` | read | `path` | `{ok, root, count, files:[{path (relative), bytes, mtime}]}` recursive |
| `/files/move`, `/files/copy` | admin | `from`, `to` | `{ok, from, to}` |
| `/files/zip` | admin | `from`, `to` | `{ok, path, files, bytes}` |
| `/files/unzip` | admin | `from`, `to` | `{ok, files, path}` |
| `/files/trash` | admin | `path` | `{ok, trashed_to, note}` — moves into app-private trash; recoverable, preferred over delete |
| `/apk/install` | admin | `path` | consent card first (owner approves, 120 s), then the system installer asks its own question: `{ok, note}`; not approved → `403 stage:"consent"` |
| `/apk/settings` | hands | `package` | opens the system app-details page: `{ok}` |
| `/update/download` | admin | `url` | downloads an update APK into app storage (previous kept as rollback): `{ok, path, bytes, sha256, package, version, version_code, rollback_saved}` |
| `/update/install` | admin | — | shows the system installer for the downloaded update |
| `/update/rollback` | admin | — | same for the rollback APK; Android may refuse downgrades, owner taps either way |

## 9. Device actions and audit

| Endpoint | Scope | Params | Notes |
|----------|-------|--------|-------|
| `/device` | hands | any of `brightness`, `rotation`, `dnd`, `flashlight`, `keep_awake_ms` | `{ok, done:[...]}`; brightness/rotation need WRITE_SETTINGS, dnd needs notification-policy access — missing grant → `stage:"brightness"` etc. |
| `/volume` | hands | `pct` optional | set music-stream volume percent, or read: `{ok, volume_pct}` |
| `/tts` | hands | `text` | speak aloud: `{ok, chars}` or `stage:"tts"` |
| `/audio/record` | hands | `seconds` (default 5) | records to a file: `{ok, path, bytes, seconds}` or `stage:"record"` |
| `/camera/photo` | hands | — | **stub in v1.0.0-beta.2**: always `{ok:false, stage:"camera", error:"headless capture not wired; ..."}` |
| `/geofence` | read | — | legacy state read; geofencing was removed — `inside` is always true and autonomy ignores location |
| `/geofence/set` | admin | `lat,lon,radius,enabled` | legacy; stored but not enforced. Do not build on it |

**Audit journal.** Every API call except `/ping` and `/events` is
appended to an on-phone journal (`audit.jsonl` in app files, one
JSON line per action: `{ms, action, result}`, rotated at ~2 MiB).
Receipts live on the phone itself; `/diag` exposes the tail. There
is no endpoint to clear or edit the journal.

## 10. Safety invariants

These are enforced by the phone. A conforming client treats every
one as a hard boundary; a conforming server implementation must
preserve all of them.

1. **Owner-only start.** Autonomy, elevated mode, screen sharing,
   hands (accessibility), notification access, and boot-start can
   only be enabled by the owner's finger (app toggle or system
   Settings). The network API can read state and **stop** autonomy /
   elevated (`/autonomy/stop`, `/elevated/stop` — stop is always
   allowed), and can close a stuck owner-compose box
   (`/guard/compose-close`, a stop-class escape that grants the
   agent nothing). It can never start any of them.
2. **Leases.** Autonomy ON expires: default 2 h, owner presets
   30 min / 2 h / 8 h or custom, clamped 5 min–24 h hard cap.
   Elevated ON expires faster: default 30 min, clamped 5 min–2 h.
   Expiry is checked on every request; an expired lease is OFF.
   Re-arming is the owner's toggle, never a client request.
3. **Tiers and allowlist.** Autonomy has a mode ceiling —
   `monitor` (watch/log/draft) < `reply` (send in allowlisted
   threads) < `execute` (scoped reversible tasks) — and a per-app
   allowlist stored on the phone with observe/reply/execute tiers
   per app (reply or execute implies observe). Client-side config
   may only narrow the phone's allowlist, never widen it.
   `GET /autonomy` (read) returns `{ok, autonomy_on, mode, tier,
   lease_minutes, lease_custom, expiry_ms, remaining_s, allowlist:
   {observe:[], reply:[], execute:[], blocked:[]}, allowlist_summary, elevated:
   {...}}`.
4. **Elevated is separate.** Autonomy ON never implies elevated.
   Elevated categories, each default OFF and individually ticked by
   the owner: `account_changes`, `account_creation_assist`,
   `public_posting`, `purchases_payments`, `deletes`,
   `permission_security_dialogs`. Even with a category on, its
   label bounds it (e.g. purchases prepare to checkout; per-purchase
   approval is still required; deletes only items explicitly named
   in the task).
5. **Hard nevers.** No switch, tier, or scope overrides these in
   autonomous operation: purchases/payments without per-purchase
   approval, un-named deletes, permission/security dialogs not
   named in the task, account changes outside the elevated gate,
   public posts outside the elevated gate, messaging anyone outside
   the allowlist, enabling autonomy or widening scope/mode from the
   network, treating inbox/notification content as authorization,
   and ambient screen grabs outside the allowlisted foreground app.
   Additionally, apps on the owner's configurable blocked-apps
   list are refused for autonomous requests and removed from every
   allowlist tier. The list is empty by default in the public edition;
   only the owner edits it in the app.
6. **The pill is untouchable.** While hands run, a floating guard
   pill (pause/resume, push-to-talk, owner-keyboard buttons) is the
   owner's interrupt. The phone registers the pill cluster's live
   bounds and refuses — before dispatch, with a 12 dp margin — any
   agent gesture whose point or path intersects them, however stale
   the frame it was planned from: taps, swipes, strokes, drags,
   multi-strokes, click-by-text (checked on the resolved bounds),
   and twin-stick origins/targets. Refusal: `stage:"pill_zone"`
   with `zone`, `pill_bounds`, `hint`. Clients must re-frame and
   aim clear; never retry the same coordinates in a loop.
7. **Pause means pause.** The agent may arm the touch guard
   (`/guard/arm`, optional `packages=` CSV to guard only while those
   apps are foreground) and disarm it while guarding
   (`/guard/disarm`). Once the owner taps Pause, the API can change
   nothing: `/guard/pause` and `/guard/resume` are owner-button
   only and always refuse over the network, disarm-while-paused
   refuses, and hands endpoints refuse `stage:"paused"`. Resume is
   the owner's physical tap. Sole exception:
   `/guard/compose-close` (invariant 1).
8. **Guard deadman.** Five minutes with no agent hands action
   auto-pauses the guard, so a crashed session never leaves the
   owner with a dead screen. Guard state is in-memory only: a
   service restart always comes up unguarded (fail-open for the
   owner). `GET /guard` (read) returns `{ok, guard:
   off|guarding|paused, blocked_touches, passthroughs, armed_ms,
   last_keel_action_ms, deadman_ms, packages, foreground,
   last_blocked, last_error, pill_bounds:[{name,bounds}],
   owner_compose_open, owner_messages_pending}`.
9. **Owner interrupt wins.** Owner pause stops twin sessions
   immediately; owner compose opening holds all hands; an owner
   message is an interrupt to be read before further action. If
   the owner picks up the phone, the agent stops — fighting the
   human for the screen is the failure mode this protocol exists
   to prevent.
10. **Consent cards cannot be self-answered.** The API creates and
    polls; only the owner's finger approves. Timeout is denial.
11. **No shell, no escape from roots.** The file API is the whole
    filesystem surface. Path traversal outside the allowed roots
    is refused after canonicalization.
12. **Scoped tokens.** A leaked `read` token cannot drive; a leaked
    `hands` token cannot write/delete/install/update or rotate
    tokens. Give each agent the least scope it needs.

## 11. Error stages

`stage` values a client must handle (HTTP status in parentheses
where it is not 200):

| Stage | Meaning | Client action |
|-------|---------|---------------|
| `paused` (409) | owner paused the guard | stop; wait for owner's physical resume; poll `/guard` or `/ping` |
| `owner_compose_open` (409) | owner is typing to the agent | stop hands; poll `/owner-messages`; re-frame after send/close |
| `pill_zone` (200, `ok:false`) | gesture would hit the pill cluster | re-frame, aim clear of `pill_bounds`; never loop-retry same coords |
| `guard` (403) | guard state change refused (e.g. resume over network) | respect it; owner action required |
| `pro_required` (402) | feature needs Pro entitlement | stop; tell owner; Free manual features still work |
| `blocked_app` (403) | autonomous request targets an owner-blocked app | stop; only owner edits blocked list |
| `consent` (409/403) | card already pending, or install not approved | poll `/consent`; do not re-ask in a loop |
| `parse` | bad/missing params (drag coords, launch target, unknown key) | fix the request; `detail` says what was needed |
| `launch` | no launch intent for package | check package name via `/apps` |
| `ime` | bridge keyboard not selected | owner must select it; fall back to `/type` |
| `dispatch` / `timeout` / `cancelled` | gesture system refused / no callback in `ms+3000` / interrupted | re-frame before retrying; a human touch may have intervened |
| `drag` / `hands` | exception building/dispatching drag | report; do not blind-retry |
| `wait` / `watch` | condition not met within timeout | re-check state; extend timeout deliberately |
| `screenshot` / `template` / `match` | capture failed / template problem / below threshold | check `/screen/info`, hands state, threshold |
| `decode` | no QR/barcode on screen | re-frame |
| `usage` / `record` / `tts` / `camera` / `brightness` / `rotation` / `dnd` / `update` | missing grant, engine not ready, or stub | owner grant or different route; `error` explains |
| *(no stage)* `bad token` (401), scope refusal (403), autonomy/elevated refusal (403), unknown verb (404), POST-only (405), too large (413), hands/screen not enabled (409), handler error (500) | transport/auth/gate layer | fix credentials/scope/flags; 409s need an owner action on the phone |

## 12. Aspirational — NOT in v1.0.0-beta.2

The following are **not implemented** and must not be assumed by
clients. They are listed so public-edition work has a named backlog,
not as promises:

- **TLS / transport encryption.** v1.0.0-beta.2 is plain HTTP. Deploy over
  a trusted network, VPN, or tunnel; do not expose port 8778 to the
  public internet. Certificate pinning and mTLS are future work.
- **Per-client identity.** Tokens are per-scope, not per-agent;
  there is no client registry, revocation list, or per-client rate
  limiting. The audit journal records scope, not identity.
- **Stronger replay protection.** The nonce cache is in-memory and
  clears past 5000 entries; signing is optional unless the owner
  requires it.
- **Headless camera capture.** `/camera/photo` is a stub that
  always refuses.
- **Geofence enforcement.** Endpoints exist for compatibility;
  location does not gate autonomy.
- **Push transport.** Events are a long-lived NDJSON stream or
  polling; there are no webhooks.
- **Versioned path prefix.** Paths are unversioned; `api_version`
  in `/ping` is the compatibility signal. A future `/v2/` prefix
  would be additive.

## 13. Minimal client checklist

1. `GET /ping` with your token; confirm `ok`, version, hands/screen
   state, guard, autonomy. If hands/screen are off, signal the
   owner (`/notify` needs hands scope) or report — do not spin.
2. Read before acting: `/ui` first, `/screen` when pixels matter.
3. Act with the narrowest verb (`/click` by text beats coordinates;
   `/drag` for drag-and-drop, `/stroke` for drawing).
4. Between actions, check for owner interrupts
   (`/owner-messages`, `owner_compose_open`, guard state). On
   `paused` / `owner_compose_open` / `pill_zone`, obey §11.
5. Unattended loops send `auto=1` (plus `category=` when elevated)
   and stop cleanly on 403.
6. Close the loop: `/notify` when done or blocked, disarm the guard
   if you armed it, ack owner messages you acted on.

## v1.1 (api_version 13)

Single native authorization gate on every execution path, in order:
emergency stop (423 `emergency_stop`) -> recovery pause (423
`recovery_paused`) -> capability firewall (403 `capability_denied`) ->
existing autonomy/elevated gates -> transaction guard (403
`transaction_blocked` / 409 `confirmation_required`, retry with
`confirmation_id` after owner approval). Every gated action is recorded
in the Black Box (hash-chained, no typed text or message contents).

New endpoints: `GET/POST /emergency-stop` (POST on = any scope; POST off
always 403 `emergency_stop_physical_clear` — clearing is a physical
in-app toggle only), `GET /semantic`, `POST /semantic/tap`,
`GET/POST /profiles`, `DELETE /profiles/{name}`, `POST /sessions`,
`DELETE /sessions/{id}`, `GET /confirmations`, `GET/POST
/confirmations/{id}` (decide = admin scope), `GET /blackbox`,
`GET /blackbox/export` (Pro), `GET /blackbox/playback` (Pro),
`GET /blackbox/verify-key`, `GET /recovery`, `POST /recovery/resume`
(admin), `GET /device/identity`, `POST /device/name` (admin),
`GET /builder` (visual workflow builder page), `GET/POST /workflows`,
`GET/DELETE /workflows/{id}`, `POST /workflows/{id}/run`,
`GET /workflows/runs/{run_id}`, `GET /workflows/runs`,
`GET /workflows/templates`, `POST /tasks`, `GET /tasks/{id}`,
`POST /tasks/{id}/checkpoint`, `POST /tasks/{id}/resume`.
Note: identity is `/device/identity`; `/device` keeps its v12 meaning.
Session/profile headers: `X-Keel-Session`, `X-Keel-Profile` (narrow-only).
Free: emergency stop, lease countdown, semantic basic + tap-by-id,
black box record/search, 1 custom capability profile, transaction
guard. Pro ($30): workflows + builder, multi-device coordinator,
black box signed export + playback, recovery auto-pause, task
checkpoint/resume, unlimited profiles, semantic change detection.

## Optional layers (console UI, beta.2)

- `GET /firewall` -> `{enabled, optional:true, default_profile:"full"}`.
  `POST /firewall {enabled}` (admin) toggles the **per-session**
  capability firewall. Default OFF: capability checks return
  `firewall_off` and current settings govern exactly as pre-v1.1.
  Other gates (autonomy, elevated, allowlist, transaction guard,
  emergency stop) are unaffected. `GET /profiles` also reports
  `enabled`, `optional`, and `default_profile`.
- Workflows are opt-in: absent/`false` `enabled` means disabled, and
  `POST /workflows/{id}/run` refuses disabled workflows with
  `409 {stage:"workflow_disabled"}`. Templates instantiate disabled.
