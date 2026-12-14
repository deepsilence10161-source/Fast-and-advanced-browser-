from __future__ import annotations

import argparse
import asyncio
import json
import os
import sys
from pathlib import Path

import uvicorn

from .api import create_app
from .config import Settings, generate_api_token, generate_backup_key
from .errors import AgentBrowserError
from .service import BrowserService


def _print(value: object) -> None:
    print(json.dumps(value, indent=2, ensure_ascii=False, default=str))


def _write_secret(path: Path, value: str) -> None:
    path = path.expanduser().resolve()
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(descriptor, "w", encoding="utf-8") as handle:
        handle.write(value)
        handle.write("\n")
    _print({"created": str(path), "permissions": "owner-only", "secret_printed": False})


def _settings(*, api: bool = False) -> Settings:
    return Settings.from_env(require_api_token=api)


async def _run(args: argparse.Namespace) -> None:
    if args.command == "init":
        service = BrowserService(_settings(), ensure_defaults=True)
        _print(
            {
                "data_dir": str(service.settings.data_dir),
                "profiles": [p.name for p in service.registry.list()],
            }
        )
        return
    service = BrowserService(_settings())
    if args.command == "launch":
        _print(await service.launch(args.profile))
    elif args.command == "status":
        if args.profile:
            _print(await service.health(args.profile))
        else:
            _print([await service.health(profile.name) for profile in service.registry.list()])
    elif args.command == "stop":
        _print(await service.stop(args.profile))
    elif args.command == "backup":
        _print(await service.backup(args.profile, include_cache=args.include_cache))
    elif args.command == "verify-backup":
        _print(await service.verify_backup(args.backup.expanduser().resolve()))
    elif args.command == "restore":
        if not args.yes:
            raise AgentBrowserError(
                "Restore replaces the profile; repeat with --yes after stopping Chrome."
            )
        _print(await service.restore(args.profile, args.backup.expanduser().resolve()))
    await service.detach_all()


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="agent-browser")
    subcommands = parser.add_subparsers(dest="command", required=True)
    subcommands.add_parser("init", help="Create the data directories and three default profiles.")
    serve = subcommands.add_parser("serve", help="Run the loopback-only authenticated REST bridge.")
    serve.add_argument("--log-level", default="info")
    for name in ("launch", "stop", "backup"):
        command = subcommands.add_parser(name)
        command.add_argument("profile")
    subcommands.choices["backup"].add_argument("--include-cache", action="store_true")
    status = subcommands.add_parser("status")
    status.add_argument("profile", nargs="?")
    restore = subcommands.add_parser("restore")
    restore.add_argument("profile")
    restore.add_argument("backup", type=Path)
    restore.add_argument("--yes", action="store_true")
    verify = subcommands.add_parser("verify-backup")
    verify.add_argument("backup", type=Path)
    for name, default in (
        ("generate-api-token", "~/.secrets/agent-browser-api-token"),
        ("generate-backup-key", "~/.secrets/agent-browser-backup-key"),
    ):
        command = subcommands.add_parser(name)
        command.add_argument("path", nargs="?", type=Path, default=Path(default))
    return parser


def main() -> None:
    args = build_parser().parse_args()
    try:
        if args.command == "generate-api-token":
            _write_secret(args.path, generate_api_token())
        elif args.command == "generate-backup-key":
            _write_secret(args.path, generate_backup_key())
        elif args.command == "serve":
            settings = _settings(api=True)
            app = create_app(settings)
            uvicorn.run(
                app,
                host=settings.host,
                port=settings.port,
                log_level=args.log_level,
                access_log=False,
            )
        else:
            asyncio.run(_run(args))
    except (AgentBrowserError, ValueError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        raise SystemExit(2) from None


if __name__ == "__main__":
    main()
