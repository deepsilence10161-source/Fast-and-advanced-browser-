from __future__ import annotations

import asyncio
import os
import socket
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import httpx
import pytest
import uvicorn
from playwright.sync_api import sync_playwright

from agent_browser.api import create_app
from agent_browser.config import Settings
from agent_browser.errors import BrowserUnavailable
from agent_browser.service import BrowserService

pytestmark = pytest.mark.browser


@pytest.fixture(scope="session")
def chrome_executable() -> Path:
    with sync_playwright() as playwright:
        path = Path(playwright.chromium.executable_path)
    if not path.is_file():
        pytest.skip("Run `playwright install chromium` before browser tests.")
    return path


@pytest.fixture
def web_server():
    class Handler(BaseHTTPRequestHandler):
        def do_GET(self) -> None:
            if self.path == "/set-cookie":
                body = b"""<!doctype html><title>Persistent</title><script>
                    localStorage.setItem('persistent-key', 'persistent-value');
                    const request = indexedDB.open('agent-e2e', 1);
                    request.onupgradeneeded = () => {
                        const db = request.result;
                        const store = db.createObjectStore('values');
                        store.put('indexed-value', 'indexed-key');
                    };
                </script><h1>Persistence fixture</h1>"""
                self.send_response(200)
                self.send_header("Set-Cookie", "e2e_session=persistent; Path=/; SameSite=Lax")
            elif self.path == "/":
                body = b"""<!doctype html><title>Agent fixture</title>
                    <input id='name' aria-label='Name'>
                    <select id='choice'>
                        <option value='a'>A</option><option value='b'>B</option>
                    </select>
                    <input id='agree' type='checkbox'>
                    <button id='increment' onclick="this.textContent='clicked'">click</button>
                    <input id='file' type='file'>
                    <a id='download' href='/download' download='fixture.txt'>download</a>
                    <video id='video' src='/media.mp4' controls></video>
                    <iframe id='fixture-frame' src='/frame'></iframe>
                    <div id='shadow-host'></div>
                    <div style='height:1500px'>scroll fixture</div>
                    <script>
                        console.log('fixture-ready');
                        const host = document.querySelector('#shadow-host');
                        const shadow = host.attachShadow({mode: 'open'});
                        const button = document.createElement('button');
                        button.id = 'shadow-button';
                        button.textContent = 'shadow';
                        button.onclick = () => button.textContent = 'shadow-ok';
                        shadow.append(button);
                    </script>"""
                self.send_response(200)
            elif self.path == "/frame":
                body = b"""<!doctype html><title>Frame</title>
                    <button id='frame-button'
                        onclick="this.textContent='frame-ok'">frame</button>"""
                self.send_response(200)
            elif self.path == "/next":
                body = b"<!doctype html><title>Next</title><h1>Next page</h1>"
                self.send_response(200)
            elif self.path == "/download":
                body = b"managed-download-content"
                self.send_response(200)
                self.send_header("Content-Disposition", "attachment; filename=fixture.txt")
            elif self.path == "/media.mp4":
                body = b"00000020667479706d6973666d69736f6d"
                self.send_response(200)
                self.send_header("Content-Type", "video/mp4")
            elif self.path == "/challenge":
                body = (
                    b"<!doctype html><title>Challenge</title>"
                    b"<h1>Verify you are human</h1><p>CAPTCHA</p>"
                )
                self.send_response(200)
            else:
                body = b"not found"
                self.send_response(404)
            self.send_header(
                "Content-Type",
                "text/html; charset=utf-8" if self.path != "/media.mp4" else "video/mp4",
            )
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *_: object) -> None:
            return

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    yield f"http://127.0.0.1:{server.server_port}"
    server.shutdown()
    server.server_close()
    thread.join(timeout=2)


def free_port() -> int:
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def browser_settings(tmp_path: Path, executable: Path) -> Settings:
    return Settings(
        data_dir=tmp_path / "browser-data",
        chrome_executable=executable,
        api_token="e2e-api-token-not-for-production",
        backup_key=bytes(range(32)),
        headless=True,
        no_sandbox=os.environ.get("AGENT_BROWSER_NO_SANDBOX", "false").lower()
        in {"1", "true", "yes"},
        launch_timeout_seconds=25,
        command_timeout_seconds=20,
    )


async def stop_quietly(service: BrowserService, profile: str = "gf-main") -> None:
    try:
        await service.stop(profile)
    except Exception:
        pass


@pytest.mark.asyncio
async def test_real_chrome_detach_restart_and_encrypted_restore(
    tmp_path: Path, chrome_executable: Path, web_server: str
) -> None:
    settings = browser_settings(tmp_path, chrome_executable)
    services = [BrowserService(settings)]
    services[0].registry.create("gf-main", free_port())
    try:
        runtime = await services[0].get_runtime("gf-main")
        tab = await runtime.new_tab(f"{web_server}/set-cookie", "persistent")
        indexed_value = await runtime.evaluate(
            tab["id"],
            """async () => {
                const db = await new Promise((resolve, reject) => {
                    const request = indexedDB.open('agent-e2e', 1);
                    request.onsuccess = () => resolve(request.result);
                    request.onerror = () => reject(request.error);
                });
                return await new Promise((resolve, reject) => {
                    const store = db.transaction('values').objectStore('values');
                    const request = store.get('indexed-key');
                    request.onsuccess = () => resolve(request.result);
                    request.onerror = () => reject(request.error);
                });
            }""",
        )
        assert indexed_value == "indexed-value"
        await services[0].detach_all()
        assert (await services[0].health("gf-main"))["running"] is True

        services.append(BrowserService(settings))
        reconnected = await services[-1].get_runtime("gf-main")
        tabs = await reconnected.list_tabs()
        persistent_tab = next(item for item in tabs if item["url"].endswith("/set-cookie"))
        assert persistent_tab["name"] == "persistent"
        assert (
            await reconnected.evaluate(
                persistent_tab["id"], "localStorage.getItem('persistent-key')"
            )
            == "persistent-value"
        )
        cookies = await reconnected.context.cookies(web_server)
        assert any(cookie["name"] == "e2e_session" for cookie in cookies)
        await services[-1].stop("gf-main")

        services.append(BrowserService(settings))
        restarted = await services[-1].get_runtime("gf-main")
        restored_tab = next(
            item for item in await restarted.list_tabs() if item["url"].endswith("/set-cookie")
        )
        assert (
            await restarted.evaluate(restored_tab["id"], "localStorage.getItem('persistent-key')")
            == "persistent-value"
        )
        assert any(
            cookie["name"] == "e2e_session"
            for cookie in await restarted.context.cookies(web_server)
        )
        with pytest.raises(BrowserUnavailable):
            await services[-1].backup("gf-main")
        await services[-1].stop("gf-main")
        backup = await services[-1].backup("gf-main")
        assert (await services[-1].verify_backup(Path(backup["path"])))["files"] > 0
        assert (await services[-1].restore("gf-main", Path(backup["path"])))["files"] > 0
    finally:
        for service in reversed(services):
            await stop_quietly(service)


@pytest.mark.asyncio
async def test_real_http_api_end_to_end(
    tmp_path: Path, chrome_executable: Path, web_server: str
) -> None:
    settings = browser_settings(tmp_path, chrome_executable)
    app = create_app(settings, ensure_defaults=False)
    service: BrowserService = app.state.service
    service.registry.create("gf-main", free_port())
    api_port = free_port()
    server = uvicorn.Server(
        uvicorn.Config(app, host="127.0.0.1", port=api_port, log_level="error", access_log=False)
    )
    server_task = asyncio.create_task(server.serve())
    for _ in range(100):
        if server.started:
            break
        await asyncio.sleep(0.05)
    assert server.started
    headers = {"Authorization": f"Bearer {settings.api_token}"}
    try:
        async with httpx.AsyncClient(base_url=f"http://127.0.0.1:{api_port}", timeout=40) as client:
            assert (await client.get("/v1/profiles")).status_code == 401
            launched = await client.post("/v1/profiles/gf-main/launch", headers=headers)
            assert launched.status_code == 200, launched.text
            created = await client.post(
                "/v1/profiles/gf-main/tabs",
                headers=headers,
                json={"url": f"{web_server}/set-cookie", "name": "api-e2e"},
            )
            assert created.status_code == 201, created.text
            tab = created.json()["id"]
            assert (
                await client.post(
                    "/v1/profiles/gf-main/network/start",
                    headers=headers,
                    json={"include_bodies": True, "max_body_bytes": 2048},
                )
            ).status_code == 200
            navigated = await client.post(
                f"/v1/profiles/gf-main/tabs/{tab}/goto",
                headers=headers,
                json={"url": f"{web_server}/"},
            )
            assert navigated.status_code == 200, navigated.text
            assert (
                await client.post(
                    f"/v1/profiles/gf-main/tabs/{tab}/click",
                    headers=headers,
                    json={"selector": "#increment"},
                )
            ).status_code == 200
            frame_click = await client.post(
                f"/v1/profiles/gf-main/tabs/{tab}/click",
                headers=headers,
                json={"selector": "#frame-button", "frame": "#fixture-frame"},
            )
            assert frame_click.status_code == 200, frame_click.text
            shadow_click = await client.post(
                f"/v1/profiles/gf-main/tabs/{tab}/click",
                headers=headers,
                json={"selector": "#shadow-button"},
            )
            assert shadow_click.status_code == 200, shadow_click.text
            frame_result = await client.post(
                f"/v1/profiles/gf-main/tabs/{tab}/evaluate",
                headers=headers,
                json={
                    "expression": "document.querySelector('#fixture-frame')"
                    ".contentDocument.querySelector('#frame-button').textContent"
                },
            )
            assert frame_result.json()["result"] == "frame-ok"
            assert (
                await client.post(
                    f"/v1/profiles/gf-main/tabs/{tab}/type",
                    headers=headers,
                    json={"selector": "#name", "text": "Agent"},
                )
            ).status_code == 200
            assert (
                await client.post(
                    f"/v1/profiles/gf-main/tabs/{tab}/select",
                    headers=headers,
                    json={"selector": "#choice", "values": ["b"]},
                )
            ).json()["selected"] == ["b"]
            assert (
                await client.post(
                    f"/v1/profiles/gf-main/tabs/{tab}/check",
                    headers=headers,
                    json={"selector": "#agree"},
                )
            ).status_code == 200
            assert (
                await client.post(
                    f"/v1/profiles/gf-main/tabs/{tab}/scroll", headers=headers, json={"y": 300}
                )
            ).json()["y"] == 300
            result = await client.post(
                f"/v1/profiles/gf-main/tabs/{tab}/evaluate",
                headers=headers,
                json={"expression": "document.querySelector('#name').value"},
            )
            assert result.json()["result"] == "Agent"

            screenshot = await client.post(
                f"/v1/profiles/gf-main/tabs/{tab}/screenshot",
                headers=headers,
                json={"format": "png"},
            )
            assert screenshot.status_code == 200
            assert screenshot.content.startswith(b"\x89PNG")
            assert float(screenshot.headers["x-capture-ms"]) > 0
            snapshot = await client.post(
                f"/v1/profiles/gf-main/tabs/{tab}/snapshot", headers=headers
            )
            assert snapshot.status_code == 200, snapshot.text
            assert any(node["tag"] == "input" for node in snapshot.json()["dom"])
            assert snapshot.json()["accessibility"]
            assert snapshot.json()["frames"]

            upload = settings.upload_roots[0] / "dummy.mp4"
            upload.write_bytes(b"dummy-video")
            assert (
                await client.post(
                    f"/v1/profiles/gf-main/tabs/{tab}/upload",
                    headers=headers,
                    json={"selector": "#file", "files": [str(upload)]},
                )
            ).status_code == 200
            uploaded_name = await client.post(
                f"/v1/profiles/gf-main/tabs/{tab}/evaluate",
                headers=headers,
                json={"expression": "document.querySelector('#file').files[0].name"},
            )
            assert uploaded_name.json()["result"] == "dummy.mp4"

            media = await client.get(f"/v1/profiles/gf-main/tabs/{tab}/media", headers=headers)
            assert any(item["url"].endswith("/media.mp4") for item in media.json())
            downloaded_media = await client.post(
                f"/v1/profiles/gf-main/tabs/{tab}/media/download",
                headers=headers,
                json={"url": f"{web_server}/media.mp4", "max_bytes": 10000},
            )
            assert downloaded_media.status_code == 200, downloaded_media.text
            assert Path(downloaded_media.json()["path"]).is_file()

            assert (
                await client.post("/v1/profiles/gf-main/trace/start", headers=headers, json={})
            ).status_code == 200
            assert (
                await client.post(f"/v1/profiles/gf-main/tabs/{tab}/reload", headers=headers)
            ).status_code == 200
            trace = await client.post("/v1/profiles/gf-main/trace/stop", headers=headers)
            assert trace.status_code == 200, trace.text
            assert Path(trace.json()["path"]).stat().st_size > 0

            assert (
                await client.post(
                    f"/v1/profiles/gf-main/tabs/{tab}/click",
                    headers=headers,
                    json={"selector": "#download"},
                )
            ).status_code == 200
            for _ in range(100):
                downloads = (
                    await client.get("/v1/profiles/gf-main/downloads", headers=headers)
                ).json()
                if any(
                    item.get("suggested_filename") == "fixture.txt" and item["status"] == "complete"
                    for item in downloads
                ):
                    break
                await asyncio.sleep(0.1)
            else:
                pytest.fail(f"Managed download did not finish: {downloads}")
            assert (
                await client.post("/v1/profiles/gf-main/network/stop", headers=headers)
            ).status_code == 200
            events = (
                await client.get("/v1/profiles/gf-main/network/events", headers=headers)
            ).json()
            assert events
            for event in events:
                for values in (event.get("request_headers", {}), event.get("response_headers", {})):
                    assert all(value != "persistent" for value in values.values())
            har = (await client.get("/v1/profiles/gf-main/network/har", headers=headers)).json()
            assert har["log"]["entries"]

            challenge = await client.post(
                "/v1/profiles/gf-main/tabs",
                headers=headers,
                json={"url": f"{web_server}/challenge"},
            )
            intervention = await client.get(
                f"/v1/profiles/gf-main/tabs/{challenge.json()['id']}/intervention", headers=headers
            )
            assert intervention.json()["required"] is True
            assert (
                await client.post("/v1/profiles/gf-main/backup", headers=headers, json={})
            ).status_code == 503
            assert (
                await client.post("/v1/profiles/gf-main/stop", headers=headers)
            ).status_code == 200
            backup = await client.post("/v1/profiles/gf-main/backup", headers=headers, json={})
            assert backup.status_code == 200, backup.text
            backup_name = Path(backup.json()["path"]).name
            assert (
                await client.post(
                    "/v1/profiles/gf-main/restore",
                    headers=headers,
                    json={"backup_name": backup_name, "confirm_profile": "wrong"},
                )
            ).status_code == 400
            restored = await client.post(
                "/v1/profiles/gf-main/restore",
                headers=headers,
                json={"backup_name": backup_name, "confirm_profile": "gf-main"},
            )
            assert restored.status_code == 200, restored.text
            assert (
                await client.post("/v1/profiles/gf-main/launch", headers=headers)
            ).status_code == 200
            assert (
                await client.post("/v1/profiles/gf-main/stop", headers=headers)
            ).status_code == 200
    finally:
        await stop_quietly(service)
        server.should_exit = True
        await asyncio.wait_for(server_task, timeout=10)


@pytest.mark.asyncio
async def test_pro_endpoints_humanized_reel_screencast_and_intervention_guard(
    tmp_path: Path, chrome_executable: Path, web_server: str
) -> None:
    """Real Chrome E2E for the PRO layer: humanized input, screencast, reel grab,
    intervention guard and metrics/egress tracking."""

    settings = browser_settings(tmp_path, chrome_executable)
    app = create_app(settings, ensure_defaults=False)
    service: BrowserService = app.state.service
    service.registry.create("gf-main", free_port())
    api_port = free_port()
    server = uvicorn.Server(
        uvicorn.Config(app, host="127.0.0.1", port=api_port, log_level="error", access_log=False)
    )
    server_task = asyncio.create_task(server.serve())
    for _ in range(100):
        if server.started:
            break
        await asyncio.sleep(0.05)
    assert server.started
    headers = {"Authorization": f"Bearer {settings.api_token}"}
    try:
        async with httpx.AsyncClient(base_url=f"http://127.0.0.1:{api_port}", timeout=60) as client:
            launched = await client.post("/v1/profiles/gf-main/launch", headers=headers)
            assert launched.status_code == 200, launched.text
            created = await client.post(
                "/v1/profiles/gf-main/tabs",
                headers=headers,
                json={"url": f"{web_server}/", "name": "pro"},
            )
            assert created.status_code == 201, created.text
            tab = created.json()["id"]

            # humanized click -> bezier pointer moves + real click
            human_click = await client.post(
                f"/v1/profiles/gf-main/tabs/{tab}/human/click",
                headers=headers,
                json={"selector": "#increment", "seed": 42},
                timeout=30,
            )
            assert human_click.status_code == 200, human_click.text
            assert human_click.json()["humanized"] is True
            assert (
                await client.post(
                    f"/v1/profiles/gf-main/tabs/{tab}/evaluate",
                    headers=headers,
                    json={"expression": "document.querySelector('#increment').textContent"},
                )
            ).json()["result"] == "clicked"

            # humanized typing with paced keys
            human_type = await client.post(
                f"/v1/profiles/gf-main/tabs/{tab}/human/type",
                headers=headers,
                json={"selector": "#name", "text": "Gf", "seed": 7},
                timeout=30,
            )
            assert human_type.status_code == 200, human_type.text
            assert (
                await client.post(
                    f"/v1/profiles/gf-main/tabs/{tab}/evaluate",
                    headers=headers,
                    json={"expression": "document.querySelector('#name').value"},
                )
            ).json()["result"] == "Gf"

            # reel-style scroll returns a structured step report
            scrolled = await client.post(
                f"/v1/profiles/gf-main/tabs/{tab}/human/scroll",
                headers=headers,
                json={"direction": 1, "kind": "reel"},
                timeout=30,
            )
            assert scrolled.status_code == 200, scrolled.text

            # screencast frames stream back (live-view substitute)
            cast = await client.post(
                f"/v1/profiles/gf-main/tabs/{tab}/screencast",
                headers=headers,
                json={"duration_ms": 900, "every_nth": 1, "quality": 50},
                timeout=30,
            )
            assert cast.status_code == 200, cast.text
            payload = cast.json()
            assert payload["frame_count"] >= 1
            assert payload["total_bytes"] > 0
            assert payload["frames"][0]["data_b64"]

            # metrics + egress were recorded by the middleware
            metrics = await client.get("/v1/metrics", headers=headers)
            assert metrics.status_code == 200
            assert metrics.json()["egress"]["total_bytes"] > 0
            latency_keys = metrics.json()["latency"]
            assert any("screencast" in key or "click" in key for key in latency_keys)

            # intervention guard: a challenge page blocks actions until cleared
            await client.post(
                f"/v1/profiles/gf-main/tabs/{tab}/goto",
                headers=headers,
                json={"url": f"{web_server}/challenge"},
            )
            blocked = await client.post(
                f"/v1/profiles/gf-main/tabs/{tab}/click",
                headers=headers,
                json={"selector": "#increment"},
            )
            assert blocked.status_code == 429, blocked.text
            assert "Manual intervention required" in blocked.json()["detail"]
            assert (
                await client.post(
                    f"/v1/profiles/gf-main/tabs/{tab}/clear-intervention", headers=headers
                )
            ).json()["cleared"] is False
            await client.post(
                f"/v1/profiles/gf-main/tabs/{tab}/goto",
                headers=headers,
                json={"url": f"{web_server}/"},
            )
            # still flagged until explicitly cleared after leaving the challenge
            assert (
                await client.post(
                    f"/v1/profiles/gf-main/tabs/{tab}/clear-intervention", headers=headers
                )
            ).json()["cleared"] is True
            assert (
                await client.post(
                    f"/v1/profiles/gf-main/tabs/{tab}/click",
                    headers=headers,
                    json={"selector": "#increment"},
                )
            ).status_code == 200
    finally:
        server.should_exit = True
        await server_task
        await stop_quietly(service)
