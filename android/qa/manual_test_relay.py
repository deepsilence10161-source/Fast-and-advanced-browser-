#!/usr/bin/env python3
"""User-run, isolated loopback relay. Expose only through a NEW HTTPS/WSS tunnel.

The production relay is never contacted. No key, endpoint, heartbeat body,
screenshot, page content or command response is printed or saved. The user must
open /fixture on the phone before starting the sequence.
"""
from __future__ import annotations

import argparse
import asyncio
import base64
import hashlib
import hmac
import io
import json
import math
import os
import struct
import statistics
import sys
import time
import uuid
import wave
from pathlib import Path
from urllib.parse import urlsplit, urlunsplit

from websockets.asyncio.server import serve
from websockets.exceptions import ConnectionClosed

from fake_device_relay_e2e import envelope, sign
from emulator_relay_batch import SEGMENT_FIELDS, args_for, check_response, stats

# Preserve the user-run fixture workload independently of the emulator's
# fast-only/mixed benchmark. Responses may arrive out of order.
OPS = ["health", "tabs", "evaluate", "screenshot"] * 7 + ["health", "tabs"]
WARMUPS = ["health", "tabs", "evaluate", "screenshot", "health"]

FIXTURE = """<!doctype html><html lang="en"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>GF isolated fixture</title><body><h1>Isolated test page</h1><p>No account or private information.</p>
<canvas id="gpu" width="220" height="140"></canvas><script>
window.gpuReady=false;const gl=document.querySelector('#gpu').getContext('webgl',{preserveDrawingBuffer:true});
if(gl){gl.clearColor(1,0,1,1);gl.clear(gl.COLOR_BUFFER_BIT);window.gpuReady=true;}
window.keyEvidence=[];</script>
<div id="editor" contenteditable="true" role="textbox" style="border:1px solid;min-height:60px"></div>
<script>document.querySelector('#editor').addEventListener('keydown',e=>window.keyEvidence.push({key:e.key,trusted:e.isTrusted}));</script>
<p><label>Test password <input id="password" type="password"></label></p>
<p><label>Test OTP <input id="otp" autocomplete="one-time-code"></label></p>
<audio src="/sample-audio.wav" controls></audio><p style="height:1000px">Scroll fixture</p></body></html>"""
CHALLENGE = """<!doctype html><html><title>Isolated test</title><body>
<p>Fixture only: CAPTCHA. Verify you are human.</p><div id="editor" contenteditable="true"></div>
</body></html>"""
TEST_TEXT = "abcdefghijklmnopqrstuvwxyz0123456789ABCD"  # 40 inert characters


def sample_audio() -> bytes:
    """Generate a tiny original PCM/WAV sample, with no external asset."""
    out = io.BytesIO()
    with wave.open(out, "wb") as audio:
        audio.setnchannels(1)
        audio.setsampwidth(2)
        audio.setframerate(8000)
        audio.writeframes(b"".join(struct.pack("<h", int(4000 * math.sin(2 * math.pi * 440 * n / 8000))) for n in range(2400)))
    return out.getvalue()


AUDIO = sample_audio()


def is_fixture_heartbeat(raw: str, expected_url: str) -> bool:
    # 1.2.1 heartbeats expose only origin and an empty title; this is NOT proof
    # of the exact fixture page. The sequence separately evaluates a boolean
    # location check before screenshots. 1.2's older full fixture shape remains
    # accepted for the historical user-run guide.
    try:
        payload = json.loads(raw)
        actual, expected = urlsplit(payload["url"]), urlsplit(expected_url)
        same_origin = (actual.scheme == "https" and actual.hostname == expected.hostname
                       and (actual.port or 443) == (expected.port or 443)
                       and actual.username is None and actual.password is None
                       and not actual.query and not actual.fragment)
        redacted = actual.path in ("", "/") and payload.get("title") == ""
        legacy_fixture = actual.path == "/fixture" and payload.get("title") == "GF isolated fixture"
        return same_origin and (redacted or legacy_fixture)
    except (ValueError, KeyError, TypeError, AttributeError):
        return False


def write_report(path: Path, report: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    flags = os.O_WRONLY | os.O_CREAT | os.O_TRUNC
    if hasattr(os, "O_NOFOLLOW"):
        flags |= os.O_NOFOLLOW
    fd = os.open(str(path), flags, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as out:
        json.dump(report, out, ensure_ascii=False, indent=2)
        out.write("\n")
    os.chmod(path, 0o600)


def valid_type_evidence(raw: object) -> bool:
    """Allow only line breaks caused by Enter after the exact 40-character input."""
    try:
        evidence = json.loads(raw)
        text, events = evidence.get("text"), evidence.get("keys")
        return isinstance(text, str) and text.rstrip("\r\n") == TEST_TEXT and isinstance(events, list) and any(
            isinstance(event, dict) and event.get("key") == "Enter" and event.get("trusted") is True for event in events
        )
    except (TypeError, ValueError, AttributeError):
        return False


def valid_heartbeat(message: object, key: str) -> bool:
    """Check freshness and signature without logging heartbeat contents."""
    try:
        if not isinstance(message, dict) or message.get("op") != "heartbeat":
            return False
        ident, ts, args, signature = (message.get(k) for k in ("id", "ts", "args", "sig"))
        if not isinstance(ident, str) or type(ts) is not int or not isinstance(args, str) or not isinstance(signature, str):
            return False
        return abs(int(time.time() * 1000) - ts) <= 300_000 and hmac.compare_digest(
            sign(key, ident, ts, "heartbeat", args), signature
        )
    except (ValueError, TypeError):
        return False


async def monitor_heartbeats(socket, key: str, fixture_url: str) -> None:
    """Drain heartbeats until closure; reject a different origin or invalid signature.

    Redacted heartbeats do not prove the current path. Even the later boolean
    fixture check cannot eliminate a race with a page switch. Never print data.
    """
    try:
        async for raw in socket:
            try:
                message = json.loads(raw)
            except (TypeError, ValueError):
                print("FAIL: invalid relay message; closing test session", flush=True)
                return
            if not isinstance(message, dict):
                print("FAIL: invalid relay message; closing test session", flush=True)
                return
            if message.get("op") != "heartbeat":
                # There are no commands pending during monitoring. Do not print
                # unsolicited responses, which may contain sensitive data.
                continue
            if not valid_heartbeat(message, key) or not is_fixture_heartbeat(message["args"], fixture_url):
                print("FAIL: later heartbeat was invalid or not from the isolated origin; closing session", flush=True)
                return
            print("INFO: additional signed heartbeat from isolated origin", flush=True)
    except ConnectionClosed:
        # Disconnect may be caused by GF OFF, the tunnel, server or network.
        pass


async def wait_for_confirmation(socket, key: str, fixture_url: str) -> bool:
    """Wait for Enter without leaving an uncancellable stdin thread behind.

    The manual guide specifies an interactive Unix-like terminal. Monitoring in
    parallel lets a disconnect release this session even if Enter is not pressed.
    """
    loop = asyncio.get_running_loop()
    entered = loop.create_future()
    try:
        fd = sys.stdin.fileno()

        def on_stdin():
            if entered.done():
                return
            try:
                char = os.read(fd, 1)
            except OSError:
                char = b""
            if not char:
                entered.set_result(False)
            elif char == b"\n":
                entered.set_result(True)

        loop.add_reader(fd, on_stdin)
    except (OSError, ValueError, NotImplementedError):
        print("FAIL: an interactive Unix-like terminal is required", flush=True)
        return False
    monitoring = asyncio.create_task(monitor_heartbeats(socket, key, fixture_url))
    try:
        done, _ = await asyncio.wait({entered, monitoring}, return_when=asyncio.FIRST_COMPLETED)
        return entered in done and entered.result() and not monitoring.done()
    finally:
        loop.remove_reader(fd)
        if not monitoring.done():
            monitoring.cancel()
        try:
            await monitoring
        except asyncio.CancelledError:
            pass


def latency_stats(values: list[float]) -> dict:
    if not values or any(not math.isfinite(value) or value < 0 for value in values):
        raise ValueError("invalid latency sample")
    ordered = sorted(values)
    return {"n": len(values), "p50_ms": round(statistics.median(ordered), 3),
            "p95_ms": round(ordered[math.ceil(len(ordered) * .95) - 1], 3),
            "max_ms": round(ordered[-1], 3)}


def manual_burst_summary(samples: list[dict], elapsed_ms: float) -> dict:
    """Historical 30-command fixture: report strict raw targets across all ops."""
    if len(samples) != 30 or [s["index"] for s in samples] != list(range(30)):
        raise AssertionError("Exactly 30 unique samples sorted by send index are required")
    if [s["op"] for s in samples] != OPS:
        raise AssertionError("Burst operation order differs from the fixed workload")
    fields = []
    for field in SEGMENT_FIELDS:
        present = sum(field in sample for sample in samples)
        if present not in (0, len(samples)):
            raise AssertionError("Inconsistent timing fields")
        if present:
            fields.append(field)
    metrics = {field: stats([sample[field] for sample in samples]) for field in fields}
    per_op = {}
    for op in ("health", "tabs", "evaluate", "screenshot"):
        subset = [sample for sample in samples if sample["op"] == op]
        per_op[op] = {field: stats([sample[field] for sample in subset]) for field in fields}
    dispatch = sorted(sample["dispatch_ms"] for sample in samples)
    p95 = dispatch[math.ceil(len(dispatch) * .95) - 1]
    segments = ("receive_to_processing_ms", "processing_to_accepted_ms", "accepted_to_dequeue_ms", "dequeue_to_start_ms")
    spikes = []
    for sample in samples:
        if sample["dispatch_ms"] >= 40 or sample["receive_to_accepted_ms"] >= 10:
            largest = max(segments, key=lambda key: sample[key])
            spikes.append({"index": sample["index"], "op": sample["op"],
                           "dispatch_ms": sample["dispatch_ms"], "receive_to_accepted_ms": sample["receive_to_accepted_ms"],
                           "largest_observed_segment": largest, "largest_observed_segment_ms": sample[largest]})
    return {"sample_count": 30, "batch_total_ms": round(elapsed_ms, 3),
            "target_receive_to_accepted_all_below_10_ms": all(s["receive_to_accepted_ms"] < 10 for s in samples),
            "receive_to_accepted_at_or_above_10_count": sum(s["receive_to_accepted_ms"] >= 10 for s in samples),
            "target_all_dispatch_below_60_ms": all(s["dispatch_ms"] < 60 for s in samples),
            "dispatch_at_or_above_60_count": sum(s["dispatch_ms"] >= 60 for s in samples),
            "target_dispatch_p95_below_40_ms": p95 < 40,
            "overall": metrics, "per_op": per_op, "spikes_at_40_dispatch_or_10_acceptance": spikes,
            "samples": samples}


async def measure_relay_latency(socket, key: str, fixture_url: str) -> dict:
    """User-requested fixture-only burst plus sequential screenshot E2E, no content saved."""
    nonce = uuid.uuid4().hex

    async def response_for(pending: set[str], timeout: float = 45):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            raw = await asyncio.wait_for(socket.recv(), max(.1, deadline - time.monotonic()))
            message = json.loads(raw)
            if message.get("op") == "heartbeat":
                if not valid_heartbeat(message, key) or not is_fixture_heartbeat(message.get("args", ""), fixture_url):
                    raise RuntimeError("heartbeat control failed")
                continue
            if message.get("type") == "response" and message.get("id") in pending:
                return message
        raise TimeoutError("response missing")

    async def send_command(ident: str, op: str, arguments: dict):
        msg = envelope(key, ident, op, arguments)
        await socket.send(json.dumps(msg, separators=(",", ":")))

    # An origin-only heartbeat is insufficient: check exact fixture location
    # before collecting screenshots. A later page switch can still race.
    check_id = "latency-fixture-" + nonce
    check_js = "location.href === new URL(" + json.dumps(fixture_url) + ").href"
    await send_command(check_id, "evaluate", {"js": check_js})
    check = await response_for({check_id})
    if check.get("status") != 200 or check.get("result", {}).get("result") is not True:
        raise RuntimeError("fixture location was not confirmed")

    def timing_for(response: dict) -> dict:
        try:
            return check_response(response, require_scheduler_fields=False)
        except AssertionError:
            raise RuntimeError("operation or split device timing unavailable") from None

    async def measure_one(label: str, op: str) -> dict:
        ident = f"latency-{nonce}-{label}"
        await send_command(ident, op, args_for(op))
        reply = await response_for({ident})
        return {"op": op, **timing_for(reply)}

    # The functional sequence already ran: this first sample is NOT process-cold.
    first_sample = await measure_one("first-after-fixture", "health")
    warmups = [await measure_one(f"warm-{i}", op) for i, op in enumerate(WARMUPS)]
    pending = {}
    first = time.perf_counter_ns()
    for i, op in enumerate(OPS):
        ident = f"latency-{nonce}-{i}"
        pending[ident] = (i, op, time.perf_counter_ns())
        await send_command(ident, op, args_for(op))
    samples = []
    while pending:
        response = await response_for(set(pending))
        index, op, sent_at = pending.pop(response["id"])
        elapsed = (time.perf_counter_ns() - sent_at) / 1_000_000
        samples.append({"index": index, "op": op, **timing_for(response), "e2e_ms": elapsed})
    batch_total = (time.perf_counter_ns() - first) / 1_000_000
    samples.sort(key=lambda sample: sample["index"])
    try:
        burst = manual_burst_summary(samples, batch_total)
    except AssertionError:
        raise RuntimeError("batch count, send order or timing fields invalid") from None
    for op in ("health", "tabs", "evaluate", "screenshot"):
        burst["per_op"][op]["e2e_ms"] = latency_stats([s["e2e_ms"] for s in samples if s["op"] == op])

    # The separate screenshot E2E series avoids judging a per-screenshot target
    # from only one sample or conflating it with burst queue wait.
    screenshots = []
    for i in range(10):
        ident = f"latency-shot-{nonce}-{i}"
        before = time.perf_counter_ns()
        await send_command(ident, "screenshot", {"quality": 45, "maxWidth": 320, "fullPage": False})
        response = await response_for({ident})
        elapsed = (time.perf_counter_ns() - before) / 1_000_000
        image = response.get("result", {}).get("image_b64", "")
        if response.get("status") != 200 or not isinstance(image, str) or not image.startswith("/9j/"):
            raise RuntimeError("screenshot response missing")
        screenshots.append(elapsed)
    e2e = latency_stats(screenshots)
    return {"status": "MEASURED", "scope": "user-run isolated relay and real network; not production relay",
            "dispatch_definition": "device complete-message onMessage entry to operation start; accepted-to-start includes lane, ordering and capacity waits, excluding network",
            "first_sample_definition": "first command after fixture checks; not process-cold",
            "e2e_definition": "test relay send to complete response, including network and execution",
            "first_after_fixture": first_sample, "five_warmups_excluded": warmups,
            "batch_count": len(samples), "batch_total_ms": round(batch_total, 3),
            "all_dispatch_below_60_ms": burst["target_all_dispatch_below_60_ms"],
            "burst": burst, "independent_screenshot_load": "NOT MEASURED",
            "sequential_screenshot_e2e": e2e,
            "screenshot_e2e_p50_below_500_ms": statistics.median(screenshots) < 500}


async def run(args):
    key = args.key_file.read_text(encoding="utf-8").strip()
    if len(key) < 32:
        raise RuntimeError("Test key is missing or too short")
    report = {"environment": "USER-RUN isolated test relay", "steps": [], "complete": False}
    active = False
    audio_requests = 0
    # Never leave a previous PASS report in place when starting a new session.
    write_report(args.results_file, report)

    def mark(name: str, ok: bool, detail: str = ""):
        report["steps"].append({"step": name, "result": "PASS" if ok else "FAIL", "detail": detail})
        print(f"{'PASS' if ok else 'FAIL'}: {name}", flush=True)
        write_report(args.results_file, report)

    def process_request(connection, request):
        nonlocal audio_requests
        # Exact paths only; no request target, header or remote address is logged.
        if request.path in ("/fixture", "/challenge"):
            response = connection.respond(200, FIXTURE if request.path == "/fixture" else CHALLENGE)
            del response.headers["Content-Type"]
            response.headers["Content-Type"] = "text/html; charset=utf-8"
            response.headers["Cache-Control"] = "no-store"
            return response
        if request.path == "/sample-audio.wav":
            audio_requests += 1
            response = connection.respond(200, "")
            response.body = AUDIO
            del response.headers["Content-Type"]
            del response.headers["Content-Length"]
            response.headers["Content-Type"] = "audio/wav"
            response.headers["Content-Length"] = str(len(AUDIO))
            response.headers["Cache-Control"] = "no-store"
            return response
        if request.path == "/bootstrap" and args.relay_url_file:
            try:
                url = args.relay_url_file.read_text(encoding="utf-8").strip()
                parsed = urlsplit(url)
                if parsed.scheme != "wss" or not parsed.hostname or parsed.username or parsed.password or parsed.fragment:
                    return connection.respond(503, "not configured")
                ts = int(time.time() * 1000)
                doc = json.dumps({"url": url, "ts": ts, "sig": sign(key, "bootstrap", ts, "relay_url", url)}, separators=(",", ":"))
                response = connection.respond(200, doc)
                del response.headers["Content-Type"]
                response.headers["Content-Type"] = "application/json"
                response.headers["Cache-Control"] = "no-store"
                return response
            except Exception:
                return connection.respond(503, "not configured")
        if request.path != "/relay":
            return connection.respond(404, "not found")
        return None

    async def handle(socket):
        nonlocal active
        if active:
            await socket.close(code=1013, reason="one test at a time")
            return
        active = True
        verified = False
        try:
            # Every accepted phone session gets a fresh report; a previous PASS
            # must not carry over to a later incomplete or failed attempt.
            report["steps"] = []
            report["complete"] = False
            report.pop("latency", None)
            write_report(args.results_file, report)
            incoming = json.loads(await asyncio.wait_for(socket.recv(), 45))
            signed = valid_heartbeat(incoming, key)
            mark("signed heartbeat", signed)
            if not signed:
                return
            if not args.relay_url_file:
                mark("isolated fixture configuration", False, "relay URL file is required for the navigation test")
                return
            parsed = urlsplit(args.relay_url_file.read_text(encoding="utf-8").strip())
            if parsed.scheme != "wss" or not parsed.hostname or parsed.username or parsed.password or parsed.fragment:
                mark("isolated fixture configuration", False, "invalid test WSS URL")
                return
            fixture_base = urlunsplit(("https", parsed.netloc, "", "", ""))
            fixture_url = fixture_base + "/fixture"
            fixture_heartbeat = is_fixture_heartbeat(incoming["args"], fixture_url)
            mark("heartbeat from isolated origin", fixture_heartbeat)
            if not fixture_heartbeat:
                return
            verified = True
            if args.monitor_only:
                print("INFO: monitor-only; no test commands will be sent", flush=True)
                await monitor_heartbeats(socket, key, fixture_url)
                return
            print("फोन पर परीक्षण पृष्ठ दिखाई दे तो यहाँ Enter दबाएँ।", flush=True)
            if not await wait_for_confirmation(socket, key, fixture_url):
                print("INFO: no test sequence started", flush=True)
                return
            steps = [
                ("health", {}, "health", 200),
                # Read-only precondition returns only a boolean. Requiring the
                # top of the page also makes the post-scroll check meaningful.
                ("evaluate", {"js": "location.href === new URL(" + json.dumps(fixture_url) + ").href && Math.abs(window.scrollY) < 1"}, "verify isolated fixture at top", 200),
                ("screenshot", {"quality": 75, "maxWidth": 720}, "screenshot", 200),
                ("human_scroll", {"kind": "reel", "direction": 1}, "human/scroll", 200),
                ("evaluate", {"js": "window.scrollY > 5"}, "verify page scrolled", 200),
                ("media", {}, "audio source discovery", 200),
                ("media_download", {"index": 0, "maxBytes": 100_000, "filename": "gf-test-audio.wav"}, "audio download", 200),
                ("POST /v1/profiles/default/file/pull", {}, "downloaded audio file pull", 200),
                ("activity_note", {"text": "isolated test"}, "Kartoot feed", 200),
                ("human_type", {"selector": "#editor", "text": TEST_TEXT, "clear": True, "perKeyDelayMs": 60}, "40-character contenteditable type", 200),
                ("keyboard", {"key": "Enter"}, "Enter key", 200),
                ("evaluate", {"js": "JSON.stringify({text:document.querySelector('#editor').innerText,keys:window.keyEvidence})"}, "text and isTrusted check", 200),
                ("type", {"selector": "#password", "text": "x"}, "password target rejected", 403),
                ("human_type", {"selector": "#otp", "text": "x"}, "OTP target rejected", 403),
                ("goto", {"url": fixture_base + "/challenge", "wait": "load"}, "open inert challenge fixture", 200),
                ("type", {"selector": "#editor", "text": "x"}, "challenge blocks input", 429),
                ("clear_intervention", {}, "challenge stays blocked", 200),
                ("goto", {"url": fixture_base + "/fixture", "wait": "load"}, "return to inert fixture", 200),
                ("clear_intervention", {}, "clean fixture clears challenge", 200),
            ]
            session_id = uuid.uuid4().hex
            saved_audio_ref = None
            for number, (op, arguments, label, expected_status) in enumerate(steps):
                if label == "downloaded audio file pull":
                    if not isinstance(saved_audio_ref, str):
                        mark(label, False, "download reference was not available; no pull was sent")
                        break
                    arguments = {"fileRef": saved_audio_ref, "offset": 0, "length": 100_000}
                ident = f"user-test-{session_id}-{number}"
                msg = envelope(key, ident, op, arguments)
                before = time.perf_counter()
                previous_audio_requests = audio_requests
                await socket.send(json.dumps(msg, separators=(",", ":")))
                result = None
                deadline = time.monotonic() + 45
                try:
                    while time.monotonic() < deadline:
                        incoming = json.loads(await asyncio.wait_for(socket.recv(), max(0.1, deadline - time.monotonic())))
                        if incoming.get("type") == "response" and incoming.get("id") == ident:
                            result = incoming
                            break
                except (TimeoutError, ConnectionError):
                    mark(label, False, "no response; result may be unknown; do not automatically retry")
                    break
                ok = isinstance(result, dict) and result.get("status") == expected_status
                if ok and label in ("verify isolated fixture at top", "verify page scrolled"):
                    ok = isinstance(result.get("result"), dict) and result["result"].get("result") is True
                if ok and op == "screenshot":
                    try:
                        image = base64.b64decode(result["result"]["image_b64"], validate=True)
                        from PIL import Image
                        bitmap = Image.open(io.BytesIO(image)).convert("RGB")
                        bitmap.thumbnail((360, 800))
                        magenta = sum(1 for r, g, b in bitmap.getdata() if r > 180 and g < 90 and b > 160)
                        ok = len(image) > 100 and image.startswith(b"\xff\xd8") and magenta >= 100
                        del image, bitmap
                    except Exception:
                        ok = False
                if ok and label == "audio source discovery":
                    found = result["result"].get("media", [])
                    ok = isinstance(found, list) and bool(found) and found[0].get("kind") == "audio" and str(found[0].get("url", "")).endswith("/sample-audio.wav")
                if ok and label == "audio download":
                    data = result["result"]
                    ok = (data.get("bytes") == len(AUDIO) and data.get("content_type") == "audio/wav"
                          and isinstance(data.get("file_ref"), str) and audio_requests > previous_audio_requests)
                    if ok:
                        saved_audio_ref = data["file_ref"]
                if ok and label == "downloaded audio file pull":
                    try:
                        data = result["result"]
                        pulled = base64.b64decode(data["chunk_b64"], validate=True)
                        ok = data.get("bytes") == len(AUDIO) and data.get("eof") is True and pulled == AUDIO
                        del pulled
                    except (KeyError, TypeError, ValueError):
                        ok = False
                backend = None
                if ok and label == "Enter key":
                    backend = result["result"].get("input_backend")
                    ok = backend in ("cdp", "android-keyevent")
                if ok and label == "text and isTrusted check":
                    try:
                        ok = valid_type_evidence(result["result"]["result"])
                    except (KeyError, TypeError):
                        ok = False
                if ok and expected_status == 403:
                    ok = result.get("reason") == "credential_field_focused"
                if ok and expected_status == 429:
                    ok = result.get("reason") == "manual_intervention" and isinstance(result.get("retry_after"), int)
                if ok and label == "challenge stays blocked":
                    ok = result["result"].get("cleared") is False
                if ok and label == "clean fixture clears challenge":
                    ok = result["result"].get("cleared") is True
                details = f"elapsed_ms={round((time.perf_counter() - before) * 1000, 2)}"
                if backend:
                    details += f"; input_backend={backend}"
                mark(label, bool(ok), details)
                if not ok:
                    break
            report["complete"] = all(step["result"] == "PASS" for step in report["steps"]) and len(report["steps"]) == len(steps) + 2
            write_report(args.results_file, report)
            if report["complete"]:
                if args.latency_benchmark:
                    try:
                        report["latency"] = await measure_relay_latency(socket, key, fixture_url)
                        print("INFO: isolated relay timing measured; see private results file", flush=True)
                    except Exception:
                        report["latency"] = {"status": "INCONCLUSIVE", "detail": "fixture, response, or timing unavailable; no automatic retry"}
                        print("FAIL: isolated relay timing inconclusive", flush=True)
                    write_report(args.results_file, report)
                print("INFO: sequence complete; save the report; monitoring until disconnect", flush=True)
                await monitor_heartbeats(socket, key, fixture_url)
            else:
                print("FAIL: sequence incomplete; closing test session", flush=True)
        except Exception:
            mark("relay exchange", False, "connection or protocol error; no response details saved")
        finally:
            active = False
            await socket.close()
            if verified:
                print("INFO: verified relay WebSocket closed; check cause separately", flush=True)

    async with serve(handle, "127.0.0.1", args.port, process_request=process_request, max_size=8 * 1024 * 1024):
        print("पृथक परीक्षण सर्वर केवल इसी कंप्यूटर के loopback पर तैयार है। उत्पादन रिले का उपयोग नहीं हुआ।", flush=True)
        await asyncio.Future()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--key-file", type=Path, required=True)
    parser.add_argument("--results-file", type=Path, required=True)
    parser.add_argument("--relay-url-file", type=Path)
    parser.add_argument("--port", type=int, default=9881)
    parser.add_argument("--monitor-only", action="store_true", help="observe origin heartbeats and disconnect; send no test commands")
    parser.add_argument("--latency-benchmark", action="store_true", help="after fixture checks, run five excluded warm-ups, a 30-command burst and ten sequential screenshots")
    args = parser.parse_args()
    try:
        asyncio.run(run(args))
    except KeyboardInterrupt:
        pass
    except Exception as error:
        print("परीक्षण सर्वर नहीं चल सका:", type(error).__name__, file=sys.stderr)
        raise SystemExit(1)


if __name__ == "__main__":
    main()
