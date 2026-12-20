"""Python SDK + mock bridge tests (unittest, stdlib only).

Run via tests/run_tests.py (starts the mock on an ephemeral port and
sets BRIDGE_URL), or directly against any mock:
    BRIDGE_URL=http://127.0.0.1:8765 python3 -m unittest discover tests
"""
import json
import os
import sys
import unittest
import urllib.request

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "python"))
from keel_bridge import (  # noqa: E402
    BridgeError, BlockedAppError, GuardPausedError, KeelBridge,
    OwnerComposeOpenError, PillZoneError, ProRequiredError,
)

BASE = os.environ.get("BRIDGE_URL", "http://127.0.0.1:8765")
TOKEN = os.environ.get("BRIDGE_TOKEN", "test-token")


def mock_control(path):
    req = urllib.request.Request(
        BASE + path, headers={"X-Bridge-Token": TOKEN})
    with urllib.request.urlopen(req, timeout=5) as resp:
        return json.loads(resp.read().decode())


class BridgeTestCase(unittest.TestCase):
    def setUp(self):
        mock_control("/mock/reset")
        self.bridge = KeelBridge(base_url=BASE, token=TOKEN)


class TestEyes(BridgeTestCase):
    def test_ping(self):
        obj = self.bridge.ping()
        self.assertTrue(obj["ok"])
        self.assertEqual(obj["app"], "keel-bridge")
        self.assertIn("owner_messages_pending", obj)

    def test_ui_tree_shape(self):
        tree = self.bridge.ui()
        self.assertTrue(tree["ok"])
        self.assertEqual(tree["package"], "com.example.sampleapp")
        labels = [n.get("text") for n in tree["nodes"]]
        self.assertIn("Send", labels)
        field = [n for n in tree["nodes"] if n["editable"]]
        self.assertEqual(len(field), 1)
        self.assertTrue(field[0]["focused"])
        self.assertEqual(len(field[0]["bounds_norm"]), 4)

    def test_screen_frame_bytes(self):
        frame = self.bridge.screen()
        self.assertTrue(frame.content_type.startswith("image/"))
        self.assertGreater(len(frame.data), 0)

    def test_bad_token_rejected(self):
        bad = KeelBridge(base_url=BASE, token="bad-token")
        with self.assertRaises(BridgeError) as ctx:
            bad.ping()
        self.assertEqual(ctx.exception.http_status, 401)


class TestHands(BridgeTestCase):
    def test_tap_ok(self):
        self.assertTrue(self.bridge.tap(0.5, 0.5)["ok"])

    def test_tap_pill_zone_refused(self):
        with self.assertRaises(PillZoneError) as ctx:
            self.bridge.tap(0.9, 0.5)  # inside mock pill rect
        self.assertEqual(ctx.exception.stage, "pill_zone")
        self.assertIn("pill_bounds", ctx.exception.payload)

    def test_swipe_ok_and_pill_refusal(self):
        self.assertTrue(self.bridge.swipe(0.5, 0.8, 0.5, 0.3)["ok"])
        with self.assertRaises(PillZoneError):
            self.bridge.swipe(0.5, 0.5, 0.9, 0.5)

    def test_type_replace_then_append_reflected_in_ui(self):
        self.bridge.type_text("hello")
        self.bridge.type_text("world")  # replace, not append
        field = [n for n in self.bridge.ui()["nodes"] if n["editable"]][0]
        self.assertEqual(field["text"], "world")
        self.bridge.type_text("!", mode="append")
        field = [n for n in self.bridge.ui()["nodes"] if n["editable"]][0]
        self.assertEqual(field["text"], "world!")

    def test_click_text_send_clears_field_once(self):
        self.bridge.type_text("hi there")
        obj = self.bridge.click_text("Send")
        self.assertTrue(obj["ok"])
        state = mock_control("/mock/state")
        self.assertEqual(state["sent_count"], 1)
        self.assertEqual(state["field_text"], "")

    def test_click_missing_text_raises(self):
        with self.assertRaises(BridgeError):
            self.bridge.click_text("No Such Button")

    def test_launch_package_and_url(self):
        self.assertEqual(
            self.bridge.launch(package="com.example.sampleapp")["launched"],
            "com.example.sampleapp")
        self.assertEqual(
            self.bridge.launch(url="https://example.com/")["launched"],
            "https://example.com/")
        with self.assertRaises(ValueError):
            self.bridge.launch()


class TestSignalsAndOwner(BridgeTestCase):
    def test_signal_kinds(self):
        for kind in ("working", "done", "blocked"):
            self.assertTrue(self.bridge.signal(kind, "test")["ok"])
        state = mock_control("/mock/state")
        self.assertEqual(state["last_signal"]["title"],
                         "Agent blocked - needs you")
        with self.assertRaises(ValueError):
            self.bridge.signal("bogus")

    def test_owner_messages_drain(self):
        mock_control("/mock/owner-message?text=stop%20please")
        peek = self.bridge.owner_messages()
        self.assertEqual(peek["pending"], 1)
        messages = self.bridge.drain_owner_messages()
        self.assertEqual([m["text"] for m in messages], ["stop please"])
        self.assertEqual(self.bridge.owner_messages()["pending"], 0)
        self.assertEqual(self.bridge.drain_owner_messages(), [])

    def test_owner_compose_open_refuses_hands_not_reads(self):
        mock_control("/mock/compose?open=1")
        with self.assertRaises(OwnerComposeOpenError) as ctx:
            self.bridge.tap(0.5, 0.5)
        self.assertEqual(ctx.exception.stage, "owner_compose_open")
        self.assertTrue(self.bridge.ui()["ok"])       # reads still work
        self.assertTrue(self.bridge.ping()["owner_compose_open"])
        mock_control("/mock/compose?open=0")
        self.assertTrue(self.bridge.tap(0.5, 0.5)["ok"])


class TestGuardAutonomy(BridgeTestCase):
    def test_guard_arm_disarm(self):
        self.assertEqual(self.bridge.guard_status()["guard"], "off")
        armed = self.bridge.guard_arm(["com.example.sampleapp"])
        self.assertEqual(armed["guard"], "guarding")
        self.assertIn("pill_bounds", armed)
        self.assertEqual(self.bridge.guard_disarm()["guard"], "off")

    def test_guard_paused_refuses_hands(self):
        self.bridge.guard_arm()
        mock_control("/mock/guard-pause?paused=1")
        with self.assertRaises(GuardPausedError) as ctx:
            self.bridge.click_text("Send")
        self.assertEqual(ctx.exception.stage, "paused")
        self.assertTrue(self.bridge.ui()["ok"])
        mock_control("/mock/guard-pause?paused=0")

    def test_autonomy_status_and_stop(self):
        status = self.bridge.autonomy_status()
        self.assertTrue(status["autonomy_on"])
        stopped = self.bridge.autonomy_stop()
        self.assertFalse(stopped["autonomy_on"])
        self.assertFalse(self.bridge.autonomy_status()["autonomy_on"])


class TestFreePro(BridgeTestCase):
    def test_license_status_pro_mock(self):
        obj = self.bridge.license_status()
        self.assertTrue(obj["pro"])
        self.assertEqual(obj["price_usd"], 30)

    def test_free_manual_works_pro_verbs_refuse(self):
        mock_control("/mock/pro?on=0")
        self.assertEqual(self.bridge.ping()["edition"], "free")
        self.assertTrue(self.bridge.ui()["ok"])
        self.assertTrue(self.bridge.tap(0.5, 0.5)["ok"])
        with self.assertRaises(ProRequiredError) as ctx:
            self.bridge._call("/events")
        self.assertEqual(ctx.exception.stage, "pro_required")
        self.assertEqual(ctx.exception.http_status, 402)
        with self.assertRaises(ProRequiredError):
            self.bridge._call("/macro/list")
        # Stop verbs remain free.
        self.assertFalse(self.bridge.autonomy_stop()["autonomy_on"])

    def test_blocked_app_refuses_autonomous(self):
        mock_control("/mock/blocked?package=com.example.blocked")
        with self.assertRaises(BlockedAppError) as ctx:
            self.bridge._call(
                "/tap", {"nx": 0.5, "ny": 0.5, "auto": 1,
                         "package": "com.example.blocked"})
        self.assertEqual(ctx.exception.stage, "blocked_app")


class TestBatch(BridgeTestCase):
    def test_batch_happy_path(self):
        result = self.bridge.batch([
            {"do": "launch", "target": "com.example.sampleapp"},
            {"do": "type", "text": "batch hello"},
            {"do": "click", "text": "Send"},
            {"do": "signal", "kind": "done", "text": "sent"},
        ])
        self.assertTrue(result.ok)
        self.assertEqual(len(result.results), 4)
        self.assertEqual(mock_control("/mock/state")["sent_count"], 1)

    def test_batch_stops_on_pill_zone_even_if_optional(self):
        result = self.bridge.batch([
            {"do": "tap", "x": 0.9, "y": 0.5, "optional": True},
            {"do": "click", "text": "Send"},
        ])
        self.assertFalse(result.ok)
        self.assertEqual(result.stopped_stage, "pill_zone")
        self.assertEqual(len(result.results), 1)
        self.assertEqual(mock_control("/mock/state")["sent_count"], 0)

    def test_batch_stops_on_owner_message(self):
        mock_control("/mock/owner-message?text=wait")
        result = self.bridge.batch([
            {"do": "click", "text": "Send"},
        ])
        self.assertFalse(result.ok)
        self.assertEqual(result.stopped_stage, "owner_message")
        self.assertEqual(result.owner_message, "wait")
        self.assertEqual(mock_control("/mock/state")["sent_count"], 0)

    def test_batch_optional_failure_continues(self):
        result = self.bridge.batch([
            {"do": "click", "text": "Missing", "optional": True},
            {"do": "ping"},
        ])
        self.assertTrue(result.ok)
        self.assertEqual(len(result.results), 2)
        self.assertFalse(result.results[0]["ok"])


if __name__ == "__main__":
    unittest.main()
