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
import sys
import time
import uuid
import wave
from pathlib import Path
from urllib.parse import urlsplit, urlunsplit

from websockets.asyncio.server import serve

from fake_device_relay_e2e import envelope, sign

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
    # Do not print or save the heartbeat: on an incorrectly prepared phone it
    # may already contain sensitive URL/title metadata visible to the relay.
    try:
        payload = json.loads(raw)
        actual, expected = urlsplit(payload["url"]), urlsplit(expected_url)
        return (actual.scheme == "https" and actual.hostname == expected.hostname
                and (actual.port or 443) == (expected.port or 443)
                and actual.username is None and actual.password is None
                and actual.path == "/fixture" and not actual.query and not actual.fragment
                and payload.get("title") == "GF isolated fixture")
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
        try:
            # Every accepted phone session gets a fresh report; a previous PASS
            # must not carry over to a later incomplete or failed attempt.
            report["steps"] = []
            report["complete"] = False
            write_report(args.results_file, report)
            incoming = json.loads(await asyncio.wait_for(socket.recv(), 45))
            signed = isinstance(incoming.get("args"), str) and incoming.get("op") == "heartbeat" and hmac.compare_digest(
                sign(key, incoming.get("id", ""), incoming.get("ts", 0), incoming.get("op", ""), incoming.get("args", "")), incoming.get("sig", ""))
            fresh = abs(int(time.time() * 1000) - incoming.get("ts", 0)) <= 300_000
            mark("signed heartbeat", bool(signed and fresh))
            if not signed or not fresh:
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
            mark("heartbeat is isolated fixture", fixture_heartbeat)
            if not fixture_heartbeat:
                return
            print("फोन पर परीक्षण पृष्ठ दिखाई दे तो यहाँ Enter दबाएँ।", flush=True)
            await asyncio.to_thread(sys.stdin.readline)
            steps = [
                ("health", {}, "health", 200),
                # Read-only precondition returning only a boolean, not the active
                # URL or any page contents. Stop before screenshot/input if wrong.
                ("evaluate", {"js": "location.href === new URL(" + json.dumps(fixture_url) + ").href"}, "verify isolated fixture", 200),
                ("screenshot", {"quality": 75, "maxWidth": 720}, "screenshot", 200),
                ("human_scroll", {"kind": "wheel", "direction": 1}, "human/scroll", 200),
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
                if ok and label == "verify isolated fixture":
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
                        evidence = json.loads(result["result"]["result"])
                        ok = evidence.get("text", "").startswith(TEST_TEXT) and any(
                            event.get("key") == "Enter" and event.get("trusted") is True for event in evidence.get("keys", []))
                    except Exception:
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
            print("जाँच समाप्त। GF बंद करके पृथक परीक्षण रिले को रोकें।", flush=True)
        except Exception:
            mark("relay exchange", False, "connection or protocol error; no response details saved")
        finally:
            active = False
            await socket.close()

    async with serve(handle, "127.0.0.1", args.port, process_request=process_request, max_size=8 * 1024 * 1024):
        print("पृथक परीक्षण सर्वर केवल इसी कंप्यूटर के loopback पर तैयार है। उत्पादन रिले का उपयोग नहीं हुआ।", flush=True)
        await asyncio.Future()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--key-file", type=Path, required=True)
    parser.add_argument("--results-file", type=Path, required=True)
    parser.add_argument("--relay-url-file", type=Path)
    parser.add_argument("--port", type=int, default=9881)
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
