#!/usr/bin/env python3
"""End-to-end Android 15 UI smoke tests against a real emulator and local web fixture.

The only credentials created in this throwaway emulator stay in memory: they are never
printed, added to artifacts, or sent anywhere except the emulator's loopback server.
"""
from __future__ import annotations

import argparse
import base64
import io
import hashlib
import http.client
import http.server
import json
import re
import statistics
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET
from pathlib import Path

PACKAGE = "com.gfbrowser"
RESULTS = Path("android/qa/results")
REPORT: list[str] = []
TEST_MASTER: str | None = None
# Synthetic noncredential markers only; neither represents a real account or token.
OLD_ACTIVITY_MARKER = "old-activity-migration-fixture"
NEW_ACTIVITY_MARKER = "new-nonsensitive-activity-fixture"
OLD_ACTIVITY_BYTES = json.dumps([{"id": 42, "ts": 1000, "kind": "note", "label": OLD_ACTIVITY_MARKER,
                                  "detail": "", "ok": True}], separators=(",", ":")).encode()


def command(*args: str, timeout: int = 30, check: bool = True) -> str:
    proc = subprocess.run(args, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout, check=False)
    if check and proc.returncode:
        raise AssertionError(f"Command failed: {args[0]} {args[1] if len(args) > 1 else ''} (exit {proc.returncode})")
    return proc.stdout.decode("utf-8", "replace")


def adb(*args: str, timeout: int = 30, check: bool = True) -> str:
    return command("adb", *args, timeout=timeout, check=check)


def passed(text: str) -> None:
    print("PASS:", text, flush=True)
    REPORT.append("PASS: " + text)


def screenshot(name: str) -> None:
    proc = subprocess.run(["adb", "exec-out", "screencap", "-p"], stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=30)
    if proc.returncode or not proc.stdout.startswith(b"\x89PNG"):
        raise AssertionError("Emulator screenshot failed")
    (RESULTS / (name + ".png")).write_bytes(proc.stdout)


def hierarchy() -> ET.Element:
    adb("shell", "uiautomator", "dump", "--compressed", "/sdcard/gf-ui.xml", timeout=45)
    data = adb("exec-out", "cat", "/sdcard/gf-ui.xml", timeout=20)
    return ET.fromstring(data[data.find("<?xml"):])


def node_by_id(tree: ET.Element, suffix: str) -> ET.Element | None:
    rid = f"{PACKAGE}:id/{suffix}"
    for node in tree.iter("node"):
        if node.get("resource-id") == rid and visible(node):
            return node
    return None


def node_containing(tree: ET.Element, text: str) -> ET.Element | None:
    for node in tree.iter("node"):
        if visible(node) and (text in (node.get("text") or "") or text in (node.get("content-desc") or "")):
            return node
    return None


def bounds(node: ET.Element) -> tuple[int, int, int, int]:
    match = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
    if not match:
        raise AssertionError("UI element has no usable bounds")
    return tuple(map(int, match.groups()))  # type: ignore[return-value]


def visible(node: ET.Element) -> bool:
    try:
        x1, y1, x2, y2 = bounds(node)
        return x2 > x1 and y2 > y1
    except AssertionError:
        return False


def wait_for(predicate, description: str, seconds: int = 35) -> ET.Element:
    deadline = time.monotonic() + seconds
    last_error = None
    while time.monotonic() < deadline:
        try:
            tree = hierarchy()
            # An emulator boot can occasionally leave Pixel Launcher stalled on
            # top of the app. Dismiss only this identified *system launcher* ANR;
            # never dismiss the browser's own ANR or crash dialog.
            launcher_anr = any(
                n.get("resource-id") == "android:id/alertTitle"
                and n.get("text") == "Pixel Launcher isn't responding"
                for n in tree.iter("node")
            )
            if launcher_anr:
                close = next((n for n in tree.iter("node") if n.get("resource-id") == "android:id/aerr_close"), None)
                if close is not None:
                    tap(close)
                    print("INFO: dismissed Pixel Launcher ANR (emulator infrastructure)", flush=True)
                    REPORT.append("INFO: एमुलेटर के Pixel Launcher का अटका संवाद बंद किया; ऐप की त्रुटि नहीं दबाई गई")
                    time.sleep(1)
                    continue
            node = predicate(tree)
            if node is not None and node is not False:
                return node
        except (ET.ParseError, AssertionError, subprocess.TimeoutExpired) as error:
            last_error = type(error).__name__
        time.sleep(0.6)
    raise AssertionError(f"Timed out waiting for {description}" + (f" ({last_error})" if last_error else ""))


def wait_id(name: str, seconds: int = 35) -> ET.Element:
    return wait_for(lambda tree: node_by_id(tree, name), name, seconds)


def tap(node: ET.Element) -> None:
    x1, y1, x2, y2 = bounds(node)
    adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))


def tap_id(name: str) -> None:
    tap(wait_id(name))


def wait_url(part: str) -> ET.Element:
    return wait_for(lambda tree: (n if (n := node_by_id(tree, "urlInput")) is not None and part in (n.get("text") or "") else None), "address " + part, 50)


def assert_home_has_no_focused_hidden_webview() -> None:
    tree = hierarchy()
    if node_by_id(tree, "homePage") is None:
        raise AssertionError("Blank home page is not visible for the focus control")
    if any(n.get("package") == PACKAGE and n.get("class") == "android.webkit.WebView" and n.get("focused") == "true"
           for n in tree.iter("node")):
        raise AssertionError("A hidden home WebView stole focus")


def enter_address(url: str) -> None:
    tap_id("urlInput")
    wait_for(lambda tree: (n if (n := node_by_id(tree, "urlInput")) is not None and n.get("focused") == "true" else None), "address-bar focus", 25)
    adb("shell", "input", "text", url)
    wait_for(lambda tree: (n if (n := node_by_id(tree, "urlInput")) is not None and n.get("focused") == "true" and url == (n.get("text") or "") else None), "focused address-bar text", 20)
    adb("shell", "input", "keyevent", "66")


def scroll_settings_to(name: str) -> ET.Element:
    for _ in range(9):
        tree = hierarchy()
        node = node_by_id(tree, name)
        if node is not None:
            return node
        root = node_by_id(tree, "settingsRoot")
        if root is None:
            raise AssertionError("Settings scroll container is not visible")
        x1, y1, x2, y2 = bounds(root)
        x = (x1 + x2) // 2
        adb("shell", "input", "swipe", str(x), str(y1 + (y2 - y1) * 4 // 5), str(x), str(y1 + (y2 - y1) // 4), "400")
    raise AssertionError("Settings item was not found: " + name)


def scroll_activity_to_text(text: str) -> None:
    for _ in range(10):
        tree = hierarchy()
        if node_containing(tree, text) is not None:
            return
        root = node_by_id(tree, "activityRoot")
        if root is None:
            raise AssertionError("Activity panel is not visible")
        x1, y1, x2, y2 = bounds(root)
        x = (x1 + x2) // 2
        adb("shell", "input", "swipe", str(x), str(y1 + (y2 - y1) * 4 // 5), str(x), str(y1 + (y2 - y1) // 4), "400")
    raise AssertionError("Restored benign activity fixture was not found")


def active_agent_wake_lock_from_dump(dump: str) -> bool:
    # PowerManager also prints a historical Wake Lock Log. Searching the entire
    # dump confuses a released lock with a held one, so read only the live list.
    match = re.search(r"(?ms)^[ \t]*Wake Locks:[ \t]*size=(\d+)[^\n]*\n(.*?)^[ \t]*Suspend Blockers:", dump)
    if not match:
        raise AssertionError("Live wake-lock section unavailable; check is inconclusive")
    count, live_section = int(match.group(1)), match.group(2)
    entries = re.findall(r"(?m)^[ \t]*[A-Z0-9_]+_WAKE_LOCK[ \t]+'[^']+'[^\n]*", live_section)
    if len(entries) != count:
        raise AssertionError("Live wake-lock section is incomplete; check is inconclusive")
    return any(re.search(r"\bPARTIAL_WAKE_LOCK[ \t]+'gf:agent-session'(?:[ \t]|$)", line) for line in entries)


def agent_wake_lock_held() -> bool:
    # Disposable CI emulator only. Never run this on the user's phone.
    return active_agent_wake_lock_from_dump(adb("shell", "dumpsys", "power", timeout=20))


def wait_agent_wake_lock(expected: bool, seconds: int = 6) -> None:
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if agent_wake_lock_held() is expected:
            return
        time.sleep(0.25)
    raise AssertionError("Agent wake lock did not reach expected state: " + ("active" if expected else "idle"))


def assert_no_devtools_socket(socket_table: str, pid: str) -> None:
    lines = socket_table.splitlines()
    if not lines or "Num" not in lines[0] or "Path" not in lines[0]:
        raise AssertionError("DevTools socket table is unavailable; closure is unverified")
    name = "@webview_devtools_remote_" + pid
    if any(line.split() and line.split()[-1] == name for line in lines[1:]):
        raise AssertionError("WebView DevTools socket remains present")


def assert_devtools_http_unreachable(url: str) -> None:
    try:
        with urllib.request.urlopen(url, timeout=3):
            raise AssertionError("WebView DevTools remained reachable after input")
    except urllib.error.HTTPError as error:
        # HTTPError is also a URLError/OSError: it PROVES a server responded.
        raise AssertionError("DevTools responded with HTTP %s" % error.code) from None
    except urllib.error.URLError as error:
        if isinstance(error.reason, (ConnectionRefusedError, ConnectionResetError,
                                     ConnectionAbortedError, BrokenPipeError, http.client.RemoteDisconnected)):
            return
        raise AssertionError("DevTools HTTP closure is inconclusive") from None
    except (ConnectionRefusedError, ConnectionResetError, ConnectionAbortedError,
            BrokenPipeError, http.client.RemoteDisconnected):
        return
    except OSError:
        # A timeout, DNS error, etc. is not proof of closure.
        raise AssertionError("DevTools HTTP closure is inconclusive") from None


def assert_devtools_http_reachable(url: str) -> None:
    try:
        with urllib.request.urlopen(url, timeout=3):
            return
    except urllib.error.HTTPError:
        # Even an error response proves this probe reached a server.
        return
    except (OSError, urllib.error.URLError):
        raise AssertionError("Positive DevTools HTTP control was not reachable") from None


def assert_devtools_open_positive_control() -> None:
    # The legacy debuggable APK is used only in the throwaway CI emulator.
    # Without a positive control, an access-denied probe could masquerade as closure.
    deadline = time.monotonic() + 20
    while time.monotonic() < deadline:
        pids = adb("shell", "pidof", PACKAGE).strip().split()
        table = adb("shell", "cat", "/proc/net/unix")
        if len(pids) == 1 and pids[0].isdigit():
            try:
                assert_no_devtools_socket(table, pids[0])
            except AssertionError as error:
                if str(error) != "WebView DevTools socket remains present":
                    raise
                adb("forward", "tcp:19992", "localabstract:webview_devtools_remote_" + pids[0])
                try:
                    assert_devtools_http_reachable("http://127.0.0.1:19992/json/list")
                except AssertionError:
                    pass  # server can appear just after its abstract socket
                else:
                    return
                finally:
                    adb("forward", "--remove", "tcp:19992", check=False)
        time.sleep(0.5)
    raise AssertionError("Positive DevTools socket control was not observed")


def assert_devtools_closed() -> None:
    # ADB is restricted to this throwaway CI emulator, never a user's phone.
    pids = adb("shell", "pidof", PACKAGE).strip().split()
    if len(pids) != 1 or not pids[0].isdigit():
        raise AssertionError("Browser process ID is unavailable or ambiguous")
    pid = pids[0]
    # An HTTP reset alone could also be access denial; check the named socket too.
    assert_no_devtools_socket(adb("shell", "cat", "/proc/net/unix"), pid)
    adb("forward", "tcp:19992", "localabstract:webview_devtools_remote_" + pid)
    try:
        assert_devtools_http_unreachable("http://127.0.0.1:19992/json/list")
    finally:
        adb("forward", "--remove", "tcp:19992", check=False)


def health_available(expected: bool, seconds: int = 20) -> None:
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        try:
            with urllib.request.urlopen("http://127.0.0.1:18787/health", timeout=2) as response:
                obj = json.load(response)
            available = obj.get("gf_mode") is True
        except (OSError, urllib.error.URLError, ValueError):
            available = False
        if available == expected:
            return
        time.sleep(0.5)
    raise AssertionError("GF loopback listener did not reach expected state")


def protected_status(token: str) -> int:
    req = urllib.request.Request(
        "http://127.0.0.1:18787/v1/profiles/default/tabs",
        headers={"Authorization": "Bearer " + token},
    )
    try:
        with urllib.request.urlopen(req, timeout=8) as response:
            return response.status
    except urllib.error.HTTPError as error:
        return error.code


def post_profile(token: str, route: str, payload: dict) -> tuple[int, dict]:
    request = urllib.request.Request(
        "http://127.0.0.1:18787/v1/profiles/default/" + route,
        data=json.dumps(payload).encode("utf-8"),
        headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"},
        method="POST",
    )
    try:
        with urllib.request.urlopen(request, timeout=15) as response:
            return response.status, json.load(response)
    except urllib.error.HTTPError as error:
        return error.code, json.load(error)


def show_settings_after_editor(token: str) -> None:
    # Blur first so an asynchronously appearing IME cannot cover the bottom bar
    # between the hierarchy check and the tap. This touches only the local fixture.
    status, _ = post_profile(token, "evaluate", {"js": "if(document.activeElement) document.activeElement.blur(); 'ok'"})
    if status != 200:
        raise AssertionError("Could not blur the test editor")
    time.sleep(1)
    if node_by_id(hierarchy(), "navSettings") is None:
        adb("shell", "input", "keyevent", "4")
        time.sleep(1)
    tap_id("navSettings")


def metrics_in_memory(token: str) -> dict:
    request = urllib.request.Request("http://127.0.0.1:18787/v1/metrics", headers={"Authorization": "Bearer " + token})
    with urllib.request.urlopen(request, timeout=8) as response:
        return json.load(response)


def wait_status(token: str, expected: int, seconds: int = 20) -> None:
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        try:
            if protected_status(token) == expected:
                return
        except (OSError, urllib.error.URLError):
            pass
        time.sleep(0.5)
    raise AssertionError(f"Protected API did not return HTTP {expected}")


def legacy_master_token_in_memory() -> str:
    # The old installation's ephemeral emulator token is never printed or archived.
    xml = adb("exec-out", "run-as", PACKAGE, "cat", "shared_prefs/gf_browser.xml")
    root = ET.fromstring(xml)
    for child in root:
        if child.get("name") == "master_token" and child.text:
            return child.text
    raise AssertionError("Ephemeral emulator credential was not available")


def master_token_in_memory() -> str:
    if TEST_MASTER is None:
        raise AssertionError("The upgrade credential fixture was not available")
    return TEST_MASTER


def assert_secrets_migrated(old_token: str) -> None:
    # Compare only in memory; never emit preference XML, values, or their digests.
    plain = adb("exec-out", "run-as", PACKAGE, "cat", "shared_prefs/gf_browser.xml")
    root = ET.fromstring(plain)
    legacy_keys = {child.get("name") for child in root}
    if {"master_token", "backup_key", "relay_url", "relay_hmac"} & legacy_keys:
        raise AssertionError("Legacy sensitive preference was not removed")
    encrypted = adb("exec-out", "run-as", PACKAGE, "cat", "shared_prefs/gf_secure_secrets.xml")
    if old_token in encrypted or old_token in plain:
        raise AssertionError("A secret appeared in preference plaintext")


def assert_touch_targets(names: list[str]) -> None:
    density_text = adb("shell", "wm", "density")
    densities = re.findall(r"density:\s*(\d+)", density_text)
    if not densities:
        raise AssertionError("Could not determine emulator density")
    density = int(densities[-1])
    tree = hierarchy()
    for name in names:
        node = node_by_id(tree, name)
        if node is None:
            raise AssertionError(f"Touch target not visible: {name}")
        x1, y1, x2, y2 = bounds(node)
        width, height = (x2 - x1) * 160 / density, (y2 - y1) * 160 / density
        if width < 47.5 or height < 47.5:
            raise AssertionError(f"Touch target {name} is too small: {width:.1f} x {height:.1f} dp")


def assert_contrast() -> None:
    """Check the actual opaque palette against Android's 4.5:1 text guidance."""
    root = ET.parse("android/app/src/main/res/values/colors.xml").getroot()
    colors = {node.get("name"): (node.text or "").strip() for node in root.findall("color")}

    def luminance(value: str) -> float:
        channels = [int(value[i:i + 2], 16) / 255 for i in (1, 3, 5)]
        linear = [v / 12.92 if v <= 0.04045 else ((v + 0.055) / 1.055) ** 2.4 for v in channels]
        return 0.2126 * linear[0] + 0.7152 * linear[1] + 0.0722 * linear[2]

    for foreground, background in [
        ("gf_text", "gf_surface"),
        ("gf_text_muted", "gf_surface_alt"),
        ("gf_pink", "gf_surface"),
        ("gf_ink", "gf_pink"),
    ]:
        lo, hi = sorted((luminance(colors[foreground]), luminance(colors[background])))
        ratio = (hi + 0.05) / (lo + 0.05)
        if ratio < 4.5:
            raise AssertionError(f"Text contrast below 4.5:1: {foreground} on {background}")
    passed("मुख्य पाठ और सतह रंगों का अनुपात कम से कम 4.5:1")


class Fixture(http.server.BaseHTTPRequestHandler):
    hits: list[str] = []
    agents: list[tuple[str, str]] = []
    cookie_paths: list[str] = []
    # Each observation is committed with its path and cookie result together.
    # Only the synthetic cookie-presence boolean is retained, never its header.
    request_records: list[tuple[str, bool]] = []
    requests_changed = threading.Condition()

    @classmethod
    def record_request(cls, path: str, agent: str, has_fixture_cookie: bool) -> None:
        with cls.requests_changed:
            cls.hits.append(path)
            cls.agents.append((path, agent))
            if has_fixture_cookie:
                cls.cookie_paths.append(path)
            cls.request_records.append((path, has_fixture_cookie))
            cls.requests_changed.notify_all()

    @classmethod
    def request_marker(cls) -> int:
        with cls.requests_changed:
            return len(cls.request_records)

    @classmethod
    def wait_cookie_observation(cls, path: str, after: int, timeout: float) -> bool | None:
        """The first exact-path request after a marker: true, false, or unseen."""
        deadline = time.monotonic() + timeout
        with cls.requests_changed:
            while True:
                for request_path, has_cookie in cls.request_records[after:]:
                    if request_path == path:
                        return has_cookie
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    return None
                cls.requests_changed.wait(remaining)

    def do_GET(self) -> None:
        # A noncredential, HttpOnly fixture cookie is checked in server memory;
        # no actual cookie value or header is written to reports/artifacts.
        cookie_parts = self.headers.get("Cookie", "").split(";")
        has_fixture_cookie = any(part.strip() == "gf_fixture_cookie=not-a-login" for part in cookie_parts)
        Fixture.record_request(self.path, self.headers.get("User-Agent", ""), has_fixture_cookie)
        if self.path == "/cookie-probe-after-restart":
            body = b"non-sensitive cookie persistence control"
            self.send_response(200)
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Type", "text/plain")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if self.path == "/cookie-seed" or self.path.startswith("/session-tab-") or self.path.startswith("/history-"):
            title = ("Cookie Seed" if self.path == "/cookie-seed" else
                     self.path.strip("/").replace("-", " ").title())
            body = ("<!doctype html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'>"
                    f"<title>{title}</title></head><body><h1>{title}</h1>"
                    "<input id='plain' type='text'><input id='password' type='password'></body></html>").encode()
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            if self.path == "/cookie-seed":
                self.send_header("Set-Cookie", "gf_fixture_cookie=not-a-login; Max-Age=86400; HttpOnly; Path=/")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if self.path == "/prosemirror-bundle.js":
            body = Path("android/qa/fixtures/prosemirror-bundle.js").read_bytes()
            self.send_response(200)
            self.send_header("Content-Type", "application/javascript; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if self.path == "/test-media":
            body = b"Local test media for GF Browser"
            self.send_response(200)
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        second = self.path.startswith("/two")
        title = "Fixture Two" if second else "Fixture One"
        body = f"""<!doctype html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'>
<title>{title}</title></head><body style='font:22px sans-serif;padding:24px;background:#fff;color:#222'>
<h1>{title}</h1><p>Local browser test page.</p>
<canvas id='gpu' width='160' height='100' style='width:160px;height:100px;transform:translateZ(0);will-change:transform'></canvas>
<script>window.webglReady=false; try {{const c=document.querySelector('#gpu'); const gl=c.getContext('webgl', {{preserveDrawingBuffer:true}}); if(gl) {{gl.clearColor(1,0,1,1);gl.clear(gl.COLOR_BUFFER_BIT);window.webglReady=true;}}}} catch(e) {{}}</script>
<a style='display:block;padding:24px;background:#eee' href='/two'>Open second page</a>
<p><label>Plain <input id='plain' type='text'></label></p>
<p><label>Password <input id='password' type='password'></label></p>
<p><label>Code <input id='otp' type='text' autocomplete='one-time-code'></label></p>
<button id='clickOnce' onclick='window.gfClicks=(window.gfClicks||0)+1'>Count click</button>
<div id='editor' contenteditable='true' role='textbox' style='border:1px solid black;min-height:50px'></div>
<script>window.keyEvidence=[];document.querySelector('#editor').addEventListener('keydown',function(e){{window.keyEvidence.push({{key:e.key,trusted:e.isTrusted}})}});</script>
<div id='pm' style='border:1px solid #777;min-height:60px'></div><script src='/prosemirror-bundle.js'></script>
<div id='scroll-fixture' style='height:1800px'>Long local scroll fixture</div>
</body></html>""".encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, fmt, *args) -> None:
        pass


def get_tabs(token: str) -> dict:
    request = urllib.request.Request("http://127.0.0.1:18787/v1/profiles/default/tabs",
                                     headers={"Authorization": "Bearer " + token})
    with urllib.request.urlopen(request, timeout=10) as response:
        return json.load(response)


def seed_old_activity_fixture() -> None:
    # The previous *debug* app is used only on a disposable CI emulator.
    # Preserve this old-file byte-for-byte after the upgrade, while verifying
    # new activity goes elsewhere and cannot appear in plaintext there.
    adb("shell", "am", "force-stop", PACKAGE)
    adb("shell", f"run-as {PACKAGE} mkdir -p files/gf")
    encoded = base64.b64encode(OLD_ACTIVITY_BYTES).decode("ascii")
    adb("shell", f"run-as {PACKAGE} sh -c 'echo {encoded} | base64 -d > files/gf/activity.json'")


def read_test_private_file(path: str) -> bytes:
    result = subprocess.run(["adb", "exec-out", "run-as", PACKAGE, "cat", path],
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=20, check=False)
    if result.returncode:
        raise AssertionError("A test-only app-private fixture file was unavailable")
    return result.stdout


def process_death_session_test(token: str) -> None:
    """Disposable emulator only; no login, real account or production relay."""
    tap_id("navSettings")
    toggle = wait_id("switchGfMode")
    if toggle.get("checked") != "true":
        tap(toggle)
    health_available(True)
    wait_status(token, 200)
    tap_id("navBrowse")
    before = get_tabs(token)
    active = before["active"]
    for item in before["tabs"]:
        if item["id"] != active:
            status, _ = post_profile(token, "tabs", {"action": "close", "tab_id": item["id"]})
            if status != 200:
                raise AssertionError("Could not prepare five-tab session fixture")
    status, result = post_profile(token, "goto", {"url": "http://127.0.0.1:18765/cookie-seed", "timeoutMs": 10000})
    if status != 200 or not result.get("loaded"):
        raise AssertionError("Could not set the persistent dummy cookie")
    for i in range(1, 5):
        status, _ = post_profile(token, "tabs", {"action": "open", "url": f"http://127.0.0.1:18765/session-tab-{i}"})
        if status != 200:
            raise AssertionError("Could not open five session tabs")
    status, _ = post_profile(token, "tabs", {"action": "focus", "tab_id": active})
    if status != 200:
        raise AssertionError("Could not focus history fixture")
    for suffix in ("a", "b", "c"):
        status, result = post_profile(token, "goto", {"url": f"http://127.0.0.1:18765/history-{suffix}", "timeoutMs": 10000})
        if status != 200 or not result.get("loaded"):
            raise AssertionError("Could not build navigation order fixture")
    status, _ = post_profile(token, "back", {})
    if status != 200:
        raise AssertionError("Could not move back before process kill")
    wait_url("/history-b")
    status, _ = post_profile(token, "evaluate", {"js": "document.querySelector('#plain').value='dummy-form-only';document.querySelector('#password').value='dummy-password-only';'ok'"})
    if status != 200:
        raise AssertionError("Could not prepare inert form fixture")
    status, cookie_js = post_profile(token, "evaluate", {"js": "document.cookie.includes('gf_fixture_cookie')"})
    if status != 200 or cookie_js.get("result") is not False or Fixture.wait_cookie_observation("/history-b", 0, 0) is not True:
        raise AssertionError("Persistent HttpOnly cookie positive control failed")
    deadline = time.monotonic() + 20
    while time.monotonic() < deadline:
        before = get_tabs(token)
        if len(before["tabs"]) == 5 and all(t.get("title") and t.get("title") != "New tab" for t in before["tabs"]):
            break
        time.sleep(0.3)
    else:
        raise AssertionError("Five titled tabs did not settle before process kill")
    expected = [(t["id"], t["url"], t["title"]) for t in before["tabs"]]
    if before["active"] != active:
        raise AssertionError("Wrong active tab before process kill")
    status, _ = post_profile(token, "activity/note", {"text": NEW_ACTIVITY_MARKER})
    if status != 200:
        raise AssertionError("Could not create a non-sensitive activity persistence fixture")
    time.sleep(1.5)  # Allow the asynchronous encrypted journal write to complete.
    tap_id("navSettings")
    tap(wait_id("switchGfMode"))
    health_available(False)
    # Save the Browse section, not Settings, as the activity's visible state.
    tap_id("navBrowse")
    wait_url("/history-b")
    adb("shell", "input", "keyevent", "3")  # Home: let Android kill a background process, not a force-stop.
    time.sleep(3)
    old_pid = adb("shell", "pidof", PACKAGE, check=False).strip()
    if not old_pid:
        raise AssertionError("Process disappeared before the controlled kill")
    adb("shell", "am", "kill", PACKAGE)
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline and adb("shell", "pidof", PACKAGE, check=False).strip():
        time.sleep(0.3)
    if adb("shell", "pidof", PACKAGE, check=False).strip():
        raise AssertionError("Android did not kill the background process; restoration is unverified")
    adb("shell", "am", "start", "-n", f"{PACKAGE}/.ui.MainActivity")
    wait_url("/history-b")
    new_pid = adb("shell", "pidof", PACKAGE, check=False).strip()
    if not new_pid or new_pid == old_pid:
        raise AssertionError("A new application process was not established")
    # A restored page can come from cache. Its absence from the server request
    # list says nothing about the cookie, so probe an uncached same-origin URL
    # after the listener is enabled and the restored page is demonstrably ready.
    tap_id("navSettings")
    tap(wait_id("switchGfMode"))
    health_available(True)
    wait_status(token, 200)
    tap_id("navActivity")
    scroll_activity_to_text(NEW_ACTIVITY_MARKER)
    tap_id("navBrowse")
    wait_url("/history-b")
    deadline = time.monotonic() + 25
    while time.monotonic() < deadline:
        status, ready = post_profile(token, "evaluate", {"js": "document.readyState === 'complete' && location.pathname === '/history-b'"})
        if status == 200 and ready.get("result") is True:
            break
        time.sleep(0.3)
    else:
        raise AssertionError("The restored page did not become ready for cookie control")
    probe = "/cookie-probe-after-restart"
    marker = Fixture.request_marker()
    status, cookie_js = post_profile(token, "evaluate", {"js": "fetch('/cookie-probe-after-restart',{cache:'no-store'}); !document.cookie.includes('gf_fixture_cookie')"})
    if status != 200 or cookie_js.get("result") is not True:
        raise AssertionError("The HttpOnly cookie visibility control failed after restart")
    observation = Fixture.wait_cookie_observation(probe, marker, 20)
    if observation is None:
        raise AssertionError("Cookie control request did not reach the fixture; result is inconclusive")
    if observation is not True:
        raise AssertionError("Persistent dummy HttpOnly cookie was absent from the uncached request")
    restored = get_tabs(token)
    actual = [(t["id"], t["url"], t["title"]) for t in restored["tabs"]]
    if actual != expected or restored["active"] != active:
        raise AssertionError("Five tab IDs, URLs, titles, order or active tab did not restore")
    status, fields = post_profile(token, "evaluate", {"js": "document.querySelector('#plain').value+'|'+document.querySelector('#password').value"})
    if status != 200 or fields.get("result") != "|":
        raise AssertionError("A form draft or password was unexpectedly restored")
    for route, suffix in (("back", "a"), ("forward", "b"), ("forward", "c")):
        status, _ = post_profile(token, route, {})
        if status != 200:
            raise AssertionError("Restored navigation operation failed")
        wait_url("/history-" + suffix)
    passed("बैकग्राउंड process kill के बाद पाँच टैब, क्रम, शीर्षक, सक्रिय टैब, back/forward और benign activity लौटे; dummy HttpOnly cookie बची, form/password नहीं लौटे")
    tap_id("navSettings")
    tap(wait_id("switchGfMode"))
    health_available(False)
    tap_id("navBrowse")
    wait_url("/history-c")
    time.sleep(2)


def corrupt_session_ui_test(debug_apk: Path) -> None:
    """Switch to a public-test-key debug APK only on the throwaway CI emulator."""
    if not debug_apk.is_file():
        raise AssertionError("Signed CI debug APK required for corruption fixture")
    adb("install", "-r", str(debug_apk), timeout=120)
    adb("shell", "am", "start", "-n", f"{PACKAGE}/.ui.MainActivity")
    wait_url("/history-c")
    time.sleep(2)
    adb("shell", "am", "force-stop", PACKAGE)
    old_activity = read_test_private_file("files/gf/activity.json")
    encrypted_prefs = read_test_private_file("shared_prefs/gf_secure_secrets.xml")
    if old_activity != OLD_ACTIVITY_BYTES:
        raise AssertionError("Pre-upgrade activity data was unexpectedly modified")
    if len(encrypted_prefs) < 100 or any(marker.encode() in encrypted_prefs for marker in (OLD_ACTIVITY_MARKER, NEW_ACTIVITY_MARKER)):
        raise AssertionError("Activity fixture appeared in protected preference storage")
    if NEW_ACTIVITY_MARKER.encode() in old_activity:
        raise AssertionError("A new activity fixture was appended to the old plaintext file")
    passed("केवल CI debug emulator: नए activity records encrypted preferences में; पुरानी फ़ाइल अपरिवर्तित रखी गई")
    for file in ("session.v1", "recovery.v1"):
        proc = subprocess.run(["adb", "exec-out", "run-as", PACKAGE, "cat", "files/browser-session/" + file],
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=15, check=False)
        if proc.returncode or len(proc.stdout) < 32:
            raise AssertionError("Encrypted session fixture was not readable by test-only run-as")
        if any(value in proc.stdout for value in (b"History C", b"dummy-form-only", b"dummy-password-only", b"not-a-login")):
            raise AssertionError("A fixture title, form value, password or cookie appeared in session ciphertext")
    # Overwrite only the disposable app's primary session, never its rescue file.
    adb("shell", f"run-as {PACKAGE} sh -c 'printf broken > files/browser-session/session.v1'")
    adb("shell", "am", "start", "-n", f"{PACKAGE}/.ui.MainActivity")
    wait_for(lambda tree: node_containing(tree, "सत्र क्षतिग्रस्त है"), "session recovery dialog", 50)
    wait_for(lambda tree: node_containing(tree, "127.0.0.1:18765"), "offered previous tab addresses", 30)
    tap(wait_for(lambda tree: node_containing(tree, "नया खाली सत्र"), "start fresh"))
    wait_id("homePage", 30)
    passed("केवल CI debug emulator: मुख्य सत्र बिगाड़ने पर पुरानी URL सूची दिखाई दी और नया खाली सत्र खुला; फ़ाइलों में fixture values plaintext नहीं मिलीं")


def run(apk: Path, previous_apk: Path | None, release_like: bool = False, debug_apk: Path | None = None) -> None:
    global TEST_MASTER
    if "device" not in adb("get-state"):
        raise AssertionError("No Android emulator is connected")
    assert_contrast()
    image_type = adb("shell", "getprop", "ro.build.type").strip()
    if release_like and image_type != "user":
        raise AssertionError("Release-like DevTools closure requires an Android user image, got " + image_type)
    REPORT.append("ENVIRONMENT: Android image type=" + image_type + "; release-like=" + str(release_like))
    if previous_apk is None or not previous_apk.is_file():
        raise AssertionError("Previous signed APK is required for the upgrade and encrypted-migration fixture")
    if previous_apk.is_file():
        adb("install", "-r", str(previous_apk), timeout=120)
        adb("shell", "pm", "grant", PACKAGE, "android.permission.POST_NOTIFICATIONS", check=False)
        adb("shell", "am", "start", "-n", f"{PACKAGE}/.ui.MainActivity")
        wait_id("btnTabs", 60)
        assert_devtools_open_positive_control()
        passed("पुराने debug APK पर DevTools probe का positive control मिला; यह केवल अलग CI emulator है")
        # Compare only in memory; neither the token nor its digest is logged or stored.
        TEST_MASTER = legacy_master_token_in_memory()
        seed_old_activity_fixture()
    adb("install", "-r", str(apk), timeout=120)
    adb("shell", "pm", "grant", PACKAGE, "android.permission.POST_NOTIFICATIONS", check=False)
    adb("shell", "settings", "put", "secure", "show_ime_with_hard_keyboard", "1", check=False)
    adb("logcat", "-c")
    adb("shell", "am", "start", "-n", f"{PACKAGE}/.ui.MainActivity")
    wait_id("homePage", 60)
    assert_devtools_closed()
    if release_like:
        # The new app must not be debuggable. The old APK's emulator-only token
        # was obtained before upgrade; run-as cannot inspect release preferences.
        run_as = subprocess.run(["adb", "shell", "run-as", PACKAGE, "true"], stdout=subprocess.PIPE,
                                stderr=subprocess.PIPE, timeout=20, check=False)
        message = (run_as.stdout + run_as.stderr).decode("utf-8", "replace").lower()
        if run_as.returncode == 0 or "not debuggable" not in message:
            raise AssertionError("CI release-like APK was not confirmed non-debuggable")
        passed("पुराने APK के ऊपर non-debug परीक्षण APK स्थापित; release preferences को run-as से नहीं पढ़ा गया")
        REPORT.append("NOT INSPECTED: release preference contents; previous debug-emulator evidence covers migration")
    else:
        assert_secrets_migrated(master_token_in_memory())
        passed("पुराने APK पर इन-प्लेस अद्यतन; पुराने गुप्त मान साधारण सेटिंग से हटे और एन्क्रिप्टेड भंडारण मौजूद है")
    wait_id("homeSearch")
    assert_home_has_no_focused_hidden_webview()
    assert_touch_targets(["btnTabs", "btnRefresh", "btnBack", "btnForward", "navBrowse", "navActivity", "navSettings"])
    screenshot("01-home")
    passed("हिन्दी मुखपृष्ठ खुला; मुख्य नियंत्रणों के स्पर्श क्षेत्र कम से कम 48 dp हैं")

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Fixture)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        adb("reverse", "tcp:18765", f"tcp:{server.server_port}")
        enter_address("http://127.0.0.1:18765/one")
        wait_url("/one")
        wait_for(lambda tree: node_containing(tree, "Fixture One"), "first page content", 50)
        if sum(path == "/one" for path in Fixture.hits) != 1:
            raise AssertionError("Hardware Enter did not navigate to the fixture exactly once")
        tap(wait_for(lambda tree: node_containing(tree, "Open second page"), "page link"))
        wait_url("/two")
        wait_for(lambda tree: node_containing(tree, "Fixture Two"), "second page content")
        tap_id("btnBack")
        wait_url("/one")
        tap_id("btnForward")
        wait_url("/two")
        passed("वास्तविक WebView में स्थानीय पृष्ठ, लिंक, पीछे और आगे का नेविगेशन")

        tap_id("btnTabs")
        wait_id("btnNewTab")
        screenshot("02-tabs")
        tap_id("btnNewTab")
        wait_id("homePage")
        wait_for(lambda tree: (n if (n := node_by_id(tree, "btnTabs")) is not None and (n.get("content-desc") or "").startswith("2 ") else None), "two tabs")
        assert_home_has_no_focused_hidden_webview()
        enter_address("http://127.0.0.1:18765/one")
        wait_url("/one")
        tap_id("btnTabs")
        tap(wait_for(lambda tree: node_containing(tree, "Fixture Two, http"), "first tab"))
        wait_url("/two")
        wait_for(lambda tree: node_containing(tree, "Fixture Two"), "visible first tab")
        tap_id("btnTabs")
        tap(wait_for(lambda tree: node_containing(tree, "Fixture One बंद करें"), "close second tab"))
        wait_for(lambda tree: (n if (n := node_by_id(tree, "tabsSheetTitle")) is not None and "1" in (n.get("text") or "") else None), "one tab")
        adb("shell", "input", "keyevent", "4")
        passed("टैब बनाना, अलग पृष्ठों के बीच बदलना और टैब बंद करना")

        tap_id("navSettings")
        wait_id("switchGfMode")
        screenshot("03-settings")
        adb("forward", "tcp:18787", "tcp:8787")
        health_available(False)
        tap_id("switchGfMode")
        wait_for(lambda tree: (n if (n := node_by_id(tree, "switchGfMode")) is not None and n.get("checked") == "true" else None), "GF mode enabled")
        health_available(True)
        token = master_token_in_memory()
        wait_status(token, 200)
        passed("अद्यतन के बाद पुराने मुख्य टोकन से लोकल API प्रमाणीकरण सफल")
        tap_id("navBrowse")
        wait_url("/two")
        status, result = post_profile(token, "evaluate", {"js": "navigator.userAgent"})
        actual_agent = result.get("result") if status == 200 else None
        if not isinstance(actual_agent, str) or not re.search(r"\bwv\b", actual_agent):
            raise AssertionError("WebView did not report its native user agent")
        page_agents = [agent for path, agent in Fixture.agents if path.startswith("/two")]
        if actual_agent not in page_agents or "OPPO A6x 5G" in actual_agent:
            raise AssertionError("WebView request does not use the real emulator user agent")
        status, media_result = post_profile(token, "media/download", {"url": "http://127.0.0.1:18765/test-media", "filename": "gf-test.bin", "maxBytes": 512})
        media_agents = [agent for path, agent in Fixture.agents if path == "/test-media"]
        if status != 200 or not media_agents or media_agents[-1] != actual_agent:
            raise AssertionError("Media request did not use the actual WebView user agent")
        ref = media_result.get("file_ref")
        if not isinstance(ref, str) or not ref.startswith("gf-dl-"):
            raise AssertionError("Media download did not return a pullable reference")
        status, pulled = post_profile(token, "file/pull", {"fileRef": ref, "offset": 0, "length": 512})
        if status != 200 or base64.b64decode(pulled.get("chunk_b64", "")) != b"Local test media for GF Browser":
            raise AssertionError("Downloaded media could not be pulled exactly by its file reference")
        passed("ब्राउज़र और मीडिया में असली WebView पहचान; डाउनलोड को fileRef से सही वापस पढ़ा गया")
        status, result = post_profile(token, "evaluate", {"js": "window.webglReady"})
        if status != 200 or result.get("result") is not True:
            raise AssertionError("GPU canvas fixture was not available")
        status, result = post_profile(token, "screenshot", {"quality": 90, "maxWidth": 720})
        if status != 200:
            raise AssertionError("PixelCopy screenshot failed")
        from PIL import Image
        image = Image.open(io.BytesIO(base64.b64decode(result["image_b64"]))).convert("RGB")
        pixels = list(image.resize((image.width // 2, image.height // 2)).getdata())
        if sum(1 for r, g, b in pixels if r > 180 and g < 90 and b > 160) < 100:
            raise AssertionError("PixelCopy did not capture the visible GPU-colored canvas")
        # Exercise direct PixelCopy scaling too: the same GPU canvas must remain
        # present, with the same aspect ratio and the requested width cap.
        status, small_result = post_profile(token, "screenshot", {"quality": 90, "maxWidth": 320})
        if status != 200:
            raise AssertionError("Scaled PixelCopy screenshot failed")
        small = Image.open(io.BytesIO(base64.b64decode(small_result["image_b64"]))).convert("RGB")
        if small.width != min(320, image.width) or abs(small.height / small.width - image.height / image.width) > .02:
            raise AssertionError("Scaled PixelCopy dimensions or aspect ratio are incorrect")
        if sum(1 for r, g, b in small.getdata() if r > 180 and g < 90 and b > 160) < 20:
            raise AssertionError("Scaled PixelCopy did not capture the GPU-colored canvas")
        passed("PixelCopy के मूल और 320 px चित्र में GPU-transformed WebGL canvas के रंगीन पिक्सेल मिले")
        status, _ = post_profile(token, "human/scroll", {"kind": "reel", "direction": 1, "seed": 5})
        if status != 200:
            raise AssertionError("Humanized swipe was rejected")
        time.sleep(0.4)
        status, result = post_profile(token, "evaluate", {"js": "window.scrollY"})
        if status != 200 or not isinstance(result.get("result"), (int, float)) or result["result"] <= 10:
            raise AssertionError("Humanized swipe did not scroll the actual WebView fixture")
        status, _ = post_profile(token, "evaluate", {"js": "window.scrollTo(0,0);'ok'"})
        if status != 200:
            raise AssertionError("Could not reset the scroll fixture")
        passed("स्थानीय लंबे पृष्ठ पर humanized touch swipe से वास्तविक WebView scroll हुआ")
        wait_agent_wake_lock(False)
        active_result: list[tuple[int, dict]] = []
        def active_typing() -> None:
            active_result.append(post_profile(token, "human/type", {"selector": "#plain", "text": "inert-fixture-work-1234567890", "clear": True, "perKeyDelayMs": 180}))
        worker = threading.Thread(target=active_typing, daemon=True)
        worker.start()
        try:
            wait_agent_wake_lock(True)
            if not worker.is_alive():
                raise AssertionError("Wake lock was not observed while the command was in flight")
        finally:
            worker.join(timeout=20)
        if worker.is_alive() or not active_result or active_result[0][0] != 200:
            raise AssertionError("Active-work wake-lock fixture did not complete")
        wait_agent_wake_lock(False)
        passed("केवल emulator पर agent कमांड चलते समय wake lock मिला; idle पर छोड़ा गया, battery soak नहीं")
        status, result = post_profile(token, "type", {"selector": "#plain", "text": "sampletext", "clear": True})
        if status != 200:
            raise AssertionError(f"Ordinary input was rejected: HTTP {status}")
        status, result = post_profile(token, "evaluate", {"js": "document.querySelector('#plain').value"})
        if status != 200 or result.get("result") != "sampletext":
            raise AssertionError("Ordinary input did not reach the WebView")
        status, result = post_profile(token, "evaluate", {"js": "typeof window.GFBridge"})
        if status != 200 or result.get("result") != "undefined":
            raise AssertionError("Default-empty GFBridge was unexpectedly exposed")
        status, _ = post_profile(token, "click", {"selector": "#clickOnce"})
        if status != 200:
            raise AssertionError("A real selector click failed")
        status, result = post_profile(token, "evaluate", {"js": "window.gfClicks"})
        if status != 200 or result.get("result") != 1:
            raise AssertionError("Selector click was not executed exactly once")
        for bad_ref in ["", ".", ".."]:
            status, _ = post_profile(token, "file/push", {"fileRef": bad_ref, "chunk": "eA=="})
            if status != 400:
                raise AssertionError("Unsafe file reference was not rejected")
        passed("डिफ़ॉल्ट GFBridge अनुपस्थित; चयनकर्ता क्लिक एक बार हुआ और असुरक्षित फ़ाइल संदर्भ रोके गए")
        paced_text = "0123456789abcdefghijABCDEFGHIJklmnopqrst"  # 40 harmless fixture characters
        status, _ = post_profile(token, "human/type", {"selector": "#plain", "text": paced_text, "clear": True})
        if status != 200:
            raise AssertionError("Paced typing into the ordinary field was rejected")
        status, result = post_profile(token, "evaluate", {"js": "document.querySelector('#plain').value"})
        if status != 200 or result.get("result") != paced_text:
            raise AssertionError("Paced typing did not enter all 40 fixture characters exactly")
        passed("WebView में सामान्य और गति-नियंत्रित 40 अक्षरों की लिखाई सही पहुँची")
        status, _ = post_profile(token, "type", {"selector": "#editor", "text": "editor sample", "clear": True})
        if status != 200:
            raise AssertionError("Contenteditable typing failed")
        status, result = post_profile(token, "evaluate", {"js": "document.querySelector('#editor').innerText"})
        if status != 200 or result.get("result") != "editor sample":
            raise AssertionError("Contenteditable text did not arrive exactly")
        status, result = post_profile(token, "keyboard", {"key": "Enter"})
        if status != 200 or result.get("input_backend") != "android-keyevent":
            raise AssertionError("Default native Enter injection failed")
        status, result = post_profile(token, "evaluate", {"js": "JSON.stringify(window.keyEvidence)"})
        key_evidence = json.loads(result.get("result", "[]")) if status == 200 else []
        if not any(item.get("key") == "Enter" and item.get("trusted") is True for item in key_evidence):
            raise AssertionError("WebView did not observe a trusted Enter event")
        passed("contenteditable में लिखाई और देशी Enter पर isTrusted=true; यह CDP परीक्षण नहीं है")
        status, result = post_profile(token, "evaluate", {"js": "window.gfPmReady === true"})
        if status != 200 or result.get("result") is not True:
            raise AssertionError("Actual ProseMirror fixture did not initialize")
        pm_text = "Rich editor: quotes \" and emoji 🌟"
        status, _ = post_profile(token, "type", {"selector": ".ProseMirror", "text": pm_text, "clear": True})
        if status != 200:
            raise AssertionError("Typing into ProseMirror was rejected")
        time.sleep(0.3)
        status, result = post_profile(token, "evaluate", {"js": "window.gfPm.state.doc.textContent"})
        if status != 200 or result.get("result") != pm_text:
            raise AssertionError("ProseMirror model did not contain the requested replacement text")
        passed("स्थानीय वास्तविक ProseMirror मॉडल में execCommand से बदला गया Unicode पाठ सुरक्षित पहुँचा; CDP नहीं")
        status, _ = post_profile(token, "evaluate", {"js": "document.querySelector('#password').focus(); 'ok'"})
        if status != 200:
            raise AssertionError("Could not focus the local test password field")
        status, result = post_profile(token, "type", {"selector": "#plain", "text": "x"})
        if status != 403 or result.get("reason") != "credential_field_focused":
            raise AssertionError("Typing with a credential field focused was not blocked")
        post_profile(token, "evaluate", {"js": "document.querySelector('#password').blur(); 'ok'"})
        time.sleep(1)
        for route, selector in [("type", "#password"), ("human/type", "#otp")]:
            status, result = post_profile(token, route, {"selector": selector, "text": "x"})
            if status != 403 or result.get("reason") != "credential_field_focused":
                raise AssertionError("A targeted credential field was not blocked")
        passed("वास्तविक WebView में पासवर्ड/OTP लक्ष्य और फ़ोकस पर एजेंट लिखाई रोकी गई")
        # CDP is opt-in and its process-wide security warning must be confirmed.
        show_settings_after_editor(token)
        tap(scroll_settings_to("switchCdpInput"))
        tap(wait_for(lambda tree: node_containing(tree, "जोखिम समझकर चालू करें"), "CDP opt-in confirmation"))
        wait_for(lambda tree: (n if (n := node_by_id(tree, "switchCdpInput")) is not None and n.get("checked") == "true" else None), "CDP input opted in")
        tap_id("navBrowse")
        wait_url("/two")
        status, _ = post_profile(token, "evaluate", {"js": "window.keyEvidence=[];document.querySelector('#editor').focus();'ok'"})
        if status != 200:
            raise AssertionError("Could not focus the CDP fixture")
        status, result = post_profile(token, "keyboard", {"key": "Enter"})
        if status != 200 or result.get("input_backend") != "cdp":
            raise AssertionError("Opt-in CDP Enter failed: HTTP %s, %s" % (status, result.get("detail", "missing backend")))
        status, result = post_profile(token, "evaluate", {"js": "JSON.stringify(window.keyEvidence)"})
        key_evidence = json.loads(result.get("result", "[]")) if status == 200 else []
        if not any(item.get("key") == "Enter" and item.get("trusted") is True for item in key_evidence):
            raise AssertionError("CDP Enter did not reach contenteditable as trusted")
        assert_devtools_closed()
        status, _ = post_profile(token, "evaluate", {"js": "window.gfPmKeyEvents=[];window.gfPm.focus();'ok'"})
        if status != 200:
            raise AssertionError("Could not focus the ProseMirror fixture")
        status, result = post_profile(token, "keyboard", {"key": "Enter"})
        if status != 200 or result.get("input_backend") != "cdp":
            raise AssertionError("CDP Enter failed for ProseMirror: HTTP %s, %s" % (status, result.get("detail", "missing backend")))
        status, result = post_profile(token, "evaluate", {"js": "JSON.stringify(window.gfPmKeyEvents)"})
        pm_events = json.loads(result.get("result", "[]")) if status == 200 else []
        if not any(item.get("key") == "Enter" and item.get("trusted") is True for item in pm_events):
            raise AssertionError("ProseMirror did not observe a trusted CDP Enter")
        assert_devtools_closed()
        passed("स्पष्ट सहमति से CDP Input Enter contenteditable और ProseMirror में isTrusted=true; बाद में DevTools बंद")

        # Revoking consent returns to the safe native backend; re-enable only for the GF-OFF reset check.
        show_settings_after_editor(token)
        tap(scroll_settings_to("switchCdpInput"))
        wait_for(lambda tree: (n if (n := node_by_id(tree, "switchCdpInput")) is not None and n.get("checked") == "false" else None), "CDP consent revoked")
        assert_devtools_closed()
        tap_id("navBrowse")
        status, _ = post_profile(token, "evaluate", {"js": "document.querySelector('#editor').focus();'ok'"})
        status, result = post_profile(token, "keyboard", {"key": "Enter"})
        if status != 200 or result.get("input_backend") != "android-keyevent":
            raise AssertionError("Revoking CDP consent did not restore the native keyboard backend")
        show_settings_after_editor(token)
        tap(scroll_settings_to("switchCdpInput"))
        tap(wait_for(lambda tree: node_containing(tree, "जोखिम समझकर चालू करें"), "CDP second confirmation"))
        wait_for(lambda tree: (n if (n := node_by_id(tree, "switchCdpInput")) is not None and n.get("checked") == "true" else None), "CDP consent restored for GF-OFF test")
        tap_id("navBrowse")
        passed("CDP सहमति हटाने पर देशी कीबोर्ड और बंद DevTools वापस आए")
        # Warm, end-to-end local measurements; not a real-phone performance claim.
        for _ in range(2):
            status, _ = post_profile(token, "screenshot", {"quality": 60, "maxWidth": 720})
            if status != 200:
                raise AssertionError("Screenshot warm-up failed")
        screenshot_ms = []
        for _ in range(10):
            started = time.perf_counter()
            status, _ = post_profile(token, "screenshot", {"quality": 60, "maxWidth": 720})
            screenshot_ms.append(round((time.perf_counter() - started) * 1000, 3))
            if status != 200:
                raise AssertionError("Screenshot timing request failed")
        health_ms = []
        for _ in range(30):
            started = time.perf_counter()
            with urllib.request.urlopen("http://127.0.0.1:18787/health", timeout=5) as response:
                json.load(response)
            health_ms.append(round((time.perf_counter() - started) * 1000, 3))
        dispatch_ms = metrics_in_memory(token).get("dispatch_samples_ms", {}).get("GET /health", [])[-30:]
        if len(dispatch_ms) < 30:
            raise AssertionError("Raw dispatch samples are missing")
        benchmarks = {"environment": "isolated Android emulator, loopback end-to-end; not real device",
                      "screenshot_ms": screenshot_ms, "screenshot_p50_ms": statistics.median(screenshot_ms),
                      "health_http_ms": health_ms, "health_http_p50_ms": statistics.median(health_ms),
                      "health_dispatch_ms": dispatch_ms, "health_dispatch_p50_ms": statistics.median(dispatch_ms),
                      "snapshot_cache_hit_ms": None}
        (RESULTS / "benchmarks.json").write_text(json.dumps(benchmarks, indent=2) + "\n", encoding="utf-8")
        REPORT.append("MEASURE: warm screenshot p50 {:.3f} ms; health HTTP p50 {:.3f} ms; health dispatch p50 {:.3f} ms (emulator only)".format(benchmarks["screenshot_p50_ms"], benchmarks["health_http_p50_ms"], benchmarks["health_dispatch_p50_ms"]))
        if node_by_id(hierarchy(), "navActivity") is None:
            adb("shell", "input", "keyevent", "4")
        tap_id("navActivity")
        wait_id("btnPauseGf")
        screenshot("04-activity")
        tap_id("btnPauseGf")
        wait_status(token, 423)
        tap_id("btnPauseGf")
        wait_status(token, 200)
        tap_id("btnGfOff")
        health_available(False)
        assert_devtools_closed()
        tap_id("navSettings")
        cdp_toggle = scroll_settings_to("switchCdpInput")
        if cdp_toggle.get("checked") != "false":
            raise AssertionError("GF OFF did not erase CDP opt-in")
        del token
        passed("GF मोड बंद/चालू, असली लोकल API, विराम पर HTTP 423, फिर से शुरू और बंद; GF OFF पर CDP सहमति रीसेट")

        # A narrow 320dp screen and 130% system font scale; the emulator is still Android 15.
        adb("shell", "wm", "size", "960x2000")
        adb("shell", "wm", "density", "480")
        adb("shell", "settings", "put", "system", "font_scale", "1.3")
        adb("shell", "am", "force-stop", PACKAGE)
        adb("shell", "am", "start", "-n", f"{PACKAGE}/.ui.MainActivity")
        wait_id("btnTabs", 60)
        # Session restore keeps the previous page; create a fresh blank tab for the
        # home-screen layout check instead of assuming restart clears browsing.
        tap_id("btnTabs")
        tap_id("btnNewTab")
        wait_id("homePage", 60)
        assert_touch_targets(["btnTabs", "btnRefresh", "btnBack", "btnForward", "navBrowse", "navActivity", "navSettings"])
        screenshot("05-narrow-large-text")
        tap_id("urlInput")
        wait_for(lambda tree: (ET.Element("ok") if node_by_id(tree, "navBrowse") is None else None), "keyboard-aware navigation", 25)
        screenshot("06-keyboard")
        adb("shell", "input", "keyevent", "4")
        wait_id("navBrowse")
        passed("320 dp चौड़ाई, 130% अक्षर आकार और कीबोर्ड के साथ नियंत्रण")

        # Match the OPPO A6x 5G's reported pixel dimensions, without claiming OEM equivalence.
        adb("shell", "wm", "size", "720x1570")
        adb("shell", "wm", "density", "320")
        adb("shell", "settings", "put", "system", "font_scale", "1.0")
        adb("shell", "am", "force-stop", PACKAGE)
        adb("shell", "am", "start", "-n", f"{PACKAGE}/.ui.MainActivity")
        wait_id("homePage", 60)
        assert_touch_targets(["btnTabs", "btnRefresh", "btnBack", "btnForward", "navBrowse", "navActivity", "navSettings", "shortcutInstagram", "shortcutYoutube", "shortcutGoogle", "shortcutMail"])
        screenshot("07-oppo-sized-emulator")
        passed("720 × 1570 आकार के एमुलेटर पर मुखपृष्ठ और त्वरित नियंत्रण")

        # Exercise real process death and corrupt-file recovery in this disposable emulator.
        process_death_session_test(master_token_in_memory())
        if debug_apk is not None:
            corrupt_session_ui_test(debug_apk)
        else:
            raise AssertionError("Corrupt-session UI fixture requires the signed debug test APK")

        logs = adb("logcat", "-d", "-s", "AndroidRuntime:E", timeout=45, check=False)
        blocks = logs.split("FATAL EXCEPTION")
        if any("Process: com.gfbrowser" in block for block in blocks[1:]):
            raise AssertionError("App process crashed during UI smoke test")
        passed("पूरे परीक्षण में ऐप की कोई दर्ज घातक दुर्घटना नहीं मिली")
    finally:
        server.shutdown()
        adb("reverse", "--remove", "tcp:18765", check=False)
        adb("forward", "--remove", "tcp:18787", check=False)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--apk", required=True, type=Path)
    parser.add_argument("--previous-apk", type=Path, default=None)
    parser.add_argument("--release-like", action="store_true", help="CI-only, non-debuggable APK on a user image")
    parser.add_argument("--debug-apk", type=Path, help="CI-only signed debug APK for corruption fixture")
    args = parser.parse_args()
    RESULTS.mkdir(parents=True, exist_ok=True)
    try:
        run(args.apk, args.previous_apk, args.release_like, args.debug_apk)
    except Exception as error:
        REPORT.append(f"FAIL: {type(error).__name__}: {error}")
        print(REPORT[-1], file=sys.stderr, flush=True)
        # Counts and booleans only: never log URLs beyond these fixed inert paths,
        # request headers, cookies, fixture field contents or credentials.
        diagnostic = ("CONTROL: initial_fixture_requests=" + str(sum(path == "/one" for path in Fixture.hits)) +
                      "; post_restart_cookie_probe_seen=" + str("/cookie-probe-after-restart" in Fixture.hits))
        REPORT.append(diagnostic)
        print(diagnostic, file=sys.stderr, flush=True)
        try:
            screenshot("failure")
            # The tested screens never reveal a token. The transient credential is not in the hierarchy.
            (RESULTS / "failure-hierarchy.xml").write_text(ET.tostring(hierarchy(), encoding="unicode"), encoding="utf-8")
        except Exception:
            pass
        raise SystemExit(1)
    finally:
        (RESULTS / "report.txt").write_text("\n".join(REPORT) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
