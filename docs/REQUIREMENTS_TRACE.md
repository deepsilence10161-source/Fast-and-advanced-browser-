# Requirements trace

| Requested capability | Implementation | Verification |
| --- | --- | --- |
| Persistent real Chrome | Detached process, custom user-data-dir, default CDP context | Real-Chrome detach/restart E2E |
| Multiple identities | Independent directories and CDP ports | Registry tests |
| Named multi-tab control | Create/list/focus/close, session catalog | API and restart E2E |
| Navigation and normal input | Playwright routes for goto/history/click/type/select/check/hover/scroll/keyboard | HTTP API E2E |
| Screenshots and structured perception | PNG/JPEG artifacts, bounded DOM and CDP accessibility tree | HTTP API E2E |
| Console, errors, network and traces | Bounded event records, redacted HAR, Playwright trace ZIP | HTTP API E2E |
| Upload/download and media | Upload-root containment, managed downloads, cookie-aware bounded media fetch | HTTP API E2E |
| Reconnect after tunnel failure | Async client with bounded exponential backoff | Unit retry test; manual tunnel test required |
| Secure remote access | Loopback API/CDP, bearer token, Tailscale Serve runbook | Unit auth; manual tailnet test required |
| Encrypted backup/restore | AES-256-GCM, manifest hashes, atomic safe restore | Round-trip, wrong-key, tamper and ZIP-slip tests |
| Checkpoint handling | Detection report with manual-intervention instruction | Fixture E2E |
| Warm performance | Persistent process/cache and measured screenshot timing | Benchmark script; hardware-specific result |
| Live third-party account/media | Supported by the real browser, not asserted without the user's account/network | Manual PC acceptance required |
| Anti-detection bypass | Intentionally not implemented | Safety boundary documented |
| Steel/WebRTC/session replay PRO | Not part of this LITE implementation | Future roadmap, not claimed |
| `chrome.tabCapture` audio and CDP screencast | Not yet exposed; screenshots, traces and media URLs are available | Manual live view or a future capture extension required |
