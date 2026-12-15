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
from manual_test_relay import AUDIO, TEST_TEXT, is_fixture_heartbeat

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


async def fake_phone(base: str, port: int, key: str, *, wrong_fixture: bool = False, wrong_heartbeat: bool = False) -> None:
    jpeg = io.BytesIO()
    Image.new("RGB", (220, 140), (255, 0, 255)).save(jpeg, format="JPEG")
    screenshot = base64.b64encode(jpeg.getvalue()).decode("ascii")
    challenge = False
    operations = []
    async with connect(f"ws://127.0.0.1:{port}/relay", max_size=8 * 1024 * 1024) as peer:
        fixture = f"https://localhost:{port}/fixture" if not wrong_heartbeat else "https://wrong.invalid/other"
        await peer.send(json.dumps(envelope(key, "selftest-heartbeat", "heartbeat", {"url": fixture, "title": "GF isolated fixture", "tabs": 1})))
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
    expected = [] if wrong_heartbeat else ["health", "evaluate"] if wrong_fixture else [
        "health", "evaluate", "screenshot", "human_scroll", "media", "media_download",
        "POST /v1/profiles/default/file/pull", "activity_note", "human_type", "keyboard", "evaluate",
        "type", "human_type", "goto", "type", "clear_intervention", "goto", "clear_intervention",
    ]
    assert operations == expected


def main() -> None:
    expected_url = "https://example.invalid:443/fixture"
    page = {"url": "https://example.invalid/fixture", "title": "GF isolated fixture"}
    assert is_fixture_heartbeat(json.dumps(page), expected_url)
    for bad in ("https://other.invalid/fixture", "https://user@example.invalid/fixture",
                "https://example.invalid/fixture?private=1", "http://example.invalid/fixture"):
        assert not is_fixture_heartbeat(json.dumps({**page, "url": bad}), expected_url)
    assert not is_fixture_heartbeat("not-json", expected_url)
    with tempfile.TemporaryDirectory(prefix="gf-manual-harness-selftest-") as directory:
        root = Path(directory)
        os.chmod(root, 0o700)
        key = secrets.token_hex(32)
        (root / "key").write_text(key)
        os.chmod(root / "key", 0o600)
        with socket.socket() as reserve:
            reserve.bind(("127.0.0.1", 0))
            port = reserve.getsockname()[1]
        base = f"http://127.0.0.1:{port}"
        relay_url = f"wss://localhost:{port}/relay"
        (root / "url").write_text(relay_url)
        proc = subprocess.Popen(
            [sys.executable, str(HERE / "manual_test_relay.py"), "--key-file", str(root / "key"),
             "--relay-url-file", str(root / "url"), "--results-file", str(root / "results.json"), "--port", str(port)],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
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
            asyncio.run(fake_phone(base, port, key))
            result = json.loads((root / "results.json").read_text())
            assert result["complete"] is True
            assert len(result["steps"]) == 20 and all(item["result"] == "PASS" for item in result["steps"])
            assert (root / "results.json").stat().st_mode & 0o077 == 0
            assert key not in json.dumps(result) and relay_url not in json.dumps(result)
            # A new session must erase the prior PASS; on a wrong page it must
            # stop after a read-only fixture check, before capture or input.
            proc.stdin.write("\n")
            proc.stdin.flush()
            asyncio.run(fake_phone(base, port, key, wrong_fixture=True))
            result = json.loads((root / "results.json").read_text())
            assert result["complete"] is False
            assert len(result["steps"]) == 4
            assert result["steps"][-1]["step"] == "verify isolated fixture"
            assert result["steps"][-1]["result"] == "FAIL"
            assert key not in json.dumps(result) and relay_url not in json.dumps(result)
            # A heartbeat from a non-fixture page is rejected before any command.
            asyncio.run(fake_phone(base, port, key, wrong_heartbeat=True))
            result = json.loads((root / "results.json").read_text())
            assert result["complete"] is False and len(result["steps"]) == 2
            assert result["steps"][-1]["step"] == "heartbeat is isolated fixture"
            assert result["steps"][-1]["result"] == "FAIL"
            assert "wrong.invalid" not in json.dumps(result)
        finally:
            proc.terminate()
            try:
                proc.communicate(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.communicate(timeout=5)
    print("PASS: manual harness self-test with SYNTHETIC device and loopback fixture (not Android)")
    print("Real-relay verification: PENDING (user-run)")


if __name__ == "__main__":
    main()
