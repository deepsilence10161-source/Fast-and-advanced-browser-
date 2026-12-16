import copy
import hashlib
import hmac
import json
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path
from unittest.mock import patch

import emulator_relay_batch as batch


class RelayBatchMathTest(unittest.TestCase):
    def test_idle_and_mixed_have_the_required_operation_counts(self):
        self.assertEqual(len(batch.FAST_OPS), 30)
        self.assertNotIn("screenshot", batch.FAST_OPS)
        self.assertEqual(len(batch.MIXED_OPS), 30)
        self.assertEqual(batch.MIXED_OPS.count("screenshot"), 6)
        self.assertEqual(len([op for op in batch.MIXED_OPS if op != "screenshot"]), 24)
        self.assertEqual(set(batch.FAST_OPS), {"health", "tabs", "evaluate", "type", "click"})

    def test_install_guard_refuses_phone_debuggable_or_production_apk(self):
        def fake_adb(*args):
            return "List of devices attached\nemulator-5554\tdevice\n" if args == ("devices",) else "1\n"
        good = "package: name='com.gfbrowser.cibench' versionCode='4'\napplication-label:'GF'\n"
        with patch.dict(batch.os.environ, {"GITHUB_ACTIONS": "true", "ANDROID_HOME": "/fake/sdk"}), \
             patch.object(batch.ui, "adb", side_effect=fake_adb), patch.object(batch.ui, "command", return_value=good):
            batch.require_disposable_ci_emulator(Path("/fake/apk"))
            with patch.object(batch.ui, "command", return_value=good + "application-debuggable\n"), self.assertRaises(AssertionError):
                batch.require_disposable_ci_emulator(Path("/fake/debug.apk"))
            with patch.object(batch.ui, "command", return_value=good.replace("com.gfbrowser.cibench", "com.gfbrowser")), self.assertRaises(AssertionError):
                batch.require_disposable_ci_emulator(Path("/fake/production.apk"))
            with self.assertRaises(AssertionError):
                batch.require_disposable_ci_emulator(Path("/fake/production.apk"), "com.gfbrowser")
            with patch.object(batch.ui, "command", return_value=good.replace("com.gfbrowser.cibench", "com.gfbrowser.cicontrol")):
                batch.require_disposable_ci_emulator(Path("/fake/control.apk"), "com.gfbrowser.cicontrol")
            with patch.object(batch.ui, "adb", return_value="List of devices attached\nphysical-123\tdevice\n"), self.assertRaises(AssertionError):
                batch.require_disposable_ci_emulator(Path("/fake/apk"))
            with patch.object(batch.ui, "adb", return_value="List of devices attached\nemulator-5554\tdevice\nphysical-123\tdevice\n"), self.assertRaises(AssertionError):
                batch.require_disposable_ci_emulator(Path("/fake/apk"))
        with patch.dict(batch.os.environ, {"GITHUB_ACTIONS": "false"}), self.assertRaises(AssertionError):
            batch.require_disposable_ci_emulator(Path("/fake/apk"))

    def test_nearest_rank_and_even_median(self):
        self.assertEqual(batch.stats([4.0, 1.0, 3.0, 2.0]),
                         {"n": 4, "p50_ms": 2.5, "p95_ms": 4.0, "max_ms": 4.0})
        with self.assertRaises(ValueError):
            batch.stats([])

    def test_five_warmups_are_fixed_and_separate_from_the_burst(self):
        self.assertEqual(batch.WARMUPS, ["health", "tabs", "evaluate", "type", "click"])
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
                "received_to_operation_start_ms": a + b + queue + after,
                "scheduler_queue_wait_ms": queue, "snapshot_barrier_wait_ms": 0.0,
                "received_to_operation_start_excluding_barrier_ms": a + b + queue + after,
                "operation_execution_ms": 6.0,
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

    @staticmethod
    def diagnostic_response(hop_at=None):
        timing = RelayBatchMathTest.timing_wire()
        timing.update(receive_process_offset_ms=100.0, operation_start_process_offset_ms=110.0)
        hops = [] if hop_at is None else [{"kind": "main_result", "posted_on_main": False,
                                          "post_ms": hop_at, "enter_ms": hop_at + .1,
                                          "return_ms": hop_at + .2, "callback_ms": None}]
        diagnostic = {"schema": "diagnostic_timing_v1", "clock": "system_nano_process_offset_ms",
                      "t0_frame_received_ms": 100.0, "t1_accepted_ms": 103.0,
                      "t_enqueue_lock_requested_ms": 103.1, "t_enqueue_lock_acquired_ms": 103.2,
                      "t2_lane_enqueue_ms": 104.0, "t_dependencies_ready_ms": 105.0,
                      "t_legacy_dequeued_ms": 106.0, "t_scheduler_selected_ms": 106.2,
                      "t3_worker_pickup_ms": 107.0, "t_worker_lock_requested_ms": 107.1,
                      "t_worker_lock_acquired_ms": 107.2, "t5_exec_start_ms": 110.0,
                      "t6_exec_finish_ms": 116.0, "selection_lock_wait_ms": .05, "selection_scan_ms": .1,
                      "lane": "FAST", "prior_kinds": ["ORDERED"], "main_hops": hops,
                      "t4_first_main_post_ms": hop_at, "t4_first_main_enter_ms": hop_at + .1 if hop_at else None}
        return {"status": 200, "timing": timing, "diagnostic_timing": diagnostic}

    def test_diagnostic_trace_accepts_no_hop_or_ui_hop_on_either_side_of_legacy_start(self):
        for hop in (None, 108.0, 111.0):
            response = self.diagnostic_response(hop)
            timing = batch.check_response(response)
            diag = batch.check_diagnostic_response(response, timing)
            self.assertEqual(diag["t4_first_main_post_ms"], hop)
            self.assertAlmostEqual(diag["t5_exec_start_ms"] - diag["t0_frame_received_ms"], timing["dispatch_ms"])

    def test_diagnostic_trace_rejects_missing_reordered_and_nonadditive_values(self):
        valid = self.diagnostic_response(108.0)
        changes = (("schema", "bad"), ("t3_worker_pickup_ms", None),
                   ("t2_lane_enqueue_ms", 102.0), ("t_dependencies_ready_ms", 106.1),
                   ("t5_exec_start_ms", 110.5), ("lane", "OTHER"),
                   ("prior_kinds", ["untrusted arbitrary value"]), ("selection_scan_ms", float("nan")),
                   ("t4_first_main_post_ms", 107.0))
        for name, value in changes:
            response = copy.deepcopy(valid)
            response["diagnostic_timing"][name] = value
            with self.subTest(name=name), self.assertRaises(AssertionError):
                batch.check_diagnostic_response(response, batch.check_response(response))
        response = self.diagnostic_response()
        response["diagnostic_timing"]["t4_first_main_enter_ms"] = 109.0
        with self.assertRaises(AssertionError):
            batch.check_diagnostic_response(response, batch.check_response(response))

    def test_manual_timing_allows_legacy_fields_but_rejects_partial_new_fields(self):
        legacy = self.timing_wire()
        for key in ("scheduler_queue_wait_ms", "snapshot_barrier_wait_ms", "received_to_operation_start_excluding_barrier_ms"):
            legacy.pop(key)
        checked = batch.check_response({"status": 200, "timing": legacy}, require_scheduler_fields=False)
        self.assertNotIn("snapshot_barrier_wait_ms", checked)
        with self.assertRaises(AssertionError):
            batch.check_response({"status": 200, "timing": legacy})
        legacy["snapshot_barrier_wait_ms"] = 0
        with self.assertRaises(AssertionError):
            batch.check_response({"status": 200, "timing": legacy}, require_scheduler_fields=False)

    def test_all_boundary_targets_and_spike_segments_are_truthful_and_unrounded(self):
        base = batch.check_response({"status": 200, "timing": self.timing_wire(a=.5, b=.5, queue=2., after=1.)})
        samples = [{"index": i, "op": op, **base} for i, op in enumerate(batch.FAST_OPS)]
        result = batch.burst_summary(samples, 12.0, batch.FAST_OPS)
        self.assertTrue(result["target_receive_to_accepted_all_below_10_ms"])
        self.assertTrue(result["target_all_adjusted_dispatch_below_60_ms"])
        self.assertTrue(result["target_adjusted_dispatch_p95_below_40_ms"])
        self.assertEqual(result["per_op"]["type"]["dispatch_ms"]["n"], 6)
        samples[-1] = {"index": 29, "op": batch.FAST_OPS[29], **batch.check_response(
            {"status": 200, "timing": self.timing_wire(a=5., b=5., queue=46., after=4.)})}
        result = batch.burst_summary(samples, 12.0, batch.FAST_OPS)
        self.assertFalse(result["target_receive_to_accepted_all_below_10_ms"])
        self.assertFalse(result["target_all_adjusted_dispatch_below_60_ms"])
        self.assertEqual(result["adjusted_dispatch_at_or_above_60_count"], 1)
        self.assertEqual(result["spikes_at_40_adjusted_or_10_acceptance"][0]["largest_observed_segment"], "accepted_to_dequeue_ms")
        # 29th sorted sample is p95 for n=30; a rounded 40.000 must not make
        # an actual 39.9996 look like a missed threshold (or vice versa).
        for i in (27, 28, 29):
            samples[i] = {"index": i, "op": batch.FAST_OPS[i], **batch.check_response(
                {"status": 200, "timing": self.timing_wire(a=1., b=1., queue=36.9996, after=1.)})}
        result = batch.burst_summary(samples, 12.0, batch.FAST_OPS)
        self.assertEqual(result["fast_overall"]["dispatch_excluding_barrier_ms"]["p95_ms"], 40.0)
        self.assertTrue(result["target_adjusted_dispatch_p95_below_40_ms"])
        samples[0]["index"] = 5
        with self.assertRaises(AssertionError):
            batch.burst_summary(samples, 12.0, batch.FAST_OPS)

    def test_raw_threshold_miss_is_not_hidden_by_barrier_adjustment(self):
        timing = self.timing_wire(a=1, b=1, queue=65, after=1)
        timing["snapshot_barrier_wait_ms"] = 60.0
        timing["received_to_operation_start_excluding_barrier_ms"] -= 60.0
        base = batch.check_response({"status": 200, "timing": timing})
        samples = [{"index": i, "op": op, **base} for i, op in enumerate(batch.FAST_OPS)]
        report = batch.burst_summary(samples, 100, batch.FAST_OPS)
        self.assertFalse(report["target_all_raw_dispatch_below_60_ms"])
        self.assertFalse(report["target_raw_dispatch_p95_below_40_ms"])
        self.assertTrue(report["target_all_adjusted_dispatch_below_60_ms"])
        self.assertTrue(report["target_adjusted_dispatch_p95_below_40_ms"])
        self.assertEqual(len(report["spikes_at_40_raw_or_10_acceptance"]), 30)
        self.assertEqual(len(report["spikes_at_40_adjusted_or_10_acceptance"]), 0)

    def test_mixed_summary_reports_fast_targets_and_screenshot_e2e_separately(self):
        base = batch.check_response({"status": 200, "timing": self.timing_wire()})
        samples = []
        for index, op in enumerate(batch.MIXED_OPS):
            sample = {"index": index, "op": op, **base}
            if op == "screenshot":
                sample.update(local_e2e_ms=125.0, screenshot_jpeg_encode_ms=12.0, screenshot_coalesced=False)
            samples.append(sample)
        report = batch.burst_summary(samples, 500.0, batch.MIXED_OPS)
        self.assertEqual((report["fast_count"], report["screenshot_count"]), (24, 6))
        self.assertEqual(report["fast_overall"]["dispatch_ms"]["n"], 24)
        self.assertEqual(report["local_mixed_screenshot_e2e"]["n"], 6)
        self.assertEqual(report["mean_observed_jpeg_encoding_ms"], 12.0)
        self.assertEqual(report["mean_fast_barrier_credit_ms"], 0.0)
        # A slow screenshot cannot be hidden by a fast-only target summary.
        shot_index = batch.MIXED_OPS.index("screenshot")
        slow_shot = batch.check_response({"status": 200, "timing": self.timing_wire(a=5., b=5., queue=65., after=1.)})
        samples[shot_index].update(slow_shot)
        report = batch.burst_summary(samples, 500.0, batch.MIXED_OPS)
        self.assertTrue(report["target_all_raw_dispatch_below_60_ms"])
        self.assertFalse(report["target_all_commands_raw_dispatch_below_60_ms"])
        self.assertFalse(report["target_all_commands_receive_to_accepted_below_10_ms"])
        self.assertEqual(report["all_commands_overall"]["dispatch_ms"]["n"], 30)
        self.assertEqual(report["all_command_spikes_at_40_raw_or_10_acceptance"][0]["op"], "screenshot")

    def test_semantics_probe_requires_observed_device_timestamp_overlap(self):
        class FakeConnection:
            def __init__(self, cross_start, read_start=510, scroll_after=300):
                self.items = []
                self.cross_start = cross_start
                self.read_start = read_start
                self.scroll_after = scroll_after
            def send(self, text):
                ident = json.loads(text)["id"]
                result, timing = {}, {}
                if ident == "sem-tabs": result = {"active": "a"}
                elif ident == "sem-open": result = {"tab": {"id": "b"}}
                elif ident.startswith("sem-ready-"): result = {"result": True}
                elif ident == "sem-scroll": result = {"result": 300}
                elif ident == "sem-shot":
                    result = {"image_b64": "/9j/fixture"}
                    timing = {"operation_start_process_offset_ms": 100, "screenshot_pixels_process_offset_ms": 500,
                              "screenshot_capture_to_pixels_ms": 400, "screenshot_jpeg_encode_ms": 12}
                elif ident == "sem-read":
                    result = {"result": self.scroll_after}
                    timing = {"receive_process_offset_ms": 200, "operation_start_process_offset_ms": self.read_start, "snapshot_barrier_wait_ms": 300}
                elif ident == "sem-write":
                    result = {"result": True}
                    timing = {"receive_process_offset_ms": 210, "operation_start_process_offset_ms": 520}
                elif ident == "sem-cross":
                    result = {"result": 2}
                    timing = {"operation_start_process_offset_ms": self.cross_start}
                elif ident == "sem-health":
                    result = {"status": "ok"}
                    timing = {"operation_start_process_offset_ms": 350}
                self.items.append(json.dumps({"type": "response", "id": ident, "status": 200, "result": result, "timing": timing}))
            def recv(self, timeout):
                return self.items.pop(0)
        with patch.object(batch.time, "sleep"):
            good = batch.semantics_probe(FakeConnection(300), "nonsecret")
            missed = batch.semantics_probe(FakeConnection(550), "nonsecret")
            unsafe = batch.semantics_probe(FakeConnection(300, read_start=400, scroll_after=500), "nonsecret")
        for key in ("same_tab_read_waits", "same_tab_write_waits", "cross_tab_execution_during_capture",
                    "global_health_during_capture", "full_page_scroll_restored", "fixture_tab_cleanup"):
            self.assertEqual(good[key], "PASS")
        self.assertEqual(missed["cross_tab_execution_during_capture"], "NOT VERIFIED")
        self.assertEqual(unsafe["same_tab_read_waits"], "FAIL")
        self.assertEqual(unsafe["full_page_scroll_restored"], "FAIL")

        class FailingCapture(FakeConnection):
            def send(self, text):
                super().send(text)
                if json.loads(text)["id"] == "sem-shot":
                    reply = json.loads(self.items[-1])
                    reply.update(status=503, reason="screenshot_interrupted", detail="private-detail")
                    self.items[-1] = json.dumps(reply)
        with patch.object(batch.time, "sleep"):
            rejected = batch.semantics_probe(FailingCapture(300), "nonsecret")
        self.assertEqual(rejected["probe_stage"], "capture_and_order")
        self.assertEqual(rejected["response_failures"]["sem-shot"]["reason"], "screenshot_interrupted")
        self.assertNotIn("private-detail", json.dumps(rejected))

        class LoadingFixture(FakeConnection):
            def __init__(self):
                super().__init__(300)
                self.ready_scripts = []
                self.scroll_mutations = 0
            def send(self, text):
                msg = json.loads(text)
                ident = msg["id"]
                super().send(text)
                reply = json.loads(self.items[-1])
                if ident.startswith("sem-ready-"):
                    self.ready_scripts.append(json.loads(msg["args"])["js"])
                    # An initially ready about:blank must not pass the fixture check.
                    reply["result"] = {"result": len(self.ready_scripts) > 1}
                elif ident == "sem-scroll":
                    self.scroll_mutations += 1
                    reply["result"] = {"result": 0}
                elif ident.startswith("sem-scroll-observe-"):
                    reply["result"] = {"result": 300}
                self.items[-1] = json.dumps(reply)
        loading = LoadingFixture()
        with patch.object(batch.time, "sleep"):
            measured = batch.semantics_probe(loading, "nonsecret")
        self.assertEqual(measured["fixture_ready_attempts"], 2)
        self.assertTrue(all("location.href" in js and "scrollHeight" in js for js in loading.ready_scripts))
        self.assertEqual(loading.scroll_mutations, 1)
        self.assertEqual(measured["initial_scroll_observations"], 2)
        self.assertEqual(measured["full_page_scroll_restored"], "PASS")
        batch.require_semantics_verified(measured)

    def test_unverified_or_failed_semantics_cannot_be_reported_as_green(self):
        verified = {key: "PASS" for key in batch.SEMANTICS_CONTROLS}
        batch.require_semantics_verified(verified)
        for key in batch.SEMANTICS_CONTROLS:
            for state in ("FAIL", "NOT VERIFIED", "private-value"):
                candidate = dict(verified, **{key: state})
                with self.assertRaises(batch.SafeBenchmarkFailure) as caught:
                    batch.require_semantics_verified(candidate)
                self.assertNotIn("private-value", str(caught.exception))
        with self.assertRaises(batch.SafeBenchmarkFailure):
            batch.require_semantics_verified({})

    def test_barrier_credit_is_subtracted_only_once_and_must_fit_actual_wait(self):
        timing = self.timing_wire(a=1, b=2, queue=12, after=4)
        timing["snapshot_barrier_wait_ms"] = 7.0
        timing["received_to_operation_start_excluding_barrier_ms"] -= 7.0
        checked = batch.check_response({"status": 200, "timing": timing})
        self.assertEqual(checked["dispatch_ms"], 19.0)
        self.assertEqual(checked["dispatch_excluding_barrier_ms"], 12.0)
        timing["snapshot_barrier_wait_ms"] = 17.0
        timing["received_to_operation_start_excluding_barrier_ms"] = 2.0
        with self.assertRaises(AssertionError):
            batch.check_response({"status": 200, "timing": timing})

    def test_fixture_results_are_checked_without_storing_screenshots(self):
        valid = {"health": {"status": "ok"}, "tabs": {"tabs": []},
                 "evaluate": {"result": 2}, "type": {"ok": True}, "click": {"ok": True},
                 "screenshot": {"image_b64": "/9j/fixture"}}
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

    def test_rerun_clears_old_relay_results_but_preserves_ui_report(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for name in ("relay-batch.json", "relay-batch-partial.json", "relay-bootstrap.json", "relay-failure.txt", "report.txt"):
                (root / name).write_text("old", encoding="utf-8")
            batch.clear_previous_relay_results(root)
            self.assertEqual(sorted(path.name for path in root.iterdir()), ["report.txt"])

    def test_response_diagnostics_allow_only_fixed_codes_and_no_private_text(self):
        secret = "private-value-not-for-reporting"
        safe = batch.safe_response_failure(503, {"reason": "screenshot_interrupted", "detail": secret})
        self.assertEqual(safe, {"http_status": 503, "reason": "screenshot_interrupted", "detail_category": "other"})
        classified = batch.safe_response_failure(503, {"reason": "screenshot_interrupted", "detail": "The visible browser changed during capture."})
        self.assertEqual(classified["detail_category"], "copy_context_changed_or_unsettled")
        for reason in ("screenshot_memory_limit", "screenshot_allocation_failed", "screenshot_output_limit"):
            diagnostic = batch.safe_response_failure(503, {"reason": reason, "detail": secret})
            self.assertEqual(diagnostic["reason"], reason)
            self.assertNotIn(secret, json.dumps(diagnostic))
        unknown = batch.safe_response_failure(secret, {"reason": secret, "detail": secret})
        self.assertEqual(unknown, {"http_status": "invalid", "reason": "other", "detail_category": "other"})
        with self.assertRaises(batch.SafeBenchmarkFailure) as caught:
            batch.check_response({"status": 503, "reason": secret, "detail": secret})
        self.assertNotIn(secret, str(caught.exception))
        self.assertNotIn(secret, json.dumps(caught.exception.diagnostic))

    def test_mixed_burst_failure_records_only_safe_operation_and_reason(self):
        class Connection:
            def send(self, data):
                pass
        response = {"id": "mixed-batch-4", "status": 503,
                    "reason": "screenshot_interrupted", "detail": "private-detail"}
        with patch.object(batch, "recv_response", return_value=response):
            with self.assertRaises(batch.SafeBenchmarkFailure) as caught:
                batch.run_burst(Connection(), "nonsecret-test-key", "mixed", batch.MIXED_OPS)
        diagnostic = caught.exception.diagnostic
        self.assertEqual((diagnostic["stage"], diagnostic["index"], diagnostic["operation"]), ("mixed", 4, "screenshot"))
        self.assertEqual(diagnostic["reason"], "screenshot_interrupted")
        self.assertNotIn("private-detail", json.dumps(diagnostic))

    def test_screenshot_load_reports_a_safe_rejection_and_never_retains_response(self):
        load = batch.ScreenshotLoad("private-token")
        with patch.object(batch.ui, "post_profile", return_value=(503, {"reason": "screenshot_interrupted", "detail": "private-detail"})):
            load.run()
        self.assertEqual(load.error, {"issue": "request_rejected", "http_status": 503,
                                      "reason": "screenshot_interrupted", "detail_category": "other"})
        with patch.object(load.thread, "join"), patch.object(load.thread, "is_alive", return_value=False):
            with self.assertRaises(batch.SafeBenchmarkFailure) as caught:
                load.finish(10, 20)
        self.assertNotIn("private", json.dumps(caught.exception.diagnostic))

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
