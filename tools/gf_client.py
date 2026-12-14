#!/usr/bin/env python3
"""GF workbench CLI — thin wrappers over AgentBrowserClient (spec N2 / N6 / N7).

Token never travels through argv or shell history: it is read from the
AGENT_BROWSER_API_TOKEN_FILE (or --token-file) owner-only file, or from the
AGENT_BROWSER_API_TOKEN environment variable.

Examples
--------
  python tools/gf_client.py --profile gf-instagram health
  python tools/gf_client.py --profile gf-instagram launch
  python tools/gf_client.py --profile gf-instagram tabs
  python tools/gf_client.py --profile gf-instagram goto https://www.instagram.com/reels/
  python tools/gf_client.py --profile gf-instagram reel-grab --limit 2
  python tools/gf_client.py --profile gf-instagram human-click "button[type=submit]"
  python tools/gf_client.py metrics
"""
from __future__ import annotations

import argparse
import asyncio
import json
import os
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "src"))

from agent_browser.client import AgentBrowserClient  # noqa: E402


def read_token(path: str | None) -> str:
    candidate = path or os.environ.get("AGENT_BROWSER_API_TOKEN_FILE") or os.path.expanduser(
        "~/.secrets/agent-browser-api-token"
    )
    env_token = os.environ.get("AGENT_BROWSER_API_TOKEN")
    if env_token and not Path(candidate).is_file():
        return env_token.strip()
    token = Path(candidate).expanduser().read_text(encoding="utf-8").strip()
    if len(token) < 24:
        raise SystemExit("API token file looks empty or too short.")
    return token


def emit(value: object) -> None:
    print(json.dumps(value, indent=2, ensure_ascii=False, default=str))


async def run(args: argparse.Namespace) -> None:
    token = read_token(args.token_file)
    base_url = args.base_url or os.environ.get("AGENT_BROWSER_URL", "http://127.0.0.1:8787")
    profile = args.profile
    async with AgentBrowserClient(base_url, token, timeout=args.timeout) as client:
        command = args.command
        if command == "health":
            emit(await client.health())
        elif command == "profile-health":
            emit(await client.request("GET", f"/v1/profiles/{profile}/health"))
        elif command == "launch":
            emit(await client.launch(profile))
        elif command == "profile-stop":
            emit(await client.request("POST", f"/v1/profiles/{profile}/stop"))
        elif command == "profiles":
            emit(await client.profiles())
        elif command == "tabs":
            emit(await client.tabs(profile))
        elif command == "new-tab":
            emit(await client.new_tab(profile, args.url, args.name))
        elif command == "goto":
            tab = args.tab or await first_tab(client, profile)
            emit(await client.navigate(profile, tab, args.url, wait_until=args.wait_until))
        elif command == "click":
            tab = args.tab or await first_tab(client, profile)
            emit(await client.click(profile, tab, args.selector))
        elif command == "human-click":
            tab = args.tab or await first_tab(client, profile)
            emit(await client.human_click(profile, tab, args.selector, seed=args.seed))
        elif command == "human-type":
            tab = args.tab or await first_tab(client, profile)
            emit(await client.human_type(profile, tab, args.selector, args.text, seed=args.seed))
        elif command == "human-scroll":
            tab = args.tab or await first_tab(client, profile)
            emit(await client.human_scroll(profile, tab, direction=args.direction, kind=args.kind))
        elif command == "eval":
            tab = args.tab or await first_tab(client, profile)
            emit({"result": await client.evaluate(profile, tab, args.expression)})
        elif command == "snapshot":
            tab = args.tab or await first_tab(client, profile)
            emit(await client.snapshot(profile, tab, max_nodes=args.max_nodes))
        elif command == "screenshot":
            tab = args.tab or await first_tab(client, profile)
            options = {"format": "jpeg", "quality": args.quality, "full_page": args.full_page}
            target = Path(args.output)
            emit({"saved": str(await client.screenshot(profile, tab, target, **options))})
        elif command == "media":
            tab = args.tab or await first_tab(client, profile)
            emit(await client.media(profile, tab))
        elif command == "reel-open":
            tab = args.tab or await first_tab(client, profile)
            emit(await client.reel_open(profile, tab, args.url, wait_ms=args.wait_ms))
        elif command == "reel-grab":
            tab = args.tab or await first_tab(client, profile)
            emit(await client.reel_grab(profile, tab, limit=args.limit))
        elif command == "screencast":
            tab = args.tab or await first_tab(client, profile)
            emit(await client.screencast(profile, tab, duration_ms=args.duration_ms))
        elif command == "intervention":
            tab = args.tab or await first_tab(client, profile)
            emit(await client.intervention(profile, tab))
        elif command == "clear-intervention":
            tab = args.tab or await first_tab(client, profile)
            emit(await client.clear_intervention(profile, tab))
        elif command == "metrics":
            emit(await client.metrics())
        elif command == "issue-access":
            emit(await client.issue_access(
                profile, label=args.label, scope=args.scope, ttl_hours=args.ttl_hours
            ))
        else:  # pragma: no cover - argparse guards this
            raise SystemExit(f"Unknown command: {command}")


async def first_tab(client: AgentBrowserClient, profile: str) -> str:
    tabs = await client.tabs(profile)
    if not tabs:
        created = await client.new_tab(profile, "about:blank", "workbench")
        return created["id"]
    return tabs[0]["id"]


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="gf_client",
        description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument("--base-url")
    parser.add_argument("--token-file")
    parser.add_argument("--profile", "-p", default="gf-instagram")
    parser.add_argument("--tab", "-t")
    parser.add_argument("--timeout", type=float, default=45.0)
    sub = parser.add_subparsers(dest="command", required=True)
    for name in ("health", "profiles", "tabs", "launch", "profile-stop", "profile-health",
                 "metrics", "media", "intervention", "clear-intervention"):
        sub.add_parser(name)
    new_tab = sub.add_parser("new-tab")
    new_tab.add_argument("url")
    new_tab.add_argument("--name")
    goto = sub.add_parser("goto")
    goto.add_argument("url")
    goto.add_argument("--wait-until", default="domcontentloaded")
    click = sub.add_parser("click")
    click.add_argument("selector")
    human_click = sub.add_parser("human-click")
    human_click.add_argument("selector")
    human_click.add_argument("--seed", type=int)
    human_type = sub.add_parser("human-type")
    human_type.add_argument("selector")
    human_type.add_argument("text")
    human_type.add_argument("--seed", type=int)
    human_scroll = sub.add_parser("human-scroll")
    human_scroll.add_argument("--direction", type=int, default=1)
    human_scroll.add_argument("--kind", default="reel", choices=["reel", "wheel"])
    evaluate = sub.add_parser("eval")
    evaluate.add_argument("expression")
    snapshot = sub.add_parser("snapshot")
    snapshot.add_argument("--max-nodes", type=int, default=2000)
    screenshot = sub.add_parser("screenshot")
    screenshot.add_argument("--output", default="screenshot.jpg")
    screenshot.add_argument("--quality", type=int, default=75)
    screenshot.add_argument("--full-page", action="store_true")
    reel_open = sub.add_parser("reel-open")
    reel_open.add_argument("url")
    reel_open.add_argument("--wait-ms", type=int, default=1500)
    reel_grab = sub.add_parser("reel-grab")
    reel_grab.add_argument("--limit", type=int, default=3)
    screencast = sub.add_parser("screencast")
    screencast.add_argument("--duration-ms", type=int, default=3000)
    access = sub.add_parser("issue-access")
    access.add_argument("--label", default="device")
    access.add_argument("--scope", default="full", choices=["full", "read"])
    access.add_argument("--ttl-hours", type=float, default=24.0)
    return parser


def main() -> None:
    args = build_parser().parse_args()
    try:
        asyncio.run(run(args))
    except KeyboardInterrupt:
        raise SystemExit(130) from None
    except Exception as exc:  # safe summary, never prints the token
        print(json.dumps({"error": type(exc).__name__, "detail": str(exc)[:600]}, indent=2))
        raise SystemExit(1) from None


if __name__ == "__main__":
    main()
