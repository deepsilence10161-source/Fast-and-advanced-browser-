from __future__ import annotations

import hmac
import re
from pathlib import Path
from urllib.parse import urlparse

from fastapi import HTTPException, status
from fastapi.security import HTTPAuthorizationCredentials

from .config import Settings
from .errors import InvalidRequest

_SAFE_FILENAME = re.compile(r"[^A-Za-z0-9._-]+")
_SENSITIVE_HEADERS = {"authorization", "cookie", "set-cookie", "proxy-authorization", "x-api-key"}


def authenticate(settings: Settings, credentials: HTTPAuthorizationCredentials | None) -> None:
    if (
        credentials is None
        or credentials.scheme.lower() != "bearer"
        or settings.api_token is None
        or not hmac.compare_digest(
            credentials.credentials.encode("utf-8"), settings.api_token.encode("utf-8")
        )
    ):
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="A valid bearer token is required.",
            headers={"WWW-Authenticate": "Bearer"},
        )


def validate_web_url(value: str) -> str:
    parsed = urlparse(value)
    if value == "about:blank":
        return value
    if parsed.scheme not in {"http", "https"} or not parsed.hostname:
        raise InvalidRequest("Only http://, https:// and about:blank navigation is allowed.")
    if parsed.username or parsed.password:
        raise InvalidRequest("Credentials in URLs are not accepted.")
    return value


def safe_filename(value: str, *, fallback: str = "artifact") -> str:
    name = Path(value).name.strip().replace("\x00", "")
    name = _SAFE_FILENAME.sub("-", name).strip(".-")
    if not name:
        name = fallback
    return name[:160]


def redact_headers(headers: dict[str, str]) -> dict[str, str]:
    return {
        key: "[redacted]" if key.lower() in _SENSITIVE_HEADERS else value
        for key, value in headers.items()
    }


def validate_upload_path(settings: Settings, value: str) -> Path:
    path = Path(value).expanduser().resolve()
    if not path.is_file():
        raise InvalidRequest(f"Upload file does not exist: {path.name}")
    if not any(path == root or root in path.parents for root in settings.upload_roots):
        raise InvalidRequest("Uploads must be inside a configured upload root.")
    return path
