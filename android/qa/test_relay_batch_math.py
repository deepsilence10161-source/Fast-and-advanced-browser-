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

    def test_settings_text_hides_keyboard_before_the_next_scroll(self):
        calls = []
        with patch.object(batch.ui, "scroll_settings_to", side_effect=lambda name: calls.append("scroll") or object()), \
             patch.object(batch.ui, "tap", side_effect=lambda node: calls.append("tap")), \
             patch.object(batch.ui, "wait_for", side_effect=lambda *args: calls.append("wait")), \
             patch.object(batch.ui, "adb", side_effect=lambda *args: calls.append("back" if args[-1] == "4" else "type")), \
             patch.object(batch.ui, "wait_id", side_effect=lambda *args: calls.append("nav")):
            batch.enter_settings_text("field", "nonsecret-fixture")
        self.assertEqual(["scroll", "tap", "wait", "type", "wait", "back", "nav"], calls)

    def test_missing_or_negative_timing_cannot_be_reported_as_a_pass(self):
        with self.assertRaises(AssertionError):
            batch.check_response({"status": 200})
        with self.assertRaises(AssertionError):
            batch.check_response({"status": 200, "timing": {"clock": "monotonic_on_device",
                                                             "received_to_operation_start_ms": -1,
                                                             "operation_execution_ms": 2}})


if __name__ == "__main__":
    unittest.main()
