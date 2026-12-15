#!/usr/bin/env python3
"""Isolated WSS relay + fake-device contract test. It never contacts production.

Only loopback is bound. The throwaway TLS key is created in a private temporary
folder and deleted on exit. The separate HMAC test key comes from an environment
secret or a private file, never from source code or a command-line argument.
"""
from __future__ import annotations

import asyncio
import hashlib
import hmac
import json
import os
import ssl
import statistics
import subprocess
import tempfile
import time
from pathlib import Path

from websockets.asyncio.client import connect
from websockets.asyncio.server import serve

RESULTS = Path(__file__).resolve().parent / "relay-results"


def test_key() -> str:
    value = os.environ.get("GF_CI_RELAY_HMAC")
    if not value:
        path = os.environ.get("GF_CI_RELAY_KEY_FILE")
        if not path:
            raise RuntimeError("Private test key is not configured")
        value = Path(path).read_text(encoding="utf-8").strip()
    if len(value) < 32:
        raise RuntimeError("Private test key is too short")
    return value


def sign(key: str, ident: str, ts: int, op: str, args_json: str) -> str:
    payload = f"{ident}|{ts}|{op}|{args_json}".encode("utf-8")
    return hmac.new(key.encode("utf-8"), payload, hashlib.sha256).hexdigest()


def envelope(key: str, ident: str, op: str, args: dict, *, skew_ms: int = 0, invalid: bool = False) -> dict:
    ts = int(time.time() * 1000) + skew_ms
    args_json = json.dumps(args, separators=(",", ":"), ensure_ascii=False)
    signature = sign(key, ident, ts, op, args_json)
    if invalid:
        signature = ("0" if signature[0] != "0" else "1") + signature[1:]
    return {"id": ident, "ts": ts, "op": op, "args": args_json, "sig": signature}


async def fake_device(socket, key: str) -> None:
    heartbeat = envelope(key, "hb-test", "heartbeat", {"url": "about:blank", "title": "fixture", "tabs": 1})
    await socket.send(json.dumps(heartbeat, separators=(",", ":")))
    async for raw in socket:
        item = json.loads(raw)
        ident, ts, op, args_json, sig = (item.get(k) for k in ("id", "ts", "op", "args", "sig"))
        valid = isinstance(ident, str) and isinstance(ts, int) and isinstance(op, str) and isinstance(args_json, str) and isinstance(sig, str)
        if valid:
            valid = abs(int(time.time() * 1000) - ts) <= 300_000 and hmac.compare_digest(sign(key, ident, ts, op, args_json), sig)
        if not valid:
            await socket.send(json.dumps({"type": "response", "id": ident, "status": 401, "error": "unauthorized"}))
            continue
        args = json.loads(args_json)
        responses = {
            "health": {"status": "ok", "fixture": True},
            "screenshot": {"mime": "image/jpeg", "bytes": 4, "fixture": True},
            "human_scroll": {"humanized": True, "fixture": True},
            "media": {"media": [{"kind": "audio"}], "fixture": True},
            "POST /v1/profiles/default/activity/note": {"ok": True, "fixture": True},
        }
        result = responses.get(op, {"ok": True, "fixture": True})
        assert isinstance(args, dict)
        await socket.send(json.dumps({"type": "response", "id": ident, "status": 200, "result": result}, separators=(",", ":")))


async def exercise(key: str, cert: Path, private_key: Path) -> dict:
    server_context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    server_context.load_cert_chain(str(cert), str(private_key))
    client_context = ssl.create_default_context(cafile=str(cert))
    finished = asyncio.get_running_loop().create_future()
    timings = []
    checks = []

    async def relay(socket):
        try:
            heartbeat = json.loads(await asyncio.wait_for(socket.recv(), 5))
            assert isinstance(heartbeat.get("args"), str)
            assert heartbeat["op"] == "heartbeat"
            assert hmac.compare_digest(sign(key, heartbeat["id"], heartbeat["ts"], heartbeat["op"], heartbeat["args"]), heartbeat["sig"])
            checks.append("heartbeat_signature")
            ops = [("health", {}), ("screenshot", {}), ("human_scroll", {"kind": "reel"}),
                   ("media", {}), ("POST /v1/profiles/default/activity/note", {"text": "fixture"})]
            for index, (op, args) in enumerate(ops):
                item = envelope(key, f"op-{index}", op, args)
                start = time.perf_counter_ns()
                await socket.send(json.dumps(item, separators=(",", ":")))
                response = json.loads(await asyncio.wait_for(socket.recv(), 5))
                timings.append((time.perf_counter_ns() - start) / 1_000_000)
                assert response.get("type") == "response" and response.get("id") == item["id"] and response.get("status") == 200
                checks.append(op)
            for name, item in [
                ("bad_signature", envelope(key, "bad", "health", {}, invalid=True)),
                ("expired_timestamp", envelope(key, "old", "health", {}, skew_ms=-301_000)),
            ]:
                await socket.send(json.dumps(item, separators=(",", ":")))
                reply = json.loads(await asyncio.wait_for(socket.recv(), 5))
                assert reply.get("status") == 401 and reply.get("id") == item["id"]
                checks.append(name)
            # A batch on the same connection; every request uses its exact args string.
            batch = [envelope(key, f"batch-{n}", "health", {"n": n}) for n in range(30)]
            started = time.perf_counter_ns()
            for item in batch:
                await socket.send(json.dumps(item, separators=(",", ":")))
            ids = []
            for _ in batch:
                reply = json.loads(await asyncio.wait_for(socket.recv(), 5))
                assert reply.get("status") == 200
                ids.append(reply.get("id"))
            elapsed = (time.perf_counter_ns() - started) / 1_000_000
            assert ids == [item["id"] for item in batch]
            checks.append("same_connection_batch_30_fifo")
            finished.set_result({"kind": "FAKE DEVICE ONLY, not Android, not production relay",
                                 "checks": checks, "operation_roundtrip_ms": [round(x, 3) for x in timings],
                                 "operation_roundtrip_p50_ms": round(statistics.median(timings), 3),
                                 "batch_count": len(batch), "batch_total_ms": round(elapsed, 3)})
            await socket.close()
        except Exception as error:
            if not finished.done():
                finished.set_exception(error)
            await socket.close()

    async with serve(relay, "127.0.0.1", 0, ssl=server_context) as server:
        port = server.sockets[0].getsockname()[1]
        async with connect(f"wss://localhost:{port}/", ssl=client_context, open_timeout=5) as device:
            task = asyncio.create_task(fake_device(device, key))
            result = await asyncio.wait_for(finished, 30)
            await task
            return result


def main() -> None:
    key = test_key()
    with tempfile.TemporaryDirectory(prefix="gf-relay-fixture-") as directory:
        root = Path(directory)
        os.chmod(root, 0o700)
        cert, private = root / "cert.pem", root / "tls-private.pem"
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-sha256", "-nodes", "-days", "1",
                        "-keyout", str(private), "-out", str(cert), "-subj", "/CN=localhost",
                        "-addext", "subjectAltName=DNS:localhost,IP:127.0.0.1"],
                       check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=30)
        os.chmod(private, 0o600)
        result = asyncio.run(exercise(key, cert, private))
    RESULTS.mkdir(parents=True, exist_ok=True)
    (RESULTS / "fake-device-relay-evidence.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    print("PASS: isolated TLS relay / fake-device contract; 30 operations on one connection")
    print("Real-relay verification: PENDING (user-run)")


if __name__ == "__main__":
    main()
