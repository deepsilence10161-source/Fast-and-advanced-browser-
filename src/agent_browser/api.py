from __future__ import annotations

import hashlib
import json
from contextlib import asynccontextmanager
from typing import Any

from fastapi import APIRouter, Depends, FastAPI, Query, Request, Response
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from playwright.async_api import Error as PlaywrightError

from . import __version__
from .config import Settings
from .errors import (
    AgentBrowserError,
    BrowserUnavailable,
    ConfigurationError,
    ProfileAlreadyExists,
    ProfileNotFound,
    TabNotFound,
)
from .models import (
    BackupRequest,
    CheckRequest,
    ClickRequest,
    EvaluateRequest,
    KeyRequest,
    MediaDownloadRequest,
    NavigateRequest,
    NetworkStartRequest,
    ProfileCreate,
    RestoreRequest,
    ScreenshotRequest,
    ScrollRequest,
    SelectRequest,
    TabCreate,
    TraceStartRequest,
    TypeRequest,
    UploadRequest,
)
from .security import authenticate
from .service import BrowserService


def create_app(settings: Settings, *, ensure_defaults: bool = True) -> FastAPI:
    service = BrowserService(settings, ensure_defaults=ensure_defaults)
    bearer = HTTPBearer(auto_error=False)

    @asynccontextmanager
    async def lifespan(_: FastAPI):
        yield
        await service.detach_all()

    app = FastAPI(
        title="Persistent Agent Browser",
        version=__version__,
        docs_url=None,
        redoc_url=None,
        openapi_url=None,
        lifespan=lifespan,
    )
    app.state.service = service

    async def authorized(
        credentials: HTTPAuthorizationCredentials | None = Depends(bearer),
    ) -> None:
        authenticate(settings, credentials)

    router = APIRouter(prefix="/v1", dependencies=[Depends(authorized)])

    @app.exception_handler(AgentBrowserError)
    async def browser_error(_: Request, exc: AgentBrowserError) -> Response:
        status = 400
        if isinstance(exc, (ProfileNotFound, TabNotFound)):
            status = 404
        elif isinstance(exc, ProfileAlreadyExists):
            status = 409
        elif isinstance(exc, (BrowserUnavailable, ConfigurationError)):
            status = 503
        return Response(
            content=json.dumps({"detail": str(exc)}),
            status_code=status,
            media_type="application/json",
        )

    @app.exception_handler(PlaywrightError)
    async def playwright_error(_: Request, exc: PlaywrightError) -> Response:
        return Response(
            content=json.dumps({"detail": f"Browser operation failed ({type(exc).__name__})."}),
            status_code=502,
            media_type="application/json",
        )

    @app.get("/health")
    async def health() -> dict:
        return {"status": "ok", "version": __version__, "authentication": "bearer"}

    @router.get("/profiles")
    async def profiles() -> list[dict[str, Any]]:
        return [
            {"name": item.name, "port": item.port, "created_at": item.created_at}
            for item in service.registry.list()
        ]

    @router.post("/profiles", status_code=201)
    async def create_profile(body: ProfileCreate) -> dict:
        profile = service.registry.create(body.name, body.port)
        return {"name": profile.name, "port": profile.port, "created_at": profile.created_at}

    @router.post("/profiles/{profile}/launch")
    async def launch(profile: str) -> dict:
        return await service.launch(profile)

    @router.get("/profiles/{profile}/health")
    async def profile_health(profile: str) -> dict:
        return await service.health(profile)

    @router.post("/profiles/{profile}/stop")
    async def stop(profile: str) -> dict:
        return await service.stop(profile)

    @router.post("/profiles/{profile}/backup")
    async def backup(profile: str, body: BackupRequest) -> dict:
        return await service.backup(profile, include_cache=body.include_cache)

    @router.post("/profiles/{profile}/restore")
    async def restore(profile: str, body: RestoreRequest) -> dict:
        if body.confirm_profile != profile:
            return Response(
                content=json.dumps({"detail": "confirm_profile must exactly match the profile."}),
                status_code=400,
                media_type="application/json",
            )
        return await service.restore(profile, service.backup_path(body.backup_name))

    @router.get("/profiles/{profile}/tabs")
    async def tabs(profile: str) -> list[dict]:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.list_tabs()

    @router.post("/profiles/{profile}/tabs", status_code=201)
    async def new_tab(profile: str, body: TabCreate) -> dict:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.new_tab(body.url, body.name)

    @router.delete("/profiles/{profile}/tabs/{tab}", status_code=204)
    async def close_tab(profile: str, tab: str) -> Response:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            await runtime.close_tab(tab)
        return Response(status_code=204)

    @router.post("/profiles/{profile}/tabs/{tab}/focus")
    async def focus_tab(profile: str, tab: str) -> dict:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.focus_tab(tab)

    @router.post("/profiles/{profile}/tabs/{tab}/goto")
    async def goto(profile: str, tab: str, body: NavigateRequest) -> dict:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.navigate(
                tab, body.url, wait_until=body.wait_until, timeout_ms=body.timeout_ms
            )

    @router.post("/profiles/{profile}/tabs/{tab}/back")
    async def back(profile: str, tab: str) -> dict:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.navigation_action(tab, "back")

    @router.post("/profiles/{profile}/tabs/{tab}/forward")
    async def forward(profile: str, tab: str) -> dict:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.navigation_action(tab, "forward")

    @router.post("/profiles/{profile}/tabs/{tab}/reload")
    async def reload_tab(profile: str, tab: str) -> dict:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.navigation_action(tab, "reload")

    @router.post("/profiles/{profile}/tabs/{tab}/stop")
    async def stop_tab(profile: str, tab: str) -> dict:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.navigation_action(tab, "stop")

    @router.post("/profiles/{profile}/tabs/{tab}/click")
    async def click(profile: str, tab: str, body: ClickRequest) -> dict:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            await runtime.click(
                tab,
                body.selector,
                button=body.button,
                click_count=body.click_count,
                timeout_ms=body.timeout_ms,
                frame=body.frame,
            )
        return {"ok": True}

    @router.post("/profiles/{profile}/tabs/{tab}/type")
    async def type_text(profile: str, tab: str, body: TypeRequest) -> dict:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            await runtime.type_text(
                tab,
                body.selector,
                body.text,
                clear=body.clear,
                delay_ms=body.delay_ms,
                frame=body.frame,
            )
        return {"ok": True}

    @router.post("/profiles/{profile}/tabs/{tab}/select")
    async def select(profile: str, tab: str, body: SelectRequest) -> dict:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            values = await runtime.select(tab, body.selector, body.values, body.frame)
        return {"selected": values}

    @router.post("/profiles/{profile}/tabs/{tab}/check")
    async def check(profile: str, tab: str, body: CheckRequest) -> dict:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            await runtime.set_checked(tab, body.selector, body.checked, body.frame)
        return {"ok": True}

    @router.post("/profiles/{profile}/tabs/{tab}/hover")
    async def hover(profile: str, tab: str, body: ClickRequest) -> dict:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            await runtime.hover(tab, body.selector, body.frame)
        return {"ok": True}

    @router.post("/profiles/{profile}/tabs/{tab}/scroll")
    async def scroll(profile: str, tab: str, body: ScrollRequest) -> dict:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.scroll(tab, body.selector, body.x, body.y, body.frame)

    @router.post("/profiles/{profile}/tabs/{tab}/keyboard")
    async def keyboard(profile: str, tab: str, body: KeyRequest) -> dict:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            await runtime.keyboard(tab, body.key)
        return {"ok": True}

    @router.post("/profiles/{profile}/tabs/{tab}/evaluate")
    async def evaluate(profile: str, tab: str, body: EvaluateRequest) -> dict:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return {"result": await runtime.evaluate(tab, body.expression)}

    @router.post("/profiles/{profile}/tabs/{tab}/upload")
    async def upload(profile: str, tab: str, body: UploadRequest) -> dict:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            await runtime.upload(tab, body.selector, body.files, body.frame)
        return {"ok": True, "files": len(body.files)}

    @router.post("/profiles/{profile}/tabs/{tab}/screenshot")
    async def screenshot(profile: str, tab: str, body: ScreenshotRequest) -> Response:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            content, path, duration = await runtime.screenshot(
                tab,
                full_page=body.full_page,
                selector=body.selector,
                format=body.format,
                quality=body.quality,
                frame=body.frame,
            )
        return Response(
            content=content,
            media_type=f"image/{body.format}",
            headers={
                "Content-Disposition": f'attachment; filename="{path.name}"',
                "X-Capture-Ms": f"{duration:.3f}",
                "X-Artifact-Sha256": hashlib.sha256(content).hexdigest(),
            },
        )

    @router.post("/profiles/{profile}/tabs/{tab}/snapshot")
    async def snapshot(
        profile: str, tab: str, max_nodes: int = Query(default=2000, ge=1, le=5000)
    ) -> dict:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.snapshot(tab, max_nodes=max_nodes)

    @router.get("/profiles/{profile}/tabs/{tab}/intervention")
    async def intervention(profile: str, tab: str) -> dict:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.intervention(tab)

    @router.get("/profiles/{profile}/tabs/{tab}/media")
    async def media(profile: str, tab: str) -> list[dict]:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.media(tab)

    @router.post("/profiles/{profile}/tabs/{tab}/media/download")
    async def download_media(profile: str, tab: str, body: MediaDownloadRequest) -> dict:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.download_media(tab, body.url, body.filename, body.max_bytes)

    @router.get("/profiles/{profile}/console")
    async def console(profile: str, limit: int = Query(default=200, ge=1, le=1000)) -> list[dict]:
        runtime = await service.get_runtime(profile)
        return runtime.console(limit)

    @router.get("/profiles/{profile}/errors")
    async def errors(profile: str, limit: int = Query(default=200, ge=1, le=500)) -> list[dict]:
        runtime = await service.get_runtime(profile)
        return runtime.errors(limit)

    @router.get("/profiles/{profile}/dialogs")
    async def dialogs(profile: str, limit: int = Query(default=100, ge=1, le=200)) -> list[dict]:
        runtime = await service.get_runtime(profile)
        return runtime.dialogs(limit)

    @router.get("/profiles/{profile}/downloads")
    async def downloads(profile: str) -> list[dict]:
        runtime = await service.get_runtime(profile)
        return runtime.downloads()

    @router.post("/profiles/{profile}/network/start")
    async def network_start(profile: str, body: NetworkStartRequest) -> dict:
        runtime = await service.get_runtime(profile)
        runtime.network.start(
            include_bodies=body.include_bodies, max_body_bytes=body.max_body_bytes
        )
        return {"recording": True, "include_bodies": body.include_bodies}

    @router.post("/profiles/{profile}/network/stop")
    async def network_stop(profile: str) -> dict:
        runtime = await service.get_runtime(profile)
        await runtime.network.stop()
        return {"recording": False, "events": len(runtime.network.events())}

    @router.get("/profiles/{profile}/network/events")
    async def network_events(
        profile: str, limit: int = Query(default=500, ge=1, le=5000)
    ) -> list[dict]:
        runtime = await service.get_runtime(profile)
        return runtime.network.events(limit=limit)

    @router.get("/profiles/{profile}/network/har")
    async def network_har(profile: str) -> dict:
        runtime = await service.get_runtime(profile)
        return runtime.network.har()

    @router.post("/profiles/{profile}/trace/start")
    async def trace_start(profile: str, body: TraceStartRequest) -> dict:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            await runtime.start_trace(
                screenshots=body.screenshots, snapshots=body.snapshots, sources=body.sources
            )
        return {"recording": True}

    @router.post("/profiles/{profile}/trace/stop")
    async def trace_stop(profile: str) -> dict:
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.stop_trace()

    app.include_router(router)
    return app
