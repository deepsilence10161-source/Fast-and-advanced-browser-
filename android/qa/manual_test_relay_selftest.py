#!/usr/bin/env python3
"""Exercise the manual relay with a SYNTHETIC device, never a phone or production.

This checks the test tool's own contract and fixtures. It cannot establish the
behavior, trust or performance of a real Android device.
"""
from __future__ import annotations

import asyncio
import base64
import io
import json
import os
import re
import secrets
import socket
import subprocess
import sys
import tempfile
import time
import urllib.request
from pathlib import Path

from PIL import Image
from websockets.asyncio.client import connect
from websockets.exceptions import ConnectionClosed

from fake_device_relay_e2e import envelope, sign
from manual_test_relay import AUDIO, TEST_TEXT, is_fixture_heartbeat, valid_heartbeat, valid_type_evidence, measure_relay_latency

HERE = Path(__file__).resolve().parent


def read_http(url: str) -> tuple[bytes, str]:
    with urllib.request.urlopen(url, timeout=5) as response:
        return response.read(), response.headers.get_content_type()


def wait_server(base: str) -> None:
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        try:
            page, kind = read_http(base + "/fixture")
            assert b"id=\"editor\"" in page and kind == "text/html"
            return
        except OSError:
            time.sleep(0.1)
    raise AssertionError("Isolated fixture server did not start")


def wait_report(path: Path, predicate, timeout: float = 10) -> dict:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            data = json.loads(path.read_text())
            if predicate(data):
                return data
        except (OSError, ValueError):
            pass
        time.sleep(0.05)
    raise AssertionError("Timed out waiting for synthetic relay report")


def wait_log(path: Path, message: str, count: int = 1, timeout: float = 10) -> None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            if path.read_text().count(message) >= count:
                return
        except OSError:
            pass
        time.sleep(0.05)
    raise AssertionError("Timed out waiting for sanitized relay log event")


async def fake_phone(base: str, port: int, key: str, report_path: Path, *, wrong_fixture: bool = False, wrong_heartbeat: bool = False, no_scroll: bool = False) -> None:
    jpeg = io.BytesIO()
    Image.new("RGB", (220, 140), (255, 0, 255)).save(jpeg, format="JPEG")
    screenshot = base64.b64encode(jpeg.getvalue()).decode("ascii")
    challenge = False
    operations = []
    async with connect(f"ws://127.0.0.1:{port}/relay", max_size=8 * 1024 * 1024) as peer:
        fixture = f"https://localhost:{port}" if not wrong_heartbeat else "https://wrong.invalid"
        await peer.send(json.dumps(envelope(key, "selftest-heartbeat", "heartbeat", {"url": fixture, "title": "", "tabs": 1})))
        while True:
            try:
                raw = await asyncio.wait_for(peer.recv(), 15)
            except ConnectionClosed:
                break
            item = json.loads(raw)
            assert isinstance(item.get("args"), str)
            assert item.get("sig") == sign(key, item["id"], item["ts"], item["op"], item["args"])
            op, args = item["op"], json.loads(item["args"])
            operations.append(op)
            payload = {"type": "response", "id": item["id"], "status": 200, "result": {"ok": True}}
            if op == "screenshot":
                payload["result"] = {"image_b64": screenshot}
            elif op == "media":
                payload["result"] = {"media": [{"kind": "audio", "url": base + "/sample-audio.wav"}]}
            elif op == "media_download":
                media, kind = await asyncio.to_thread(read_http, base + "/sample-audio.wav")
                assert media == AUDIO and kind == "audio/wav"
                payload["result"] = {"file_ref": "synthetic-test", "content_type": kind, "bytes": len(media)}
            elif op == "POST /v1/profiles/default/file/pull":
                assert args.get("fileRef") == "synthetic-test" and args.get("offset") == 0
                payload["result"] = {"bytes": len(AUDIO), "eof": True, "chunk_b64": base64.b64encode(AUDIO).decode("ascii")}
            elif op == "keyboard":
                payload["result"] = {"ok": True, "input_backend": "android-keyevent"}
            elif op == "evaluate" and args.get("js", "").startswith("location.href === "):
                payload["result"] = {"result": not wrong_fixture}
            elif op == "evaluate" and args.get("js") == "window.scrollY > 5":
                payload["result"] = {"result": not no_scroll}
            elif op == "evaluate":
                payload["result"] = {"result": json.dumps({"text": TEST_TEXT + "\n", "keys": [{"key": "Enter", "trusted": True}]})}
            elif op == "goto":
                challenge = args["url"].endswith("/challenge")
            elif op in ("type", "human_type") and challenge:
                payload.update(status=429, reason="manual_intervention", retry_after=5)
                payload.pop("result")
            elif op in ("type", "human_type") and args.get("selector") in ("#password", "#otp"):
                payload.update(status=403, reason="credential_field_focused")
                payload.pop("result")
            elif op == "clear_intervention":
                payload["result"] = {"cleared": not challenge}
            await peer.send(json.dumps(payload))
            if not wrong_fixture and not wrong_heartbeat and not no_scroll and len(operations) == 19:
                # A completed sequence must preserve its report and keep the
                # socket open until the device disconnects (no new commands).
                await asyncio.to_thread(wait_report, report_path, lambda r: r.get("complete") is True)
                heartbeat = envelope(key, "selftest-heartbeat-2", "heartbeat", {"url": fixture, "title": "", "tabs": 1})
                await peer.send(json.dumps(heartbeat))
                try:
                    await asyncio.wait_for(peer.recv(), 0.3)
                except TimeoutError:
                    break
                raise AssertionError("Completed relay session unexpectedly sent another command")
    expected = [] if wrong_heartbeat else ["health", "evaluate"] if wrong_fixture else [
        "health", "evaluate", "screenshot", "human_scroll", "evaluate"] if no_scroll else [
        "health", "evaluate", "screenshot", "human_scroll", "evaluate", "media", "media_download",
        "POST /v1/profiles/default/file/pull", "activity_note", "human_type", "keyboard", "evaluate",
        "type", "human_type", "goto", "type", "clear_intervention", "goto", "clear_intervention",
    ]
    assert operations == expected


async def fake_monitor_phone(port: int, key: str, report_path: Path, *, bad_later: bool = False) -> None:
    """Observe-only mode must keep a valid connection open and send no commands."""
    fixture = f"https://localhost:{port}"
    async with connect(f"ws://127.0.0.1:{port}/relay") as peer:
        hb = envelope(key, "monitor-first", "heartbeat", {"url": fixture, "title": "", "tabs": 1})
        await peer.send(json.dumps(hb))
        await asyncio.to_thread(wait_report, report_path, lambda r: len(r.get("steps", [])) == 2)
        next_url = "https://wrong.invalid/private" if bad_later else fixture
        hb = envelope(key, "monitor-next", "heartbeat", {"url": next_url, "title": "", "tabs": 1})
        await peer.send(json.dumps(hb))
        try:
            await asyncio.wait_for(peer.recv(), 1 if bad_later else 0.3)
        except ConnectionClosed:
            assert bad_later
            return
        except TimeoutError:
            assert not bad_later
            return
        raise AssertionError("Monitor-only relay sent a command")


async def disconnect_at_prompt(port: int, key: str, report_path: Path) -> None:
    """Closing before Enter must release the session without a stuck stdin read."""
    fixture = f"https://localhost:{port}"
    async with connect(f"ws://127.0.0.1:{port}/relay") as peer:
        await peer.send(json.dumps(envelope(key, "prompt-first", "heartbeat", {"url": fixture, "title": "", "tabs": 1})))
        await asyncio.to_thread(wait_report, report_path, lambda r: len(r.get("steps", [])) == 2 and all(s["result"] == "PASS" for s in r["steps"]))


async def synthetic_latency_check() -> None:
    class FakeSocket:
        def __init__(self, wrong_fixture=False, missing_timing=False, reverse_batch=False):
            self.replies = asyncio.Queue()
            self.sent = []
            self.wrong_fixture = wrong_fixture
            self.missing_timing = missing_timing
            self.reverse_batch = reverse_batch
            self.held = []

        async def send(self, raw):
            request = json.loads(raw)
            self.sent.append(request["op"])
            args = json.loads(request["args"])
            result = {"ok": True}
            if request["op"] == "evaluate":
                result = {"result": not self.wrong_fixture if args.get("js", "").startswith("location.href ===") else 2}
            elif request["op"] == "screenshot":
                result = {"image_b64": "/9j/2Q=="}
            answer = {"type": "response", "id": request["id"], "status": 200, "result": result}
            if not self.missing_timing:
                answer["timing"] = {"clock": "monotonic_on_device",
                                    "received_to_processing_start_ms": .2, "processing_start_to_accepted_ms": .3,
                                    "received_to_accepted_ms": .5, "accepted_to_dequeued_ms": 1.,
                                    "dequeued_to_operation_start_ms": .5, "accepted_to_operation_start_ms": 1.5,
                                    "received_to_operation_start_ms": 2., "operation_execution_ms": 4.,
                                    "receive_callback_on_main_thread": False, "acceptance_worker_on_main_thread": False}
            if self.reverse_batch and re.fullmatch(r"latency-[0-9a-f]{32}-\d+", request["id"]):
                self.held.append(json.dumps(answer))
                if len(self.held) == 30:
                    for item in reversed(self.held):
                        await self.replies.put(item)
            else:
                await self.replies.put(json.dumps(answer))

        async def recv(self):
            return await self.replies.get()

    url = "https://example.invalid/fixture"
    peer = FakeSocket()
    result = await measure_relay_latency(peer, "synthetic-only-key", url)
    assert result["status"] == "MEASURED" and result["batch_count"] == 30
    assert result["all_dispatch_below_60_ms"] is True
    assert result["burst"]["per_op"]["screenshot"]["dispatch_ms"]["n"] == 7
    assert len(result["five_warmups_excluded"]) == 5
    assert result["burst"]["target_receive_to_accepted_all_below_10_ms"] is True
    assert result["burst"]["target_dispatch_p95_below_40_ms"] is True
    assert result["independent_screenshot_load"] == "NOT MEASURED"
    assert result["sequential_screenshot_e2e"]["n"] == 10
    assert len(peer.sent) == 47 and "synthetic-only-key" not in json.dumps(result) and url not in json.dumps(result)
    reversed_peer = FakeSocket(reverse_batch=True)
    reordered = await measure_relay_latency(reversed_peer, "synthetic-only-key", url)
    assert [sample["index"] for sample in reordered["burst"]["samples"]] == list(range(30))
    assert len(reversed_peer.held) == 30
    bad = FakeSocket(wrong_fixture=True)
    try:
        await measure_relay_latency(bad, "synthetic-only-key", url)
        raise AssertionError("wrong fixture accepted")
    except RuntimeError:
        assert bad.sent == ["evaluate"]
    no_timing = FakeSocket(missing_timing=True)
    try:
        await measure_relay_latency(no_timing, "synthetic-only-key", url)
        raise AssertionError("missing timing accepted")
    except RuntimeError:
        assert len(no_timing.sent) == 2  # fixture control and first timed command; no retry


def main() -> None:
    asyncio.run(synthetic_latency_check())
    expected_url = "https://example.invalid:443/fixture"
    page = {"url": "https://example.invalid/fixture", "title": "GF isolated fixture"}
    assert is_fixture_heartbeat(json.dumps(page), expected_url)
    redacted = {**page, "url": "https://example.test", "title": ""}
    expected_origin = "https://example.test/fixture"
    assert is_fixture_heartbeat(json.dumps(redacted), expected_origin)
    assert not is_fixture_heartbeat(json.dumps({**redacted, "url": "https://other.test"}), expected_origin)
    for bad in ("https://other.invalid/fixture", "https://user@example.invalid/fixture",
                "https://example.invalid/fixture?private=1", "http://example.invalid/fixture"):
        assert not is_fixture_heartbeat(json.dumps({**page, "url": bad}), expected_url)
    assert not is_fixture_heartbeat("not-json", expected_url)
    event = [{"key": "Enter", "trusted": True}]
    assert valid_type_evidence(json.dumps({"text": TEST_TEXT + "\n", "keys": event}))
    assert not valid_type_evidence(json.dumps({"text": TEST_TEXT + "extra", "keys": event}))
    assert not valid_type_evidence(json.dumps({"text": TEST_TEXT, "keys": [{"key": "Enter", "trusted": False}]}))
    with tempfile.TemporaryDirectory(prefix="gf-manual-harness-selftest-") as directory:
        root = Path(directory)
        os.chmod(root, 0o700)
        key = secrets.token_hex(32)
        args = {"url": expected_url, "title": "GF isolated fixture", "tabs": 1}
        assert valid_heartbeat(envelope(key, "valid", "heartbeat", args), key)
        assert not valid_heartbeat(envelope(key, "invalid", "heartbeat", args, invalid=True), key)
        assert not valid_heartbeat(envelope(key, "stale", "heartbeat", args, skew_ms=-301_000), key)
        (root / "key").write_text(key)
        os.chmod(root / "key", 0o600)
        with socket.socket() as reserve:
            reserve.bind(("127.0.0.1", 0))
            port = reserve.getsockname()[1]
        base = f"http://127.0.0.1:{port}"
        relay_url = f"wss://localhost:{port}/relay"
        (root / "url").write_text(relay_url)
        report_a = root / "results.json"
        log_a = root / "relay-a.log"
        with log_a.open("w", encoding="utf-8") as output:
            proc = subprocess.Popen(
                [sys.executable, str(HERE / "manual_test_relay.py"), "--key-file", str(root / "key"),
                 "--relay-url-file", str(root / "url"), "--results-file", str(report_a), "--port", str(port)],
                stdin=subprocess.PIPE, stdout=output, stderr=output, text=True,
            )
            try:
                wait_server(base)
                body, kind = read_http(base + "/sample-audio.wav")
                assert body == AUDIO and kind == "audio/wav" and body.startswith(b"RIFF")
                challenge, _ = read_http(base + "/challenge")
                assert b"CAPTCHA" in challenge
                doc = json.loads(read_http(base + "/bootstrap")[0])
                assert doc["url"] == relay_url and doc["sig"] == sign(key, "bootstrap", doc["ts"], "relay_url", relay_url)
                assert proc.stdin is not None
                proc.stdin.write("\n")
                proc.stdin.flush()
                asyncio.run(fake_phone(base, port, key, report_a))
                wait_log(log_a, "INFO: additional signed heartbeat from isolated origin")
                wait_log(log_a, "INFO: verified relay WebSocket closed", 1)
                result = json.loads(report_a.read_text())
                assert result["complete"] is True
                assert len(result["steps"]) == 21 and all(item["result"] == "PASS" for item in result["steps"])
                assert report_a.stat().st_mode & 0o077 == 0
                assert key not in json.dumps(result) and relay_url not in json.dumps(result)
                # A new session must erase the prior PASS; on a wrong page it must
                # stop after a read-only fixture check, before capture or input.
                proc.stdin.write("\n")
                proc.stdin.flush()
                asyncio.run(fake_phone(base, port, key, report_a, wrong_fixture=True))
                wait_log(log_a, "INFO: verified relay WebSocket closed", 2)
                result = json.loads(report_a.read_text())
                assert result["complete"] is False
                assert len(result["steps"]) == 4
                assert result["steps"][-1]["step"] == "verify isolated fixture at top"
                assert result["steps"][-1]["result"] == "FAIL"
                assert key not in json.dumps(result) and relay_url not in json.dumps(result)
                # A successful scroll response alone is insufficient: an
                # unmoved synthetic page must fail before media or typing.
                proc.stdin.write("\n")
                proc.stdin.flush()
                asyncio.run(fake_phone(base, port, key, report_a, no_scroll=True))
                wait_log(log_a, "INFO: verified relay WebSocket closed", 3)
                result = json.loads(report_a.read_text())
                assert result["complete"] is False and result["steps"][-1]["step"] == "verify page scrolled"
                assert result["steps"][-1]["result"] == "FAIL"
                # A heartbeat from a different origin is rejected before any command.
                asyncio.run(fake_phone(base, port, key, report_a, wrong_heartbeat=True))
                result = json.loads(report_a.read_text())
                assert result["complete"] is False and len(result["steps"]) == 2
                assert result["steps"][-1]["step"] == "heartbeat from isolated origin"
                assert result["steps"][-1]["result"] == "FAIL"
                assert "wrong.invalid" not in json.dumps(result)
                # Disconnecting while waiting for Enter must release the session;
                # another synthetic device can connect without pressing Enter.
                asyncio.run(disconnect_at_prompt(port, key, report_a))
                wait_log(log_a, "INFO: verified relay WebSocket closed", 4)
                asyncio.run(fake_phone(base, port, key, report_a, wrong_heartbeat=True))
                assert json.loads(report_a.read_text())["steps"][-1]["result"] == "FAIL"

                # Synthetic two-server contract: A signs a changed URL to B, and
                # B accepts only its own origin. This does not test Android.
                with socket.socket() as reserve_b:
                    reserve_b.bind(("127.0.0.1", 0))
                    port_b = reserve_b.getsockname()[1]
                base_b = f"http://127.0.0.1:{port_b}"
                url_b = f"wss://localhost:{port_b}/relay"
                (root / "url-b").write_text(url_b)
                report_b, log_b = root / "results-b.json", root / "relay-b.log"
                with log_b.open("w", encoding="utf-8") as output_b:
                    proc_b = subprocess.Popen(
                        [sys.executable, str(HERE / "manual_test_relay.py"), "--key-file", str(root / "key"),
                         "--relay-url-file", str(root / "url-b"), "--results-file", str(report_b),
                         "--port", str(port_b), "--monitor-only"],
                        stdin=subprocess.DEVNULL, stdout=output_b, stderr=output_b, text=True,
                    )
                    try:
                        wait_server(base_b)
                        (root / "next-url").write_text(url_b)
                        os.replace(root / "next-url", root / "url")
                        changed = json.loads(read_http(base + "/bootstrap")[0])
                        assert changed["url"] == url_b and changed["sig"] == sign(key, "bootstrap", changed["ts"], "relay_url", url_b)
                        asyncio.run(fake_monitor_phone(port_b, key, report_b))
                        wait_log(log_b, "INFO: additional signed heartbeat from isolated origin")
                        wait_log(log_b, "INFO: verified relay WebSocket closed", 1)
                        passive = json.loads(report_b.read_text())
                        assert passive["complete"] is False and len(passive["steps"]) == 2
                        assert all(step["result"] == "PASS" for step in passive["steps"])
                        asyncio.run(fake_monitor_phone(port_b, key, report_b, bad_later=True))
                        wait_log(log_b, "FAIL: later heartbeat was invalid or not from the isolated origin")
                        wait_log(log_b, "INFO: verified relay WebSocket closed", 2)
                        assert key not in log_b.read_text() and url_b not in log_b.read_text()
                        assert "wrong.invalid" not in log_b.read_text()
                    finally:
                        proc_b.terminate()
                        try:
                            proc_b.communicate(timeout=5)
                        except subprocess.TimeoutExpired:
                            proc_b.kill()
                            proc_b.communicate(timeout=5)
                assert key not in log_a.read_text() and relay_url not in log_a.read_text()
            finally:
                proc.terminate()
                try:
                    proc.communicate(timeout=5)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.communicate(timeout=5)
    print("PASS: manual harness self-test with SYNTHETIC device, two loopback relays and disconnect monitoring (not Android)")
    print("Real-relay verification: PENDING (user-run)")


if __name__ == "__main__":
    main()
