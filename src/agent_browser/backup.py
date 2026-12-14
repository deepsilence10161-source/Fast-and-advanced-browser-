from __future__ import annotations

import hashlib
import json
import os
import shutil
import stat
import tempfile
import zipfile
from datetime import UTC, datetime
from pathlib import Path, PurePosixPath

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

from .errors import BackupError

_MAGIC = b"AGENT-BROWSER-BACKUP\x01"
_CHUNK_SIZE = 8 * 1024 * 1024
_CACHE_PARTS = {"cache", "code cache", "gpucache", "shadercache", "crashpad"}
_LOCK_NAMES = {"singletoncookie", "singletonlock", "singletonsocket", "devtoolsactiveport"}


def _digest(path: Path) -> str:
    hasher = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            hasher.update(chunk)
    return hasher.hexdigest()


def _encrypt_file(source: Path, destination: Path, key: bytes) -> None:
    nonce = os.urandom(12)
    encryptor = Cipher(algorithms.AES(key), modes.GCM(nonce)).encryptor()
    encryptor.authenticate_additional_data(_MAGIC)
    with source.open("rb") as reader, destination.open("wb") as writer:
        writer.write(_MAGIC)
        writer.write(nonce)
        for chunk in iter(lambda: reader.read(_CHUNK_SIZE), b""):
            writer.write(encryptor.update(chunk))
        writer.write(encryptor.finalize())
        writer.write(encryptor.tag)
    if os.name != "nt":
        destination.chmod(0o600)


def _decrypt_file(source: Path, destination: Path, key: bytes) -> None:
    size = source.stat().st_size
    if size < len(_MAGIC) + 28:
        raise BackupError("The backup is too short or has an invalid format.")
    with source.open("rb") as reader:
        if reader.read(len(_MAGIC)) != _MAGIC:
            raise BackupError("The backup format is not recognized.")
        nonce = reader.read(12)
        ciphertext_size = size - len(_MAGIC) - 12 - 16
        decryptor = Cipher(algorithms.AES(key), modes.GCM(nonce)).decryptor()
        decryptor.authenticate_additional_data(_MAGIC)
        with destination.open("wb") as writer:
            remaining = ciphertext_size
            while remaining:
                chunk = reader.read(min(_CHUNK_SIZE, remaining))
                if not chunk:
                    raise BackupError("The encrypted backup is truncated.")
                writer.write(decryptor.update(chunk))
                remaining -= len(chunk)
            tag = reader.read(16)
            try:
                writer.write(decryptor.finalize_with_tag(tag))
            except InvalidTag as exc:
                raise BackupError(
                    "Backup authentication failed; the key or data is invalid."
                ) from exc


def _safe_member(name: str) -> PurePosixPath:
    if "\\" in name:
        raise BackupError("The backup contains a platform-ambiguous path.")
    path = PurePosixPath(name)
    if path.is_absolute() or not path.parts or any(part in {"", ".", ".."} for part in path.parts):
        raise BackupError("The backup contains an unsafe path.")
    if path.parts[0].endswith(":"):
        raise BackupError("The backup contains a drive-qualified path.")
    return path


class ProfileBackup:
    def __init__(self, key: bytes):
        if len(key) != 32:
            raise BackupError("A 32-byte backup key is required.")
        self.key = key

    def create(self, profile_dir: Path, destination: Path, *, include_cache: bool = False) -> dict:
        profile_dir = profile_dir.resolve()
        destination = destination.resolve()
        if not profile_dir.is_dir():
            raise BackupError("The profile directory does not exist.")
        destination.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
        manifest = {
            "version": 1,
            "created_at": datetime.now(UTC).isoformat(),
            "source_name": profile_dir.name,
            "files": {},
            "skipped": [],
        }
        with tempfile.TemporaryDirectory(prefix=".backup-", dir=destination.parent) as temporary:
            plain_zip = Path(temporary) / "profile.zip"
            with zipfile.ZipFile(plain_zip, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as archive:
                for path in sorted(profile_dir.rglob("*")):
                    relative = path.relative_to(profile_dir)
                    lowered = {part.lower() for part in relative.parts}
                    if path.name.lower() in _LOCK_NAMES:
                        continue
                    if not include_cache and lowered & _CACHE_PARTS:
                        continue
                    if path.is_symlink():
                        manifest["skipped"].append(relative.as_posix())
                        continue
                    if path.is_dir():
                        continue
                    if not path.is_file():
                        manifest["skipped"].append(relative.as_posix())
                        continue
                    name = relative.as_posix()
                    _safe_member(name)
                    archive.write(path, name)
                    manifest["files"][name] = {
                        "sha256": _digest(path),
                        "size": path.stat().st_size,
                    }
                archive.writestr(
                    "agent-browser-manifest.json", json.dumps(manifest, sort_keys=True)
                )
            _encrypt_file(plain_zip, destination, self.key)
        return {
            "path": str(destination),
            "sha256": _digest(destination),
            "files": len(manifest["files"]),
            "bytes": destination.stat().st_size,
        }

    def verify(self, backup: Path) -> dict:
        backup = backup.resolve()
        with tempfile.TemporaryDirectory(prefix=".verify-") as temporary:
            plain_zip = Path(temporary) / "profile.zip"
            _decrypt_file(backup, plain_zip, self.key)
            return self._verify_zip(plain_zip)

    @staticmethod
    def _verify_zip(archive_path: Path) -> dict:
        try:
            with zipfile.ZipFile(archive_path) as archive:
                names = archive.namelist()
                if names.count("agent-browser-manifest.json") != 1:
                    raise BackupError("The backup manifest is missing or duplicated.")
                for info in archive.infolist():
                    _safe_member(info.filename)
                    mode = info.external_attr >> 16
                    if stat.S_ISLNK(mode):
                        raise BackupError("Symbolic links are not allowed in backups.")
                manifest = json.loads(archive.read("agent-browser-manifest.json"))
                if manifest.get("version") != 1 or not isinstance(manifest.get("files"), dict):
                    raise BackupError("The backup manifest has an unsupported format.")
                if set(manifest["files"]) != set(names) - {"agent-browser-manifest.json"}:
                    raise BackupError("The backup file list does not match its manifest.")
                for name, metadata in manifest["files"].items():
                    _safe_member(name)
                    hasher = hashlib.sha256()
                    size = 0
                    with archive.open(name) as member:
                        for chunk in iter(lambda: member.read(1024 * 1024), b""):
                            size += len(chunk)
                            hasher.update(chunk)
                    if size != metadata["size"] or hasher.hexdigest() != metadata["sha256"]:
                        raise BackupError(f"Integrity verification failed for '{name}'.")
                return {
                    "created_at": manifest.get("created_at"),
                    "source_name": manifest.get("source_name"),
                    "files": len(manifest["files"]),
                }
        except (zipfile.BadZipFile, KeyError, ValueError, TypeError, json.JSONDecodeError) as exc:
            raise BackupError("The backup archive is damaged or invalid.") from exc

    def restore(self, backup: Path, profile_dir: Path) -> dict:
        backup = backup.resolve()
        profile_dir = profile_dir.resolve()
        profile_dir.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
        with tempfile.TemporaryDirectory(prefix=".restore-", dir=profile_dir.parent) as temporary:
            root = Path(temporary)
            plain_zip = root / "profile.zip"
            _decrypt_file(backup, plain_zip, self.key)
            metadata = self._verify_zip(plain_zip)
            restored = root / "profile"
            restored.mkdir(mode=0o700)
            with zipfile.ZipFile(plain_zip) as archive:
                for info in archive.infolist():
                    if info.filename == "agent-browser-manifest.json":
                        continue
                    relative = _safe_member(info.filename)
                    target = restored.joinpath(*relative.parts)
                    target.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
                    with archive.open(info) as reader, target.open("wb") as writer:
                        shutil.copyfileobj(reader, writer)
                    if os.name != "nt":
                        target.chmod(0o600)
            rollback = profile_dir.parent / f".{profile_dir.name}.rollback-{os.getpid()}"
            if rollback.exists():
                shutil.rmtree(rollback)
            moved_old = False
            try:
                if profile_dir.exists():
                    os.replace(profile_dir, rollback)
                    moved_old = True
                os.replace(restored, profile_dir)
                if moved_old:
                    shutil.rmtree(rollback)
            except Exception:
                if profile_dir.exists() and moved_old:
                    shutil.rmtree(profile_dir)
                if rollback.exists():
                    os.replace(rollback, profile_dir)
                raise
        return metadata
