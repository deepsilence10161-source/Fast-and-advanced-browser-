from __future__ import annotations

import hashlib
import secrets
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta

from .errors import InvalidRequest
from .registry import ProfileRegistry

_PREFIX = "abp_"


def _fingerprint(token: str) -> str:
    """Only a fingerprint of a scoped token is ever persisted."""
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


@dataclass
class ProfileAccess:
    profile: str
    label: str
    scope: str
    fingerprint: str
    created_at: str
    expires_at: str

    def expired(self, now: datetime | None = None) -> bool:
        now = now or datetime.now(UTC)
        return datetime.fromisoformat(self.expires_at) <= now


class AccessRegistry:
    """Issues per-profile bearer tokens for the relay hub (NAT/phone access).

    The master API token can never reach a device; a phone receives a token that
    is scoped to exactly one profile and expires on its own.
    """

    def __init__(self, settings, registry: ProfileRegistry):
        self.settings = settings
        self.registry = registry
        self.path = settings.data_dir / "access.json"

    def _load(self) -> list[ProfileAccess]:
        if not self.path.exists():
            return []
        import json

        raw = json.loads(self.path.read_text(encoding="utf-8"))
        return [ProfileAccess(**item) for item in raw.get("tokens", [])]

    def _save(self, items: list[ProfileAccess]) -> None:
        import json
        import os
        import tempfile

        payload = {"version": 1, "tokens": [item.__dict__ for item in items]}
        descriptor, temporary = tempfile.mkstemp(prefix=".access-", dir=self.path.parent)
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

    def issue(self, profile: str, label: str, scope: str, ttl_hours: float) -> dict:
        self.registry.get(profile)  # raises ProfileNotFound
        if scope not in {"full", "read"}:
            raise InvalidRequest("Token scope must be 'full' or 'read'.")
        token = f"{_PREFIX}{secrets.token_urlsafe(36)}"
        now = datetime.now(UTC)
        entry = ProfileAccess(
            profile=profile,
            label=label or "device",
            scope=scope,
            fingerprint=_fingerprint(token),
            created_at=now.isoformat(),
            expires_at=(now + timedelta(hours=ttl_hours)).isoformat(),
        )
        items = [item for item in self._load() if not item.expired(now)]
        items.append(entry)
        self._save(items)
        return {
            "token": token,
            "profile": profile,
            "label": entry.label,
            "scope": scope,
            "created_at": entry.created_at,
            "expires_at": entry.expires_at,
            "note": "Store this token on the device now; only its fingerprint is kept.",
        }

    def list(self) -> list[dict]:
        now = datetime.now(UTC)
        return [
            {
                "profile": item.profile,
                "label": item.label,
                "scope": item.scope,
                "created_at": item.created_at,
                "expires_at": item.expires_at,
                "expired": item.expired(now),
                "fingerprint": item.fingerprint[:12],
            }
            for item in self._load()
        ]

    def revoke(self, token: str) -> bool:
        fingerprint = _fingerprint(token)
        items = self._load()
        remaining = [item for item in items if item.fingerprint != fingerprint]
        self._save(remaining)
        return len(remaining) != len(items)

    def resolve(self, token: str) -> ProfileAccess | None:
        if not token.startswith(_PREFIX):
            return None
        fingerprint = _fingerprint(token)
        now = datetime.now(UTC)
        for item in self._load():
            if secrets.compare_digest(item.fingerprint, fingerprint) and not item.expired(now):
                return item
        return None
