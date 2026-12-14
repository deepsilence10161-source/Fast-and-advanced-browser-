from __future__ import annotations

import asyncio
import json
import os
import shutil
import socket
import subprocess
import time
import urllib.request
from pathlib import Path
from typing import Any

from .config import Settings
from .errors import BrowserUnavailable
from .registry import Profile, ProfileRegistry


class ChromeProcessManager:
    def __init__(self, settings: Settings, registry: ProfileRegistry):
        self.settings = settings
        self.registry = registry
        self._processes: dict[str, subprocess.Popen[bytes]] = {}

    def discover_executable(self) -> Path:
        if self.settings.chrome_executable:
            if self.settings.chrome_executable.is_file():
                return self.settings.chrome_executable
            raise BrowserUnavailable("The configured Chrome executable does not exist.")
        names = (
            "google-chrome",
            "google-chrome-stable",
            "chromium",
            "chromium-browser",
            "chrome",
            "msedge",
        )
        for name in names:
            found = shutil.which(name)
            if found:
                return Path(found).resolve()
        candidates: list[Path] = []
        if os.name == "nt":
            for variable in ("PROGRAMFILES", "PROGRAMFILES(X86)", "LOCALAPPDATA"):
                root = os.environ.get(variable)
                if root:
                    candidates.extend(
                        [
                            Path(root) / "Google/Chrome/Application/chrome.exe",
                            Path(root) / "Chromium/Application/chrome.exe",
                            Path(root) / "Microsoft/Edge/Application/msedge.exe",
                        ]
                    )
        elif sys_platform() == "darwin":
            candidates.extend(
                [
                    Path("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"),
                    Path("/Applications/Chromium.app/Contents/MacOS/Chromium"),
                ]
            )
        cache = Path.home() / ".cache/ms-playwright"
        if cache.is_dir():
            candidates.extend(sorted(cache.glob("chromium-*/chrome-linux*/chrome"), reverse=True))
            candidates.extend(
                sorted(
                    cache.glob(
                        "chromium_headless_shell-*/chrome-headless-shell-linux*/headless_shell"
                    ),
                    reverse=True,
                )
            )
        for candidate in candidates:
            if candidate.is_file():
                return candidate.resolve()
        raise BrowserUnavailable(
            "Chrome or Chromium was not found. Install real Chrome or set "
            "AGENT_BROWSER_CHROME_EXECUTABLE."
        )

    def build_arguments(self, profile: Profile) -> list[str]:
        profile_dir = self.registry.profile_dir(profile.name)
        arguments = [
            str(self.discover_executable()),
            "--remote-debugging-address=127.0.0.1",
            f"--remote-debugging-port={profile.port}",
            f"--user-data-dir={profile_dir}",
            "--no-first-run",
            "--no-default-browser-check",
            "--restore-last-session",
            "--disable-backgrounding-occluded-windows",
            "--disable-session-crashed-bubble",
            f"--disk-cache-size={self.settings.disk_cache_bytes}",
        ]
        # --- PRO speed + identity flags ---
        if self.settings.locale:
            arguments.append(f"--lang={self.settings.locale}")
        if self.settings.window_width and self.settings.window_height:
            arguments.append(
                f"--window-size={self.settings.window_width},{self.settings.window_height}"
            )
        # Honesty boundary: no automation-hiding flag is added here. The project
        # deliberately keeps real-Chrome behaviour and leaves pacing to the client.
        if self.settings.headless:
            arguments.append("--headless=new")
        if self.settings.no_sandbox:
            arguments.append("--no-sandbox")
        if not profile.session:
            arguments.append("about:blank")
        return arguments

    async def health(self, profile: Profile) -> dict[str, Any] | None:
        return await asyncio.to_thread(self._health_sync, profile)

    @staticmethod
    def _health_sync(profile: Profile) -> dict[str, Any] | None:
        try:
            with urllib.request.urlopen(
                f"{profile.endpoint}/json/version", timeout=1.5
            ) as response:
                if response.status != 200:
                    return None
                payload = json.load(response)
            if not payload.get("webSocketDebuggerUrl"):
                return None
            return {
                "running": True,
                "browser": payload.get("Browser", "Chromium"),
                "protocol_version": payload.get("Protocol-Version"),
                "v8_version": payload.get("V8-Version"),
                "profile": profile.name,
                "cdp_loopback_only": True,
            }
        except (OSError, ValueError, json.JSONDecodeError):
            return None

    async def ensure_running(self, profile: Profile) -> dict[str, Any]:
        existing = await self.health(profile)
        if existing:
            return {**existing, "launched": False}
        if await asyncio.to_thread(self._port_open, profile.port):
            raise BrowserUnavailable(
                f"Loopback port {profile.port} is occupied by a non-CDP service."
            )
        profile_dir = self.registry.profile_dir(profile.name)
        profile_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
        log_path = self.settings.logs_dir / f"{profile.name}-chrome.log"
        descriptor = os.open(log_path, os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600)
        arguments = self.build_arguments(profile)
        popen_options: dict[str, Any] = {
            "stdin": subprocess.DEVNULL,
            "stdout": descriptor,
            "stderr": subprocess.STDOUT,
            "close_fds": True,
        }
        if os.name == "nt":
            popen_options["creationflags"] = (
                subprocess.CREATE_NEW_PROCESS_GROUP | subprocess.DETACHED_PROCESS
            )
        else:
            popen_options["start_new_session"] = True
        try:
            process = subprocess.Popen(arguments, **popen_options)
        except OSError as exc:
            raise BrowserUnavailable(
                "Chrome could not be started; check the executable path."
            ) from exc
        finally:
            os.close(descriptor)
        self._processes[profile.name] = process
        deadline = time.monotonic() + self.settings.launch_timeout_seconds
        while time.monotonic() < deadline:
            health = await self.health(profile)
            if health:
                return {**health, "launched": True}
            if process.poll() is not None:
                self._processes.pop(profile.name, None)
                raise BrowserUnavailable(
                    f"Chrome exited during startup. Inspect the private log at {log_path}."
                )
            await asyncio.sleep(0.1)
        raise BrowserUnavailable(
            "Chrome did not expose loopback CDP within "
            f"{self.settings.launch_timeout_seconds:.0f}s. "
            f"Inspect the private log at {log_path}."
        )

    async def wait_stopped(self, profile: Profile, timeout: float = 15.0) -> None:
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if not await self.health(profile):
                self._processes.pop(profile.name, None)
                return
            await asyncio.sleep(0.1)
        raise BrowserUnavailable("Chrome did not stop within the expected time.")

    async def require_stopped(self, profile: Profile) -> None:
        if await self.health(profile):
            raise BrowserUnavailable(
                "The profile must be stopped for a consistent backup or restore."
            )

    @staticmethod
    def _port_open(port: int) -> bool:
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
            sock.settimeout(0.25)
            return sock.connect_ex(("127.0.0.1", port)) == 0


def sys_platform() -> str:
    import sys

    return sys.platform
