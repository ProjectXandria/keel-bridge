// KEEL Bridge multi-device coordinator (JavaScript, Node 18+, zero deps).
// Lane D, v1.1. Core parity with python/keel_network.py: same registry
// file format, same routing rules, same redaction, same fan-out
// emergency-stop semantics. A registry written by one SDK is readable
// by the other.
//
//   import { KeelNetwork } from "./keel-network.mjs";
//   const net = await KeelNetwork.fromRegistry();   // ~/.keel-bridge/devices.json
//   console.log(net.listDevices());                 // redacted
//   console.log(await net.statusAll());             // one phone down != failure
//   await net.call("pixel", "/ui");
//   await net.emergencyStop();                      // ALL devices
//
// Safety: the coordinator adds no authority. Each phone enforces its own
// consent gates/profile/lease; refusals surface with the phone's stage
// verbatim, tagged with the device alias. Emergency stop with no device
// fans out to ALL (stop is the safe direction); clearing is refused
// locally with no network call -- it is the owner's physical toggle.
// Discovered (mDNS) devices are never trusted or routable until the
// owner pairs a token via enroll().

import { createHmac, randomBytes } from "node:crypto";
import { promises as fs } from "node:fs";
import os from "node:os";
import path from "node:path";

export const API_VERSION = 13;
export const SERVICE_TYPE = "_keelbridge._tcp";
export const REGISTRY_VERSION = 1;

export function defaultRegistryPath() {
  return process.env.KEEL_REGISTRY?.trim()
    || path.join(os.homedir(), ".keel-bridge", "devices.json");
}

export class NetworkError extends Error {
  constructor(message, { stage = null } = {}) {
    super(message);
    this.name = "NetworkError";
    this.stage = stage;
  }
}

export class DeviceRefusal extends NetworkError {
  // A phone answered and refused; .stage/.payload are the phone's verbatim.
  constructor(message, { device, stage = null, httpStatus = null, payload = {} } = {}) {
    super(message, { stage });
    this.name = "DeviceRefusal";
    this.device = device;
    this.httpStatus = httpStatus;
    this.payload = payload;
  }
}

export class DeviceUnreachable extends NetworkError {
  // No usable answer. Ambiguous for action verbs -- never blind-retry.
  constructor(message, { device } = {}) {
    super(message, { stage: "transport" });
    this.name = "DeviceUnreachable";
    this.device = device;
  }
}

// ------------------------------------------------------------------ entry

export class DeviceEntry {
  constructor({ alias, baseUrl, base_url, token = "", tokenEnv, token_env,
                profile = "", session = "", deviceId, device_id,
                name = "", scope = "", source = "registry" } = {}) {
    this.alias = String(alias ?? "").trim();
    this.baseUrl = String(baseUrl ?? base_url ?? "").replace(/\/+$/, "");
    this.token = token ?? "";
    this.tokenEnv = tokenEnv ?? token_env ?? "";
    this.profile = profile ?? "";
    this.session = session ?? "";
    this.deviceId = deviceId ?? device_id ?? "";
    this.name = name ?? "";
    this.scope = scope ?? "";
    this.source = source ?? "registry";
    if (!this.alias) {
      throw new NetworkError("device alias must not be empty", { stage: "parse" });
    }
    if (!/^https?:\/\//.test(this.baseUrl)) {
      throw new NetworkError(
        `device ${this.alias}: base_url must be http(s)://..., got ${this.baseUrl}`,
        { stage: "parse" });
    }
  }

  resolvedToken() {
    return this.tokenEnv ? (process.env[this.tokenEnv] ?? "") : this.token;
  }

  get paired() {
    return Boolean(this.resolvedToken());
  }

  // Redacted view: safe to log/show an agent. Never the token.
  publicDict() {
    return {
      alias: this.alias,
      base_url: this.baseUrl,
      device_id: this.deviceId || null,
      name: this.name || null,
      profile: this.profile || null,
      session: this.session || null,
      scope: this.scope || null,
      source: this.source,
      paired: this.paired,
      token: this.paired ? "<redacted>" : null,
      token_env: this.tokenEnv || null,
    };
  }

  registryDict() {
    const out = { alias: this.alias, base_url: this.baseUrl };
    if (this.tokenEnv) out.token_env = this.tokenEnv;
    else if (this.token) out.token = this.token;
    for (const [key, value] of [["profile", this.profile],
                                ["session", this.session],
                                ["device_id", this.deviceId],
                                ["name", this.name],
                                ["scope", this.scope]]) {
      if (value) out[key] = value;
    }
    return out;
  }

  static fromDict(obj) {
    const known = new Set(["alias", "base_url", "token", "token_env",
                           "profile", "session", "device_id", "name",
                           "scope", "source"]);
    const unknown = Object.keys(obj ?? {}).filter((k) => !known.has(k));
    if (unknown.length) {
      throw new NetworkError(
        `device entry ${obj?.alias}: unknown keys ${unknown} (typo in registry?)`,
        { stage: "parse" });
    }
    return new DeviceEntry(obj);
  }
}

// ------------------------------------------------------------------ client

// Minimal signed HTTP client for ONE phone (X-Bridge-Token + HMAC
// X-Bridge-Ts/Nonce/Sig + v1.1 X-Keel-Session/X-Keel-Profile).
// fetchImpl is injectable for tests.
export class BridgeClient {
  constructor(entry, { timeoutMs = 15000, fetchImpl = fetch } = {}) {
    this.entry = entry;
    this.timeoutMs = timeoutMs;
    this.fetchImpl = fetchImpl;
  }

  #headers(method, pathName) {
    const token = this.entry.resolvedToken();
    const headers = { "X-Bridge-Token": token };
    if (this.entry.session) headers["X-Keel-Session"] = this.entry.session;
    if (this.entry.profile) headers["X-Keel-Profile"] = this.entry.profile;
    if (token) {
      const ts = String(Date.now());
      const nonce = randomBytes(12).toString("hex");
      const bare = pathName.split("?")[0];
      const sig = createHmac("sha256", token)
        .update(`${ts}.${nonce}.${method}.${bare}`)
        .digest("hex");
      headers["X-Bridge-Ts"] = ts;
      headers["X-Bridge-Nonce"] = nonce;
      headers["X-Bridge-Sig"] = sig;
    }
    return headers;
  }

  async call(pathName, { params, method = "GET", body } = {}) {
    const qs = new URLSearchParams();
    for (const [k, v] of Object.entries(params ?? {})) {
      if (v !== undefined && v !== null) qs.set(k, String(v));
    }
    const url = this.entry.baseUrl + pathName + (qs.size ? `?${qs}` : "");
    const headers = this.#headers(method, pathName);
    const init = { method, headers, signal: AbortSignal.timeout(this.timeoutMs) };
    if (body !== undefined && body !== null) {
      init.body = JSON.stringify(body);
      headers["Content-Type"] = "application/json";
    }
    let resp;
    try {
      resp = await this.fetchImpl(url, init);
    } catch (cause) {
      throw new DeviceUnreachable(
        `cannot reach device ${this.entry.alias} at ${this.entry.baseUrl} ` +
        `(${cause.message}); phone asleep, bridge stopped, or wrong base_url?`,
        { device: this.entry.alias });
    }
    let obj;
    try {
      obj = await resp.json();
    } catch {
      throw new DeviceUnreachable(
        `non-JSON response from device ${this.entry.alias} ${pathName} (HTTP ${resp.status})`,
        { device: this.entry.alias });
    }
    if (typeof obj !== "object" || obj === null || Array.isArray(obj)) {
      throw new DeviceUnreachable(
        `unexpected response shape from device ${this.entry.alias} ${pathName} (HTTP ${resp.status})`,
        { device: this.entry.alias });
    }
    if (obj.ok === false || resp.status >= 400) {
      let message = obj.error || obj.result
        || `${pathName} failed on ${this.entry.alias} (HTTP ${resp.status})`;
      if (obj.detail) message = `${message} -- ${obj.detail}`;
      throw new DeviceRefusal(String(message), {
        device: this.entry.alias,
        stage: obj.stage ?? null,
        httpStatus: resp.status,
        payload: obj,
      });
    }
    return obj;
  }
}

// ------------------------------------------------------------------ coordinator

export class KeelNetwork {
  constructor(devices = [], { defaultDevice = null, clientFactory,
                              timeoutMs = 15000, fetchImpl } = {}) {
    this._devices = new Map();
    this._clients = new Map();
    this.timeoutMs = timeoutMs;
    this._factory = clientFactory
      ?? ((entry) => new BridgeClient(entry, { timeoutMs, fetchImpl }));
    for (const entry of devices) this.add(entry);
    this.defaultDevice = defaultDevice;
    if (defaultDevice !== null && !this._devices.has(defaultDevice)) {
      throw new NetworkError(
        `default_device ${defaultDevice} is not registered (have: ${this.aliases()})`,
        { stage: "unknown_device" });
    }
  }

  static async fromRegistry(registryPath, opts = {}) {
    const file = registryPath || defaultRegistryPath();
    let raw;
    try {
      raw = await fs.readFile(file, "utf8");
    } catch (cause) {
      if (cause.code === "ENOENT") {
        throw new NetworkError(
          `no device registry at ${file}; create one or set KEEL_REGISTRY`,
          { stage: "registry_missing" });
      }
      throw new NetworkError(`cannot read registry ${file}: ${cause.message}`,
                             { stage: "parse" });
    }
    let obj;
    try {
      obj = JSON.parse(raw);
    } catch (cause) {
      throw new NetworkError(`cannot parse registry ${file}: ${cause.message}`,
                             { stage: "parse" });
    }
    return KeelNetwork.fromRegistryObj(obj, opts);
  }

  static fromRegistryObj(obj, opts = {}) {
    if (!obj || typeof obj !== "object" || !Array.isArray(obj.devices)) {
      throw new NetworkError("registry must be an object with a 'devices' list",
                             { stage: "parse" });
    }
    return new KeelNetwork(obj.devices.map((d) => DeviceEntry.fromDict(d)),
                           { defaultDevice: obj.default_device ?? null, ...opts });
  }

  registryObj() {
    const obj = {
      version: REGISTRY_VERSION,
      devices: [...this._devices.values()]
        .filter((e) => e.source === "registry")
        .map((e) => e.registryDict()),
    };
    if (this.defaultDevice) obj.default_device = this.defaultDevice;
    return obj;
  }

  // Atomic write, 0600 (the file may carry literal tokens).
  async saveRegistry(registryPath) {
    const file = registryPath || defaultRegistryPath();
    const dir = path.dirname(path.resolve(file));
    await fs.mkdir(dir, { recursive: true });
    const tmp = path.join(dir, `.devices-${process.pid}-${Date.now()}.tmp`);
    await fs.writeFile(tmp, JSON.stringify(this.registryObj(), null, 2) + "\n",
                       { mode: 0o600 });
    await fs.rename(tmp, file);
    return file;
  }

  aliases() {
    return [...this._devices.keys()].sort();
  }

  add(entry, { replace = false } = {}) {
    if (this._devices.has(entry.alias) && !replace) {
      throw new NetworkError(`duplicate device alias ${entry.alias}`,
                             { stage: "parse" });
    }
    if (entry.deviceId) {
      for (const other of this._devices.values()) {
        if (other.alias !== entry.alias && other.deviceId === entry.deviceId) {
          throw new NetworkError(
            `device_id ${entry.deviceId} already registered as ${other.alias}; one phone, one alias`,
            { stage: "parse" });
        }
      }
    }
    this._devices.set(entry.alias, entry);
    this._clients.delete(entry.alias);
    return entry;
  }

  remove(alias) {
    const entry = this._devices.get(alias);
    if (!entry) {
      throw new NetworkError(`unknown device ${alias} (have: ${this.aliases()})`,
                             { stage: "unknown_device" });
    }
    this._devices.delete(alias);
    this._clients.delete(alias);
    if (this.defaultDevice === alias) this.defaultDevice = null;
    return entry;
  }

  setDefault(alias) {
    if (alias !== null && !this._devices.has(alias)) {
      throw new NetworkError(`unknown device ${alias} (have: ${this.aliases()})`,
                             { stage: "unknown_device" });
    }
    this.defaultDevice = alias;
  }

  // alias | device_id | display name -> entry. Omitted -> default, else
  // the only device, else an error (never guess a phone).
  resolve(device) {
    if (device === undefined || device === null || device === "") {
      if (this.defaultDevice) return this._devices.get(this.defaultDevice);
      if (this._devices.size === 1) return [...this._devices.values()][0];
      throw new NetworkError(
        `no device given and no default set (have: ${this.aliases()}); pass a device alias`,
        { stage: "unknown_device" });
    }
    if (this._devices.has(device)) return this._devices.get(device);
    const byId = [...this._devices.values()]
      .filter((e) => e.deviceId && e.deviceId === device);
    if (byId.length === 1) return byId[0];
    const byName = [...this._devices.values()]
      .filter((e) => e.name && e.name.toLowerCase() === String(device).toLowerCase());
    if (byName.length === 1) return byName[0];
    if (byName.length > 1) {
      throw new NetworkError(
        `device name ${device} is ambiguous (${byName.map((e) => e.alias)}); use an alias`,
        { stage: "ambiguous_device" });
    }
    throw new NetworkError(`unknown device ${device} (have: ${this.aliases()})`,
                           { stage: "unknown_device" });
  }

  client(device) {
    const entry = this.resolve(device);
    if (!entry.paired) {
      throw new NetworkError(
        `device ${entry.alias} is discovered but not paired (no token); ` +
        "the owner must pair it before it can be driven",
        { stage: "unpaired_device" });
    }
    if (!this._clients.has(entry.alias)) {
      this._clients.set(entry.alias, this._factory(entry));
    }
    return this._clients.get(entry.alias);
  }

  // Route one endpoint call to one device; result tagged _device=<alias>.
  async call(device, pathName, opts = {}) {
    const entry = this.resolve(device);
    const result = await this.client(entry.alias).call(pathName, opts);
    if (result && typeof result === "object" && !("_device" in result)) {
      return { ...result, _device: entry.alias };
    }
    return result;
  }

  ping(device) { return this.call(device, "/ping"); }
  ui(device) { return this.call(device, "/ui"); }

  // GET /device identity; refreshes pin/name, flags identity mismatch.
  async deviceInfo(device) {
    const entry = this.resolve(device);
    const info = await this.call(entry.alias, "/device");
    const seenId = String(info.device_id ?? "");
    let out = info;
    if (seenId) {
      if (entry.deviceId && entry.deviceId !== seenId) {
        out = { ...info, identity_mismatch: {
          pinned_device_id: entry.deviceId,
          seen_device_id: seenId,
          hint: "address now answers as a different device than enrolled; " +
                "re-pair deliberately, do not just update the pin",
        } };
      } else if (!entry.deviceId) {
        entry.deviceId = seenId;
      }
    }
    if (info.name) entry.name = String(info.name);
    return out;
  }

  tap(device, nx, ny, { ms = 60 } = {}) {
    return this.call(device, "/tap", { params: { nx, ny, ms } });
  }

  clickText(device, text) {
    return this.call(device, "/click", { params: { text } });
  }

  typeText(device, text, { mode = "replace" } = {}) {
    return this.call(device, "/type", { params: { text, mode } });
  }

  launch(device, { package: pkg, url } = {}) {
    if (!pkg && !url) throw new TypeError("launch needs {package} or {url}");
    return this.call(device, "/launch", { params: { package: pkg, url } });
  }

  signal(device, title, text = "", { vibrate = true } = {}) {
    return this.call(device, "/notify",
                     { params: { title, text, vibrate: vibrate ? "1" : "0" } });
  }

  listDevices() {
    return {
      ok: true,
      default_device: this.defaultDevice,
      count: this._devices.size,
      devices: this.aliases().map((a) => this._devices.get(a).publicDict()),
    };
  }

  async #statusOne(entry) {
    const base = entry.publicDict();
    if (!entry.paired) {
      return { ...base, reachable: false, stage: "unpaired_device",
               error: "discovered but not paired (no token)" };
    }
    let info, ping;
    try {
      info = await this.deviceInfo(entry.alias);
      ping = await this.ping(entry.alias);
    } catch (err) {
      if (err instanceof DeviceUnreachable) {
        return { ...base, reachable: false, stage: "transport", error: err.message };
      }
      if (err instanceof DeviceRefusal) {
        return { ...base, reachable: true, ok: false, stage: err.stage, error: err.message };
      }
      throw err;
    }
    const out = {
      ...base,
      reachable: true,
      ok: true,
      device_id: info.device_id ?? entry.deviceId ?? null,
      name: info.name ?? entry.name ?? null,
      model: info.model ?? null,
      api_version: info.api_version ?? null,
      emergency_stop: Boolean(info.emergency_stop),
      lease_state: info.lease_state ?? null,
      version: ping.version ?? null,
      guard: ping.guard ?? null,
      autonomy: ping.autonomy ?? null,
      owner_messages_pending: ping.owner_messages_pending ?? null,
      owner_compose_open: ping.owner_compose_open ?? null,
    };
    if (info.identity_mismatch) out.identity_mismatch = info.identity_mismatch;
    if (Number.isInteger(info.api_version) && info.api_version !== API_VERSION) {
      out.api_version_warning =
        `device speaks api_version ${info.api_version}, coordinator expects ` +
        `${API_VERSION}; v1.1 endpoints may 404 on this phone`;
    }
    return out;
  }

  // Aggregate status; one phone down is an entry, never a failure.
  async statusAll() {
    const entries = this.aliases().map((a) => this._devices.get(a));
    const results = await Promise.all(entries.map((e) => this.#statusOne(e)));
    const reachable = results.filter((r) => r.reachable);
    return {
      ok: true,
      default_device: this.defaultDevice,
      count: results.length,
      reachable: reachable.length,
      unreachable: results.length - reachable.length,
      any_emergency_stop: reachable.some((r) => r.emergency_stop),
      devices: results,
    };
  }

  async deviceStatus(device) {
    const entry = this.resolve(device);
    return { ok: true, device: await this.#statusOne(entry) };
  }

  // Engage emergency stop on one device, or ALL when omitted/"*".
  // ok=true only when every targeted device confirmed. on=false is
  // refused locally, no network call (owner's physical toggle only).
  async emergencyStop(device, { on = true } = {}) {
    if (!on) {
      throw new NetworkError(
        "emergency stop cannot be cleared over the API; the owner clears " +
        "it with the in-app physical toggle",
        { stage: "emergency_stop_physical_clear" });
    }
    const targets = (device === undefined || device === null || device === "*")
      ? this.aliases().map((a) => this._devices.get(a))
      : [this.resolve(device)];
    const stopOne = async (entry) => {
      if (!entry.paired) {
        return { alias: entry.alias, ok: false, stage: "unpaired_device",
                 error: "discovered but not paired (no token)" };
      }
      try {
        const result = await this.client(entry.alias)
          .call("/emergency-stop", { method: "POST", body: { on: true } });
        return { alias: entry.alias, ok: true,
                 emergency_stop: Boolean(result.emergency_stop ?? true) };
      } catch (err) {
        if (err instanceof DeviceUnreachable) {
          return { alias: entry.alias, ok: false, stage: "transport", error: err.message };
        }
        if (err instanceof DeviceRefusal) {
          return { alias: entry.alias, ok: false, stage: err.stage, error: err.message };
        }
        throw err;
      }
    };
    const results = await Promise.all(targets.map(stopOne));
    const stopped = results.filter((r) => r.ok).map((r) => r.alias);
    const failed = results.filter((r) => !r.ok).map((r) => r.alias);
    return {
      ok: results.length > 0 && failed.length === 0,
      emergency_stop: true,
      targeted: targets.map((e) => e.alias),
      stopped,
      failed,
      results,
    };
  }

  // Pair a phone with the owner-supplied token; pins device_id/name.
  async enroll(alias, baseUrl, { token = "", tokenEnv = "", profile = "",
                                 session = "" } = {}) {
    const entry = new DeviceEntry({ alias, baseUrl, token, tokenEnv,
                                    profile, session });
    if (!entry.paired) {
      throw new NetworkError(
        "enroll needs a token (token or tokenEnv) copied from the app by the owner",
        { stage: "unpaired_device" });
    }
    this.add(entry, { replace: true });
    let info;
    try {
      info = await this.deviceInfo(alias);
    } catch (err) {
      this.remove(alias);
      throw err;
    }
    return {
      ok: true,
      device: entry.publicDict(),
      identity: { device_id: info.device_id ?? null, name: info.name ?? null,
                  model: info.model ?? null, api_version: info.api_version ?? null },
    };
  }

  // Discovery stub: registry is the source of truth today; see
  // mergeDiscovered() + INTEGRATION.md for the mDNS note.
  discover() {
    return {
      ok: true,
      service_type: SERVICE_TYPE,
      source: "registry",
      devices: this.listDevices().devices,
      note: "mDNS browse not bundled (no stdlib mDNS in Node either); phones " +
            "advertise _keelbridge._tcp TXT {id,name,api,mdl}. Pass browse " +
            "results to mergeDiscovered(); discovered devices stay unpaired " +
            "until the owner supplies a token via enroll().",
    };
  }

  // Fold mDNS candidates in WITHOUT trusting them: paired devices are
  // never re-pointed by an advertisement (spoofing guard; reported as a
  // hint), unknown ids land unpaired and unroutable until enroll().
  mergeDiscovered(candidates) {
    const added = [], refreshed = [], hints = [];
    for (const cand of candidates ?? []) {
      const deviceId = String(cand.device_id ?? cand.id ?? "");
      const baseUrl = String(cand.base_url ?? "");
      const name = String(cand.name ?? "");
      if (!deviceId || !baseUrl) continue;
      const known = [...this._devices.values()]
        .find((e) => e.deviceId === deviceId);
      if (known) {
        if (known.paired && known.baseUrl !== baseUrl) {
          hints.push({ alias: known.alias,
                       registered_base_url: known.baseUrl,
                       discovered_base_url: baseUrl,
                       hint: "paired device seen at a new address; not " +
                             "auto-updated (spoofing guard) -- owner " +
                             "confirms before re-pointing" });
        } else {
          known.baseUrl = baseUrl;
          this._clients.delete(known.alias);
        }
        if (name && !known.name) known.name = name;
        refreshed.push(known.alias);
        continue;
      }
      const alias = this.#freshAlias(name || deviceId.slice(0, 8));
      this._devices.set(alias, new DeviceEntry({
        alias, baseUrl, deviceId, name, source: "mdns" }));
      added.push(alias);
    }
    return { ok: true, added_unpaired: added, refreshed, hints,
             devices: this.listDevices().devices };
  }

  #freshAlias(seed) {
    const base = seed.trim().toLowerCase()
      .replace(/[^a-z0-9-_]+/g, "-").replace(/^-+|-+$/g, "") || "device";
    let alias = base, n = 2;
    while (this._devices.has(alias)) alias = `${base}-${n++}`;
    return alias;
  }
}

export default KeelNetwork;
