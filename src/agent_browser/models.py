from __future__ import annotations

from typing import Literal

from pydantic import BaseModel, Field, field_validator

from .config import validate_profile_name
from .errors import ConfigurationError


class ProfileCreate(BaseModel):
    name: str
    port: int | None = Field(default=None, ge=1024, le=65535)

    @field_validator("name")
    @classmethod
    def valid_name(cls, value: str) -> str:
        try:
            return validate_profile_name(value)
        except ConfigurationError as exc:
            raise ValueError(str(exc)) from exc


class TabCreate(BaseModel):
    url: str = "about:blank"
    name: str | None = Field(default=None, max_length=80)


class NavigateRequest(BaseModel):
    url: str
    wait_until: Literal["commit", "domcontentloaded", "load", "networkidle"] = "domcontentloaded"
    timeout_ms: int = Field(default=30_000, ge=1, le=120_000)


class ClickRequest(BaseModel):
    selector: str = Field(min_length=1)
    frame: str | None = Field(default=None, max_length=500)
    button: Literal["left", "middle", "right"] = "left"
    click_count: int = Field(default=1, ge=1, le=3)
    timeout_ms: int = Field(default=30_000, ge=1, le=120_000)


class TypeRequest(BaseModel):
    selector: str = Field(min_length=1)
    frame: str | None = Field(default=None, max_length=500)
    text: str
    clear: bool = True
    delay_ms: float = Field(default=0, ge=0, le=1000)


class SelectRequest(BaseModel):
    selector: str = Field(min_length=1)
    frame: str | None = Field(default=None, max_length=500)
    values: list[str] = Field(min_length=1, max_length=100)


class CheckRequest(BaseModel):
    selector: str = Field(min_length=1)
    frame: str | None = Field(default=None, max_length=500)
    checked: bool = True


class ScrollRequest(BaseModel):
    selector: str | None = None
    frame: str | None = Field(default=None, max_length=500)
    x: float = 0
    y: float = 0


class KeyRequest(BaseModel):
    key: str = Field(min_length=1, max_length=100)


class EvaluateRequest(BaseModel):
    expression: str = Field(min_length=1)


class ScreenshotRequest(BaseModel):
    full_page: bool = False
    selector: str | None = None
    frame: str | None = Field(default=None, max_length=500)
    format: Literal["png", "jpeg"] = "jpeg"
    quality: int = Field(default=75, ge=0, le=100)


class UploadRequest(BaseModel):
    selector: str = Field(min_length=1)
    frame: str | None = Field(default=None, max_length=500)
    files: list[str] = Field(min_length=1, max_length=20)


class NetworkStartRequest(BaseModel):
    include_bodies: bool = False
    max_body_bytes: int = Field(default=1_048_576, ge=1, le=10_485_760)


class MediaDownloadRequest(BaseModel):
    url: str
    filename: str | None = None
    max_bytes: int = Field(default=52_428_800, ge=1, le=524_288_000)


class TraceStartRequest(BaseModel):
    screenshots: bool = True
    snapshots: bool = True
    sources: bool = False


class BackupRequest(BaseModel):
    include_cache: bool = False


class RestoreRequest(BaseModel):
    backup_name: str = Field(min_length=1)
    confirm_profile: str = Field(min_length=1)


class HumanClickRequest(BaseModel):
    selector: str = Field(min_length=1)
    frame: str | None = Field(default=None, max_length=500)
    button: Literal["left", "middle", "right"] = "left"
    click_count: int = Field(default=1, ge=1, le=3)
    timeout_ms: int = Field(default=30_000, ge=1, le=120_000)
    seed: int | None = None


class HumanTypeRequest(BaseModel):
    selector: str = Field(min_length=1)
    frame: str | None = Field(default=None, max_length=500)
    text: str
    clear: bool = True
    delay_ms: float | None = Field(default=None, ge=0, le=1000)
    seed: int | None = None


class HumanScrollRequest(BaseModel):
    direction: int = Field(default=1, ge=-1, le=1)
    kind: Literal["reel", "wheel"] = "reel"


class ReelOpenRequest(BaseModel):
    url: str
    wait_ms: int = Field(default=1500, ge=0, le=30_000)
    timeout_ms: int = Field(default=30_000, ge=1, le=120_000)


class ReelGrabRequest(BaseModel):
    max_bytes: int = Field(default=52_428_800, ge=1, le=524_288_000)
    limit: int = Field(default=3, ge=1, le=10)
    filename: str | None = None


class ScreencastRequest(BaseModel):
    duration_ms: int = Field(default=3000, ge=100, le=30_000)
    every_nth: int = Field(default=2, ge=1, le=120)
    format: Literal["jpeg"] = "jpeg"
    quality: int = Field(default=60, ge=0, le=100)
    max_width: int = Field(default=960, ge=160, le=3840)
    max_height: int = Field(default=720, ge=120, le=2160)


class AccessCreate(BaseModel):
    profile: str
    label: str = Field(default="device", max_length=80)
    scope: Literal["full", "read"] = "full"
    ttl_hours: float = Field(default=24.0, gt=0, le=720)


class AccessRevoke(BaseModel):
    token: str = Field(min_length=16)
