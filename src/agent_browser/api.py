from __future__ import annotations

import hashlib
import json
import time
from contextlib import asynccontextmanager
from typing import Any

from fastapi import APIRouter, Depends, FastAPI, Query, Request, Response
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from playwright.async_api import Error as PlaywrightError

from . import __version__
from .access import AccessRegistry
from .config import Settings
from .errors import (
    AgentBrowserError,
    BrowserUnavailable,
    ConfigurationError,
    InterventionBlocked,
    ProfileAlreadyExists,
    ProfileNotFound,
    RateLimitExceeded,
    TabNotFound,
)
from .metrics import EGRESS, LATENCY, RATE
from .models import (
    AccessCreate,
    AccessRevoke,
    BackupRequest,
    CheckRequest,
    ClickRequest,
    EvaluateRequest,
    HumanClickRequest,
    HumanScrollRequest,
    HumanTypeRequest,
    KeyRequest,
    MediaDownloadRequest,
    NavigateRequest,
    NetworkStartRequest,
    ProfileCreate,
    ReelGrabRequest,
    ReelOpenRequest,
    RestoreRequest,
    ScreencastRequest,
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


class InvalidProfileScope(AgentBrowserError):
    pass


class ReadOnlyScope(AgentBrowserError):
    pass


def create_app(settings: Settings, *, ensure_defaults: bool = True) -> FastAPI:
    service = BrowserService(settings, ensure_defaults=ensure_defaults)
    access = AccessRegistry(settings, service.registry)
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
    app.state.access = access

    class AuthContext:
        def __init__(self, scope: str = "full", profile: str | None = None):
            self.scope = scope
            self.profile = profile

    async def authorized(
        credentials: HTTPAuthorizationCredentials | None = Depends(bearer),
    ) -> AuthContext:
        # Master token first; then a scoped per-profile relay token.
        if credentials is not None and credentials.scheme.lower() == "bearer":
            token = credentials.credentials
            try:
                authenticate(settings, credentials)
                return AuthContext(scope="full", profile=None)
            except Exception:
                entry = access.resolve(token)
                if entry is not None:
                    return AuthContext(scope=entry.scope, profile=entry.profile)
                raise
        # No credentials: fall through to authenticate() to raise 401 consistently.
        authenticate(settings, credentials)
        return AuthContext()  # pragma: no cover - unreachable

    def enforce(ctx: AuthContext, profile: str | None, *, mutating: bool = False) -> None:
        if ctx.profile is not None and profile is not None and ctx.profile != profile:
            raise InvalidProfileScope(
                f"This relay token is scoped to profile '{ctx.profile}'."
            )
        if ctx.scope == "read" and mutating:
            raise ReadOnlyScope("This relay token is read-only.")
        if mutating:
            RATE.check()

    router = APIRouter(prefix="/v1", dependencies=[Depends(authorized)])

    @app.exception_handler(AgentBrowserError)
    async def browser_error(_: Request, exc: AgentBrowserError) -> Response:
        status = 400
        headers: dict[str, str] = {}
        if isinstance(exc, (ProfileNotFound, TabNotFound)):
            status = 404
        elif isinstance(exc, ProfileAlreadyExists):
            status = 409
        elif isinstance(exc, (BrowserUnavailable, ConfigurationError)):
            status = 503
        elif isinstance(exc, (RateLimitExceeded, InterventionBlocked)):
            status = 429
            headers["Retry-After"] = "5"
        elif isinstance(exc, (InvalidProfileScope, ReadOnlyScope)):
            status = 403
        return Response(
            content=json.dumps({"detail": str(exc)}),
            status_code=status,
            media_type="application/json",
            headers=headers,
        )

    @app.exception_handler(PlaywrightError)
    async def playwright_error(_: Request, exc: PlaywrightError) -> Response:
        return Response(
            content=json.dumps({"detail": f"Browser operation failed ({type(exc).__name__})."}),
            status_code=502,
            media_type="application/json",
        )

    @app.middleware("http")
    async def observe(request: Request, call_next):
        started = time.perf_counter()
        response = await call_next(request)
        elapsed_ms = (time.perf_counter() - started) * 1000
        path = request.url.path
        LATENCY.record(f"{request.method} {path}", elapsed_ms)
        try:
            size = int(response.headers.get("content-length") or 0)
        except ValueError:
            size = 0
        if size:
            EGRESS.record(path, size)
        return response

    @app.get("/health")
    async def health() -> dict:
        return {"status": "ok", "version": __version__, "authentication": "bearer"}

    # ---------------- profiles ----------------
    @router.get("/profiles")
    async def profiles(ctx: AuthContext = Depends(authorized)) -> list[dict[str, Any]]:
        items = service.registry.list()
        if ctx.profile is not None:
            items = [item for item in items if item.name == ctx.profile]
        return [
            {"name": item.name, "port": item.port, "created_at": item.created_at}
            for item in items
        ]

    @router.post("/profiles", status_code=201)
    async def create_profile(
        body: ProfileCreate, ctx: AuthContext = Depends(authorized)
    ) -> dict:
        enforce(ctx, body.name, mutating=True)
        profile = service.registry.create(body.name, body.port)
        return {"name": profile.name, "port": profile.port, "created_at": profile.created_at}

    @router.post("/profiles/{profile}/launch")
    async def launch(profile: str, ctx: AuthContext = Depends(authorized)) -> dict:
        enforce(ctx, profile, mutating=True)
        return await service.launch(profile)

    @router.get("/profiles/{profile}/health")
    async def profile_health(profile: str, ctx: AuthContext = Depends(authorized)) -> dict:
        enforce(ctx, profile)
        return await service.health(profile)

    @router.post("/profiles/{profile}/stop")
    async def stop(profile: str, ctx: AuthContext = Depends(authorized)) -> dict:
        enforce(ctx, profile, mutating=True)
        return await service.stop(profile)

    @router.post("/profiles/{profile}/backup")
    async def backup(
        profile: str, body: BackupRequest, ctx: AuthContext = Depends(authorized)
    ) -> dict:
        enforce(ctx, profile, mutating=True)
        return await service.backup(profile, include_cache=body.include_cache)

    @router.post("/profiles/{profile}/restore")
    async def restore(
        profile: str, body: RestoreRequest, ctx: AuthContext = Depends(authorized)
    ) -> dict:
        enforce(ctx, profile, mutating=True)
        if body.confirm_profile != profile:
            return Response(
                content=json.dumps({"detail": "confirm_profile must exactly match the profile."}),
                status_code=400,
                media_type="application/json",
            )
        return await service.restore(profile, service.backup_path(body.backup_name))

    # ---------------- tabs ----------------
    @router.get("/profiles/{profile}/tabs")
    async def tabs(profile: str, ctx: AuthContext = Depends(authorized)) -> list[dict]:
        enforce(ctx, profile)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.list_tabs()

    @router.post("/profiles/{profile}/tabs", status_code=201)
    async def new_tab(
        profile: str, body: TabCreate, ctx: AuthContext = Depends(authorized)
    ) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.new_tab(body.url, body.name)

    @router.delete("/profiles/{profile}/tabs/{tab}", status_code=204)
    async def close_tab(profile: str, tab: str, ctx: AuthContext = Depends(authorized)) -> Response:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            await runtime.close_tab(tab)
        return Response(status_code=204)

    @router.post("/profiles/{profile}/tabs/{tab}/focus")
    async def focus_tab(profile: str, tab: str, ctx: AuthContext = Depends(authorized)) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.focus_tab(tab)

    @router.post("/profiles/{profile}/tabs/{tab}/goto")
    async def goto(
        profile: str, tab: str, body: NavigateRequest, ctx: AuthContext = Depends(authorized)
    ) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.navigate(
                tab, body.url, wait_until=body.wait_until, timeout_ms=body.timeout_ms
            )

    @router.post("/profiles/{profile}/tabs/{tab}/back")
    async def back(profile: str, tab: str, ctx: AuthContext = Depends(authorized)) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.navigation_action(tab, "back")

    @router.post("/profiles/{profile}/tabs/{tab}/forward")
    async def forward(profile: str, tab: str, ctx: AuthContext = Depends(authorized)) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.navigation_action(tab, "forward")

    @router.post("/profiles/{profile}/tabs/{tab}/reload")
    async def reload_tab(profile: str, tab: str, ctx: AuthContext = Depends(authorized)) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.navigation_action(tab, "reload")

    @router.post("/profiles/{profile}/tabs/{tab}/stop")
    async def stop_tab(profile: str, tab: str, ctx: AuthContext = Depends(authorized)) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.navigation_action(tab, "stop")

    @router.post("/profiles/{profile}/tabs/{tab}/click")
    async def click(
        profile: str, tab: str, body: ClickRequest, ctx: AuthContext = Depends(authorized)
    ) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        await runtime._guard_intervention(tab)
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
    async def type_text(
        profile: str, tab: str, body: TypeRequest, ctx: AuthContext = Depends(authorized)
    ) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        await runtime._guard_intervention(tab)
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
    async def select(
        profile: str, tab: str, body: SelectRequest, ctx: AuthContext = Depends(authorized)
    ) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            values = await runtime.select(tab, body.selector, body.values, body.frame)
        return {"selected": values}

    @router.post("/profiles/{profile}/tabs/{tab}/check")
    async def check(
        profile: str, tab: str, body: CheckRequest, ctx: AuthContext = Depends(authorized)
    ) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            await runtime.set_checked(tab, body.selector, body.checked, body.frame)
        return {"ok": True}

    @router.post("/profiles/{profile}/tabs/{tab}/hover")
    async def hover(
        profile: str, tab: str, body: ClickRequest, ctx: AuthContext = Depends(authorized)
    ) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            await runtime.hover(tab, body.selector, body.frame)
        return {"ok": True}

    @router.post("/profiles/{profile}/tabs/{tab}/scroll")
    async def scroll(
        profile: str, tab: str, body: ScrollRequest, ctx: AuthContext = Depends(authorized)
    ) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.scroll(tab, body.selector, body.x, body.y, body.frame)

    @router.post("/profiles/{profile}/tabs/{tab}/keyboard")
    async def keyboard(
        profile: str, tab: str, body: KeyRequest, ctx: AuthContext = Depends(authorized)
    ) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            await runtime.keyboard(tab, body.key)
        return {"ok": True}

    @router.post("/profiles/{profile}/tabs/{tab}/evaluate")
    async def evaluate(
        profile: str, tab: str, body: EvaluateRequest, ctx: AuthContext = Depends(authorized)
    ) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return {"result": await runtime.evaluate(tab, body.expression)}

    @router.post("/profiles/{profile}/tabs/{tab}/upload")
    async def upload(
        profile: str, tab: str, body: UploadRequest, ctx: AuthContext = Depends(authorized)
    ) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            await runtime.upload(tab, body.selector, body.files, body.frame)
        return {"ok": True, "files": len(body.files)}

    @router.post("/profiles/{profile}/tabs/{tab}/screenshot")
    async def screenshot(
        profile: str, tab: str, body: ScreenshotRequest, ctx: AuthContext = Depends(authorized)
    ) -> Response:
        enforce(ctx, profile)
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
        profile: str,
        tab: str,
        max_nodes: int = Query(default=2000, ge=1, le=5000),
        ctx: AuthContext = Depends(authorized),
    ) -> dict:
        enforce(ctx, profile)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.snapshot(tab, max_nodes=max_nodes)

    @router.get("/profiles/{profile}/tabs/{tab}/intervention")
    async def intervention(profile: str, tab: str, ctx: AuthContext = Depends(authorized)) -> dict:
        enforce(ctx, profile)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            verdict = await runtime.intervention(tab)
        return {**verdict, "flagged": runtime.intervention_state()}

    @router.post("/profiles/{profile}/tabs/{tab}/clear-intervention")
    async def clear_intervention(
        profile: str, tab: str, ctx: AuthContext = Depends(authorized)
    ) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            verdict = await runtime.intervention(tab)
            if verdict.get("required"):
                return {"cleared": False, "markers": verdict.get("markers", [])}
            runtime.clear_intervention()
            return {"cleared": True, "markers": []}

    @router.get("/profiles/{profile}/tabs/{tab}/media")
    async def media(profile: str, tab: str, ctx: AuthContext = Depends(authorized)) -> list[dict]:
        enforce(ctx, profile)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.media(tab)

    @router.post("/profiles/{profile}/tabs/{tab}/media/download")
    async def download_media(
        profile: str,
        tab: str,
        body: MediaDownloadRequest,
        ctx: AuthContext = Depends(authorized),
    ) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.download_media(tab, body.url, body.filename, body.max_bytes)

    # ---------------- PRO: humanized input + reel helpers + screencast ----------------
    @router.post("/profiles/{profile}/tabs/{tab}/human/click")
    async def human_click(
        profile: str, tab: str, body: HumanClickRequest, ctx: AuthContext = Depends(authorized)
    ) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        await runtime._guard_intervention(tab)
        async with runtime.lock:
            await runtime.human_click(
                tab,
                body.selector,
                button=body.button,
                click_count=body.click_count,
                timeout_ms=body.timeout_ms,
                frame=body.frame,
                seed=body.seed,
            )
        return {"ok": True, "humanized": True}

    @router.post("/profiles/{profile}/tabs/{tab}/human/type")
    async def human_type(
        profile: str, tab: str, body: HumanTypeRequest, ctx: AuthContext = Depends(authorized)
    ) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        await runtime._guard_intervention(tab)
        async with runtime.lock:
            await runtime.human_type(
                tab,
                body.selector,
                body.text,
                clear=body.clear,
                delay_ms=body.delay_ms,
                frame=body.frame,
                seed=body.seed,
            )
        return {"ok": True, "humanized": True}

    @router.post("/profiles/{profile}/tabs/{tab}/human/scroll")
    async def human_scroll(
        profile: str, tab: str, body: HumanScrollRequest, ctx: AuthContext = Depends(authorized)
    ) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.human_scroll(tab, direction=body.direction, kind=body.kind)

    @router.post("/profiles/{profile}/tabs/{tab}/reel/open")
    async def reel_open(
        profile: str, tab: str, body: ReelOpenRequest, ctx: AuthContext = Depends(authorized)
    ) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            result = await runtime.navigate(tab, body.url, timeout_ms=body.timeout_ms)
            await runtime.evaluate(
                tab,
                "() => { const v = document.querySelector('video'); "
                "if (v) { v.muted = true; "
                "return v.play().then(() => 'playing').catch(() => 'blocked'); } "
                "return 'no-video'; }",
            )
        if body.wait_ms:
            await asyncio_sleep(body.wait_ms / 1000)
        async with runtime.lock:
            media = await runtime.media(tab)
            verdict = await runtime.intervention(tab)
        return {**result, "media": media[:10], "intervention": verdict}

    @router.post("/profiles/{profile}/tabs/{tab}/reel/grab")
    async def reel_grab(
        profile: str, tab: str, body: ReelGrabRequest, ctx: AuthContext = Depends(authorized)
    ) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            candidates = await runtime.media(tab)
        audio_first = sorted(
            candidates,
            key=lambda item: (
                0 if "audio" in (item.get("content_type") or "") else 1,
                0 if "video" in (item.get("content_type") or "") else 1,
            ),
        )
        saved: list[dict[str, Any]] = []
        errors: list[dict[str, Any]] = []
        for item in audio_first[: body.limit]:
            url = item.get("url")
            if not url or url.startswith("blob:"):
                continue
            try:
                async with runtime.lock:
                    record = await runtime.download_media(
                        tab, url, body.filename, body.max_bytes
                    )
                saved.append(record)
            except AgentBrowserError as exc:
                errors.append({"url": url[:120], "error": str(exc)})
        return {
            "candidates": len(candidates),
            "saved": saved,
            "errors": errors,
            "note": "Files land under downloads/<profile>/ inside the data directory.",
        }

    @router.post("/profiles/{profile}/tabs/{tab}/screencast")
    async def screencast(
        profile: str, tab: str, body: ScreencastRequest, ctx: AuthContext = Depends(authorized)
    ) -> dict:
        enforce(ctx, profile)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.screencast(
                tab,
                duration_ms=body.duration_ms,
                every_nth=body.every_nth,
                quality=body.quality,
                max_width=body.max_width,
                max_height=body.max_height,
            )

    # ---------------- events / network / traces ----------------
    @router.get("/profiles/{profile}/console")
    async def console(
        profile: str, limit: int = Query(default=200, ge=1, le=1000),
        ctx: AuthContext = Depends(authorized),
    ) -> list[dict]:
        enforce(ctx, profile)
        runtime = await service.get_runtime(profile)
        return runtime.console(limit)

    @router.get("/profiles/{profile}/errors")
    async def errors(
        profile: str, limit: int = Query(default=200, ge=1, le=500),
        ctx: AuthContext = Depends(authorized),
    ) -> list[dict]:
        enforce(ctx, profile)
        runtime = await service.get_runtime(profile)
        return runtime.errors(limit)

    @router.get("/profiles/{profile}/dialogs")
    async def dialogs(
        profile: str, limit: int = Query(default=100, ge=1, le=200),
        ctx: AuthContext = Depends(authorized),
    ) -> list[dict]:
        enforce(ctx, profile)
        runtime = await service.get_runtime(profile)
        return runtime.dialogs(limit)

    @router.get("/profiles/{profile}/downloads")
    async def downloads(profile: str, ctx: AuthContext = Depends(authorized)) -> list[dict]:
        enforce(ctx, profile)
        runtime = await service.get_runtime(profile)
        return runtime.downloads()

    @router.post("/profiles/{profile}/network/start")
    async def network_start(
        profile: str, body: NetworkStartRequest, ctx: AuthContext = Depends(authorized)
    ) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        runtime.network.start(
            include_bodies=body.include_bodies, max_body_bytes=body.max_body_bytes
        )
        return {"recording": True, "include_bodies": body.include_bodies}

    @router.post("/profiles/{profile}/network/stop")
    async def network_stop(profile: str, ctx: AuthContext = Depends(authorized)) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        await runtime.network.stop()
        return {"recording": False, "events": len(runtime.network.events())}

    @router.get("/profiles/{profile}/network/events")
    async def network_events(
        profile: str, limit: int = Query(default=500, ge=1, le=5000),
        ctx: AuthContext = Depends(authorized),
    ) -> list[dict]:
        enforce(ctx, profile)
        runtime = await service.get_runtime(profile)
        return runtime.network.events(limit=limit)

    @router.get("/profiles/{profile}/network/har")
    async def network_har(profile: str, ctx: AuthContext = Depends(authorized)) -> dict:
        enforce(ctx, profile)
        runtime = await service.get_runtime(profile)
        return runtime.network.har()

    @router.post("/profiles/{profile}/trace/start")
    async def trace_start(
        profile: str, body: TraceStartRequest, ctx: AuthContext = Depends(authorized)
    ) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            await runtime.start_trace(
                screenshots=body.screenshots, snapshots=body.snapshots, sources=body.sources
            )
        return {"recording": True}

    @router.post("/profiles/{profile}/trace/stop")
    async def trace_stop(profile: str, ctx: AuthContext = Depends(authorized)) -> dict:
        enforce(ctx, profile, mutating=True)
        runtime = await service.get_runtime(profile)
        async with runtime.lock:
            return await runtime.stop_trace()

    # ---------------- metrics + relay access ----------------
    @router.get("/metrics")
    async def metrics(ctx: AuthContext = Depends(authorized)) -> dict:
        if ctx.profile is not None:
            raise InvalidProfileScope("Metrics are only available with the master token.")
        return {
            "version": __version__,
            "rate": RATE.snapshot(),
            "egress": EGRESS.snapshot(),
            "latency": LATENCY.snapshot(),
        }

    @router.get("/access")
    async def list_access(ctx: AuthContext = Depends(authorized)) -> list[dict]:
        if ctx.profile is not None:
            raise InvalidProfileScope("Only the master token can list relay tokens.")
        return access.list()

    @router.post("/access", status_code=201)
    async def issue_access(body: AccessCreate, ctx: AuthContext = Depends(authorized)) -> dict:
        if ctx.profile is not None:
            raise InvalidProfileScope("Only the master token can issue relay tokens.")
        return access.issue(body.profile, body.label, body.scope, body.ttl_hours)

    @router.post("/access/revoke")
    async def revoke_access(body: AccessRevoke, ctx: AuthContext = Depends(authorized)) -> dict:
        if ctx.profile is not None:
            raise InvalidProfileScope("Only the master token can revoke relay tokens.")
        return {"revoked": access.revoke(body.token)}

    app.include_router(router)
    return app


async def asyncio_sleep(seconds: float) -> None:
    import asyncio

    await asyncio.sleep(seconds)
