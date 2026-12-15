#!/usr/bin/env python3
"""Cold + two 30-command signed WSS bursts on a CI Android emulator.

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
OPS = ["health", "tabs", "evaluate", "screenshot"] * 7 + ["health", "tabs"]
WARMUPS = ["health", "tabs", "evaluate", "screenshot", "health"]
STAGES: list[dict] = []  # Fixed stage names and booleans only; never credentials.
SENSITIVE_VISIBLE = False  # On failure never dump a visible one-time token to disk.
SEGMENT_FIELDS = {
    "receive_to_processing_ms": "received_to_processing_start_ms",
    "processing_to_accepted_ms": "processing_start_to_accepted_ms",
    "receive_to_accepted_ms": "received_to_accepted_ms",
    "accepted_to_dequeue_ms": "accepted_to_dequeued_ms",
    "dequeue_to_start_ms": "dequeued_to_operation_start_ms",
    "accepted_to_start_ms": "accepted_to_operation_start_ms",
    "dispatch_ms": "received_to_operation_start_ms",
    "execution_ms": "operation_execution_ms",
}


def args_for(op: str) -> dict:
    if op == "evaluate":
        return {"js": "1+1"}
    if op == "screenshot":
        return {"quality": 45, "maxWidth": 320, "fullPage": False}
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


def check_response(response: dict) -> dict[str, float]:
    if response.get("status") != 200:
        raise AssertionError("A loopback relay operation was rejected (HTTP %s)" % response.get("status"))
    timing = response.get("timing")
    if not isinstance(timing, dict) or timing.get("clock") != "monotonic_on_device":
        raise AssertionError("On-device timing fields were not returned")
    if timing.get("receive_callback_on_main_thread") is not False or timing.get("acceptance_worker_on_main_thread") is not False:
        raise AssertionError("Background-thread controls are missing or reported main-thread work")
    values = {}
    for key, wire_name in SEGMENT_FIELDS.items():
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
    return values


def burst_summary(samples: list[dict], elapsed_ms: float) -> dict:
    if len(samples) != 30 or [s["index"] for s in samples] != list(range(30)):
        raise AssertionError("Exactly 30 FIFO burst samples are required")
    if [s["op"] for s in samples] != OPS:
        raise AssertionError("Burst operation order differs from the fixed workload")
    metrics = {field: stats([sample[field] for sample in samples]) for field in SEGMENT_FIELDS}
    per_op = {}
    for op in ("health", "tabs", "evaluate", "screenshot"):
        subset = [sample for sample in samples if sample["op"] == op]
        per_op[op] = {field: stats([sample[field] for sample in subset]) for field in SEGMENT_FIELDS}
    dispatch = sorted(sample["dispatch_ms"] for sample in samples)
    p95 = dispatch[math.ceil(len(dispatch) * .95) - 1]
    segments = ("receive_to_processing_ms", "processing_to_accepted_ms", "accepted_to_dequeue_ms", "dequeue_to_start_ms")
    spikes = []
    for sample in samples:
        # Every sample at/over a threshold, not merely top-N or rounded values.
        if sample["dispatch_ms"] >= 40 or sample["receive_to_accepted_ms"] >= 10:
            largest = max(segments, key=lambda key: sample[key])
            spikes.append({"index": sample["index"], "op": sample["op"],
                           "dispatch_ms": sample["dispatch_ms"],
                           "receive_to_accepted_ms": sample["receive_to_accepted_ms"],
                           "largest_observed_segment": largest,
                           "largest_observed_segment_ms": sample[largest]})
    return {"sample_count": 30, "batch_total_ms": round(elapsed_ms, 3),
            "target_receive_to_accepted_all_below_10_ms": all(s["receive_to_accepted_ms"] < 10 for s in samples),
            "receive_to_accepted_at_or_above_10_count": sum(s["receive_to_accepted_ms"] >= 10 for s in samples),
            "target_all_dispatch_below_60_ms": all(s["dispatch_ms"] < 60 for s in samples),
            "dispatch_at_or_above_60_count": sum(s["dispatch_ms"] >= 60 for s in samples),
            "target_dispatch_p95_below_40_ms": p95 < 40,
            "overall": metrics, "per_op": per_op, "spikes_at_40_dispatch_or_10_acceptance": spikes,
            "samples": samples}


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
    if op == "screenshot":
        image = result.get("image_b64")
        if not isinstance(image, str) or not image.startswith("/9j/"):
            raise AssertionError("Relay screenshot JPEG result invalid")


def send_one(connection, key: str, identifier: str, op: str) -> dict:
    connection.send(envelope(key, identifier, op, args_for(op)))
    response = recv_response(connection, {identifier})
    timing = check_response(response)
    validate_result(op, response)
    return {"op": op, **timing}


def warmup(connection, key: str, label: str) -> list[dict]:
    # Exactly five are stored separately and excluded from burst statistics.
    return [send_one(connection, key, f"{label}-warm-{i}", op) for i, op in enumerate(WARMUPS)]


def run_burst(connection, key: str, label: str) -> tuple[dict, int, int]:
    outstanding = {}
    started = time.perf_counter_ns()
    for index, op in enumerate(OPS):
        ident = f"{label}-batch-{index}"
        outstanding[ident] = (index, op)
        connection.send(envelope(key, ident, op, args_for(op)))
    samples = []
    while outstanding:
        response = recv_response(connection, set(outstanding))
        index, op = outstanding.pop(response["id"])
        timing = check_response(response)
        validate_result(op, response)
        samples.append({"index": index, "op": op, **timing})
    finished = time.perf_counter_ns()
    return burst_summary(samples, (finished - started) / 1_000_000), started, finished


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
        self.error: str | None = None
        self.thread = threading.Thread(target=self.run, name="gf-screenshot-load", daemon=True)

    def run(self) -> None:
        try:
            while not self.stop.is_set():
                started = time.perf_counter_ns()
                status, body = ui.post_profile(self.token, "screenshot", args_for("screenshot"))
                finished = time.perf_counter_ns()
                image = body.get("image_b64")
                if status != 200 or not isinstance(image, str) or not image.startswith("/9j/"):
                    raise AssertionError("Independent screenshot load failed")
                self.intervals.append((started, finished))
                self.ready.set()
                # Never retain the image beyond this request.
                del image, body
        except Exception as error:
            self.error = type(error).__name__
            self.ready.set()

    def start(self) -> None:
        self.thread.start()
        if not self.ready.wait(30) or self.error or not self.intervals:
            raise AssertionError("Independent screenshot load did not start")

    def finish(self, burst_start: int, burst_end: int) -> dict:
        self.stop.set()
        self.thread.join(30)
        if self.thread.is_alive() or self.error:
            raise AssertionError("Independent screenshot load did not finish cleanly")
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


def run(apk: Path, cert: Path, key_file: Path) -> None:
    from websockets.sync.server import serve
    global SENSITIVE_VISIBLE
    STAGES.clear()
    SENSITIVE_VISIBLE = False
    if not apk.is_file() or not cert.is_file() or not key_file.is_file():
        raise AssertionError("CI benchmark APK or one-run TLS fixture is missing")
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
        idle_warmup = warmup(connection, ephemeral_hmac, "idle")
        idle, _, _ = run_burst(connection, ephemeral_hmac, "idle")

        load = ScreenshotLoad(read_token)
        try:
            load.start()
            loaded_warmup = warmup(connection, ephemeral_hmac, "loaded")
            loaded, burst_start, burst_end = run_burst(connection, ephemeral_hmac, "loaded")
            load_measurement = load.finish(burst_start, burst_end)
        finally:
            load.stop.set()
            load.thread.join(30)
        del read_token

        # Sequential WSS screenshot round trips are a separate local control,
        # not the real-relay screenshot E2E target.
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
            "dispatch_definition": "receive-to-accepted plus accepted-to-intended-operation/engine invocation; includes signature, parsing, routing and serial queue wait; excludes network",
            "segments": {"receive_to_processing_ms": "callback entry to dedicated inbound worker start, includes inbox/scheduling wait",
                         "processing_to_accepted_ms": "worker start through authentication/parsing/routing to successful acceptance",
                         "accepted_to_dequeue_ms": "serial queue residence until command worker takes it",
                         "dequeue_to_start_ms": "dequeue through authorization/routing to intended operation invocation; includes any scheduling",
                         "execution_ms": "operation/engine invocation through return; excludes response serialization"},
            "spike_definition": "every measured dispatch >=40 ms or receive-to-accepted >=10 ms; largest measured segment, not proven root cause",
            "batch_definition": "host first send to final response; 30 frames sent without awaiting replies; includes local transfer/execution",
            "cold_first_command": cold,
            "idle_warmups_excluded": idle_warmup, "idle_burst": idle,
            "screenshot_load_warmups_excluded": loaded_warmup, "screenshot_load_burst": loaded,
            "screenshot_load": load_measurement, "local_screenshot_e2e": stats(screenshot_e2e),
            "real_relay": "PENDING (user-run)",
        }
        RESULTS.mkdir(parents=True, exist_ok=True)
        (RESULTS / "relay-batch.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        print("PASS: cold, 5+30 idle and 5+30 screenshot-load signed WSS samples collected; emulator only", flush=True)
        for label, sample in (("idle", idle), ("screenshot-load", loaded)):
            print("MEASURE:", label, "accept<10 all=", sample["target_receive_to_accepted_all_below_10_ms"],
                  "dispatch<60 all=", sample["target_all_dispatch_below_60_ms"],
                  "dispatch p95<40=", sample["target_dispatch_p95_below_40_ms"], flush=True)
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
