from __future__ import annotations

from pathlib import Path
from unittest.mock import AsyncMock

import httpx
import pytest

from agent_browser.chrome import ChromeProcessManager
from agent_browser.client import AgentBrowserClient
from agent_browser.registry import ProfileRegistry


def test_chrome_arguments_are_loopback_and_not_stealth(settings, monkeypatch) -> None:
    registry = ProfileRegistry(settings)
    profile = registry.create("gf-main")
    manager = ChromeProcessManager(settings, registry)
    monkeypatch.setattr(manager, "discover_executable", lambda: Path("/usr/bin/chrome"))
    arguments = manager.build_arguments(profile)
    assert "--remote-debugging-address=127.0.0.1" in arguments
    assert f"--user-data-dir={registry.profile_dir('gf-main')}" in arguments
    assert "--no-sandbox" not in arguments
    assert "--disable-blink-features=AutomationControlled" not in arguments
    assert "--enable-automation" not in arguments
    assert not any("0.0.0.0" in argument for argument in arguments)


@pytest.mark.asyncio
async def test_client_retries_connection_without_changing_browser() -> None:
    client = AgentBrowserClient(
        "http://127.0.0.1:1", "not-a-real-secret-token", retries=1, backoff_seconds=0
    )
    response = httpx.Response(
        200,
        json={"status": "ok"},
        request=httpx.Request("GET", "http://127.0.0.1:1/health"),
    )
    client._client.request = AsyncMock(side_effect=[httpx.ConnectError("down"), response])
    assert await client.health() == {"status": "ok"}
    assert client._client.request.await_count == 2
    await client.close()
