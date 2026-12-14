from __future__ import annotations

import asyncio
import uuid
from datetime import UTC, datetime
from pathlib import Path

from .backup import ProfileBackup
from .chrome import ChromeProcessManager
from .config import Settings
from .errors import ConfigurationError, InvalidRequest
from .registry import ProfileRegistry
from .runtime import BrowserRuntime
from .security import safe_filename


class BrowserService:
    def __init__(self, settings: Settings, *, ensure_defaults: bool = False):
        self.settings = settings
        self.settings.ensure_directories()
        self.registry = ProfileRegistry(settings)
        if ensure_defaults:
            self.registry.ensure_defaults()
        self.processes = ChromeProcessManager(settings, self.registry)
        self._runtimes: dict[str, BrowserRuntime] = {}
        self._locks: dict[str, asyncio.Lock] = {}

    def _lock(self, name: str) -> asyncio.Lock:
        return self._locks.setdefault(name, asyncio.Lock())

    async def get_runtime(self, name: str) -> BrowserRuntime:
        async with self._lock(name):
            existing = self._runtimes.get(name)
            if existing and existing.browser and existing.browser.is_connected():
                return existing
            if existing:
                await existing.detach()
            profile = self.registry.get(name)
            await self.processes.ensure_running(profile)
            runtime = BrowserRuntime(self.settings, self.registry, profile)
            await runtime.connect()
            self._runtimes[name] = runtime
            return runtime

    async def launch(self, name: str) -> dict:
        profile = self.registry.get(name)
        health = await self.processes.ensure_running(profile)
        runtime = await self.get_runtime(name)
        return {**health, "tabs": len(await runtime.list_tabs())}

    async def health(self, name: str) -> dict:
        profile = self.registry.get(name)
        health = await self.processes.health(profile)
        return health or {"running": False, "profile": name, "cdp_loopback_only": True}

    async def stop(self, name: str) -> dict:
        profile = self.registry.get(name)
        if not await self.processes.health(profile):
            return {"profile": name, "running": False, "already_stopped": True}
        runtime = await self.get_runtime(name)
        async with runtime.lock:
            await runtime.stop_browser()
        await self.processes.wait_stopped(profile)
        await self.detach(name)
        return {"profile": name, "running": False, "already_stopped": False}

    async def detach(self, name: str) -> None:
        async with self._lock(name):
            runtime = self._runtimes.pop(name, None)
            if runtime:
                await runtime.detach()

    async def detach_all(self) -> None:
        for name in list(self._runtimes):
            await self.detach(name)

    def _backup(self) -> ProfileBackup:
        if not self.settings.backup_key:
            raise ConfigurationError(
                "Set AGENT_BROWSER_BACKUP_KEY_FILE or AGENT_BROWSER_BACKUP_KEY for backups."
            )
        return ProfileBackup(self.settings.backup_key)

    async def backup(self, name: str, *, include_cache: bool = False) -> dict:
        profile = self.registry.get(name)
        await self.processes.require_stopped(profile)
        stamp = datetime.now(UTC).strftime("%Y%m%dT%H%M%SZ")
        destination = self.settings.backups_dir / f"{name}-{stamp}-{uuid.uuid4().hex[:8]}.abb"
        result = await asyncio.to_thread(
            self._backup().create,
            self.registry.profile_dir(name),
            destination,
            include_cache=include_cache,
        )
        return {**result, "profile": name}

    async def verify_backup(self, path: Path) -> dict:
        return await asyncio.to_thread(self._backup().verify, path)

    async def restore(self, name: str, backup_path: Path) -> dict:
        profile = self.registry.get(name)
        await self.processes.require_stopped(profile)
        metadata = await asyncio.to_thread(
            self._backup().restore, backup_path, self.registry.profile_dir(name)
        )
        return {**metadata, "profile": name}

    def backup_path(self, name: str) -> Path:
        filename = safe_filename(name)
        if filename != name or not filename.endswith(".abb"):
            raise InvalidRequest("A backup must be an .abb file inside the backup directory.")
        path = (self.settings.backups_dir / filename).resolve()
        if path.parent != self.settings.backups_dir.resolve() or not path.is_file():
            raise InvalidRequest("The requested backup does not exist.")
        return path
