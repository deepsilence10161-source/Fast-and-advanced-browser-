# Architecture

## Process model

Each named profile owns a dedicated Chrome user-data directory and a stable loopback CDP port. `ChromeProcessManager` starts Chrome detached from the API process, waits for `/json/version`, and never returns the WebSocket debugger URL in logs or API responses. `BrowserRuntime` then uses Playwright `connect_over_cdp(..., no_defaults=True)` and selects `browser.contexts[0]`; it never creates an incognito context for normal work.

The REST service and Chrome have independent lifetimes. Closing a Playwright connection is a detach operation. Chrome stops only through the explicit profile stop operation, which sends the CDP `Browser.close` command. A profile has one runtime lock so API operations do not mutate its tab catalog concurrently. Separate profiles must not share a user-data directory or run two Chrome instances against the same identity.

## State layers

- Chrome profile: cookies, localStorage, IndexedDB, service workers, extensions, preferences and HTTP cache.
- Session catalog: URLs and optional tab names, atomically written after tab changes and reconciled on attach.
- Runtime only: Playwright objects, console/error rings, network recorder state, dialog records and in-page JavaScript memory.
- Artifacts: screenshots, traces, managed downloads and encrypted backups under the private data directory.

Chrome's session restore and the catalog are complementary. The catalog avoids duplicate URLs when Chrome has already restored a tab. It cannot restore `sessionStorage`, in-memory tokens, unsaved form data or a crashed renderer's JavaScript heap.

## API surface

All routes except `/health` require `Authorization: Bearer <token>`.

| Area | Routes |
| --- | --- |
| Profiles | `GET/POST /v1/profiles`, `POST /v1/profiles/{p}/launch`, `GET .../health`, `POST .../stop` |
| Tabs | `GET/POST .../tabs`, `DELETE .../tabs/{t}`, `POST .../focus` |
| Navigation | `POST .../goto`, `/back`, `/forward`, `/reload`, `/stop` |
| Input | `POST .../click`, `/type`, `/select`, `/check`, `/hover`, `/scroll`, `/keyboard`, `/upload` |
| Perception | `POST .../screenshot`, `/snapshot`, `GET .../intervention` |
| Script and media | `POST .../evaluate`, `GET .../media`, `POST .../media/download` |
| Diagnostics | `GET .../console`, `/errors`, `/dialogs`, `/downloads`, `/network/events`, `/network/har` |
| Capture | `POST .../network/start`, `/network/stop`, `/trace/start`, `/trace/stop` |
| Backup | `POST .../backup`, `/restore` |

Here `{p}` is the profile and `{t}` is the CDP target ID. Target IDs can change after a browser restart; clients must list tabs again instead of caching them. Input routes accept an optional `frame` CSS selector; normal Playwright CSS selectors pierce open shadow roots, and snapshots include same-process iframe DOM plus the browser accessibility tree.

## Capture behavior

Network capture is off by default. Headers are always redacted for cookies and authorization values. Response bodies are excluded by default and, when enabled, bounded per response and retained only in memory. HAR export uses the same redacted records. Playwright traces can contain page contents and are written with owner-only directory permissions.

Screenshots are saved before being returned. The `X-Capture-Ms` header measures only Chrome's screenshot operation, not network transfer. `scripts/benchmark.py` records local latency distributions; no universal latency or speed multiplier is claimed.

## Backup format

An `.abb` file contains a magic/version header, a random 96-bit nonce, AES-256-GCM ciphertext and the authentication tag. The plaintext temporary ZIP exists only in a private temporary directory and is deleted after encryption or verification. Its manifest contains SHA-256 and size for every profile file. Restore authenticates the ciphertext, validates every ZIP path, rejects links, verifies every file hash and only then atomically swaps the profile directory.

A live Chrome profile is not a consistent backup source, so backup and restore require the selected profile to be stopped. Cache and crash directories are excluded unless explicitly requested; transient singleton locks are always excluded.
