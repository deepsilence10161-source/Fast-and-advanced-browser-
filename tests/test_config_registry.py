from __future__ import annotations

import base64

import pytest

from agent_browser.config import decode_backup_key, validate_profile_name
from agent_browser.errors import ConfigurationError, ProfileAlreadyExists, ProfileNotFound
from agent_browser.registry import ProfileRegistry


def test_profile_name_validation() -> None:
    assert validate_profile_name("gf-main-2") == "gf-main-2"
    for value in ("", "Main", "2main", "main_", "main-", "a" * 33, "../main"):
        with pytest.raises(ConfigurationError):
            validate_profile_name(value)


def test_backup_key_formats() -> None:
    key = bytes(range(32))
    assert decode_backup_key(base64.urlsafe_b64encode(key).decode()) == key
    assert decode_backup_key(key.hex()) == key
    with pytest.raises(ConfigurationError):
        decode_backup_key(base64.urlsafe_b64encode(b"short").decode())


def test_registry_persists_profiles_and_sessions(settings) -> None:
    registry = ProfileRegistry(settings)
    created = registry.create("gf-main")
    assert created.port == 9222
    registry.save_session("gf-main", [{"url": "https://example.com", "name": "research"}])
    loaded = ProfileRegistry(settings).get("gf-main")
    assert loaded.session[0]["name"] == "research"
    with pytest.raises(ProfileAlreadyExists):
        registry.create("gf-main")
    with pytest.raises(ProfileNotFound):
        registry.get("missing")


def test_default_profiles_are_isolated(settings) -> None:
    registry = ProfileRegistry(settings)
    registry.ensure_defaults()
    profiles = registry.list()
    assert [item.name for item in profiles] == ["gf-instagram", "gf-main", "gf-personal"]
    assert len({item.port for item in profiles}) == 3
    assert len({registry.profile_dir(item.name) for item in profiles}) == 3
