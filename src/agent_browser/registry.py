from __future__ import annotations

import json
import os
import socket
import tempfile
from dataclasses import asdict, dataclass, field
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

from .config import Settings, validate_profile_name
from .errors import InvalidRequest, ProfileAlreadyExists, ProfileNotFound


@dataclass
class Profile:
    name: str
    port: int
    created_at: str
    session: list[dict[str, Any]] = field(default_factory=list)

    @property
    def endpoint(self) -> str:
        return f"http://127.0.0.1:{self.port}"


class ProfileRegistry:
    def __init__(self, settings: Settings):
        self.settings = settings
        self.path = settings.data_dir / "profiles.json"
        self.settings.ensure_directories()

    def _load(self) -> dict[str, Profile]:
        if not self.path.exists():
            return {}
        try:
            raw = json.loads(self.path.read_text(encoding="utf-8"))
            profiles = {
                name: Profile(
                    name=name,
                    port=int(item["port"]),
                    created_at=item["created_at"],
                    session=list(item.get("session", [])),
                )
                for name, item in raw["profiles"].items()
            }
        except (OSError, ValueError, KeyError, TypeError) as exc:
            raise InvalidRequest(
                "The profile registry is damaged; restore it from a backup."
            ) from exc
        for name in profiles:
            validate_profile_name(name)
        return profiles

    def _save(self, profiles: dict[str, Profile]) -> None:
        payload = {"version": 1, "profiles": {name: asdict(p) for name, p in profiles.items()}}
        descriptor, temporary = tempfile.mkstemp(prefix=".profiles-", dir=self.path.parent)
        try:
            with os.fdopen(descriptor, "w", encoding="utf-8") as handle:
                json.dump(payload, handle, indent=2, sort_keys=True)
                handle.write("\n")
                handle.flush()
                os.fsync(handle.fileno())
            if os.name != "nt":
                os.chmod(temporary, 0o600)
            os.replace(temporary, self.path)
        finally:
            if os.path.exists(temporary):
                os.unlink(temporary)

    def list(self) -> list[Profile]:
        return sorted(self._load().values(), key=lambda item: item.name)

    def get(self, name: str) -> Profile:
        validate_profile_name(name)
        try:
            return self._load()[name]
        except KeyError as exc:
            raise ProfileNotFound(f"Profile '{name}' does not exist.") from exc

    def create(self, name: str, port: int | None = None) -> Profile:
        validate_profile_name(name)
        profiles = self._load()
        if name in profiles:
            raise ProfileAlreadyExists(f"Profile '{name}' already exists.")
        used_ports = {item.port for item in profiles.values()}
        selected = port or self._available_port(used_ports)
        if not 1024 <= selected <= 65535:
            raise InvalidRequest("A CDP port must be between 1024 and 65535.")
        if selected in used_ports:
            raise InvalidRequest(f"CDP port {selected} is already assigned.")
        profile = Profile(
            name=name,
            port=selected,
            created_at=datetime.now(UTC).isoformat(),
        )
        profiles[name] = profile
        self._save(profiles)
        self.profile_dir(name).mkdir(parents=True, exist_ok=True, mode=0o700)
        self.settings.downloads_dir.joinpath(name).mkdir(parents=True, exist_ok=True, mode=0o700)
        self.settings.artifacts_dir.joinpath(name).mkdir(parents=True, exist_ok=True, mode=0o700)
        return profile

    def ensure_defaults(self) -> None:
        existing = {item.name for item in self.list()}
        for name in ("gf-main", "gf-instagram", "gf-personal"):
            if name not in existing:
                self.create(name)

    def save_session(self, name: str, session: list[dict[str, Any]]) -> None:
        profiles = self._load()
        if name not in profiles:
            raise ProfileNotFound(f"Profile '{name}' does not exist.")
        profiles[name].session = session
        self._save(profiles)

    def profile_dir(self, name: str) -> Path:
        validate_profile_name(name)
        return self.settings.profiles_dir / name

    @staticmethod
    def _available_port(used: set[int]) -> int:
        for candidate in range(9222, 9322):
            if candidate in used:
                continue
            with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
                try:
                    sock.bind(("127.0.0.1", candidate))
                except OSError:
                    continue
            return candidate
        raise InvalidRequest("No free CDP port is available in the 9222-9321 range.")
