#!/usr/bin/env python3
"""User-run, read-only phone listener probe; never prints device data or tokens.

Requires a trusted computer and one ADB-authorized Android device. A GF-ON
positive control is required before interpreting GF-OFF NO_LISTENER_DETECTED.
A temporary loopback adb forward is removed after the unauthenticated /health
positive control. It is not a WebSocket or production-relay test.
"""
from __future__ import annotations

import http.client
import json
import re
import subprocess
from typing import Optional

PORT = 8787


def parse_listeners(table: str, port: int = PORT) -> Optional[int]:
    """Return matching IPv4 TCP LISTEN rows, or None for an invalid table."""
    lines = table.splitlines()
    if not lines or lines[0].split()[:4] != ["sl", "local_address", "rem_address", "st"]:
        return None
    count = 0
    for line in lines[1:]:
        if not line.strip():
            continue
        fields = line.split()
        if len(fields) < 4 or not re.fullmatch(r"[0-9A-Fa-f]{8}:[0-9A-Fa-f]{4}", fields[1]):
            return None
        if not re.fullmatch(r"[0-9A-Fa-f]{2}", fields[3]):
            return None
        if fields[3].upper() == "0A" and int(fields[1].split(":")[1], 16) == port:
            count += 1
    return count


def adb(*arguments: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        ["adb", *arguments], stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=10, check=False
    )


def device_ready() -> bool:
    result = adb("get-state")
    return result.returncode == 0 and result.stdout.strip() == "device"


def identifies_gf_health() -> bool:
    """Check supported GF health through an ephemeral forward, without showing body."""
    forwarded_port: Optional[int] = None
    try:
        result = adb("forward", "--no-rebind", "tcp:0", f"tcp:{PORT}")
        value = result.stdout.strip()
        if result.returncode != 0:
            return False
        if not value.isascii() or not value.isdigit():
            print("WARNING: could not identify temporary ADB forward; inspect and remove it privately")
            return False
        forwarded_port = int(value)
        if not 1 <= forwarded_port <= 65535:
            return False
        connection = http.client.HTTPConnection("127.0.0.1", forwarded_port, timeout=4)
        try:
            connection.request("GET", "/health", headers={"Host": f"127.0.0.1:{PORT}"})
            response = connection.getresponse()
            body = json.loads(response.read(4096))
            return (response.status == 200 and isinstance(body, dict)
                    and body.get("app_version") in {"1.2", "1.2.1"} and body.get("engine") == "webview"
                    and body.get("gf_mode") is True)
        finally:
            connection.close()
    except (OSError, ValueError, http.client.HTTPException, subprocess.SubprocessError):
        return False
    finally:
        if forwarded_port is not None and 1 <= forwarded_port <= 65535:
            try:
                removed = adb("forward", "--remove", f"tcp:{forwarded_port}")
                if removed.returncode != 0:
                    print(f"WARNING: remove temporary ADB forward tcp:{forwarded_port} privately")
            except (OSError, subprocess.SubprocessError):
                print(f"WARNING: remove temporary ADB forward tcp:{forwarded_port} privately")


def probe() -> str:
    try:
        if not device_ready():
            return "INCONCLUSIVE_ADB"
        result = adb("shell", "cat", "/proc/net/tcp")
        if result.returncode != 0:
            return "INCONCLUSIVE_TCP_TABLE"
        count = parse_listeners(result.stdout)
        if count is None or not device_ready():
            return "INCONCLUSIVE_TCP_TABLE_OR_ADB"
        if count == 0:
            # This is meaningful only after the GF-ON positive control succeeds
            # on the same device with the same table visibility and working ADB.
            return "NO_LISTENER_DETECTED"
        if identifies_gf_health() and device_ready():
            return "GF_LISTENER_IDENTIFIED"
        return "PORT_LISTENING_UNIDENTIFIED"
    except (OSError, subprocess.SubprocessError):
        return "INCONCLUSIVE_ADB"


def main() -> int:
    outcome = probe()
    print(outcome)
    return 0 if outcome in ("GF_LISTENER_IDENTIFIED", "NO_LISTENER_DETECTED") else 2


if __name__ == "__main__":
    raise SystemExit(main())
