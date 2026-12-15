import hashlib
import hmac
import json
import unittest
import xml.etree.ElementTree as ET
from unittest.mock import patch

import emulator_relay_batch as batch


class RelayBatchMathTest(unittest.TestCase):
    def test_batch_has_thirty_mixed_operations(self):
        self.assertEqual(len(batch.OPS), 30)
        self.assertEqual({op: batch.OPS.count(op) for op in set(batch.OPS)},
                         {"health": 8, "tabs": 8, "evaluate": 7, "screenshot": 7})

    def test_nearest_rank_and_even_median(self):
        self.assertEqual(batch.stats([4.0, 1.0, 3.0, 2.0]),
                         {"n": 4, "p50_ms": 2.5, "p95_ms": 4.0, "max_ms": 4.0})
        with self.assertRaises(ValueError):
            batch.stats([])

    def test_five_warmups_are_fixed_and_separate_from_the_burst(self):
        self.assertEqual(batch.WARMUPS, ["health", "tabs", "evaluate", "screenshot", "health"])
        seen = []
        with patch.object(batch, "send_one", side_effect=lambda conn, key, ident, op: seen.append((ident, op)) or {"op": op}):
            samples = batch.warmup(None, "synthetic", "idle")
        self.assertEqual(len(samples), 5)
        self.assertEqual([op for _, op in seen], batch.WARMUPS)
        self.assertTrue(all(ident.startswith("idle-warm-") for ident, _ in seen))

    @staticmethod
    def timing_wire(a=1.0, b=2.0, queue=3.0, after=4.0):
        return {"clock": "monotonic_on_device", "received_to_processing_start_ms": a,
                "processing_start_to_accepted_ms": b, "received_to_accepted_ms": a + b,
                "accepted_to_dequeued_ms": queue, "dequeued_to_operation_start_ms": after,
                "accepted_to_operation_start_ms": queue + after,
                "received_to_operation_start_ms": a + b + queue + after, "operation_execution_ms": 6.0,
                "receive_callback_on_main_thread": False, "acceptance_worker_on_main_thread": False}

    def test_split_timing_must_be_additive_off_main_and_all_fields_valid(self):
        timing = self.timing_wire()
        values = batch.check_response({"status": 200, "timing": timing})
        self.assertEqual(values["receive_to_accepted_ms"], 3.0)
        self.assertEqual(values["accepted_to_start_ms"], 7.0)
        self.assertEqual(values["dispatch_ms"], 10.0)
        for key, value in (("accepted_to_operation_start_ms", 999),
                           ("receive_callback_on_main_thread", True),
                           ("acceptance_worker_on_main_thread", None),
                           ("processing_start_to_accepted_ms", float("nan")),
                           ("accepted_to_dequeued_ms", -1),
                           ("dequeued_to_operation_start_ms", True)):
            invalid = self.timing_wire()
            invalid[key] = value
            with self.assertRaises(AssertionError):
                batch.check_response({"status": 200, "timing": invalid})

    def test_all_boundary_targets_and_spike_segments_are_truthful_and_unrounded(self):
        base = batch.check_response({"status": 200, "timing": self.timing_wire(a=.5, b=.5, queue=2., after=1.)})
        samples = [{"index": i, "op": op, **base} for i, op in enumerate(batch.OPS)]
        result = batch.burst_summary(samples, 12.0)
        self.assertTrue(result["target_receive_to_accepted_all_below_10_ms"])
        self.assertTrue(result["target_all_dispatch_below_60_ms"])
        self.assertTrue(result["target_dispatch_p95_below_40_ms"])
        self.assertEqual(result["per_op"]["screenshot"]["dispatch_ms"]["n"], 7)
        samples[-1] = {"index": 29, "op": batch.OPS[29], **batch.check_response(
            {"status": 200, "timing": self.timing_wire(a=5., b=5., queue=46., after=4.)})}
        result = batch.burst_summary(samples, 12.0)
        self.assertFalse(result["target_receive_to_accepted_all_below_10_ms"])
        self.assertFalse(result["target_all_dispatch_below_60_ms"])
        self.assertEqual(result["dispatch_at_or_above_60_count"], 1)
        self.assertEqual(result["spikes_at_40_dispatch_or_10_acceptance"][0]["largest_observed_segment"], "accepted_to_dequeue_ms")
        # 29th sorted sample is p95 for n=30; a rounded 40.000 must not make
        # an actual 39.9996 look like a missed threshold (or vice versa).
        for i in (27, 28, 29):
            samples[i] = {"index": i, "op": batch.OPS[i], **batch.check_response(
                {"status": 200, "timing": self.timing_wire(a=1., b=1., queue=36.9996, after=1.)})}
        result = batch.burst_summary(samples, 12.0)
        self.assertEqual(result["overall"]["dispatch_ms"]["p95_ms"], 40.0)
        self.assertTrue(result["target_dispatch_p95_below_40_ms"])
        samples[0]["index"] = 5
        with self.assertRaises(AssertionError):
            batch.burst_summary(samples, 12.0)

    def test_fixture_results_are_checked_without_storing_screenshots(self):
        valid = {"health": {"status": "ok"}, "tabs": {"tabs": []},
                 "evaluate": {"result": 2}, "screenshot": {"image_b64": "/9j/fixture"}}
        for op, payload in valid.items():
            batch.validate_result(op, {"result": payload})
            with self.assertRaises(AssertionError):
                batch.validate_result(op, {"result": {}})
        with self.assertRaises(AssertionError):
            batch.validate_result("evaluate", {"result": {"result": 1}})
        with self.assertRaises(AssertionError):
            batch.validate_result("screenshot", {"result": {"image_b64": "not-a-jpeg"}})

    def test_stdout_hierarchy_parsing_never_uses_device_disk(self):
        xml = "<?xml version='1.0'?><hierarchy><node resource-id='test:id/x' text='ephemeral'/></hierarchy>UI hierchary dumped to: /dev/stdout"
        with patch.object(batch.ui, "adb", return_value=xml) as adb, patch.object(batch.ui, "hierarchy", side_effect=AssertionError("disk helper must not run")):
            tree = batch.memory_hierarchy()
        self.assertEqual(tree.tag, "hierarchy")
        self.assertEqual(adb.call_args.args[-1], "/dev/stdout")
        with patch.object(batch.ui, "adb", return_value="ERROR"):
            with self.assertRaises(AssertionError):
                batch.memory_hierarchy()

    def test_visible_token_flag_fails_safe_without_printing_or_disk_dump(self):
        node = ET.Element("node")
        batch.SENSITIVE_VISIBLE = False
        try:
            with patch.object(batch.ui, "scroll_settings_to", return_value=node), patch.object(batch.ui, "tap"), \
                 patch.object(batch, "memory_scroll_to", side_effect=AssertionError("unavailable")), \
                 patch.object(batch.ui, "hierarchy", side_effect=AssertionError("must not run")):
                with self.assertRaises(AssertionError):
                    batch.issue_read_token_in_memory()
            self.assertTrue(batch.SENSITIVE_VISIBLE)
        finally:
            batch.SENSITIVE_VISIBLE = False

    def test_screenshot_load_requires_real_successful_host_interval_overlap(self):
        load = batch.ScreenshotLoad("synthetic-not-a-token")
        load.intervals = [(100, 130), (150, 170)]
        with patch.object(load.thread, "join"), patch.object(load.thread, "is_alive", return_value=False):
            report = load.finish(120, 140)
        self.assertEqual(report["successful_requests_overlapping_burst"], 1)
        with patch.object(load.thread, "join"), patch.object(load.thread, "is_alive", return_value=False):
            with self.assertRaises(AssertionError):
                load.finish(131, 149)

    def test_hmac_is_over_exact_string_args_and_not_a_secret_echo(self):
        dummy = "nonsecret-test-fixture"
        msg = json.loads(batch.envelope(dummy, "fixture-id", "evaluate", {"js": "1+1"}))
        self.assertNotIn(dummy, json.dumps(msg))
        signed = f"{msg['id']}|{msg['ts']}|{msg['op']}|{msg['args']}".encode()
        self.assertEqual(msg["sig"], hmac.new(dummy.encode(), signed, hashlib.sha256).hexdigest())

    def test_failure_hierarchy_excludes_all_dynamic_text(self):
        tree = ET.fromstring('<hierarchy extra="secret"><node resource-id="fixture:id/field" text="secret" content-desc="secret" hint="secret" focused="true">secret</node></hierarchy>')
        output = ET.tostring(batch.sanitized_hierarchy(tree), encoding="unicode")
        self.assertNotIn("secret", output)
        self.assertIn('resource-id="fixture:id/field"', output)
        self.assertIn('focused="true"', output)

    def test_crash_summary_never_contains_exception_message_or_private_data(self):
        logs = ("FATAL EXCEPTION: main\nProcess: com.gfbrowser.cibench, PID: 123\n"
                "java.lang.IndexOutOfBoundsException: private-value\n"
                " at android.graphics.Paint.getRunAdvance(Paint.java:123)\n"
                " at com.gfbrowser.ui.MainActivity.example(MainActivity.kt:8)\n"
                "FATAL EXCEPTION: other\nProcess: unrelated.app, PID: 4\n"
                "java.lang.IllegalStateException: private-value")
        result = batch.summarize_benchmark_crashes(logs)
        self.assertEqual([{"type": "java.lang.IndexOutOfBoundsException", "frames": [
            "android.graphics.Paint.getRunAdvance", "com.gfbrowser.ui.MainActivity.example"]}], result)
        self.assertNotIn("private-value", json.dumps(result))

    def test_accessibility_field_requires_password_flag_and_only_masked_text(self):
        self.assertEqual("masked", batch.password_accessibility_mask(ET.Element("node", {"password": "true", "text": "•••"})))
        self.assertEqual("empty", batch.password_accessibility_mask(ET.Element("node", {"password": "true", "text": ""})))
        for attributes in ({"password": "false", "text": "••"}, {"password": "true", "text": "not-masked"}):
            with self.assertRaises(AssertionError):
                batch.password_accessibility_mask(ET.Element("node", attributes))

    def test_keyboard_state_requires_an_explicit_visibility_signal(self):
        self.assertEqual((False, None), batch.parse_keyboard_state("mInputShown=false"))
        self.assertEqual((True, True), batch.parse_keyboard_state("mInputShown=true mIsInputViewShown=true"))
        self.assertEqual((False, True), batch.parse_keyboard_state("mInputShown=false mIsInputViewShown=true"))
        for dump in ("", "mInputShown=unknown mIsInputViewShown=true"):
            with self.assertRaises(AssertionError):
                batch.parse_keyboard_state(dump)

    def exercise_settings_input(self, keyboard_states, *, expected_error=None, nav_available=True):
        calls = []
        def fake_adb(*args, **kwargs):
            if args[1:3] == ("input", "keyevent"):
                calls.append("key:" + args[-1])
            elif args[1:3] == ("input", "text"):
                calls.append("type")
            elif args[1] == "pidof":
                return "1234"
            return ""
        def wait_id(name, *args):
            calls.append("wait:" + name)
            if name == "navSettings" and not nav_available:
                raise AssertionError("app keyboard insets are not confirmed hidden")
        batch.STAGES.clear()
        with patch.object(batch.ui, "scroll_settings_to", side_effect=lambda name: calls.append("scroll") or object()), \
             patch.object(batch.ui, "tap", side_effect=lambda node: calls.append("tap")), \
             patch.object(batch.ui, "wait_for", side_effect=lambda *args: calls.append("wait") or ET.Element("node", {"password": "true", "text": "••"})), \
             patch.object(batch.ui, "adb", side_effect=fake_adb), \
             patch.object(batch, "keyboard_state", side_effect=keyboard_states), \
             patch.object(batch.ui, "wait_id", side_effect=wait_id):
            if expected_error:
                with self.assertRaises(expected_error):
                    batch.enter_settings_text("field", "nonsecret-fixture")
            else:
                batch.enter_settings_text("field", "nonsecret-fixture")
        self.assertNotIn("key:4", calls)
        return calls

    def test_settings_hidden_keyboard_never_navigates_back(self):
        calls = self.exercise_settings_input([(False, False)])
        self.assertEqual(["scroll", "tap", "wait", "type", "wait", "wait:settingsRoot", "wait:navSettings"], calls)

    def test_settings_visible_keyboard_is_dismissed_with_escape_only(self):
        # The IME service's input-view flag can stay true after its window is
        # hidden, so app-visible insets/navigation are also required.
        calls = self.exercise_settings_input([(True, True), (False, True)])
        self.assertEqual(["scroll", "tap", "wait", "type", "wait", "key:111", "wait:settingsRoot", "wait:navSettings"], calls)

    def test_stale_ime_view_flag_requires_app_navigation_to_be_visible(self):
        calls = self.exercise_settings_input([(False, True)])
        self.assertEqual(["scroll", "tap", "wait", "type", "wait", "wait:settingsRoot", "wait:navSettings"], calls)
        calls = self.exercise_settings_input([(False, True)], nav_available=False, expected_error=AssertionError)
        self.assertEqual(["scroll", "tap", "wait", "type", "wait", "wait:settingsRoot", "wait:navSettings"], calls)

    def test_settings_unknown_keyboard_state_fails_without_key_event(self):
        calls = self.exercise_settings_input([AssertionError("unknown")], expected_error=AssertionError)
        self.assertEqual(["scroll", "tap", "wait", "type"], calls)

    def test_settings_keyboard_that_does_not_hide_fails_without_back(self):
        # Deterministic timeout: first clock call sets the deadline, the next is
        # already beyond it. No real sleep or UI retry is needed in this unit test.
        with patch.object(batch.time, "monotonic", side_effect=[10.0, 15.0]):
            calls = self.exercise_settings_input([(True, True)], expected_error=AssertionError)
        self.assertEqual(["scroll", "tap", "wait", "type", "wait", "key:111"], calls)

    def test_missing_or_negative_timing_cannot_be_reported_as_a_pass(self):
        with self.assertRaises(AssertionError):
            batch.check_response({"status": 200})
        with self.assertRaises(AssertionError):
            batch.check_response({"status": 200, "timing": {"clock": "monotonic_on_device",
                                                             "received_to_operation_start_ms": -1,
                                                             "operation_execution_ms": 2}})


if __name__ == "__main__":
    unittest.main()
