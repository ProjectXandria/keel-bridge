// KEEL Bridge client SDK (JavaScript, Node 18+, zero dependencies).
//
// KEEL Bridge is an Android app that gives an AI agent eyes and hands on
// the phone owner's device over a token-authenticated HTTP API, behind
// consent gates the owner controls physically (touch guard, autonomy
// switch/lease, owner interrupt messages). This module mirrors the
// Python SDK surface: same verbs, same refusal stages, same stop rules.
//
// Configuration (constructor options win over environment):
//   BRIDGE_URL    base URL, e.g. "http://127.0.0.1:8765" (default).
//   BRIDGE_TOKEN  token shown in the app. Sent as X-Bridge-Token plus
//                 an HMAC-SHA256 signature (X-Bridge-Ts/Nonce/Sig),
//                 exactly as the reference client does.
//
// Coordinates are normalized 0..1 fractions of the screen, matching the
// UI tree's bounds_norm and screen frames.
//
//   import { KeelBridge } from "./keel-bridge.mjs";
//   const bridge = new KeelBridge();
//   console.log((await bridge.ping()).version);
//   const tree = await bridge.ui();        // look before you touch
//   await bridge.clickText("Settings");
//   await bridge.signal("done", "opened Settings");

import { createHmac, randomBytes } from "node:crypto";

export const DEFAULT_BRIDGE_URL = "http://127.0.0.1:8765";

// Refusal stages that must stop any multi-step plan immediately, even if
// the step was optional, and must never be retried blindly:
// pill_zone (gesture would hit the owner's guard pill cluster),
// owner_compose_open (owner is typing to the agent),
// paused (owner tapped Pause and has the screen; wait for Start).
export const STOP_STAGES = new Set([
  "pill_zone",
  "owner_compose_open",
  "paused",
  "pro_required",
  "blocked_app",
]);

export class BridgeError extends Error {
  // The bridge answered but refused/failed. .stage is the server's
  // machine-readable refusal stage when present; .httpStatus and the
  // full parsed .payload are kept for receipts.
  constructor(message, { stage = null, httpStatus = null, payload = {} } = {}) {
    super(message);
    this.name = "BridgeError";
    this.stage = stage;
    this.httpStatus = httpStatus;
    this.payload = payload;
  }
}

export class BridgeTransportError extends BridgeError {
  // No usable answer (connection refused, timeout, non-JSON): phone
  // asleep, bridge stopped, or wrong BRIDGE_URL. A transport failure on
  // an action verb is ambiguous -- the gesture may still have landed --
  // so never blind-retry a tap/type/send after one.
  constructor(message, opts = {}) {
    super(message, { stage: "transport", ...opts });
    this.name = "BridgeTransportError";
  }
}

export class PillZoneError extends BridgeError {
  constructor(message, opts = {}) {
    super(message, opts);
    this.name = "PillZoneError";
  }
}

export class OwnerComposeOpenError extends BridgeError {
  constructor(message, opts = {}) {
    super(message, opts);
    this.name = "OwnerComposeOpenError";
  }
}

export class GuardPausedError extends BridgeError {
  constructor(message, opts = {}) {
    super(message, opts);
    this.name = "GuardPausedError";
  }
}

export class ProRequiredError extends BridgeError {
  constructor(message, opts = {}) {
    super(message, opts);
    this.name = "ProRequiredError";
  }
}

export class BlockedAppError extends BridgeError {
  constructor(message, opts = {}) {
    super(message, opts);
    this.name = "BlockedAppError";
  }
}

const STAGE_ERRORS = {
  pill_zone: PillZoneError,
  owner_compose_open: OwnerComposeOpenError,
  paused: GuardPausedError,
  pro_required: ProRequiredError,
  blocked_app: BlockedAppError,
};

export class KeelBridge {
  constructor({ baseUrl, token, timeoutMs = 30000 } = {}) {
    this.baseUrl = (baseUrl || process.env.BRIDGE_URL || DEFAULT_BRIDGE_URL)
      .replace(/\/+$/, "");
    this.token = token ?? process.env.BRIDGE_TOKEN ?? "";
    this.timeoutMs = timeoutMs;
  }

  #headers(method, path) {
    const headers = { "X-Bridge-Token": this.token };
    if (this.token) {
      const ts = String(Date.now());
      const nonce = randomBytes(12).toString("hex");
      const bare = path.split("?")[0];
      const sig = createHmac("sha256", this.token)
        .update(`${ts}.${nonce}.${method}.${bare}`)
        .digest("hex");
      headers["X-Bridge-Ts"] = ts;
      headers["X-Bridge-Nonce"] = nonce;
      headers["X-Bridge-Sig"] = sig;
    }
    return headers;
  }

  async #request(method, path, params) {
    const qs = new URLSearchParams();
    for (const [k, v] of Object.entries(params ?? {})) {
      if (v !== undefined && v !== null) qs.set(k, String(v));
    }
    const url = this.baseUrl + path + (qs.size ? `?${qs}` : "");
    let resp;
    try {
      resp = await fetch(url, {
        method,
        headers: this.#headers(method, path),
        signal: AbortSignal.timeout(this.timeoutMs),
      });
    } catch (cause) {
      throw new BridgeTransportError(
        `cannot reach bridge at ${this.baseUrl} (${cause.message}); ` +
          "phone asleep, bridge stopped, or wrong BRIDGE_URL?",
      );
    }
    return resp;
  }

  async #call(path, params, method = "GET") {
    const resp = await this.#request(method, path, params);
    let obj;
    try {
      obj = await resp.json();
    } catch {
      throw new BridgeTransportError(
        `non-JSON response from ${path} (HTTP ${resp.status})`,
        { httpStatus: resp.status },
      );
    }
    if (obj?.ok === false || resp.status >= 400) {
      const stage = obj?.stage ?? null;
      let message =
        obj?.error || obj?.result || `${path} failed (HTTP ${resp.status})`;
      if (obj?.detail) message = `${message} -- ${obj.detail}`;
      const ErrorType = STAGE_ERRORS[stage] ?? BridgeError;
      throw new ErrorType(String(message), {
        stage,
        httpStatus: resp.status,
        payload: obj ?? {},
      });
    }
    return obj;
  }

  // -- eyes (reads) ----------------------------------------------------

  // Health + state summary: version, screen/hands state, guard,
  // autonomy summary, ownerMessagesPending fields as sent by server
  // (owner_messages_pending, owner_compose_open).
  ping() {
    return this.#call("/ping");
  }

  // Accessibility UI tree: {ok, package, count, nodes:[{text?, desc?,
  // id?, class, clickable, editable, focused, bounds_norm:[x1,y1,x2,y2]}]}.
  // Always look (ui and/or screen) before touching anything.
  ui() {
    return this.#call("/ui");
  }

  // One screen frame: {data: Uint8Array, contentType}. JPEG from a real
  // phone; requires owner-enabled screen share (else BridgeError 409).
  // crop is "x,y,w,h" in frame pixels.
  async screen({ quality = 72, crop } = {}) {
    const resp = await this.#request("GET", "/screen", { quality, crop });
    const contentType = resp.headers.get("content-type") ?? "";
    if (resp.status >= 400 || !contentType.startsWith("image/")) {
      let obj = {};
      try {
        obj = await resp.json();
      } catch { /* keep {} */ }
      throw new BridgeError(
        String(obj.error || `screen failed (HTTP ${resp.status})`),
        { stage: obj.stage ?? null, httpStatus: resp.status, payload: obj },
      );
    }
    return {
      data: new Uint8Array(await resp.arrayBuffer()),
      contentType,
    };
  }

  screenInfo() {
    return this.#call("/screen/info");
  }

  // -- hands (writes; owner consent gates apply) ------------------------

  // Tap at normalized coords. ms is dwell; some games ignore 60ms taps
  // (use 120-200). PillZoneError if the point hits the guard pill.
  tap(nx, ny, { ms = 60 } = {}) {
    return this.#call("/tap", { nx, ny, ms });
  }

  swipe(nx1, ny1, nx2, ny2, { ms = 300 } = {}) {
    return this.#call("/swipe", { nx1, ny1, nx2, ny2, ms });
  }

  // Type into the focused editable field. Default mode "replace"
  // REPLACES the whole field (does not append) -- send the complete
  // text in one call, or read-modify-write. "append" splices at cursor.
  // Never type credentials without explicit human approval of that entry.
  typeText(text, { mode = "replace" } = {}) {
    if (mode !== "replace" && mode !== "append") {
      throw new TypeError(`mode must be 'replace' or 'append', got ${mode}`);
    }
    return this.#call("/type", { text, mode });
  }

  // Click the UI node matching text/description. Preferred over raw
  // coordinates: it targets what you actually saw in ui().
  clickText(text) {
    return this.#call("/click", { text });
  }

  // Launch an app by package name, or open a URL (optionally pinned to
  // a package). Exactly one of package/url.
  launch({ package: pkg, url } = {}) {
    if (!pkg && !url) throw new TypeError("launch needs {package} or {url}");
    return this.#call("/launch", { package: pkg, url });
  }

  // -- signals (sparse; never per-step) ---------------------------------

  notify(title, text = "", { vibrate = true } = {}) {
    return this.#call("/notify", {
      title,
      text,
      vibrate: vibrate ? "1" : "0",
    });
  }

  // "working" (hands on, no buzz) / "done" (phone is owner's, buzz) /
  // "blocked" (needs the human, buzz; say exactly what is needed).
  // Every hands task should end with done or blocked.
  signal(kind, text = "") {
    const titles = {
      done: ["Agent done - phone is yours", true],
      working: ["Agent working - hands on", false],
      blocked: ["Agent blocked - needs you", true],
    };
    if (!(kind in titles)) {
      throw new TypeError(
        `kind must be one of ${Object.keys(titles)}, got ${kind}`,
      );
    }
    const [title, vibrate] = titles[kind];
    return this.notify(title, text, { vibrate });
  }

  // -- owner interrupt channel ------------------------------------------

  // Peek at owner messages: {ok, messages:[{id,ts,text}], pending,
  // latest_id}. Does not drain.
  ownerMessages({ since = 0 } = {}) {
    return this.#call("/owner-messages", { since });
  }

  ackOwnerMessages(ackId) {
    return this.#call("/owner-messages/ack", { id: ackId }, "POST");
  }

  // Fetch + ack pending owner messages. Check before driving and
  // between steps of any long plan: an owner message outranks the plan.
  async drainOwnerMessages({ since = 0 } = {}) {
    const obj = await this.ownerMessages({ since });
    const messages = obj.messages ?? [];
    if (messages.length) {
      await this.ackOwnerMessages(obj.latest_id ?? messages.at(-1).id);
    }
    return messages;
  }

  // -- guard + autonomy (owner's switches; API can only stop) ------------

  guardStatus() {
    return this.#call("/guard");
  }

  // Arm the touch guard (optionally only for listed foreground
  // packages). Stray owner touches are eaten; the pill stays live.
  guardArm(packages) {
    return this.#call("/guard/arm", {
      packages: packages?.length ? packages.join(",") : undefined,
    });
  }

  guardDisarm() {
    return this.#call("/guard/disarm");
  }

  // Autonomy state. Turning ON is a physical toggle in the app; the
  // network can never start it.
  licenseStatus() {
    return this.#call("/license");
  }

  autonomyStatus() {
    return this.#call("/autonomy");
  }

  // Kill switch (always allowed). Also clears stuck owner-compose.
  autonomyStop() {
    return this.#call("/autonomy/stop");
  }

  // -- batch --------------------------------------------------------------

  // Run a known multi-step flow in order, stopping safely. Steps:
  // {do:"tap",x,y,ms?} {do:"swipe",x1,y1,x2,y2,ms?} {do:"click",text}
  // {do:"type",text,mode?} {do:"launch",target} {do:"ui"} {do:"ping"}
  // {do:"signal",kind,text} {do:"sleep",ms}. "optional":true continues
  // past a failure -- except pill_zone/owner_compose_open/paused, which
  // always stop. Owner messages are drained before every step; one
  // arriving stops the batch with stoppedStage "owner_message".
  // Nothing retries: after an ambiguous failure, re-frame and re-plan,
  // especially around Send/Post (a blind retry can double-send).
  async batch(steps, { checkOwnerMessages = true } = {}) {
    const result = { ok: true, results: [], stoppedStage: null,
                     ownerMessage: null, error: null };
    for (let index = 0; index < steps.length; index++) {
      const step = steps[index];
      if (checkOwnerMessages) {
        let messages = [];
        try {
          messages = await this.drainOwnerMessages();
        } catch {
          messages = []; // old app without the endpoint: proceed
        }
        if (messages.length) {
          result.ok = false;
          result.stoppedStage = "owner_message";
          result.ownerMessage = String(messages.at(-1).text ?? "");
          return result;
        }
      }
      try {
        const outcome = await this.#runStep(step);
        result.results.push({ step: index, do: step.do, ok: true, result: outcome });
      } catch (err) {
        result.results.push({ step: index, do: step.do, ok: false,
                              stage: err.stage ?? null, error: err.message });
        if (STOP_STAGES.has(err.stage) || !step.optional) {
          result.ok = false;
          result.stoppedStage = err.stage ?? "error";
          result.error = err.message;
          return result;
        }
      }
    }
    return result;
  }

  async #runStep(step) {
    switch (step.do) {
      case "ping": return this.ping();
      case "ui": return this.ui();
      case "tap": return this.tap(step.x, step.y, { ms: step.ms ?? 60 });
      case "swipe":
        return this.swipe(step.x1, step.y1, step.x2, step.y2,
                          { ms: step.ms ?? 300 });
      case "click": return this.clickText(step.text);
      case "type":
        return this.typeText(step.text, { mode: step.mode ?? "replace" });
      case "launch":
        return step.target.includes("://")
          ? this.launch({ url: step.target })
          : this.launch({ package: step.target });
      case "signal": return this.signal(step.kind ?? "done", step.text ?? "");
      case "sleep":
        await new Promise((r) => setTimeout(r, Math.max(0, step.ms ?? 0)));
        return { ok: true, slept_ms: step.ms ?? 0 };
      default:
        throw new BridgeError(`unknown batch step do=${step.do}`,
                              { stage: "parse" });
    }
  }
}

export default KeelBridge;
