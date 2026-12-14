from __future__ import annotations

import asyncio
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any

import httpx
from playwright.async_api import Browser, BrowserContext, async_playwright

from .errors import BrowserUnavailable


class AgentBrowserClient:
    def __init__(
        self,
        base_url: str,
        token: str,
        *,
        timeout: float = 30.0,
        retries: int = 3,
        backoff_seconds: float = 0.25,
    ):
        self.base_url = base_url.rstrip("/")
        self.retries = retries
        self.backoff_seconds = backoff_seconds
        self._client = httpx.AsyncClient(
            base_url=self.base_url,
            headers={"Authorization": f"Bearer {token}"},
            timeout=timeout,
        )

    async def __aenter__(self) -> AgentBrowserClient:
        return self

    async def __aexit__(self, *_: object) -> None:
        await self.close()

    async def close(self) -> None:
        await self._client.aclose()

    async def request(self, method: str, path: str, **kwargs: Any) -> Any:
        for attempt in range(self.retries + 1):
            try:
                response = await self._client.request(method, path, **kwargs)
                response.raise_for_status()
                if response.content:
                    content_type = response.headers.get("content-type", "")
                    return response.json() if "json" in content_type else response.content
                return None
            except (httpx.ConnectError, httpx.ConnectTimeout, httpx.ReadTimeout) as exc:
                if attempt >= self.retries:
                    raise BrowserUnavailable(
                        "The browser bridge is unreachable; the Chrome process was not changed."
                    ) from exc
                await asyncio.sleep(self.backoff_seconds * (2**attempt))
            except httpx.HTTPStatusError as exc:
                detail = exc.response.text[:1000]
                raise BrowserUnavailable(
                    f"Bridge HTTP {exc.response.status_code}: {detail}"
                ) from exc
        raise AssertionError("unreachable")

    async def health(self) -> dict:
        return await self.request("GET", "/health")

    async def profiles(self) -> list[dict]:
        return await self.request("GET", "/v1/profiles")

    async def launch(self, profile: str) -> dict:
        return await self.request("POST", f"/v1/profiles/{profile}/launch")

    async def tabs(self, profile: str) -> list[dict]:
        return await self.request("GET", f"/v1/profiles/{profile}/tabs")

    async def new_tab(
        self, profile: str, url: str = "about:blank", name: str | None = None
    ) -> dict:
        return await self.request(
            "POST", f"/v1/profiles/{profile}/tabs", json={"url": url, "name": name}
        )

    async def navigate(
        self, profile: str, tab: str, url: str, *, wait_until: str = "domcontentloaded"
    ) -> dict:
        return await self.request(
            "POST",
            f"/v1/profiles/{profile}/tabs/{tab}/goto",
            json={"url": url, "wait_until": wait_until},
        )

    async def click(self, profile: str, tab: str, selector: str, **kwargs: Any) -> dict:
        return await self.request(
            "POST", f"/v1/profiles/{profile}/tabs/{tab}/click",
            json={"selector": selector, **kwargs},
        )

    async def type_text(
        self, profile: str, tab: str, selector: str, text: str, **kwargs: Any
    ) -> dict:
        return await self.request(
            "POST", f"/v1/profiles/{profile}/tabs/{tab}/type",
            json={"selector": selector, "text": text, **kwargs},
        )

    async def evaluate(self, profile: str, tab: str, expression: str) -> Any:
        payload = await self.request(
            "POST", f"/v1/profiles/{profile}/tabs/{tab}/evaluate",
            json={"expression": expression},
        )
        return payload.get("result")

    async def snapshot(self, profile: str, tab: str, max_nodes: int = 2000) -> dict:
        return await self.request(
            "POST", f"/v1/profiles/{profile}/tabs/{tab}/snapshot",
            params={"max_nodes": max_nodes},
        )

    async def screenshot(
        self, profile: str, tab: str, destination: Path, **options: Any
    ) -> Path:
        content = await self.request(
            "POST", f"/v1/profiles/{profile}/tabs/{tab}/screenshot", json=options
        )
        Path(destination).write_bytes(content)
        return Path(destination)

    # ---------------- PRO endpoints ----------------
    async def human_click(self, profile: str, tab: str, selector: str, **kwargs: Any) -> dict:
        return await self.request(
            "POST", f"/v1/profiles/{profile}/tabs/{tab}/human/click",
            json={"selector": selector, **kwargs},
        )

    async def human_type(
        self, profile: str, tab: str, selector: str, text: str, **kwargs: Any
    ) -> dict:
        return await self.request(
            "POST", f"/v1/profiles/{profile}/tabs/{tab}/human/type",
            json={"selector": selector, "text": text, **kwargs},
        )

    async def human_scroll(
        self, profile: str, tab: str, *, direction: int = 1, kind: str = "reel"
    ) -> dict:
        return await self.request(
            "POST", f"/v1/profiles/{profile}/tabs/{tab}/human/scroll",
            json={"direction": direction, "kind": kind},
        )

    async def reel_open(self, profile: str, tab: str, url: str, wait_ms: int = 1500) -> dict:
        return await self.request(
            "POST", f"/v1/profiles/{profile}/tabs/{tab}/reel/open",
            json={"url": url, "wait_ms": wait_ms},
        )

    async def reel_grab(
        self, profile: str, tab: str, *, limit: int = 3, max_bytes: int = 52_428_800
    ) -> dict:
        return await self.request(
            "POST", f"/v1/profiles/{profile}/tabs/{tab}/reel/grab",
            json={"limit": limit, "max_bytes": max_bytes},
        )

    async def screencast(self, profile: str, tab: str, **options: Any) -> dict:
        return await self.request(
            "POST", f"/v1/profiles/{profile}/tabs/{tab}/screencast", json=options
        )

    async def media(self, profile: str, tab: str) -> list[dict]:
        return await self.request("GET", f"/v1/profiles/{profile}/tabs/{tab}/media")

    async def metrics(self) -> dict:
        return await self.request("GET", "/v1/metrics")

    async def intervention(self, profile: str, tab: str) -> dict:
        return await self.request("GET", f"/v1/profiles/{profile}/tabs/{tab}/intervention")

    async def clear_intervention(self, profile: str, tab: str) -> dict:
        return await self.request(
            "POST", f"/v1/profiles/{profile}/tabs/{tab}/clear-intervention"
        )

    async def issue_access(
        self, profile: str, *, label: str = "device", scope: str = "full", ttl_hours: float = 24
    ) -> dict:
        return await self.request(
            "POST", "/v1/access",
            json={
                "profile": profile,
                "label": label,
                "scope": scope,
                "ttl_hours": ttl_hours,
            },
        )


@asynccontextmanager
async def attach_cdp(
    endpoint: str, *, timeout: float = 30.0
) -> AsyncIterator[tuple[Browser, BrowserContext]]:
    playwright = await async_playwright().start()
    browser = None
    try:
        browser = await playwright.chromium.connect_over_cdp(
            endpoint, timeout=timeout * 1000, no_defaults=True
        )
        if not browser.contexts:
            raise BrowserUnavailable("No existing default Chrome context is available.")
        yield browser, browser.contexts[0]
    finally:
        if browser:
            await browser.close()
        await playwright.stop()
