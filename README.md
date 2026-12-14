# Persistent Agent Browser

A loopback-first control plane that keeps **real Chrome or Chromium running** while AI agents attach, work and detach. It uses the existing default browser context, so cookies, localStorage, IndexedDB, service workers, extensions and the HTTP cache stay in a dedicated on-disk profile.

## What it provides

- Multiple isolated profiles and named tabs; three optional defaults: `gf-main`, `gf-instagram`, `gf-personal`.
- Authenticated REST API for navigation, interaction, JavaScript, screenshots, structured DOM and accessibility snapshots.
- Redacted network metadata, optional bounded response bodies, HAR export, console/error capture and Playwright traces.
- Session-cookie-aware media downloads, constrained file uploads and managed downloads.
- Atomic, AES-256-GCM encrypted profile backups with per-file SHA-256 verification and safe restore.
- Async client with bounded reconnect backoff and a direct local CDP attachment helper.
- Humanized input layer (bezier mouse, paced keystrokes, reel-style scroll), screencast frames,
  reel helpers, action-budget rate limiting, checkpoint guard and per-endpoint metrics.
- Per-profile scoped relay tokens (TTL, revocable) for phone/NAT access; master token stays host-only.
- Workbench CLI (`tools/gf_client.py`) that reads the token from an owner-only file only.
- Real-browser integration tests and GitHub Actions E2E.

This is not a new rendering engine and it does not claim a benchmark-free speed multiplier. Its speed comes from reusing a warm browser, profile cache and connection rather than launching Chrome for every task.

## Safety boundary

CDP has full control of the logged-in browser. Chrome debugging and the API bind to loopback only. Expose **the API, never raw CDP**, through Tailscale Serve and require the independent API bearer token. Do not reuse a GitHub token.

The project does not implement stealth, CAPTCHA solving, bot-detection bypass or account-action automation. A detected checkpoint is reported for manual user intervention. Keep payment details and personal password-manager data out of these profiles.

## Install

Python 3.11+ and a current Chrome/Chromium installation are required.

```bash
python -m venv .venv
. .venv/bin/activate
pip install -e '.[test]'
agent-browser generate-api-token
agent-browser generate-backup-key
export AGENT_BROWSER_API_TOKEN_FILE="$HOME/.secrets/agent-browser-api-token"
export AGENT_BROWSER_BACKUP_KEY_FILE="$HOME/.secrets/agent-browser-backup-key"
agent-browser init
agent-browser serve
```

On Windows PowerShell, use `.venv\Scripts\Activate.ps1` and set the two `AGENT_BROWSER_*_FILE` environment variables to files under your user profile. Real headful Chrome is the production default. `AGENT_BROWSER_HEADLESS=true` is intended for CI.

## First agent request

Use the Python client so the token stays in its owner-only file instead of shell history:

```python
import asyncio
import os
from agent_browser.client import AgentBrowserClient

async def main():
    token = open(os.environ["AGENT_BROWSER_API_TOKEN_FILE"]).read().strip()
    async with AgentBrowserClient("http://127.0.0.1:8787", token) as client:
        await client.launch("gf-main")
        await client.new_tab("gf-main", "https://example.com", "research")
        print(await client.tabs("gf-main"))

asyncio.run(main())
```

Log in manually in the visible Chrome window. The agent never needs the account password or 2FA code.

## Persistence and backups

Detaching the API or a client does not intentionally stop Chrome. The session catalog is saved after tab changes and reconciled on reconnect; Chrome's `--restore-last-session` provides an additional recovery layer. `sessionStorage` and in-memory JavaScript credentials are not portable across a browser restart.

For a consistent backup, stop only the selected profile first:

```bash
agent-browser stop gf-main
agent-browser backup gf-main
agent-browser verify-backup ~/.agent-browser/backups/PROFILE_BACKUP.abb
agent-browser restore gf-main ~/.agent-browser/backups/PROFILE_BACKUP.abb --yes
agent-browser launch gf-main
```

Backup and restore refuse to run against a live profile. Restores authenticate the complete archive and verify every file before atomically replacing the profile. Cache directories and transient singleton locks are excluded by default.

## Documentation

- `docs/ARCHITECTURE.md`: process model, API surface and persistence semantics.
- `docs/SECURITY.md`: Tailscale deployment, secrets and artifact handling.
- `docs/TESTING.md`: unit, real-Chrome E2E and manual acceptance checks.
- `docs/REQUIREMENTS_TRACE.md`: specification coverage and explicit limitations.
- `docs/PRO_UPGRADE.md`: v0.2.0 PRO layer (N6-N14 mapping, new endpoints, config, verification).
