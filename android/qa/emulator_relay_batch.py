#!/usr/bin/env python3
"""30-command signed WSS batch against the real Android RelayClient on a CI emulator.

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
STAGES: list[dict] = []  # Fixed stage names and booleans only; never credentials.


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


def check_response(response: dict) -> tuple[float, float]:
    if response.get("status") != 200:
        raise AssertionError("A loopback relay operation was rejected (HTTP %s)" % response.get("status"))
    timing = response.get("timing")
    if not isinstance(timing, dict) or timing.get("clock") != "monotonic_on_device":
        raise AssertionError("On-device timing fields were not returned")
    dispatch = timing.get("received_to_operation_start_ms")
    execution = timing.get("operation_execution_ms")
    if not isinstance(dispatch, (int, float)) or not isinstance(execution, (int, float)) or not all(math.isfinite(x) and x >= 0 for x in (dispatch, execution)):
        raise AssertionError("Invalid on-device timing")
    return float(dispatch), float(execution)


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
    STAGES.clear()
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
        finished.wait(240)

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
        enter_settings_text("relayUrlInput", "wss://localhost:18999/device")
        enter_settings_text("relayKeyInput", ephemeral_hmac)
        ui.tap(ui.scroll_settings_to("btnSaveRelay"))
        try:
            connection = accepted.get(timeout=45)
        except queue.Empty:
            raise AssertionError("Isolated WSS relay did not connect") from None
        verify_heartbeat(connection, ephemeral_hmac)
        # The entry helper has verified the IME is hidden. Do not use Back to
        # infer/dismiss it: Back can leave the screen or even the app.
        # PixelCopy requires the browser viewport to be attached and visible.
        ui.tap_id("navBrowse")
        ui.wait_url("/one")
        time.sleep(1)
        for i, op in enumerate(("health", "tabs", "evaluate", "screenshot")):
            ident = "warm-" + str(i)
            connection.send(envelope(ephemeral_hmac, ident, op, args_for(op)))
            check_response(recv_response(connection, {ident}))

        # Burst all 30 on ONE persistent WSS connection, before awaiting replies.
        outstanding: dict[str, str] = {}
        start = time.perf_counter_ns()
        for i, op in enumerate(OPS):
            ident = "batch-" + str(i)
            outstanding[ident] = op
            connection.send(envelope(ephemeral_hmac, ident, op, args_for(op)))
        samples: list[dict] = []
        while outstanding:
            response = recv_response(connection, set(outstanding))
            ident = response["id"]
            dispatch, execution = check_response(response)
            samples.append({"op": outstanding.pop(ident), "dispatch_ms": dispatch, "execution_ms": execution})
        total = (time.perf_counter_ns() - start) / 1_000_000.0
        per_op = {}
        for op in ("health", "tabs", "evaluate", "screenshot"):
            filtered = [sample for sample in samples if sample["op"] == op]
            per_op[op] = {"dispatch": stats([x["dispatch_ms"] for x in filtered]),
                          "execution": stats([x["execution_ms"] for x in filtered])}

        # Also measure one-at-a-time screenshot round trips on the isolated local
        # connection; this is NOT the real-relay E2E screenshot target.
        screenshot_e2e = []
        for i in range(10):
            ident = "shot-" + str(i)
            before = time.perf_counter_ns()
            connection.send(envelope(ephemeral_hmac, ident, "screenshot", args_for("screenshot")))
            check_response(recv_response(connection, {ident}))
            screenshot_e2e.append((time.perf_counter_ns() - before) / 1_000_000.0)
        report = {
            "scope": "isolated Android user emulator; signed non-debug CI-only localhost-CA APK, one loopback WSS connection",
            "not_measured": ["production relay", "real network", "physical phone", "real-relay screenshot E2E"],
            "dispatch_definition": "OkHttp onMessage callback entry (complete text message) to intended operation/engine invocation; includes signature, parsing, routing and serial queue wait; excludes network",
            "execution_definition": "operation/engine invocation to its return, on the device monotonic clock",
            "batch_definition": "host first send to final response for 30 messages sent without awaiting replies; includes local transfer and execution",
            "sample_count": len(samples), "batch_total_ms": round(total, 3),
            "target_all_dispatch_below_60_ms": all(x["dispatch_ms"] < 60 for x in samples),
            "per_op": per_op, "local_screenshot_e2e": stats(screenshot_e2e), "samples": samples,
            "real_relay": "PENDING (user-run)",
        }
        RESULTS.mkdir(parents=True, exist_ok=True)
        (RESULTS / "relay-batch.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        print("PASS: authenticated 30-command real-Android WSS batch timing collected; 60 ms target all samples:",
              report["target_all_dispatch_below_60_ms"], "(emulator loopback only)", flush=True)
        print("MEASURE: batch total %.3f ms; per-op dispatch statistics in relay-batch.json" % total, flush=True)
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


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--apk", required=True, type=Path)
    parser.add_argument("--cert", required=True, type=Path)
    parser.add_argument("--key", required=True, type=Path)
    args = parser.parse_args()
    run(args.apk, args.cert, args.key)


if __name__ == "__main__":
    main()
