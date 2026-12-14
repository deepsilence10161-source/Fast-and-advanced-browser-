from __future__ import annotations

import json
import zipfile
from pathlib import Path

import pytest

from agent_browser.backup import ProfileBackup, _encrypt_file
from agent_browser.errors import BackupError


def make_profile(root: Path) -> Path:
    profile = root / "profile"
    (profile / "Default").mkdir(parents=True)
    (profile / "Default" / "Cookies").write_bytes(b"encrypted-cookie-database-placeholder")
    (profile / "Default" / "Preferences").write_text('{"homepage":"https://example.com"}')
    (profile / "Cache").mkdir()
    (profile / "Cache" / "large").write_bytes(b"cache")
    (profile / "SingletonLock").write_text("transient")
    return profile


def test_encrypted_backup_round_trip(tmp_path: Path) -> None:
    profile = make_profile(tmp_path)
    backup = tmp_path / "profile.abb"
    manager = ProfileBackup(bytes(range(32)))
    result = manager.create(profile, backup)
    assert result["files"] == 2
    assert b"encrypted-cookie-database-placeholder" not in backup.read_bytes()
    assert manager.verify(backup)["files"] == 2
    (profile / "Default" / "Cookies").write_bytes(b"changed")
    manager.restore(backup, profile)
    assert (
        profile / "Default" / "Cookies"
    ).read_bytes() == b"encrypted-cookie-database-placeholder"
    assert not (profile / "Cache").exists()
    assert not (profile / "SingletonLock").exists()


def test_tamper_and_wrong_key_are_rejected(tmp_path: Path) -> None:
    profile = make_profile(tmp_path)
    backup = tmp_path / "profile.abb"
    manager = ProfileBackup(bytes(range(32)))
    manager.create(profile, backup)
    content = bytearray(backup.read_bytes())
    content[-1] ^= 1
    backup.write_bytes(content)
    with pytest.raises(BackupError, match="authentication"):
        manager.verify(backup)
    manager.create(profile, backup)
    with pytest.raises(BackupError, match="authentication"):
        ProfileBackup(bytes(reversed(range(32)))).verify(backup)


@pytest.mark.parametrize("member_name", ["../escape", "..\\escape"])
def test_zip_slip_is_rejected_before_restore(tmp_path: Path, member_name: str) -> None:
    plain = tmp_path / "malicious.zip"
    manifest = {"version": 1, "files": {member_name: {"size": 4, "sha256": "x"}}}
    with zipfile.ZipFile(plain, "w") as archive:
        archive.writestr(member_name, b"bad!")
        archive.writestr("agent-browser-manifest.json", json.dumps(manifest))
    encrypted = tmp_path / "malicious.abb"
    _encrypt_file(plain, encrypted, bytes(range(32)))
    with pytest.raises(BackupError, match="path"):
        ProfileBackup(bytes(range(32))).restore(encrypted, tmp_path / "restored")
    assert not (tmp_path / "escape").exists()
