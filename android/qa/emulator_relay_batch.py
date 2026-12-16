#!/usr/bin/env python3
"""Cold + 30-fast idle and 24-fast/6-screenshot WSS bursts on a CI emulator.

CI-only APK has a separate application ID and trusts a one-run CA only for
localhost. Both web fixture and WSS server bind to the runner's loopback, and
adb reverse connects the disposable emulator to them. This is NOT a real relay
or a phone test. No production endpoint, user data or user credential is used.
"""
from __future__ import annotations

import argparse
import hashlib
import hmac
import http.server
import json
import math
import os
import queue
import re
import secrets
import ssl
import statistics
import threading
import time
import xml.etree.ElementTree as ET
from pathlib import Path

import emulator_ui_smoke as ui

PACKAGE = "com.gfbrowser.cibench"
RESULTS = Path("android/qa/results")
FAST_OPS = ["health", "tabs", "evaluate", "type", "click"] * 6
MIXED_FAST = ["health", "tabs", "evaluate", "type", "click"] * 4 + ["health", "tabs", "evaluate", "click"]
MIXED_OPS = [op for i in range(6) for op in MIXED_FAST[i * 4:(i + 1) * 4] + ["screenshot"]]
WARMUPS = ["health", "tabs", "evaluate", "type", "click"]
STAGES: list[dict] = []  # Fixed stage names and booleans only; never credentials.
SENSITIVE_VISIBLE = False  # On failure never dump a visible one-time token to disk.
# Fixed app-owned codes only: never persist arbitrary response text, page data,
# IDs, bearer tokens, or exception messages in diagnostics.
SAFE_REASONS = frozenset({
    "screenshot_interrupted", "screenshot_restore_failed", "screenshot_cleanup_pending_not_started",
    "screenshot_timeout", "screenshot_memory_limit", "screenshot_allocation_failed", "screenshot_output_limit",
    "queue_full_not_started", "queue_stopping_not_started",
    "queue_expired_not_started", "queue_cancelled_not_started", "tab_change_pending_not_started",
    "result_unknown", "page_safety_unavailable", "paused_by_user", "manual_intervention",
    "forbidden", "not_found", "duplicate_command", "unauthorized", "rate_limited",
})
SAFE_DETAILS = {
    "The browser must be visible for PixelCopy capture.": "browser_not_visible",
    "The visible browser changed during capture.": "copy_context_changed_or_unsettled",
    "The visible browser or agent mode changed during capture.": "capture_mutation_context_changed",
    "The page changed during capture.": "capture_page_changed",
    "The touch gesture is no longer active.": "touch_gesture_inactive",
}
SEMANTICS_CONTROLS = ("same_tab_read_waits", "same_tab_write_waits", "cross_tab_execution_during_capture",
                      "global_health_during_capture", "full_page_scroll_restored", "fixture_tab_cleanup")


def safe_response_failure(status, body) -> dict:
    """Return bounded diagnostics without reflecting untrusted values."""
    clean_status = status if type(status) is int and 100 <= status <= 599 else "invalid"
    body = body if isinstance(body, dict) else {}
    reason = body.get("reason")
    if not isinstance(reason, str) or reason not in SAFE_REASONS:
        reason = "unspecified" if reason is None else "other"
    detail = body.get("detail")
    category = SAFE_DETAILS.get(detail, "other") if isinstance(detail, str) else "none"
    return {"http_status": clean_status, "reason": reason, "detail_category": category}


class SafeBenchmarkFailure(AssertionError):
    """Only fixed, explicitly sanitized fields may be passed to this exception."""
    def __init__(self, diagnostic: dict):
        self.diagnostic = diagnostic
        super().__init__("Benchmark failure: " + json.dumps(diagnostic, sort_keys=True))


def clear_previous_relay_results(directory: Path) -> None:
    """A failed rerun must not leave a previous successful report in its folder."""
    directory.mkdir(parents=True, exist_ok=True)
    for name in ("relay-batch.json", "relay-batch-partial.json", "relay-bootstrap.json",
                 "relay-failure.txt", "relay-failure-control.json", "relay-failure-hierarchy.xml"):
        (directory / name).unlink(missing_ok=True)


def require_semantics_verified(report: dict) -> None:
    """A failed or unobserved safety control must not yield a green benchmark."""
    states = {key: report.get(key) if report.get(key) in ("PASS", "FAIL", "NOT VERIFIED") else "NOT VERIFIED"
              for key in SEMANTICS_CONTROLS}
    if any(value != "PASS" for value in states.values()):
        raise SafeBenchmarkFailure({"stage": "semantics_probe", "issue": "failed_or_unverified", "controls": states})


SEGMENT_FIELDS = {
    "receive_to_processing_ms": "received_to_processing_start_ms",
    "processing_to_accepted_ms": "processing_start_to_accepted_ms",
    "receive_to_accepted_ms": "received_to_accepted_ms",
    "accepted_to_dequeue_ms": "accepted_to_dequeued_ms",
    "dequeue_to_start_ms": "dequeued_to_operation_start_ms",
    "accepted_to_start_ms": "accepted_to_operation_start_ms",
    "dispatch_ms": "received_to_operation_start_ms",
    "scheduler_queue_wait_ms": "scheduler_queue_wait_ms",
    "snapshot_barrier_wait_ms": "snapshot_barrier_wait_ms",
    "dispatch_excluding_barrier_ms": "received_to_operation_start_excluding_barrier_ms",
    "execution_ms": "operation_execution_ms",
}


def args_for(op: str) -> dict:
    if op == "evaluate":
        return {"js": "1+1"}
    if op == "screenshot":
        return {"quality": 45, "maxWidth": 320, "fullPage": False}
    if op == "type":
        return {"selector": "#plain", "text": "x", "clear": False, "perKeyDelayMs": 0}
    if op == "click":
        return {"selector": "#clickOnce"}
    return {}


def envelope(key: str, identifier: str, op: str, args: dict) -> str:
    ts = int(time.time() * 1000)
    arg_string = json.dumps(args, separators=(",", ":"), ensure_ascii=False)
    payload = f"{identifier}|{ts}|{op}|{arg_string}".encode()
    sig = hmac.new(key.encode(), payload, hashlib.sha256).hexdigest()
    return json.dumps({"id": identifier, "ts": ts, "op": op, "args": arg_string, "sig": sig}, separators=(",", ":"))


def stats(values: list[float]) -> dict:
    if not values:
        raise ValueError("No samples")
    ordered = sorted(values)
    return {"n": len(ordered), "p50_ms": round(statistics.median(ordered), 3),
            "p95_ms": round(ordered[math.ceil(len(ordered) * .95) - 1], 3),
            "max_ms": round(ordered[-1], 3)}


def recv_response(connection, pending: set[str], timeout: float = 30) -> dict:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        text = connection.recv(timeout=max(0.1, deadline - time.monotonic()))
        message = json.loads(text)
        if message.get("type") == "response" and message.get("id") in pending:
            return message
    raise AssertionError("A batch response was not received")


def check_response(response: dict, *, require_scheduler_fields: bool = True) -> dict[str, float]:
    if response.get("status") != 200:
        raise SafeBenchmarkFailure({"stage": "relay_response", **safe_response_failure(response.get("status"), response)})
    timing = response.get("timing")
    if not isinstance(timing, dict) or timing.get("clock") != "monotonic_on_device":
        raise AssertionError("On-device timing fields were not returned")
    if timing.get("receive_callback_on_main_thread") is not False or timing.get("acceptance_worker_on_main_thread") is not False:
        raise AssertionError("Background-thread controls are missing or reported main-thread work")
    values = {}
    scheduler_keys = {"scheduler_queue_wait_ms", "snapshot_barrier_wait_ms", "dispatch_excluding_barrier_ms"}
    present = {key for key in scheduler_keys if SEGMENT_FIELDS[key] in timing}
    if (require_scheduler_fields or present) and present != scheduler_keys:
        raise AssertionError("Incomplete scheduler timing fields")
    for key, wire_name in SEGMENT_FIELDS.items():
        if key in scheduler_keys and not present:
            continue
        value = timing.get(wire_name)
        if isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(value) or value < 0:
            raise AssertionError("Invalid on-device timing segment")
        values[key] = float(value)
    for total, left, right in (
        ("receive_to_accepted_ms", "receive_to_processing_ms", "processing_to_accepted_ms"),
        ("accepted_to_start_ms", "accepted_to_dequeue_ms", "dequeue_to_start_ms"),
        ("dispatch_ms", "receive_to_accepted_ms", "accepted_to_start_ms"),
    ):
        if not math.isclose(values[total], values[left] + values[right], rel_tol=1e-8, abs_tol=1e-6):
            raise AssertionError("Timing segments do not add to their declared boundary")
    if present:
        if not math.isclose(values["dispatch_ms"], values["dispatch_excluding_barrier_ms"] + values["snapshot_barrier_wait_ms"], rel_tol=1e-8, abs_tol=1e-6):
            raise AssertionError("Barrier attribution does not add to dispatch")
        if values["snapshot_barrier_wait_ms"] > values["accepted_to_start_ms"] or values["scheduler_queue_wait_ms"] > values["accepted_to_start_ms"]:
            raise AssertionError("Queue or barrier attribution exceeds observed acceptance-to-start")
    return values


def check_diagnostic_response(response: dict, timing: dict[str, float]) -> dict:
    """Validate the diagnostic-only timestamps against the unchanged raw metric.

    t5 is the legacy operation/engine-call start, not necessarily the first UI
    entry. Thus a first main hop can be before OR after t5; do not force an order.
    All timestamps here are process-relative System.nanoTime milliseconds.
    """
    diag = response.get("diagnostic_timing")
    if not isinstance(diag, dict) or diag.get("schema") != "diagnostic_timing_v1" or diag.get("clock") != "system_nano_process_offset_ms":
        raise AssertionError("Diagnostic timing schema missing")

    def number(mapping: dict, name: str, *, optional: bool = False):
        value = mapping.get(name)
        if optional and value is None:
            return None
        if isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(value) or value < 0:
            raise AssertionError("Invalid diagnostic timestamp or duration")
        return float(value)

    chronological = (
        "t0_frame_received_ms", "t1_accepted_ms", "t_enqueue_lock_requested_ms", "t_enqueue_lock_acquired_ms",
        "t2_lane_enqueue_ms", "t_dependencies_ready_ms", "t_legacy_dequeued_ms", "t_scheduler_selected_ms",
        "t3_worker_pickup_ms", "t_worker_lock_requested_ms", "t_worker_lock_acquired_ms", "t5_exec_start_ms", "t6_exec_finish_ms",
    )
    values = [number(diag, name) for name in chronological]
    if any(a > b + 0.000001 for a, b in zip(values, values[1:])):
        raise AssertionError("Diagnostic timestamps are out of order")
    number(diag, "selection_lock_wait_ms")
    number(diag, "selection_scan_ms")
    prior = diag.get("prior_kinds")
    if not isinstance(prior, list) or len(prior) > 64 or any(kind not in {"GLOBAL", "CONTROL", "ORDERED", "SNAPSHOT", "STREAM"} for kind in prior):
        raise AssertionError("Diagnostic predecessor kinds are invalid")
    if diag.get("lane") not in ("FAST", "SLOW"):
        raise AssertionError("Diagnostic lane is invalid")

    t0, t1 = diag["t0_frame_received_ms"], diag["t1_accepted_ms"]
    legacy_dequeue, t5, t6 = diag["t_legacy_dequeued_ms"], diag["t5_exec_start_ms"], diag["t6_exec_finish_ms"]
    for actual, expected in ((t1 - t0, timing["receive_to_accepted_ms"]),
                             (legacy_dequeue - t1, timing["accepted_to_dequeue_ms"]),
                             (t5 - legacy_dequeue, timing["dequeue_to_start_ms"]),
                             (t5 - t0, timing["dispatch_ms"]),
                             (t6 - t5, timing["execution_ms"])):
        if not math.isclose(actual, expected, rel_tol=1e-8, abs_tol=0.00001):
            raise AssertionError("Diagnostic timestamps disagree with the unchanged raw measurement")
    wire = response["timing"]
    for key, expected in (("receive_process_offset_ms", t0), ("operation_start_process_offset_ms", t5)):
        raw = wire.get(key)
        if isinstance(raw, bool) or not isinstance(raw, (int, float)) or not math.isclose(raw, expected, rel_tol=1e-8, abs_tol=0.00001):
            raise AssertionError("Diagnostic process origin differs from the existing trace")

    hops = diag.get("main_hops")
    if not isinstance(hops, list) or len(hops) > 256:
        raise AssertionError("Diagnostic main-hop list missing or invalid")
    for hop in hops:
        if not isinstance(hop, dict) or hop.get("kind") not in {"main_result", "webview_script", "pixelcopy_request"} or type(hop.get("posted_on_main")) is not bool:
            raise AssertionError("Invalid diagnostic main-hop metadata")
        post = number(hop, "post_ms")
        enter = number(hop, "enter_ms", optional=True)
        returned = number(hop, "return_ms", optional=True)
        callback = number(hop, "callback_ms", optional=True)
        if post < diag["t3_worker_pickup_ms"] or (enter is not None and enter < post) or (returned is not None and (enter is None or returned < enter)) or (callback is not None and (enter is None or callback < enter)):
            raise AssertionError("Diagnostic main-hop timestamps are out of order")
    first_post = number(diag, "t4_first_main_post_ms", optional=True)
    first_enter = number(diag, "t4_first_main_enter_ms", optional=True)
    if hops:
        first = min(hops, key=lambda h: h["post_ms"])
        if first_post != first["post_ms"] or first_enter != first.get("enter_ms"):
            raise AssertionError("First main hop does not match the event list")
    elif first_post is not None or first_enter is not None:
        raise AssertionError("A no-main-hop operation has invented UI timestamps")
    return diag


def burst_summary(samples: list[dict], elapsed_ms: float, ops: list[str]) -> dict:
    if len(samples) != 30 or [s["index"] for s in samples] != list(range(30)):
        raise AssertionError("Exactly 30 samples sorted by send index are required")
    if [s["op"] for s in samples] != ops:
        raise AssertionError("Burst operation order differs from the fixed workload")
    fast = [sample for sample in samples if sample["op"] != "screenshot"]
    shots = [sample for sample in samples if sample["op"] == "screenshot"]
    metrics = {field: stats([sample[field] for sample in fast]) for field in SEGMENT_FIELDS}
    all_command_metrics = {field: stats([sample[field] for sample in samples]) for field in SEGMENT_FIELDS}
    per_op = {}
    for op in ("health", "tabs", "evaluate", "type", "click", "screenshot"):
        subset = [sample for sample in samples if sample["op"] == op]
        if subset:
            per_op[op] = {field: stats([sample[field] for sample in subset]) for field in SEGMENT_FIELDS}
    adjusted = sorted(sample["dispatch_excluding_barrier_ms"] for sample in fast)
    raw = sorted(sample["dispatch_ms"] for sample in fast)
    all_raw = sorted(sample["dispatch_ms"] for sample in samples)
    p95 = adjusted[math.ceil(len(adjusted) * .95) - 1]
    raw_p95 = raw[math.ceil(len(raw) * .95) - 1]
    all_raw_p95 = all_raw[math.ceil(len(all_raw) * .95) - 1]
    segments = ("receive_to_processing_ms", "processing_to_accepted_ms", "accepted_to_dequeue_ms", "dequeue_to_start_ms")
    spikes, raw_spikes, all_raw_spikes = [], [], []
    for sample in samples:
        if sample["dispatch_ms"] >= 40 or sample["receive_to_accepted_ms"] >= 10:
            largest = max(segments, key=lambda key: sample[key])
            spike = {"index": sample["index"], "op": sample["op"],
                     "raw_dispatch_ms": sample["dispatch_ms"],
                     "adjusted_dispatch_ms": sample["dispatch_excluding_barrier_ms"],
                     "snapshot_barrier_wait_ms": sample["snapshot_barrier_wait_ms"],
                     "largest_observed_segment": largest,
                     "largest_observed_segment_ms": sample[largest]}
            all_raw_spikes.append(spike)
            if sample["op"] != "screenshot":
                raw_spikes.append(spike)
                if sample["dispatch_excluding_barrier_ms"] >= 40 or sample["receive_to_accepted_ms"] >= 10:
                    spikes.append(spike)
    encodes = [s["screenshot_jpeg_encode_ms"] for s in shots if s.get("screenshot_jpeg_encode_ms") is not None]
    barriers = [s["snapshot_barrier_wait_ms"] for s in fast]
    return {"sample_count": 30, "fast_count": len(fast), "screenshot_count": len(shots),
            "batch_total_ms": round(elapsed_ms, 3),
            "target_raw_dispatch_p95_below_40_ms": raw_p95 < 40,
            "target_all_raw_dispatch_below_60_ms": all(s["dispatch_ms"] < 60 for s in fast),
            "raw_dispatch_at_or_above_60_count": sum(s["dispatch_ms"] >= 60 for s in fast),
            "target_adjusted_dispatch_p95_below_40_ms": p95 < 40,
            "target_all_adjusted_dispatch_below_60_ms": all(s["dispatch_excluding_barrier_ms"] < 60 for s in fast),
            "adjusted_dispatch_at_or_above_60_count": sum(s["dispatch_excluding_barrier_ms"] >= 60 for s in fast),
            "target_receive_to_accepted_all_below_10_ms": all(s["receive_to_accepted_ms"] < 10 for s in fast),
            "target_all_commands_receive_to_accepted_below_10_ms": all(s["receive_to_accepted_ms"] < 10 for s in samples),
            "target_all_commands_raw_dispatch_below_60_ms": all(s["dispatch_ms"] < 60 for s in samples),
            "target_all_commands_raw_dispatch_p95_below_40_ms": all_raw_p95 < 40,
            "all_commands_raw_dispatch_at_or_above_60_count": sum(s["dispatch_ms"] >= 60 for s in samples),
            "all_commands_overall": all_command_metrics,
            "fast_overall": metrics, "per_op": per_op,
            "mean_fast_barrier_credit_ms": round(statistics.mean(barriers), 3),
            "mean_positive_fast_barrier_credit_ms": round(statistics.mean([v for v in barriers if v > 0]), 3) if any(v > 0 for v in barriers) else None,
            "mean_observed_jpeg_encoding_ms": round(statistics.mean(encodes), 3) if encodes else None,
            "jpeg_encoding_sample_count": len(encodes),
            "local_mixed_screenshot_e2e": stats([s["local_e2e_ms"] for s in shots]) if shots else None,
            "screenshot_coalesced_count": sum(bool(s.get("screenshot_coalesced")) for s in shots),
            "spikes_at_40_raw_or_10_acceptance": raw_spikes,
            "all_command_spikes_at_40_raw_or_10_acceptance": all_raw_spikes,
            "spikes_at_40_adjusted_or_10_acceptance": spikes, "samples": samples}


def validate_result(op: str, response: dict) -> None:
    """Check the inert fixture result in memory; never save image contents."""
    result = response.get("result")
    if not isinstance(result, dict):
        raise AssertionError("Relay result object missing")
    if op == "health" and result.get("status") != "ok":
        raise AssertionError("Relay health result invalid")
    if op == "tabs" and not isinstance(result.get("tabs"), list):
        raise AssertionError("Relay tabs result invalid")
    if op == "evaluate" and result.get("result") != 2:
        raise AssertionError("Relay evaluate fixture result invalid")
    if op in ("type", "click") and result.get("ok") is not True:
        raise AssertionError("Relay fixture input result invalid")
    if op == "screenshot":
        image = result.get("image_b64")
        if not isinstance(image, str) or not image.startswith("/9j/"):
            raise AssertionError("Relay screenshot JPEG result invalid")


def send_one(connection, key: str, identifier: str, op: str) -> dict:
    connection.send(envelope(key, identifier, op, args_for(op)))
    response = recv_response(connection, {identifier})
    timing = check_response(response)
    diagnostic = check_diagnostic_response(response, timing)
    validate_result(op, response)
    return {"op": op, **timing, "diagnostic_timing": diagnostic}


def warmup(connection, key: str, label: str) -> list[dict]:
    # Exactly five are stored separately and excluded from burst statistics.
    return [send_one(connection, key, f"{label}-warm-{i}", op) for i, op in enumerate(WARMUPS)]


def run_burst(connection, key: str, label: str, ops: list[str]) -> tuple[dict, int, int]:
    outstanding = {}
    started = time.perf_counter_ns()
    for index, op in enumerate(ops):
        ident = f"{label}-batch-{index}"
        sent_at = time.perf_counter_ns()
        outstanding[ident] = (index, op, sent_at)
        connection.send(envelope(key, ident, op, args_for(op)))
    samples = []
    while outstanding:
        response = recv_response(connection, set(outstanding))
        received_at = time.perf_counter_ns()
        index, op, sent_at = outstanding.pop(response["id"])
        if response.get("status") != 200:
            raise SafeBenchmarkFailure({
                "stage": label if label in {"idle", "mixed", "http-loaded"} else "other",
                "index": index if type(index) is int and 0 <= index < 30 else "invalid",
                "operation": op if op in {"health", "tabs", "evaluate", "type", "click", "screenshot"} else "other",
                **safe_response_failure(response.get("status"), response),
            })
        timing = check_response(response)
        diagnostic = check_diagnostic_response(response, timing)
        validate_result(op, response)
        sample = {"index": index, "op": op, **timing, "diagnostic_timing": diagnostic}
        if op == "screenshot":
            wire = response["timing"]
            sample["local_e2e_ms"] = (received_at - sent_at) / 1_000_000.0
            sample["screenshot_coalesced"] = wire.get("screenshot_coalesced") is True
            for name in ("screenshot_capture_to_pixels_ms", "screenshot_jpeg_encode_ms"):
                value = wire.get(name)
                if value is not None and (isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(value) or value < 0):
                    raise AssertionError("Invalid screenshot phase measurement")
                sample[name] = value
        samples.append(sample)
    finished = time.perf_counter_ns()
    samples.sort(key=lambda sample: sample["index"])
    return burst_summary(samples, (finished - started) / 1_000_000, ops), started, finished


def semantics_probe(connection, key: str) -> dict:
    """Best-effort real-WebView controls; only fixture booleans/timings are saved."""
    report = {"scope": "CI-only disposable emulator, two fixture tabs, loopback WSS",
              "same_tab_read_waits": "NOT VERIFIED", "same_tab_write_waits": "NOT VERIFIED",
              "cross_tab_execution_during_capture": "NOT VERIFIED", "full_page_scroll_restored": "NOT VERIFIED",
              "global_health_during_capture": "NOT VERIFIED", "screencast_per_frame": "JVM fake-engine test only"}
    tab_b = None
    stage = "tabs"

    def request(identifier: str, op: str, args: dict) -> dict:
        connection.send(envelope(key, identifier, op, args))
        return recv_response(connection, {identifier}, 30)

    try:
        tabs = request("sem-tabs", "tabs", {})
        if tabs.get("status") != 200:
            raise AssertionError("Fixture tab list failed")
        tab_a = tabs.get("result", {}).get("active")
        if not isinstance(tab_a, str) or not tab_a:
            raise AssertionError("Fixture active tab missing")
        stage = "open"
        opened = request("sem-open", "POST /v1/profiles/default/tabs",
                         {"action": "open", "url": "http://127.0.0.1:18765/two"})
        if opened.get("status") != 200:
            raise AssertionError("Fixture second tab could not be opened")
        tab_b = opened.get("result", {}).get("tab", {}).get("id")
        if not isinstance(tab_b, str) or not tab_b or tab_b == tab_a:
            raise AssertionError("Fixture second tab ID invalid")
        stage = "ready"
        end = time.monotonic() + 25
        # A just-opened about:blank can already report readyState=complete.
        # Require the exact inert fixture AND a laid-out scrollable document.
        ready_js = ("location.href === 'http://127.0.0.1:18765/two' && "
                    "document.readyState === 'complete' && "
                    "document.documentElement.scrollHeight > window.innerHeight + 200")
        for attempt in range(100):
            ready = request(f"sem-ready-{attempt}", "evaluate", {"tab_id": tab_b, "js": ready_js})
            if ready.get("status") == 200 and ready.get("result", {}).get("result") is True:
                report["fixture_ready_attempts"] = attempt + 1
                break
            if time.monotonic() >= end:
                raise AssertionError("Fixture tab did not finish loading")
            time.sleep(.1)
        else:
            raise AssertionError("Fixture tab did not finish loading")
        stage = "initial_scroll"
        scrolled = request("sem-scroll", "evaluate", {"tab_id": tab_b,
                           "js": "(function(){window.scrollTo(0,300);return window.scrollY})()"})
        before = scrolled.get("result", {}).get("result")
        observations = 1
        # Observe the one fixture scroll without sending it again; WebView can
        # report its new scroll position only after the initiating JS returns.
        for attempt in range(20):
            valid = not isinstance(before, bool) and isinstance(before, (int, float)) and math.isfinite(before)
            if scrolled.get("status") != 200 or (valid and before >= 100):
                break
            time.sleep(.1)
            scrolled = request(f"sem-scroll-observe-{attempt}", "evaluate", {"tab_id": tab_b, "js": "window.scrollY"})
            before = scrolled.get("result", {}).get("result")
            observations += 1
        report["initial_scroll_observations"] = observations
        report["initial_scroll_status"] = safe_response_failure(scrolled.get("status"), scrolled)["http_status"]
        if not isinstance(before, bool) and isinstance(before, (int, float)) and math.isfinite(before):
            report["initial_scroll_y"] = before
        if (scrolled.get("status") != 200 or isinstance(before, bool) or not isinstance(before, (int, float))
                or not math.isfinite(before) or before < 100):
            raise AssertionError("Fixture initial scroll was unavailable")

        stage = "capture_and_order"
        connection.send(envelope(key, "sem-shot", "screenshot", {"tab_id": tab_b, "quality": 45,
                        "maxWidth": 320, "fullPage": True}))
        # The multi-frame capture has deliberate scroll-settle pauses. Wait a
        # little to make the cross-tab overlap test observable, then confirm
        # overlap from process-relative device timestamps rather than assuming it.
        time.sleep(.15)
        calls = [("sem-read", "evaluate", {"tab_id": tab_b, "js": "window.scrollY"}),
                 ("sem-write", "evaluate", {"tab_id": tab_b, "js": "window.__gf_dual_probe=1; true"}),
                 ("sem-cross", "evaluate", {"tab_id": tab_a, "js": "1+1"}),
                 ("sem-health", "health", {})]
        for ident, op, args in calls:
            connection.send(envelope(key, ident, op, args))
        pending = {"sem-shot", *(item[0] for item in calls)}
        replies = {}
        while pending:
            item = recv_response(connection, pending, 30)
            pending.remove(item["id"])
            replies[item["id"]] = item
        if any(item.get("status") != 200 for item in replies.values()):
            report["response_statuses"] = {name: safe_response_failure(item.get("status"), item)["http_status"] for name, item in replies.items()}
            report["response_failures"] = {name: safe_response_failure(item.get("status"), item)
                                           for name, item in replies.items() if item.get("status") != 200}
            raise AssertionError("One fixture operation returned an error")
        validate_result("screenshot", replies["sem-shot"])
        shot_timing = replies["sem-shot"].get("timing", {})
        start = shot_timing.get("operation_start_process_offset_ms")
        secured = shot_timing.get("screenshot_pixels_process_offset_ms")
        if any(isinstance(v, bool) or not isinstance(v, (int, float)) for v in (start, secured)):
            raise AssertionError("Capture ordering timestamps missing")
        for ident, report_key in (("sem-read", "same_tab_read_waits"), ("sem-write", "same_tab_write_waits")):
            timing = replies[ident].get("timing", {})
            receive = timing.get("receive_process_offset_ms")
            op_start = timing.get("operation_start_process_offset_ms")
            valid = all(not isinstance(v, bool) and isinstance(v, (int, float)) and math.isfinite(v)
                        for v in (receive, op_start))
            if valid and receive < secured:
                report[report_key] = "PASS" if op_start >= secured else "FAIL"
        cross = replies["sem-cross"].get("timing", {}).get("operation_start_process_offset_ms")
        cross_result = replies["sem-cross"].get("result", {}).get("result")
        report["cross_tab_execution_during_capture"] = "PASS" if isinstance(cross, (int, float)) and start <= cross < secured and cross_result == 2 else "NOT VERIFIED"
        health = replies["sem-health"].get("timing", {}).get("operation_start_process_offset_ms")
        report["global_health_during_capture"] = "PASS" if isinstance(health, (int, float)) and start <= health < secured else "NOT VERIFIED"
        after = replies["sem-read"].get("result", {}).get("result")
        report["full_page_scroll_restored"] = "PASS" if isinstance(after, (int, float)) and abs(after - before) < 2 else "FAIL"
        report["capture_to_pixels_ms"] = shot_timing.get("screenshot_capture_to_pixels_ms")
        report["jpeg_encode_ms"] = shot_timing.get("screenshot_jpeg_encode_ms")
        report["same_tab_read_barrier_credit_ms"] = replies["sem-read"].get("timing", {}).get("snapshot_barrier_wait_ms")
    except Exception as error:
        report["probe_error"] = type(error).__name__
        report["probe_stage"] = stage
    finally:
        if tab_b is not None:
            try:
                closed = request("sem-close", "POST /v1/profiles/default/tabs", {"action": "close", "tab_id": tab_b})
                report["fixture_tab_cleanup"] = "PASS" if closed.get("status") == 200 else "FAIL"
            except Exception:
                report["fixture_tab_cleanup"] = "FAIL"
    return report


def verify_heartbeat(connection, key: str) -> None:
    heartbeat = json.loads(connection.recv(timeout=20))
    if heartbeat.get("op") != "heartbeat":
        raise AssertionError("Isolated relay heartbeat missing")
    payload = f"{heartbeat['id']}|{heartbeat['ts']}|heartbeat|{heartbeat['args']}".encode()
    if not hmac.compare_digest(heartbeat.get("sig", ""), hmac.new(key.encode(), payload, hashlib.sha256).hexdigest()):
        raise AssertionError("Isolated relay heartbeat signature mismatch")


def parse_keyboard_state(dump: str) -> tuple[bool, bool | None]:
    """Parse only visibility flags; never save the potentially sensitive dump."""
    shown = re.search(r"\bmInputShown=(true|false)\b", dump)
    view = re.search(r"\bmIsInputViewShown=(true|false)\b", dump)
    if shown is None:
        raise AssertionError("Keyboard visibility is unavailable; refusing an unsafe Back key")
    return shown.group(1) == "true", (view.group(1) == "true") if view else None


def keyboard_state() -> tuple[bool, bool | None]:
    return parse_keyboard_state(ui.adb("shell", "dumpsys", "input_method", timeout=20))


def password_accessibility_mask(node: ET.Element) -> str:
    """Inspect an ephemeral field only in memory; do not record its contents."""
    if node.get("password") != "true":
        raise AssertionError("Sensitive test field was not marked as a password")
    shown = node.get("text") or ""
    if any(char not in "•●*" for char in shown):
        raise AssertionError("Sensitive test field accessibility text was not fully masked")
    return "masked" if shown else "empty"


def enter_settings_text(field_id: str, text: str) -> None:
    """Enter only an ephemeral fixture value; hide the IME before scrolling again."""
    stage = {"field": field_id, "input_finished": False}
    STAGES.append(stage)
    ui.tap(ui.scroll_settings_to(field_id))
    ui.wait_for(lambda tree: (n if (n := ui.node_by_id(tree, field_id)) is not None and n.get("focused") == "true" else None),
                "test settings field focus", 25)
    ui.adb("shell", "input", "text", text)
    stage["input_finished"] = True
    shown, view_shown = keyboard_state()
    alive = bool(ui.adb("shell", "pidof", PACKAGE, check=False).strip())
    stage.update({"process_alive": alive, "keyboard_shown": shown, "keyboard_view_shown": view_shown})
    if not alive:
        raise AssertionError("Benchmark app process stopped while entering settings")
    entered = ui.wait_for(lambda tree: (n if (n := ui.node_by_id(tree, field_id)) is not None and n.get("focused") == "true" else None),
                          "entered sensitive settings field", 25)
    stage["accessibility_password_flag"] = entered.get("password") == "true"
    stage["accessibility_mask"] = password_accessibility_mask(entered)
    if shown:
        # ESC is non-navigating on this native Settings screen. Never use Back:
        # IME visibility can change between sampling and a key event.
        ui.adb("shell", "input", "keyevent", "111")
        deadline = time.monotonic() + 4
        while time.monotonic() < deadline:
            shown, view_shown = keyboard_state()
            if not shown:
                break
            time.sleep(.25)
    stage["keyboard_input_shown_after"] = shown
    stage["keyboard_input_view_shown_after"] = view_shown
    if shown:
        raise AssertionError("The test keyboard remained visible; settings navigation is inconclusive")
    # mIsInputViewShown describes an IME's input view and can remain true while
    # its window is hidden. Independently require this app's Settings root AND
    # its bottom navigation, which the app hides whenever IME insets are visible.
    # Missing or conflicting signals fail; they never trigger Back or a re-entry.
    ui.wait_id("settingsRoot", 25)
    ui.wait_id("navSettings", 25)
    stage["settings_and_navigation_visible"] = True


def summarize_benchmark_crashes(logs: str) -> list[dict]:
    """Exception/Android frame names only, never messages or logcat payloads."""
    result = []
    for block in logs.split("FATAL EXCEPTION")[1:]:
        if "Process: " + PACKAGE + "," not in block:
            continue
        exception = re.search(r"\b((?:java|javax|android|kotlin)\.[A-Za-z0-9_.$]+(?:Exception|Error))(?::|\s|$)", block)
        frames = re.findall(r"\bat ((?:android|java|kotlin|com\.gfbrowser)\.[A-Za-z0-9_.$]+)\(", block)
        result.append({"type": exception.group(1) if exception else "unknown", "frames": frames[:8]})
    return result


def sanitized_hierarchy(tree: ET.Element) -> ET.Element:
    """Keep only structural attributes, never text, URLs or ephemeral test keys."""
    allowed = {"resource-id", "class", "package", "focused", "focusable", "bounds", "enabled", "selected", "checked", "clickable"}
    for node in tree.iter():
        node.attrib = {key: value for key, value in node.attrib.items() if key in allowed}
        node.text = None
        node.tail = None
    return tree


def memory_hierarchy() -> ET.Element:
    """stdout only; NEVER save a hierarchy while the one-time token is visible."""
    raw = ui.adb("exec-out", "uiautomator", "dump", "--compressed", "/dev/stdout", timeout=45)
    first, last = raw.find("<?xml"), raw.rfind("</hierarchy>")
    if first < 0 or last < 0:
        raise AssertionError("In-memory accessibility hierarchy unavailable")
    try:
        return ET.fromstring(raw[first:last + len("</hierarchy>")])
    except ET.ParseError:
        raise AssertionError("In-memory accessibility hierarchy invalid") from None


def memory_scroll_to(name: str, direction: str) -> ET.Element:
    if direction not in ("up", "down"):
        raise ValueError("Invalid scroll direction")
    for _ in range(9):
        tree = memory_hierarchy()
        node = ui.node_by_id(tree, name)
        if node is not None:
            return node
        root = ui.node_by_id(tree, "settingsRoot")
        if root is None:
            raise AssertionError("Settings root unavailable during one-time token handling")
        x1, y1, x2, y2 = ui.bounds(root)
        x = (x1 + x2) // 2
        top, bottom = y1 + (y2-y1)//4, y1 + (y2-y1)*4//5
        start, end = (bottom, top) if direction == "down" else (top, bottom)
        ui.adb("shell", "input", "swipe", str(x), str(start), str(x), str(end), "400")
    raise AssertionError("Token control not visible in memory-only hierarchy")


def issue_read_token_in_memory() -> str:
    """CI-only scoped token: no token, image or hierarchy written to disk/logs."""
    global SENSITIVE_VISIBLE
    button = ui.scroll_settings_to("btnIssueToken")
    SENSITIVE_VISIBLE = True  # Before the click: even partial UI failures fail safe.
    ui.tap(button)
    try:
        output = memory_scroll_to("tokenOutput", "down")
        values = re.findall(r"\babp_[A-Za-z0-9_-]{43}\b", output.get("text") or "")
        if len(values) != 1:
            raise AssertionError("One-time scoped token is unavailable or ambiguous")
        token = values[0]
        # This button overwrites the token with a redacted list of token labels.
        ui.tap(memory_scroll_to("btnViewTokens", "up"))
        cleared = memory_scroll_to("tokenOutput", "down")
        if token in (cleared.get("text") or "") or re.search(r"\babp_[A-Za-z0-9_-]{43}\b", cleared.get("text") or ""):
            raise AssertionError("One-time token remained visible")
        SENSITIVE_VISIBLE = False
        return token
    except Exception:
        # Callers must not switch to the filesystem-based hierarchy on failure.
        raise


class ScreenshotLoad:
    """Independent local read-only HTTP screenshots; only durations are retained."""
    def __init__(self, token: str):
        self.token = token
        self.stop = threading.Event()
        self.ready = threading.Event()
        self.intervals: list[tuple[int, int]] = []
        self.error: dict | None = None
        self.thread = threading.Thread(target=self.run, name="gf-screenshot-load", daemon=True)

    def run(self) -> None:
        try:
            while not self.stop.is_set():
                started = time.perf_counter_ns()
                status, body = ui.post_profile(self.token, "screenshot", args_for("screenshot"))
                finished = time.perf_counter_ns()
                if status != 200:
                    self.error = {"issue": "request_rejected", **safe_response_failure(status, body)}
                    return
                image = body.get("image_b64") if isinstance(body, dict) else None
                if not isinstance(image, str) or not image.startswith("/9j/"):
                    self.error = {"issue": "invalid_jpeg"}
                    return
                self.intervals.append((started, finished))
                self.ready.set()
                # Never retain the image beyond this request.
                del image, body
        except Exception as error:
            name = type(error).__name__
            safe_names = {"TimeoutError", "ConnectionError", "ConnectionResetError", "URLError", "HTTPError", "JSONDecodeError", "OSError"}
            self.error = {"issue": "request_exception", "exception": name if name in safe_names else "other"}
        finally:
            self.ready.set()

    def start(self) -> None:
        self.thread.start()
        ready = self.ready.wait(30)
        if not ready or self.error or not self.intervals:
            raise SafeBenchmarkFailure({"stage": "independent_http_start", "ready": ready,
                                        "request": self.error or {"issue": "no_successful_request"}})

    def finish(self, burst_start: int, burst_end: int) -> dict:
        self.stop.set()
        self.thread.join(30)
        alive = self.thread.is_alive()
        if alive or self.error:
            raise SafeBenchmarkFailure({"stage": "independent_http_finish", "thread_alive": alive,
                                        "request": self.error or {"issue": "unfinished_request"}})
        overlap = [(a, b) for a, b in self.intervals if a < burst_end and b > burst_start]
        if not overlap:
            raise AssertionError("No screenshot HTTP request overlapped the burst")
        return {"source": "independent local loopback HTTP read-only token; screenshot JPEG responses discarded",
                "completed_requests": len(self.intervals), "successful_requests_overlapping_burst": len(overlap),
                "request_duration_ms": stats([(b-a)/1_000_000 for a, b in self.intervals]),
                "overlap_scope": "host request intervals overlap the burst; not proof of exact main-thread execution overlap"}


def bootstrap_startup_test(accepted, tls, key: str) -> None:
    """HTTPS signed config + two local WSS paths, never a production relay."""
    state = {"url": "wss://localhost:18999/auto-a", "invalid": False}
    served = threading.Event()

    class Config(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            if self.path != "/bootstrap":
                self.send_error(404)
                return
            ts = int(time.time() * 1000)
            url = state["url"]
            signed = f"bootstrap|{ts}|relay_url|{url}".encode()
            signature = ("0" * 64 if state["invalid"] else hmac.new(key.encode(), signed, hashlib.sha256).hexdigest())
            body = json.dumps({"url": url, "ts": ts, "sig": signature}, separators=(",", ":")).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            served.set()

        def log_message(self, fmt, *args):
            pass

    config = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Config)
    config.socket = tls.wrap_socket(config.socket, server_side=True)
    threading.Thread(target=config.serve_forever, daemon=True).start()

    def take_path(path: str, timeout: float = 50):
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            try:
                peer = accepted.get(timeout=max(0.1, end - time.monotonic()))
            except queue.Empty:
                break
            if peer.request.path == path:
                verify_heartbeat(peer, key)
                return peer
        raise AssertionError("Expected isolated test relay path was not connected")

    def restart():
        ui.adb("shell", "am", "force-stop", PACKAGE)
        ui.adb("shell", "am", "start", "-n", f"{PACKAGE}/com.gfbrowser.ui.MainActivity")
        ui.wait_id("btnTabs", 60)

    def enter_pair(url_id: str, key_id: str, save_id: str, address: str):
        ui.tap_id("navSettings")
        enter_settings_text(url_id, address)
        enter_settings_text(key_id, key)
        ui.tap(ui.scroll_settings_to(save_id))

    try:
        ui.adb("reverse", "tcp:18998", f"tcp:{config.server_port}")
        enter_pair("bootstrapUrlInput", "bootstrapKeyInput", "btnSaveBootstrap", "https://localhost:18998/bootstrap")
        take_path("/auto-a")
        state["url"] = "wss://localhost:18999/auto-b"
        served.clear()
        restart()
        if not served.wait(35):
            raise AssertionError("Startup did not fetch the stable HTTPS configuration")
        take_path("/auto-b")

        # A tampered document must be fetched but never dialed after restart.
        while True:
            try: accepted.get_nowait()
            except queue.Empty: break
        state["url"] = "wss://localhost:18999/bad-signature"
        state["invalid"] = True
        served.clear()
        restart()
        if not served.wait(35):
            raise AssertionError("Tampered bootstrap positive-fetch control was not seen")
        end = time.monotonic() + 7
        while time.monotonic() < end:
            try: peer = accepted.get(timeout=max(.1, end - time.monotonic()))
            except queue.Empty: break
            if peer.request.path == "/bad-signature":
                raise AssertionError("Invalid signed bootstrap endpoint was dialed")

        # Explicit manual save must win even after the config changes and a restart.
        enter_pair("relayUrlInput", "relayKeyInput", "btnSaveRelay", "wss://localhost:18999/manual")
        take_path("/manual")
        state["url"] = "wss://localhost:18999/should-not-auto"
        state["invalid"] = False
        served.clear()
        restart()
        take_path("/manual")
        if served.wait(3):
            raise AssertionError("Manual override unexpectedly fetched auto config at startup")
        result = {"scope": "CI-only emulator with one-run local TLS CA",
                  "fixed_https_bootstrap_and_signed_a": "PASS",
                  "updated_b_after_process_restart": "PASS",
                  "bad_signature_rejected_after_positive_fetch": "PASS",
                  "manual_override_survives_restart": "PASS",
                  "production_relay": "NOT TOUCHED", "real_relay": "PENDING (user-run)"}
        (RESULTS / "relay-bootstrap.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
        print("PASS: isolated HTTPS bootstrap, restart switch, bad-signature rejection and manual override", flush=True)
    finally:
        config.shutdown()
        ui.adb("reverse", "--remove", "tcp:18998", check=False)


def require_disposable_ci_emulator(apk: Path, package: str = PACKAGE) -> None:
    """Before any install, reject a phone, a production package or a debug APK."""
    if package not in {"com.gfbrowser.cibench", "com.gfbrowser.cicontrol"}:
        raise AssertionError("Diagnostic installation requires a designated isolated package")
    if os.environ.get("GITHUB_ACTIONS") != "true":
        raise AssertionError("Diagnostic installation is restricted to a GitHub disposable CI emulator")
    devices = [line.split() for line in ui.adb("devices").splitlines()[1:] if line.strip()]
    if len(devices) != 1 or len(devices[0]) != 2 or not devices[0][0].startswith("emulator-") or devices[0][1] != "device":
        raise AssertionError("Diagnostic installation requires exactly one running emulator and no other ADB device")
    if ui.adb("shell", "getprop", "ro.kernel.qemu").strip() != "1":
        raise AssertionError("Diagnostic installation refused a non-emulator device")
    sdk = Path(os.environ.get("ANDROID_HOME", ""))
    aapt = sdk / "build-tools" / "36.0.0" / "aapt"
    badging = ui.command(str(aapt), "dump", "badging", str(apk), timeout=30)
    lines = badging.splitlines()
    if not lines or not lines[0].startswith(f"package: name='{package}' "):
        raise AssertionError("Diagnostic APK does not have the isolated benchmark application ID")
    if any(line.strip().startswith("application-debuggable") for line in lines):
        raise AssertionError("Refusing to install a debuggable APK")


def run(apk: Path, cert: Path, key_file: Path) -> None:
    from websockets.sync.server import serve
    global SENSITIVE_VISIBLE
    STAGES.clear()
    SENSITIVE_VISIBLE = False
    clear_previous_relay_results(RESULTS)
    if not apk.is_file() or not cert.is_file() or not key_file.is_file():
        raise AssertionError("CI benchmark APK or one-run TLS fixture is missing")
    require_disposable_ci_emulator(apk)
    if ui.adb("shell", "getprop", "ro.build.type").strip() != "user":
        raise AssertionError("Benchmark requires the same Android user emulator class")
    ui.PACKAGE = PACKAGE
    ephemeral_hmac = secrets.token_hex(32)
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.load_cert_chain(str(cert), str(key_file))
    accepted: queue.Queue = queue.Queue()
    finished = threading.Event()

    def handler(connection):
        accepted.put(connection)
        finished.wait(900)

    web = http.server.ThreadingHTTPServer(("127.0.0.1", 0), ui.Fixture)
    threading.Thread(target=web.serve_forever, daemon=True).start()
    socket_server = serve(handler, "127.0.0.1", 0, ssl=tls, ping_interval=None, max_size=8 * 1024 * 1024)
    threading.Thread(target=socket_server.serve_forever, daemon=True).start()
    try:
        ui.adb("reverse", "tcp:18765", f"tcp:{web.server_port}")
        ui.adb("reverse", "tcp:18999", f"tcp:{socket_server.socket.getsockname()[1]}")
        # Both test APKs are signed; this build never reaches a user's device.
        ui.adb("install", "-r", str(apk), timeout=120)
        ui.adb("shell", "pm", "grant", PACKAGE, "android.permission.POST_NOTIFICATIONS", check=False)
        ui.adb("shell", "am", "start", "-n", f"{PACKAGE}/com.gfbrowser.ui.MainActivity")
        ui.wait_id("homePage", 60)
        ui.enter_address("http://127.0.0.1:18765/one")
        ui.wait_url("/one")
        ui.wait_for(lambda tree: ui.node_containing(tree, "Fixture One"), "benchmark web fixture", 50)
        ui.tap_id("navSettings")
        ui.tap(ui.wait_id("switchGfMode"))
        ui.wait_for(lambda tree: (n if (n := ui.node_by_id(tree, "switchGfMode")) is not None and n.get("checked") == "true" else None), "benchmark GF mode")
        read_token = issue_read_token_in_memory()
        ui.adb("forward", "tcp:18787", "tcp:8787")
        ui.health_available(True)
        if ui.protected_status(read_token) != 200:
            raise AssertionError("Scoped screenshot-load token was not accepted")
        status, _ = ui.post_profile(read_token, "evaluate", {"js": "1+1"})
        if status != 403:
            raise AssertionError("Read-only token unexpectedly had evaluate authority")
        enter_settings_text("relayUrlInput", "wss://localhost:18999/device")
        enter_settings_text("relayKeyInput", ephemeral_hmac)
        ui.tap(ui.scroll_settings_to("btnSaveRelay"))
        try:
            connection = accepted.get(timeout=45)
        except queue.Empty:
            raise AssertionError("Isolated WSS relay did not connect") from None
        verify_heartbeat(connection, ephemeral_hmac)
        # Establish configuration first, then restart only this disposable CI
        # process without uninstalling or clearing data. Measure its first WSS
        # command as soon as the new signed heartbeat arrives. This is a real
        # process restart, but OS caches and the heartbeat are already warm.
        previous_pid = ui.adb("shell", "pidof", PACKAGE).strip()
        if not previous_pid.isdigit():
            raise AssertionError("Benchmark process identity unavailable before cold restart")
        ui.adb("shell", "am", "force-stop", PACKAGE)
        if ui.adb("shell", "pidof", PACKAGE, check=False).strip():
            raise AssertionError("Benchmark process did not stop before cold restart")
        ui.adb("shell", "am", "start", "-n", f"{PACKAGE}/com.gfbrowser.ui.MainActivity")
        try:
            connection = accepted.get(timeout=45)
        except queue.Empty:
            raise AssertionError("Cold-restart WSS relay did not connect") from None
        verify_heartbeat(connection, ephemeral_hmac)
        cold = send_one(connection, ephemeral_hmac, "cold-first-command", "health")
        new_pid = ui.adb("shell", "pidof", PACKAGE).strip()
        if not new_pid.isdigit() or new_pid == previous_pid:
            raise AssertionError("Fresh benchmark process identity not established")
        # MainActivity defaults to Browse after restart. Do not tap navBrowse
        # when already selected: doing so would navigate to about:blank.
        ui.wait_url("/one")
        if ui.protected_status(read_token) != 200:
            raise AssertionError("Scoped screenshot-load token did not survive process restart")
        time.sleep(1)
        semantics = semantics_probe(connection, ephemeral_hmac)
        # Preserve valid early observations even if a later burst fails. These
        # are explicitly partial, not proof that the workflow passed.
        RESULTS.mkdir(parents=True, exist_ok=True)
        partial_path = RESULTS / "relay-batch-partial.json"
        partial = {"complete": False, "scope": "isolated emulator loopback only; later checks may have failed",
                   "cold_first_command": cold, "semantics_probe": semantics}

        def save_partial() -> None:
            partial_path.write_text(json.dumps(partial, indent=2) + "\n", encoding="utf-8")

        save_partial()
        require_semantics_verified(semantics)
        ui.wait_url("/one")
        idle_warmup = warmup(connection, ephemeral_hmac, "idle")
        idle, _, _ = run_burst(connection, ephemeral_hmac, "idle", FAST_OPS)
        partial["idle_warmups_excluded"], partial["idle_burst"] = idle_warmup, idle
        save_partial()

        mixed_warmup = warmup(connection, ephemeral_hmac, "mixed")
        mixed, _, _ = run_burst(connection, ephemeral_hmac, "mixed", MIXED_OPS)
        partial["mixed_warmups_excluded"], partial["mixed_burst"] = mixed_warmup, mixed
        save_partial()

        # Preserve the independent HTTP-load control as a separate third burst.
        # Host overlap does not by itself prove PixelCopy execution overlap.
        load = ScreenshotLoad(read_token)
        try:
            load.start()
            loaded_warmup = warmup(connection, ephemeral_hmac, "http-loaded")
            loaded, burst_start, burst_end = run_burst(connection, ephemeral_hmac, "http-loaded", FAST_OPS)
            # The burst itself may complete even if the independent load later fails.
            partial["http_loaded_warmups_excluded"], partial["http_loaded_burst"] = loaded_warmup, loaded
            save_partial()
            load_measurement = load.finish(burst_start, burst_end)
            partial["independent_http_screenshot_load"] = load_measurement
            save_partial()
        finally:
            load.stop.set()
            load.thread.join(30)
        del read_token

        # Five excluded screenshot-specific warmups, then a separate local WSS
        # round-trip control; this is not real-relay screenshot E2E.
        for i in range(5):
            send_one(connection, ephemeral_hmac, "shot-warm-" + str(i), "screenshot")
        screenshot_e2e = []
        for i in range(10):
            before = time.perf_counter_ns()
            send_one(connection, ephemeral_hmac, "shot-" + str(i), "screenshot")
            screenshot_e2e.append((time.perf_counter_ns() - before) / 1_000_000.0)
        report = {
            "scope": "isolated Android user emulator; signed non-debug CI-only localhost-CA APK, persistent loopback WSS connection",
            "not_measured": ["production relay", "real network", "physical phone", "real-relay screenshot E2E"],
            "cold_definition": "first WSS command after a verified new Android app process and its signed heartbeat; no reinstall/data clearing; OS caches and heartbeat are already warm",
            "acceptance_definition": "complete-message onMessage entry to immediately before successful authenticated command queue insertion",
            "dispatch_definition": "raw receive-to-operation-start includes all queue and barrier waits; adjusted subtracts only conservative direct snapshot-barrier credit; excludes network",
            "segments": {"receive_to_processing_ms": "callback entry to dedicated inbound worker start, includes inbox/scheduling wait",
                         "processing_to_accepted_ms": "worker start through authentication/parsing/routing to successful acceptance",
                         "accepted_to_dequeue_ms": "time until a ready lane worker is selected, including tab order and capacity wait",
                         "scheduler_queue_wait_ms": "acceptance to ready-worker selection; may overlap barrier wait, not additive",
                         "snapshot_barrier_wait_ms": "conservative direct same-tab capture wait while a page slot was otherwise free; indirect capture effects are not credited",
                         "dequeue_to_start_ms": "selection through authorization/routing to intended operation invocation",
                         "execution_ms": "operation/engine invocation through return; excludes response serialization"},
            "spike_definition": "fast raw/adjusted lists and a separate all-command raw list include every corresponding dispatch >=40 ms or receive-to-accepted >=10 ms; largest measured segment is not a proven root cause",
            "batch_definition": "each burst sends 30 frames without awaiting replies; idle and independent-HTTP-loaded have 30 fast, mixed has 24 fast and 6 screenshots; responses may be out of order",
            "cold_first_command": cold,
            "semantics_probe": semantics,
            "idle_warmups_excluded": idle_warmup, "idle_burst": idle,
            "mixed_warmups_excluded": mixed_warmup, "mixed_burst": mixed,
            "http_loaded_warmups_excluded": loaded_warmup, "http_loaded_burst": loaded,
            "independent_http_screenshot_load": load_measurement,
            "sequential_screenshot_warmup_count_excluded": 5, "local_screenshot_e2e": stats(screenshot_e2e),
            "real_relay": "PENDING (user-run)",
        }
        RESULTS.mkdir(parents=True, exist_ok=True)
        (RESULTS / "relay-batch.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        partial_path.unlink(missing_ok=True)
        print("PASS: cold and three 30-command bursts collected, five warmups excluded per burst; emulator only", flush=True)
        for label, sample in (("idle", idle), ("mixed", mixed), ("http-loaded", loaded)):
            print("MEASURE:", label, "fast accept<10 all=", sample["target_receive_to_accepted_all_below_10_ms"],
                  "fast raw dispatch<60 all=", sample["target_all_raw_dispatch_below_60_ms"],
                  "fast raw dispatch p95<40=", sample["target_raw_dispatch_p95_below_40_ms"],
                  "all commands accept<10=", sample["target_all_commands_receive_to_accepted_below_10_ms"],
                  "all commands raw dispatch<60=", sample["target_all_commands_raw_dispatch_below_60_ms"],
                  "all commands raw p95<40=", sample["target_all_commands_raw_dispatch_p95_below_40_ms"],
                  "fast adjusted dispatch<60 all=", sample["target_all_adjusted_dispatch_below_60_ms"],
                  "fast adjusted dispatch p95<40=", sample["target_adjusted_dispatch_p95_below_40_ms"], flush=True)
        bootstrap_startup_test(accepted, tls, ephemeral_hmac)
    except Exception as error:
        RESULTS.mkdir(parents=True, exist_ok=True)
        (RESULTS / "relay-failure.txt").write_text("Relay check failed: " + type(error).__name__ + "\n", encoding="utf-8")
        try:
            logs = ui.adb("logcat", "-d", "-s", "AndroidRuntime:E", timeout=30, check=False)
            crashes = summarize_benchmark_crashes(logs)
            control = {"stages": STAGES, "benchmark_app_fatal_count": len(crashes),
                       "benchmark_crashes": crashes,
                       "benchmark_process_alive": bool(ui.adb("shell", "pidof", PACKAGE, check=False).strip())}
            if isinstance(error, SafeBenchmarkFailure):
                control["diagnostic"] = error.diagnostic
            (RESULTS / "relay-failure-control.json").write_text(json.dumps(control, indent=2) + "\n", encoding="utf-8")
        except Exception:
            pass
        if not SENSITIVE_VISIBLE:
            try:
                tree = sanitized_hierarchy(ui.hierarchy())
                (RESULTS / "relay-failure-hierarchy.xml").write_text(ET.tostring(tree, encoding="unicode"), encoding="utf-8")
            except Exception:
                pass
        raise
    finally:
        finished.set()
        socket_server.shutdown()
        web.shutdown()
        ui.adb("reverse", "--remove", "tcp:18765", check=False)
        ui.adb("reverse", "--remove", "tcp:18999", check=False)
        ui.adb("forward", "--remove", "tcp:18787", check=False)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--apk", required=True, type=Path)
    parser.add_argument("--cert", required=True, type=Path)
    parser.add_argument("--key", required=True, type=Path)
    args = parser.parse_args()
    run(args.apk, args.cert, args.key)


if __name__ == "__main__":
    main()
