// JS SDK + mock bridge tests (node:test, zero dependencies).
// Run via tests/run_tests.py, or directly against any mock:
//   BRIDGE_URL=http://127.0.0.1:8765 node --test tests/test_js_sdk.mjs
import { test, beforeEach } from "node:test";
import assert from "node:assert/strict";
import { KeelBridge, PillZoneError } from "../js/keel-bridge.mjs";

const BASE = process.env.BRIDGE_URL || "http://127.0.0.1:8765";
const TOKEN = process.env.BRIDGE_TOKEN || "test-token";
const bridge = new KeelBridge({ baseUrl: BASE, token: TOKEN });

async function mockControl(path) {
  const resp = await fetch(BASE + path, {
    headers: { "X-Bridge-Token": TOKEN },
  });
  return resp.json();
}

beforeEach(async () => {
  await mockControl("/mock/reset");
});

test("ping + ui + screen", async () => {
  const ping = await bridge.ping();
  assert.equal(ping.ok, true);
  assert.equal(ping.app, "keel-bridge");
  const tree = await bridge.ui();
  assert.equal(tree.package, "com.example.sampleapp");
  assert.ok(tree.nodes.some((n) => n.text === "Send"));
  const frame = await bridge.screen();
  assert.ok(frame.contentType.startsWith("image/"));
  assert.ok(frame.data.length > 0);
});

test("tap ok, pill_zone refused with stage", async () => {
  assert.equal((await bridge.tap(0.5, 0.5)).ok, true);
  await assert.rejects(bridge.tap(0.9, 0.5), (err) => {
    assert.ok(err instanceof PillZoneError);
    assert.equal(err.stage, "pill_zone");
    return true;
  });
});

test("type replace/append, click Send exactly once", async () => {
  await bridge.typeText("hello");
  await bridge.typeText("world");
  await bridge.typeText("!", { mode: "append" });
  const field = (await bridge.ui()).nodes.find((n) => n.editable);
  assert.equal(field.text, "world!");
  assert.equal((await bridge.clickText("Send")).ok, true);
  const state = await mockControl("/mock/state");
  assert.equal(state.sent_count, 1);
  assert.equal(state.field_text, "");
});

test("launch, signal, owner-message drain, guard, autonomy stop", async () => {
  assert.equal(
    (await bridge.launch({ package: "com.example.sampleapp" })).launched,
    "com.example.sampleapp",
  );
  assert.equal((await bridge.signal("done", "js test")).ok, true);
  await mockControl("/mock/owner-message?text=hi%20from%20owner");
  const messages = await bridge.drainOwnerMessages();
  assert.deepEqual(messages.map((m) => m.text), ["hi from owner"]);
  assert.equal((await bridge.ownerMessages()).pending, 0);
  assert.equal((await bridge.guardArm()).guard, "guarding");
  assert.equal((await bridge.guardDisarm()).guard, "off");
  assert.equal((await bridge.autonomyStatus()).autonomy_on, true);
  assert.equal((await bridge.autonomyStop()).autonomy_on, false);
});

test("batch stops on owner message and on pill_zone", async () => {
  await mockControl("/mock/owner-message?text=wait");
  let result = await bridge.batch([{ do: "click", text: "Send" }]);
  assert.equal(result.ok, false);
  assert.equal(result.stoppedStage, "owner_message");
  assert.equal(result.ownerMessage, "wait");

  result = await bridge.batch([
    { do: "tap", x: 0.9, y: 0.5, optional: true },
    { do: "click", text: "Send" },
  ]);
  assert.equal(result.ok, false);
  assert.equal(result.stoppedStage, "pill_zone");
  assert.equal((await mockControl("/mock/state")).sent_count, 0);
});
