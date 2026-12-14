from __future__ import annotations

import asyncio
import base64
import hashlib
import mimetypes
import time
import uuid
from collections import deque
from datetime import UTC, datetime
from pathlib import Path
from typing import Any
from urllib.parse import unquote, urlparse

from playwright.async_api import (
    Browser,
    BrowserContext,
    CDPSession,
    Dialog,
    Locator,
    Page,
    Playwright,
    async_playwright,
)
from playwright.async_api import Error as PlaywrightError

from .config import Settings
from .errors import BrowserUnavailable, InvalidRequest, TabNotFound
from .network import NetworkRecorder
from .registry import Profile, ProfileRegistry
from .security import safe_filename, validate_upload_path, validate_web_url


class BrowserRuntime:
    def __init__(self, settings: Settings, registry: ProfileRegistry, profile: Profile):
        self.settings = settings
        self.registry = registry
        self.profile = profile
        self.playwright: Playwright | None = None
        self.browser: Browser | None = None
        self.context: BrowserContext | None = None
        self.network = NetworkRecorder()
        self.lock = asyncio.Lock()
        self._pages: dict[str, Page] = {}
        self._attached_pages: set[Page] = set()
        self._names: dict[str, str] = {}
        self._console: deque[dict[str, Any]] = deque(maxlen=1000)
        self._errors: deque[dict[str, Any]] = deque(maxlen=500)
        self._dialogs: deque[dict[str, Any]] = deque(maxlen=200)
        self._downloads: deque[dict[str, Any]] = deque(maxlen=500)
        self._download_tasks: set[asyncio.Task] = set()
        self._download_session: CDPSession | None = None
        self._download_records: dict[str, dict[str, Any]] = {}
        self._trace_active = False

    async def connect(self) -> BrowserRuntime:
        try:
            self.playwright = await async_playwright().start()
            self.browser = await self.playwright.chromium.connect_over_cdp(
                self.profile.endpoint,
                timeout=self.settings.command_timeout_seconds * 1000,
                no_defaults=True,
            )
            if not self.browser.contexts:
                raise BrowserUnavailable("The existing default Chrome context is unavailable.")
            self.context = self.browser.contexts[0]
            for page in self.context.pages:
                self._attach_page(page)
            self.context.on("page", self._attach_page)
            self._download_session = await self.browser.new_browser_cdp_session()
            self._download_session.on("Browser.downloadWillBegin", self._download_began)
            self._download_session.on("Browser.downloadProgress", self._download_progress)
            await self._download_session.send(
                "Browser.setDownloadBehavior",
                {
                    "behavior": "allowAndName",
                    "downloadPath": str(self.settings.downloads_dir / self.profile.name),
                    "eventsEnabled": True,
                },
            )
            await self._restore_session()
            await self._refresh_pages()
            if not self.context.pages:
                await self.new_tab()
            return self
        except Exception:
            await self._cleanup_connection()
            raise

    def _attach_page(self, page: Page) -> None:
        if page in self._attached_pages:
            return
        self._attached_pages.add(page)
        self.network.attach(page)
        page.on(
            "console",
            lambda message: self._console.append(
                {
                    "at": datetime.now(UTC).isoformat(),
                    "type": message.type,
                    "text": message.text,
                    "url": page.url,
                }
            ),
        )
        page.on(
            "pageerror",
            lambda error: self._errors.append(
                {
                    "at": datetime.now(UTC).isoformat(),
                    "url": page.url,
                    "error": str(error),
                }
            ),
        )
        page.on("dialog", lambda dialog: self._handle_dialog(page, dialog))
        page.on("close", lambda: self._attached_pages.discard(page))

    def _handle_dialog(self, page: Page, dialog: Dialog) -> None:
        action = "accept" if dialog.type == "alert" else "dismiss"
        self._dialogs.append(
            {
                "at": datetime.now(UTC).isoformat(),
                "url": page.url,
                "type": dialog.type,
                "message": dialog.message,
                "action": action,
            }
        )

        async def resolve() -> None:
            if action == "accept":
                await dialog.accept()
            else:
                await dialog.dismiss()

        asyncio.create_task(resolve())

    def _download_began(self, event: dict[str, Any]) -> None:
        identifier = event["guid"]
        record = {
            "id": identifier,
            "started_at": datetime.now(UTC).isoformat(),
            "suggested_filename": event.get("suggestedFilename", "download"),
            "url": event.get("url", ""),
            "status": "downloading",
        }
        self._download_records[identifier] = record
        if self._downloads.maxlen and len(self._downloads) == self._downloads.maxlen:
            self._download_records.pop(self._downloads[0]["id"], None)
        self._downloads.append(record)

    def _download_progress(self, event: dict[str, Any]) -> None:
        record = self._download_records.get(event.get("guid", ""))
        if record is None:
            return
        record["received_bytes"] = event.get("receivedBytes", 0)
        record["total_bytes"] = event.get("totalBytes", 0)
        state = event.get("state")
        if state == "completed" and record["status"] == "downloading":
            record["status"] = "finalizing"
            task = asyncio.create_task(self._finish_cdp_download(record))
            self._download_tasks.add(task)
            task.add_done_callback(self._download_tasks.discard)
        elif state == "canceled":
            record.update({"status": "failed", "error": "canceled"})

    async def _finish_cdp_download(self, record: dict[str, Any]) -> None:
        try:
            directory = self.settings.downloads_dir / self.profile.name
            temporary = directory / record["id"]
            filename = _unique_name(
                directory, safe_filename(record["suggested_filename"], fallback="download")
            )
            path = directory / filename
            await asyncio.to_thread(temporary.replace, path)
            record.update(
                {
                    "status": "complete",
                    "path": str(path),
                    "bytes": path.stat().st_size,
                    "sha256": await asyncio.to_thread(_file_digest, path),
                    "completed_at": datetime.now(UTC).isoformat(),
                }
            )
            self._download_records.pop(record["id"], None)
        except Exception as exc:
            record.update({"status": "failed", "error": type(exc).__name__})

    async def _target_id(self, page: Page) -> str:
        if not self.context:
            raise BrowserUnavailable("The browser context is not connected.")
        session = await self.context.new_cdp_session(page)
        try:
            info = await session.send("Target.getTargetInfo")
            return info["targetInfo"]["targetId"]
        finally:
            await session.detach()

    async def _refresh_pages(self) -> None:
        if not self.context:
            return
        current: dict[str, Page] = {}
        for page in self.context.pages:
            if page.is_closed():
                continue
            self._attach_page(page)
            try:
                identifier = await self._target_id(page)
            except Exception:
                continue
            current[identifier] = page
            if identifier not in self._names:
                try:
                    name = await page.evaluate("window.name || ''")
                    if name:
                        self._names[identifier] = str(name)[:80]
                except Exception:
                    pass
        self._pages = current
        self._names = {key: value for key, value in self._names.items() if key in current}

    async def _restore_session(self) -> None:
        if not self.context:
            return
        saved = self.registry.get(self.profile.name).session
        if not saved:
            return
        existing_urls = {page.url for page in self.context.pages if not page.is_closed()}
        for item in saved:
            url = item.get("url")
            if not isinstance(url, str) or url in existing_urls:
                continue
            try:
                validate_web_url(url)
                page = await self.context.new_page()
                self._attach_page(page)
                if url != "about:blank":
                    await page.goto(url, wait_until="domcontentloaded", timeout=30_000)
                if item.get("name"):
                    await page.evaluate("name => { window.name = name; }", item["name"][:80])
                existing_urls.add(url)
            except Exception as exc:
                self._errors.append(
                    {
                        "at": datetime.now(UTC).isoformat(),
                        "url": url,
                        "error": f"Session restore: {type(exc).__name__}",
                    }
                )

    async def _save_session(self) -> None:
        await self._refresh_pages()
        session = []
        for identifier, page in self._pages.items():
            if page.url.startswith(("http://", "https://")) or page.url == "about:blank":
                session.append({"url": page.url, "name": self._names.get(identifier)})
        self.registry.save_session(self.profile.name, session)

    async def list_tabs(self) -> list[dict[str, Any]]:
        await self._refresh_pages()
        tabs = []
        for identifier, page in self._pages.items():
            try:
                title = await page.title()
            except Exception:
                title = ""
            tabs.append(
                {
                    "id": identifier,
                    "url": page.url,
                    "title": title,
                    "name": self._names.get(identifier),
                    "closed": page.is_closed(),
                }
            )
        return tabs

    async def _page(self, identifier: str) -> Page:
        page = self._pages.get(identifier)
        if page is None or page.is_closed():
            await self._refresh_pages()
            page = self._pages.get(identifier)
        if page is None:
            raise TabNotFound(
                f"Tab '{identifier}' does not exist in profile '{self.profile.name}'."
            )
        return page

    async def new_tab(self, url: str = "about:blank", name: str | None = None) -> dict[str, Any]:
        validate_web_url(url)
        if not self.context:
            raise BrowserUnavailable("The browser context is not connected.")
        page = await self.context.new_page()
        self._attach_page(page)
        if url != "about:blank":
            await page.goto(url, wait_until="domcontentloaded", timeout=30_000)
        if name:
            await page.evaluate("name => { window.name = name; }", name)
        await self._refresh_pages()
        identifier = await self._target_id(page)
        if name:
            self._names[identifier] = name
        await self._save_session()
        return next(tab for tab in await self.list_tabs() if tab["id"] == identifier)

    async def close_tab(self, identifier: str) -> None:
        page = await self._page(identifier)
        if len(self._pages) == 1 and self.context:
            replacement = await self.context.new_page()
            self._attach_page(replacement)
        await page.close()
        self._pages.pop(identifier, None)
        self._names.pop(identifier, None)
        await self._save_session()

    async def focus_tab(self, identifier: str) -> dict[str, Any]:
        page = await self._page(identifier)
        await page.bring_to_front()
        return next(tab for tab in await self.list_tabs() if tab["id"] == identifier)

    async def navigate(
        self,
        identifier: str,
        url: str,
        *,
        wait_until: str = "domcontentloaded",
        timeout_ms: int = 30_000,
    ) -> dict[str, Any]:
        validate_web_url(url)
        page = await self._page(identifier)
        response = await page.goto(url, wait_until=wait_until, timeout=timeout_ms)
        await self._save_session()
        return {
            "url": page.url,
            "status": response.status if response else None,
            "title": await page.title(),
        }

    async def navigation_action(self, identifier: str, action: str) -> dict[str, Any]:
        page = await self._page(identifier)
        if action == "back":
            response = await page.go_back(wait_until="domcontentloaded")
        elif action == "forward":
            response = await page.go_forward(wait_until="domcontentloaded")
        elif action == "reload":
            response = await page.reload(wait_until="domcontentloaded")
        elif action == "stop":
            await page.evaluate("window.stop()")
            response = None
        else:
            raise InvalidRequest("Unknown navigation action.")
        return {"url": page.url, "status": response.status if response else None}

    @staticmethod
    def _locator(page: Page, selector: str, frame: str | None) -> Locator:
        if frame:
            return page.frame_locator(frame).locator(selector)
        return page.locator(selector)

    async def click(
        self,
        identifier: str,
        selector: str,
        *,
        button: str,
        click_count: int,
        timeout_ms: int,
        frame: str | None = None,
    ) -> None:
        page = await self._page(identifier)
        await self._locator(page, selector, frame).click(
            button=button, click_count=click_count, timeout=timeout_ms
        )

    async def type_text(
        self,
        identifier: str,
        selector: str,
        text: str,
        *,
        clear: bool,
        delay_ms: float,
        frame: str | None = None,
    ) -> None:
        page = await self._page(identifier)
        locator = self._locator(page, selector, frame)
        if clear:
            await locator.fill("")
        await locator.press_sequentially(text, delay=delay_ms)

    async def select(
        self, identifier: str, selector: str, values: list[str], frame: str | None = None
    ) -> list[str]:
        page = await self._page(identifier)
        return await self._locator(page, selector, frame).select_option(value=values)

    async def set_checked(
        self, identifier: str, selector: str, checked: bool, frame: str | None = None
    ) -> None:
        page = await self._page(identifier)
        await self._locator(page, selector, frame).set_checked(checked)

    async def hover(self, identifier: str, selector: str, frame: str | None = None) -> None:
        page = await self._page(identifier)
        await self._locator(page, selector, frame).hover()

    async def scroll(
        self,
        identifier: str,
        selector: str | None,
        x: float,
        y: float,
        frame: str | None = None,
    ) -> dict:
        page = await self._page(identifier)
        if selector:
            await self._locator(page, selector, frame).evaluate(
                "(element, delta) => element.scrollBy(delta.x, delta.y)", {"x": x, "y": y}
            )
        else:
            await page.evaluate("delta => window.scrollBy(delta.x, delta.y)", {"x": x, "y": y})
        return await page.evaluate("({x: window.scrollX, y: window.scrollY})")

    async def keyboard(self, identifier: str, key: str) -> None:
        page = await self._page(identifier)
        await page.keyboard.press(key)

    async def evaluate(self, identifier: str, expression: str) -> Any:
        page = await self._page(identifier)
        return await page.evaluate(expression)

    async def screenshot(
        self,
        identifier: str,
        *,
        full_page: bool,
        selector: str | None,
        format: str,
        quality: int,
        frame: str | None = None,
    ) -> tuple[bytes, Path, float]:
        page = await self._page(identifier)
        directory = self.settings.artifacts_dir / self.profile.name
        directory.mkdir(parents=True, exist_ok=True, mode=0o700)
        path = (
            directory
            / f"{datetime.now(UTC).strftime('%Y%m%dT%H%M%S')}-{uuid.uuid4().hex[:8]}.{format}"
        )
        options: dict[str, Any] = {"path": path, "type": format}
        if format == "jpeg":
            options["quality"] = quality
        started = time.perf_counter()
        if selector:
            content = await self._locator(page, selector, frame).screenshot(**options)
        else:
            content = await page.screenshot(full_page=full_page, **options)
        duration_ms = (time.perf_counter() - started) * 1000
        return content, path, duration_ms

    async def snapshot(self, identifier: str, *, max_nodes: int = 2000) -> dict[str, Any]:
        page = await self._page(identifier)
        dom = await page.evaluate(_DOM_SCRIPT, {"maxNodes": max_nodes})
        if not self.context:
            raise BrowserUnavailable("The browser context is not connected.")
        session = await self.context.new_cdp_session(page)
        try:
            ax = await session.send("Accessibility.getFullAXTree")
        finally:
            await session.detach()
        accessibility = []
        for node in ax.get("nodes", [])[:max_nodes]:
            accessibility.append(
                {
                    "id": node.get("nodeId"),
                    "ignored": node.get("ignored", False),
                    "role": _ax_value(node.get("role")),
                    "name": _ax_value(node.get("name")),
                    "value": _ax_value(node.get("value")),
                }
            )
        frames = []
        for frame in page.frames[1:11]:
            try:
                frame_dom = await frame.evaluate(_DOM_SCRIPT, {"maxNodes": max(1, max_nodes // 10)})
                frames.append({"url": frame.url, "name": frame.name, "dom": frame_dom})
            except PlaywrightError:
                continue
        return {
            "url": page.url,
            "title": await page.title(),
            "dom": dom,
            "frames": frames,
            "accessibility": accessibility,
            "intervention": await self.intervention(identifier),
        }

    async def intervention(self, identifier: str) -> dict[str, Any]:
        page = await self._page(identifier)
        texts = []
        for frame in page.frames[:20]:
            try:
                texts.append(
                    await frame.evaluate(
                        "document.body ? document.body.innerText.slice(0, 20000) : ''"
                    )
                )
            except PlaywrightError:
                continue
        haystack = f"{page.url}\n{await page.title()}\n{' '.join(texts)}".lower()
        markers = [
            marker
            for marker in (
                "captcha",
                "verify you are human",
                "unusual activity",
                "security checkpoint",
                "two-factor authentication",
                "enter the code",
            )
            if marker in haystack
        ]
        return {
            "required": bool(markers),
            "markers": markers,
            "instruction": "Stop automation and ask the user to complete the challenge manually."
            if markers
            else None,
        }

    def console(self, limit: int = 200) -> list[dict[str, Any]]:
        return list(self._console)[-limit:]

    def errors(self, limit: int = 200) -> list[dict[str, Any]]:
        return list(self._errors)[-limit:]

    def dialogs(self, limit: int = 100) -> list[dict[str, Any]]:
        return list(self._dialogs)[-limit:]

    def downloads(self) -> list[dict[str, Any]]:
        return list(self._downloads)

    async def media(self, identifier: str) -> list[dict[str, Any]]:
        page = await self._page(identifier)
        dom_media = []
        for frame in page.frames[:20]:
            try:
                dom_media.extend(
                    await frame.evaluate(
                        """() => Array.from(
                            document.querySelectorAll('video, audio, source')
                        ).map(element => ({
                            url: element.currentSrc || element.src,
                            content_type: element.type || null,
                            source: 'dom'
                        })).filter(item => item.url)"""
                    )
                )
            except PlaywrightError:
                continue
        combined: dict[str, dict[str, Any]] = {}
        for item in [*self.network.media(), *dom_media]:
            combined[item["url"]] = item
        return list(combined.values())

    async def download_media(
        self, identifier: str, url: str, filename: str | None, max_bytes: int
    ) -> dict[str, Any]:
        page = await self._page(identifier)
        parsed = urlparse(url)
        if parsed.scheme not in {"http", "https", "blob"}:
            raise InvalidRequest("Media downloads require an http, https or blob URL.")
        if parsed.scheme == "blob":
            encoded = await page.evaluate(
                """async ({url, maxBytes}) => {
                    const response = await fetch(url);
                    const buffer = await response.arrayBuffer();
                    if (buffer.byteLength > maxBytes) throw new Error('Media exceeds max_bytes');
                    let binary = '';
                    const bytes = new Uint8Array(buffer);
                    for (let index = 0; index < bytes.length; index += 32768) {
                        binary += String.fromCharCode(...bytes.subarray(index, index + 32768));
                    }
                    return btoa(binary);
                }""",
                {"url": url, "maxBytes": max_bytes},
            )
            content = base64.b64decode(encoded)
            content_type = "application/octet-stream"
        else:
            response = await page.context.request.get(
                url,
                headers={"Referer": page.url},
                timeout=self.settings.command_timeout_seconds * 1000,
                max_redirects=10,
            )
            if not response.ok:
                raise InvalidRequest(f"Media download returned HTTP {response.status}.")
            length = int(response.headers.get("content-length", "0"))
            if length > max_bytes:
                raise InvalidRequest("Media exceeds max_bytes.")
            content = await response.body()
            content_type = response.headers.get("content-type", "application/octet-stream").split(
                ";", 1
            )[0]
        if len(content) > max_bytes:
            raise InvalidRequest("Media exceeds max_bytes.")
        directory = self.settings.downloads_dir / self.profile.name
        directory.mkdir(parents=True, exist_ok=True, mode=0o700)
        if not filename:
            filename = unquote(Path(parsed.path).name) or "media"
            if not Path(filename).suffix:
                filename += mimetypes.guess_extension(content_type) or ".bin"
        filename = _unique_name(directory, safe_filename(filename, fallback="media"))
        path = directory / filename
        path.write_bytes(content)
        record = {
            "id": uuid.uuid4().hex,
            "status": "complete",
            "path": str(path),
            "url": url,
            "bytes": len(content),
            "sha256": hashlib.sha256(content).hexdigest(),
            "content_type": content_type,
            "completed_at": datetime.now(UTC).isoformat(),
        }
        self._downloads.append(record)
        return record

    async def upload(
        self, identifier: str, selector: str, files: list[str], frame: str | None = None
    ) -> None:
        paths = [validate_upload_path(self.settings, value) for value in files]
        page = await self._page(identifier)
        await self._locator(page, selector, frame).set_input_files([str(path) for path in paths])

    async def start_trace(self, *, screenshots: bool, snapshots: bool, sources: bool) -> None:
        if not self.context:
            raise BrowserUnavailable("The browser context is not connected.")
        if self._trace_active:
            raise InvalidRequest("Tracing is already active.")
        await self.context.tracing.start(
            screenshots=screenshots, snapshots=snapshots, sources=sources
        )
        self._trace_active = True

    async def stop_trace(self) -> dict[str, Any]:
        if not self.context or not self._trace_active:
            raise InvalidRequest("Tracing is not active.")
        directory = self.settings.artifacts_dir / self.profile.name
        directory.mkdir(parents=True, exist_ok=True, mode=0o700)
        path = (
            directory
            / f"trace-{datetime.now(UTC).strftime('%Y%m%dT%H%M%S')}-{uuid.uuid4().hex[:8]}.zip"
        )
        await self.context.tracing.stop(path=path)
        self._trace_active = False
        return {"path": str(path), "bytes": path.stat().st_size}

    async def stop_browser(self) -> None:
        if not self.browser:
            return
        await self._save_session()
        session = await self.browser.new_browser_cdp_session()
        await session.send("Browser.close")

    async def detach(self) -> None:
        try:
            if self.browser and self.browser.is_connected():
                await self._save_session()
            await self.network.stop()
            if self._download_tasks:
                await asyncio.gather(*list(self._download_tasks), return_exceptions=True)
        finally:
            await self._cleanup_connection()

    async def _cleanup_connection(self) -> None:
        if self._download_session:
            try:
                await self._download_session.detach()
            except Exception:
                pass
            self._download_session = None
        if self.browser:
            try:
                await self.browser.close()
            except Exception:
                pass
        if self.playwright:
            try:
                await self.playwright.stop()
            except Exception:
                pass
        self.browser = None
        self.context = None
        self.playwright = None
        self._pages.clear()


def _ax_value(value: Any) -> Any:
    if isinstance(value, dict):
        return value.get("value")
    return None


def _file_digest(path: Path) -> str:
    hasher = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            hasher.update(chunk)
    return hasher.hexdigest()


def _unique_name(directory: Path, filename: str) -> str:
    candidate = filename
    stem = Path(filename).stem
    suffix = Path(filename).suffix
    counter = 1
    while (directory / candidate).exists():
        candidate = f"{stem}-{counter}{suffix}"
        counter += 1
    return candidate


_DOM_SCRIPT = """({maxNodes}) => {
    const result = [];
    const visit = root => {
        for (const element of root.querySelectorAll('*')) {
            if (result.length >= maxNodes) return;
            const rect = element.getBoundingClientRect();
            const style = getComputedStyle(element);
            result.push({
                tag: element.tagName.toLowerCase(),
                id: element.id || null,
                role: element.getAttribute('role'),
                name: element.getAttribute('aria-label') || element.getAttribute('name'),
                type: element.getAttribute('type'),
                text: (element.innerText || '').trim().slice(0, 300) || null,
                href: element.getAttribute('href'),
                visible: rect.width > 0 && rect.height > 0 && style.visibility !== 'hidden',
                box: {x: rect.x, y: rect.y, width: rect.width, height: rect.height}
            });
            if (element.shadowRoot) visit(element.shadowRoot);
        }
    };
    visit(document);
    return result;
}"""
