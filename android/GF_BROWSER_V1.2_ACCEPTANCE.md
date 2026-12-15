# GF Browser 1.2 — acceptance and evidence

**Status: work in progress, not a verified production release.** Real-relay verification: **PENDING (user-run)**. No access was taken to the user's phone or production relay. The private release signer and the installed phone's certificate/lineage have not been verified. Do not uninstall the existing app or clear its data. Do not use old or new public-key debug APKs with personal accounts.

## Last completed code baseline at documentation time

[CI run 49523818563](https://github.com/deepsilence10161-source/Fast-and-advanced-browser-/actions/runs/49523818563) tested commit `b30b4aaf81e5b3300e04e4b2d7412a022a0a59e7`:

- Build and **53 JVM tests passed**, zero failures or skips. Nine Python probe tests and a manual-harness synthetic self-test passed.
- Android API 35 and 36 emulator jobs passed on Google Play `user` images. They used a non-debuggable, release-like APK signed with a **public test key**, not a private production signer. The test installed over the earlier 1.1 test APK and authenticated with its previous test token; it did not inspect the release app's encrypted preference contents or establish every data-migration property.
- For both emulators, the test observed a DevTools positive control on the old debuggable test APK, then tested closure before opt-in, after CDP keys, on opt-out and with GF OFF. Native Enter and experimental CDP Enter were observed as `isTrusted=true` in the local fixture; CDP was also checked in an offline ProseMirror editor. Text insertion is `execCommand`, **not** CDP `Input.insertText`. These observations do not prove an already-attached debugger is disconnected or establish behavior on a real phone.
- Both emulator runs checked an actual touch swipe, a GPU canvas in a PixelCopy screenshot, 40-character input, a local media download and subsequent file pull, credential-target rejection, pause response and GF-OFF listener closure. Both observed a partial wake lock while a test command ran and its release at idle; that is not a battery soak. These are controlled fixtures, not Instagram, an OEM device or an external relay.
- The isolated fake-device TLS relay test and the 20-step manual-harness synthetic self-test passed. The harness self-test also rejects a wrong heartbeat/fixture and clears a prior PASS. A synthetic device is **not Android** and is not a real-relay test.

A later source revision may contain additional changes: inspect the CI run for the **exact commit** before treating those changes as tested. Emulator jobs can be skipped when the CI test-signing secret is absent; skipped does not mean passed. Earlier run `49519641210` failed both wake-lock probes; the test searched historical entries as well as live locks and could therefore report a released lock as held. The corrected probe passed both emulators in `49523818563`. Run `49521590079` passed API 35 but failed API 36 during address navigation; both passed after Enter handling was hardened, although the earlier failure's root cause is not conclusively established.

## Requested acceptance matrix

| Requirement | Honest status |
|---|---|
| Four-tab real browsing, IG/YT/Gmail, 15 minutes without crash/ANR | **PENDING** on the user's OPPO/ColorOS device. Small local fixture and tab tests passed on emulators. |
| Instagram login survives restart | **PENDING**. Do not provide passwords or OTP to the agent. |
| GF OFF: listener closed and relay disconnected | Listener closure tested on both disposable emulators; **physical-phone and real-relay disconnection pending**. Startup auto-bootstrap may make an HTTPS lookup while GF is OFF. |
| Real relay: health → scroll → screenshot → media → download | **PENDING (user-run)** using an isolated test relay and key, not production. JVM WSS/mock-server and fake-device results are narrower. |
| 40-character typing, editor and keyboard | Plain, contenteditable, offline ProseMirror and Enter tested on emulator fixtures; **phone and actual app/site pending**. |
| Challenge and credential guard | JVM/fixture coverage only; detection is best-effort, not CAPTCHA bypass or a confidentiality guarantee. A real-phone isolated-fixture run remains pending. |
| 300-command action budget | Small-limit JVM logic tested; 300 distinct commands on the phone/relay remain pending. |
| Activity panel and instant mid-burst pause | Panel/423 tested on emulators; exact mid-burst timing and all activity labels on the real phone remain pending. Already-started effects cannot be retracted. |
| 30-minute screen-off, battery and memory soak | **PENDING** on physical device and test relay. Foreground service behavior varies by OEM. |
| Encrypted backup → restore logged-in WebView | **NOT IMPLEMENTED / PENDING**. Archive authentication is tested; active WebView profile/cookies are not restored. Do not wipe app data to test this. |

## Observed timing — emulator only

| `b30b4aa` | API 35 p50 | API 36 p50 |
|---|---:|---:|
| Warm screenshot, local fixture (10 samples) | 25.303 ms | 27.236 ms |
| Local health HTTP round-trip (30 samples) | 1.1905 ms | 1.270 ms |
| Health command dispatch (30 samples) | 0.013 ms | 0.017 ms |

These measurements exclude a real phone and real relay and do not establish click/type latency, Instagram load time, battery consumption, or a snapshot-cache speedup (`snapshot_cache_hit_ms` was not measured). The fake-device relay's five-operation p50 was 0.293 ms and its 30-operation batch took 3.933 ms; neither measures the Android app or an external network.

## Security and scope notes

- Experimental CDP is default-off, process-local opt-in, and unavailable on debuggable app builds or non-`user` Android builds. Enabling it temporarily exposes debugging for **all** WebViews in the process. See `CDP_INPUT_SECURITY.md`; never infer that a debug APK is safe for private accounts.
- Screenshots, page text, arbitrary JavaScript, media and authorized agent notes can expose sensitive data. The relay also receives the active page's full URL/title in heartbeats as soon as it connects; a TLS-terminating tunnel can see these values. Credential-field guards and the site allowlist are not confidentiality or network isolation boundaries. The full agent can request HTTP(S) media; trust the agent and its relay.
- New media downloads are bounded and stored privately; cross-origin redirects do not receive the originating site's cookies, insecure downgrades and blob downloads are blocked. Some sites may not download successfully. PixelCopy can omit protected/video surfaces or include visible overlays.
- While the foreground service is running, the partial wake-lock policy is intended to cover tracked active commands only and includes a safety timeout. The app can restore GF Mode and restart agent channels during process initialization without explicitly starting the service. Notification and wake-lock coverage after process restart are therefore not guaranteed; there is no real-device battery or service-survival result yet.
- File-chooser uploads, active WebView-profile restore, last-tab restoration, complete bookmarks/history UI and all original browser features are not established. The APK contains no bundled native libraries, so `abiFilters` alone does not establish an arm64-only artifact.

## User-run next step

Once a signer-compatible and appropriately secured APK is verified, follow `GF_PHONE_RELAY_VERIFICATION_HI.md` sequentially with a separate test relay/key and inert pages. The current guide distinguishes B's fixture origin, passive WebSocket monitoring and the separate positive-controlled ADB listener probe; a synthetic harness result is not a phone or production-relay result. Share only sanitized PASS/FAIL results; never send relay URLs, keys, tokens, screenshots or account data. Production relay configuration must not be changed for this test.
