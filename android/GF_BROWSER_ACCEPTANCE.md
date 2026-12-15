# GF Browser — Acceptance Report (v1.0-mvp)

> **Correction for readers of this historical v1.0 report:** the older text below overstated several unverified features. The current source does not implement an Android file chooser or active WebView-profile restore, and the current experimental, explicitly opted-in CDP keyboard mode can temporarily enable process-wide WebView debugging (see `CDP_INPUT_SECURITY.md`). The APK contains no bundled native libraries, so an “arm64-only” claim cannot be inferred from `abiFilters` alone. Login persistence, session recovery and device performance remain unverified. See `README.md` and `GF_BROWSER_UI_ACCEPTANCE.md` for the current UI build and evidence.

> These are historical results and examples, not instructions to control a real phone. Use ADB only on disposable CI emulators; for a real phone follow `GF_PHONE_RELAY_VERIFICATION_HI.md` without uninstalling or clearing data.

Rule: **no claim without evidence.** Sections are marked **[SANDBOX-VERIFIED]** or **[DEVICE-PENDING]**.
The sandbox has no Android device/emulator with ColorOS or Instagram login — anything needing the physical OPPO A6x 5G is listed as pending with the exact command to run.

Build evidence: GitHub Actions run **49343867131** · commit **500fcb1** · **SUCCESS**
- `:app:testDebugUnitTest` → **17 tests, 17 passed, 0 failed**
- `:app:assembleDebug` → `app-debug.apk` **7,120,142 bytes (7.1 MB)**, arm64-v8a only, minSdk 26, targetSdk 35
- `aapt dump badging`: `package: com.gfbrowser versionName='1.0-mvp'`, permissions: INTERNET, ACCESS_NETWORK_STATE, POST_NOTIFICATIONS, FOREGROUND_SERVICE, FOREGROUND_SERVICE_DATA_SYNC, WAKE_LOCK, REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
- `apksigner verify`: Signer #1 CN=GF Browser Debug (release-like keystore, v1+v2)
- SHA-256 (APK): `afdf963e1008b7e18d3da8bc1f5539d29cbb61c7d4412dc3673177d78a2750ed`

---

## Part A — What was verified in the sandbox (JVM unit tests, real command layer)

These run the actual `CommandLayer` / `RateLimiter` / `AccessStore` / `Hmac` / `Humanizer` / `AbbBackup` against a fake `EngineBridge` — the same code the APK ships.

| # | Acceptance area | Evidence (JUnit test) | Result |
|---|---|---|---|
| — | Rate limiter sliding window | `rateLimiterSlidingWindow` | PASS |
| — | HMAC envelope sign/verify + tamper | `hmachEnvelopeRoundTrip` | PASS |
| — | Scoped tokens: `abp_` prefix, only SHA-256 fingerprint stored, revoke works | `scopedTokensStoreOnlyFingerprint` | PASS |
| — | URL policy: blocks `javascript:`/`file://`/`user:pass@`, smart address input | `urlPolicyBlocksBadSchemesAndCredentials` | PASS |
| — | Checkpoint marker detection (captcha / verify you are human), clean page not flagged | `interventionDetectsCheckpointMarkers` | PASS |
| — | Bezier path seeded & deterministic; reel swipe bounds | `bezierIsSeededAndCurved` | PASS |
| — | `.abb` backup round-trip, ciphertext hides plaintext, restore writes files, **tampered byte rejected** | `abbBackupRoundTripAndTamperRejection` | PASS |
| — | Metrics percentiles + egress bytes | `metricsPercentiles` | PASS |
| — | `/health` public + reports mode/battery/RAM/tabs | `healthIsPublicAndReportsModeAndBattery` | PASS |
| **T3 (logic)** | Auth required (401), GF Mode OFF → 503, PAUSE → 423 `paused_by_user` | `authIsRequiredAndModesGateEverything` | PASS |
| — | Read-only token can GET /tabs, gets 403 on click | `readOnlyTokenCanReadButNotMutate` | PASS |
| **T6 (logic)** | Challenge page → click/human-type return **429 `manual_intervention`**, navigation allowed, `clear-intervention` false until page clean then true, password field → **403 `credential_field_focused`** | `checkpointGuardBlocksInputButAllowsNavigation` | PASS |
| **T7 (logic)** | Budget 3 → 4th click **429 `action_budget_exhausted`** with Retry-After > 0 | `actionBudgetReturns429WithRetryAfter` | PASS |
| — | Humanized click/type/scroll seeded → identical steps; reel steps 7–13 | `humanizedInputIsSeededAndDeterministic` | PASS |
| — | `/media` audio-first ordering; `media/download` returns fileRef + bytes | `mediaIsAudioFirstAndDownloadReturnsFileRef` | PASS |
| **T5 (logic wiring)** | `/evaluate` passes normal result; 300 KB result → **413 `payload_too_large`**; file/push + file/pull chunking | `evaluateCapsResultSizeAndFilesChunk` | PASS |
| — | `/metrics` includes rate snapshot + recent_commands log | `metricsEndpointIncludesRateAndCommandLog` | PASS |

Full test source: `android/app/src/test/java/com/gfbrowser/CoreLogicTest.kt`.
Test report artifact: `android-test-reports` on run 49343867131.

---

## Part B — Device-only acceptance tests (PENDING on the OPPO A6x 5G)

Nothing below has been run on hardware yet. Each item lists the exact steps so you (or I, once an emulator/device is attached) can fill in real output.

| # | Test | Status | How to run |
|---|---|---|---|
| 1 | Normal browsing: IG/YT/Gmail web + 4 tabs + 15-min scroll — no crash/ANR | ⏳ DEVICE-PENDING | On the phone, open 4 harmless tabs and browse 15 min; record visible crashes/ANRs. Deeper diagnostics remain pending without authorized instrumentation. |
| 2 | IG login persists across app restart | ⏳ DEVICE-PENDING | log into m.instagram.com → force-stop → reopen → still logged in |
| 3 | GF Mode OFF → port closed + WS disconnected | ⏳ DEVICE-PENDING | Use the separate relay and the user-run phone checklist; a phone-side listener scan remains pending unless a safe user-operated method is available. |
| 4 | Agent chain over relay: health → human/scroll → screenshot → media → media/download | ⏳ DEVICE-PENDING | point Settings → Relay at your WSS relay, send the 5 ops |
| 5 | 40-char humanized typing lands exactly (verified via `/snapshot`) | ⏳ DEVICE-PENDING | `POST /human/type {"selector":"input","text":"<40 chars>"}` → `GET /snapshot` text matches |
| 6 | Checkpoint fixture → 429s, clear-intervention false until clean | ✅ logic verified (unit) · ⏳ UI-device re-run pending | load a captcha-like fixture page |
| 7 | Burst 300 → 429 + Retry-After | ✅ logic verified (unit) · ⏳ over HTTP pending | `for i in $(seq 300); do curl -s -o /dev/null -w "%{http_code}\n" -X POST .../click; done` |
| 8 | Kartoot Panel shows each test-4 command with correct label; PAUSE halts mid-burst | ⏳ DEVICE-PENDING | watch GF Activity tab during burst → tap PAUSE GF → 423 responses |
| 9 | Battery: screen off, GF idle, 30-min soak → service + WS heartbeat, RAM stable | ⏳ DEVICE-PENDING | Use user-operated Android battery/memory screens where available and isolated-relay heartbeat timestamps; do not infer a pass from the emulator. |
| 10 | Backup/restore IG login (do not wipe app data) | ⏳ DEVICE-PENDING | Do not clear app data or uninstall. Active WebView-profile restore is not implemented; test only disposable fixture data until a real restore exists. |

> Honest status: **Part A is real, automated, reproducible evidence** (17/17 pass on CI, commit 500fcb1). **Part B requires the physical device** — it is not faked, not simulated, and not claimed.

---

## Part C — Performance targets (to be measured on device)

| Metric | Target | Sandbox | Device |
|---|---|---|---|
| Cold app start | < 2.5 s | n/a | ⏳ |
| m.instagram.com load | < 4 s on decent WiFi | n/a | ⏳ |
| Warm agent click/type round-trip | < 500 ms local | n/a | ⏳ |
| Idle RAM with 4 tabs | < 400 MB | n/a | ⏳ (in-app state card shows live RAM) |
| 30-min leak | stable | n/a | ⏳ |

The app already surfaces live `battery_percent`, `ram_used_mb`, `tab_count` on `/health` and the state card, so the device measurements drop straight into this table.

---

## Part D — Known limitations (unchanged from README §8)

- Device-only tests pending (see Part B).
- Historical v1.0 note (obsolete for v1.2): the current branch includes an experimental, default-off local-socket CDP keyboard mode; see `CDP_INPUT_SECURITY.md`. Debuggable builds may expose debugging automatically and are not safe for personal accounts.
- Screencast = JPEG frame polling at ≤ 2 fps; no continuous video stream.
- Instagram story upload needs the in-app file picker path; DRM/blob-only media download out of MVP scope.
- Phase-2 custom Chromium engine: `EngineBridge` is the swap seam — one new implementation, zero changes to CommandLayer/HttpApi/RelayClient/UI.
