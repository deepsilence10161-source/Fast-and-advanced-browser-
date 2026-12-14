from __future__ import annotations

import base64
import os
import re
import secrets
from dataclasses import dataclass, field
from pathlib import Path

from .errors import ConfigurationError

_PROFILE_NAME = re.compile(r"^[a-z][a-z0-9-]{0,31}$")


def validate_profile_name(value: str) -> str:
    if not _PROFILE_NAME.fullmatch(value) or value.endswith("-"):
        raise ConfigurationError(
            "Profile names must start with a lowercase letter, contain only "
            "lowercase letters, digits and hyphens, and be at most 32 characters."
        )
    return value


def _read_secret(env_name: str) -> str | None:
    direct = os.environ.get(env_name)
    file_name = os.environ.get(f"{env_name}_FILE")
    if direct and file_name:
        raise ConfigurationError(f"Set only one of {env_name} and {env_name}_FILE.")
    if file_name:
        try:
            direct = Path(file_name).expanduser().read_text(encoding="utf-8").strip()
        except OSError as exc:
            raise ConfigurationError(
                f"Cannot read the secret configured by {env_name}_FILE."
            ) from exc
    return direct or None


def decode_backup_key(value: str) -> bytes:
    try:
        if re.fullmatch(r"[0-9a-fA-F]{64}", value):
            key = bytes.fromhex(value)
        else:
            key = base64.urlsafe_b64decode(value)
    except (ValueError, TypeError) as exc:
        raise ConfigurationError("The backup key must be base64url or hexadecimal.") from exc
    if len(key) != 32:
        raise ConfigurationError("The backup key must decode to exactly 32 bytes.")
    return key


def generate_api_token() -> str:
    return secrets.token_urlsafe(48)


def generate_backup_key() -> str:
    return base64.urlsafe_b64encode(secrets.token_bytes(32)).decode("ascii")


@dataclass(frozen=True)
class Settings:
    data_dir: Path
    api_token: str | None = field(default=None, repr=False)
    backup_key: bytes | None = field(default=None, repr=False)
    host: str = "127.0.0.1"
    port: int = 8787
    chrome_executable: Path | None = None
    headless: bool = False
    no_sandbox: bool = False
    launch_timeout_seconds: float = 30.0
    command_timeout_seconds: float = 30.0
    disk_cache_bytes: int = 1_073_741_824
    upload_roots: tuple[Path, ...] = ()
    # --- PRO performance knobs (all optional, safe defaults) ---
    locale: str = "en-US"
    timezone_id: str = "Asia/Kolkata"
    window_width: int = 1366
    window_height: int = 860
    viewport_width: int = 0
    viewport_height: int = 0
    force_prefers_color_scheme: str = ""
    # --- PRO safety knobs ---
    action_rate_limit: int = 240
    action_rate_window_seconds: float = 60.0
    qps_limit: float = 0.0
    block_private_navigation: bool = False

    def __post_init__(self) -> None:
        object.__setattr__(self, "data_dir", self.data_dir.expanduser().resolve())
        if self.chrome_executable:
            object.__setattr__(
                self, "chrome_executable", self.chrome_executable.expanduser().resolve()
            )
        if not 1 <= self.port <= 65535:
            raise ConfigurationError("The API port must be between 1 and 65535.")
        if self.host not in {"127.0.0.1", "localhost", "::1"}:
            raise ConfigurationError(
                "The API must bind to loopback. Expose it only through an authenticated tunnel."
            )
        if self.api_token is not None and len(self.api_token.encode("utf-8")) < 24:
            raise ConfigurationError("The API token must contain at least 24 UTF-8 bytes.")
        if self.disk_cache_bytes < 0:
            raise ConfigurationError("The disk cache size cannot be negative.")
        if self.action_rate_limit < 1:
            raise ConfigurationError("The action rate limit must be at least 1.")
        if self.action_rate_window_seconds <= 0:
            raise ConfigurationError("The action rate window must be positive.")
        roots = self.upload_roots or (self.data_dir / "uploads",)
        object.__setattr__(
            self, "upload_roots", tuple(path.expanduser().resolve() for path in roots)
        )

    @property
    def profiles_dir(self) -> Path:
        return self.data_dir / "profiles"

    @property
    def downloads_dir(self) -> Path:
        return self.data_dir / "downloads"

    @property
    def artifacts_dir(self) -> Path:
        return self.data_dir / "artifacts"

    @property
    def backups_dir(self) -> Path:
        return self.data_dir / "backups"

    @property
    def logs_dir(self) -> Path:
        return self.data_dir / "logs"

    def ensure_directories(self) -> None:
        for path in (
            self.data_dir,
            self.profiles_dir,
            self.downloads_dir,
            self.artifacts_dir,
            self.backups_dir,
            self.logs_dir,
            *self.upload_roots,
        ):
            path.mkdir(parents=True, exist_ok=True, mode=0o700)
            if os.name != "nt":
                path.chmod(0o700)

    @classmethod
    def from_env(cls, *, require_api_token: bool = False) -> Settings:
        token = _read_secret("AGENT_BROWSER_API_TOKEN")
        if require_api_token and not token:
            raise ConfigurationError(
                "Set AGENT_BROWSER_API_TOKEN_FILE or AGENT_BROWSER_API_TOKEN before serving."
            )
        encoded_key = _read_secret("AGENT_BROWSER_BACKUP_KEY")
        executable = os.environ.get("AGENT_BROWSER_CHROME_EXECUTABLE")
        upload_roots = tuple(
            Path(item)
            for item in os.environ.get("AGENT_BROWSER_UPLOAD_ROOTS", "").split(os.pathsep)
            if item
        )
        return cls(
            data_dir=Path(os.environ.get("AGENT_BROWSER_DATA_DIR", "~/.agent-browser")),
            api_token=token,
            backup_key=decode_backup_key(encoded_key) if encoded_key else None,
            host=os.environ.get("AGENT_BROWSER_HOST", "127.0.0.1"),
            port=int(os.environ.get("AGENT_BROWSER_PORT", "8787")),
            chrome_executable=Path(executable) if executable else None,
            headless=os.environ.get("AGENT_BROWSER_HEADLESS", "false").lower()
            in {"1", "true", "yes"},
            no_sandbox=os.environ.get("AGENT_BROWSER_NO_SANDBOX", "false").lower()
            in {"1", "true", "yes"},
            upload_roots=upload_roots,
            locale=os.environ.get("AGENT_BROWSER_LOCALE", "en-US"),
            timezone_id=os.environ.get("AGENT_BROWSER_TIMEZONE", "Asia/Kolkata"),
            window_width=int(os.environ.get("AGENT_BROWSER_WINDOW_WIDTH", "1366")),
            window_height=int(os.environ.get("AGENT_BROWSER_WINDOW_HEIGHT", "860")),
            viewport_width=int(os.environ.get("AGENT_BROWSER_VIEWPORT_WIDTH", "0")),
            viewport_height=int(os.environ.get("AGENT_BROWSER_VIEWPORT_HEIGHT", "0")),
            force_prefers_color_scheme=os.environ.get(
                "AGENT_BROWSER_FORCE_COLOR_SCHEME", ""
            ),
            action_rate_limit=int(os.environ.get("AGENT_BROWSER_ACTION_RATE_LIMIT", "240")),
            action_rate_window_seconds=float(
                os.environ.get("AGENT_BROWSER_ACTION_RATE_WINDOW", "60")
            ),
            qps_limit=float(os.environ.get("AGENT_BROWSER_QPS_LIMIT", "0")),
            block_private_navigation=os.environ.get(
                "AGENT_BROWSER_BLOCK_PRIVATE_NAVIGATION", "false"
            ).lower()
            in {"1", "true", "yes"},
        )
