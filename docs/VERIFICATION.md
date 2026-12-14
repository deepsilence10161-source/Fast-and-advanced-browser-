# Local verification — 2026-12-14

The pre-push workspace suite completed with **15 passed** tests. This includes real Chrome for Testing 160.0.8195.19, an actual Uvicorn HTTP listener, detach/reconnect, a full Chrome stop/restart, cookies, localStorage, IndexedDB, iframe and open-shadow-DOM input, managed CDP downloads, bounded media download, network body capture with redaction, HAR, traces, and encrypted backup/restore. Unit tests also cover wrong keys, ciphertext tampering and POSIX/Windows ZIP-slip paths.

Static Ruff checks, package wheel construction, workflow YAML parsing and the high-confidence secret scan passed. The source tree contains no Swiftra source remnants.

A ten-sample headless benchmark on this sandbox measured:

| Metric | Result |
| --- | ---: |
| Cold start | 1297.718 ms |
| Warm reconnect | 575.121 ms |
| Screenshot median | 39.724 ms |
| Screenshot p95 | 57.622 ms |

These are local observations, not a universal performance guarantee. The sandbox lacked system Chromium libraries, so five Debian runtime libraries were unpacked into a user-only external directory for testing; no binaries were added to the repository. CI uses Playwright's normal `install --with-deps chromium` path.

Not proven here: a visible headful desktop, real GPU, residential IP, Tailscale connectivity, third-party account login, Instagram media playback, or any bot-detection verdict. Those require the manual real-PC acceptance steps in `docs/TESTING.md`.
