# GF Browser (Android) — v1.0-mvp

Two-in-one browser for Android 15 (arm64): a **normal daily-driver browser** + a hidden **GF Layer** that lets an AI agent drive it.

- **GF Mode OFF (default):** no TCP listener, no relay, no notification — zero agent surface. Normal browsing only.
- **GF Mode ON:** loopback REST `http://127.0.0.1:8787` + optional outbound WSS relay + foreground notification + the **Kartoot Panel** (GF Activity tab) where you watch every action and can hit **PAUSE GF** instantly.

No analytics, no telemetry, no ads, no stealth/fingerprint spoofing, no CAPTCHA bypass. Humanization is *pacing only*.

---

## 1. Install (OPPO A6x 5G / ColorOS 15)

1. Download `gf-browser-1.0-mvp-debug.apk` (Artifacts from the latest CI run `android-build-and-test`, or `deliverables/gf-browser/`).
2. Allow "Install unknown apps" → open APK → Install. (~7 MB, arm64 only, minSdk 26.)
3. Open **GF Browser** → first launch shows the **Setup checklist** (4 steps) → do them once:

| Step | What | Why (ColorOS 15) |
|---|---|---|
| 1 | Battery → **Unrestricted** | ColorOS kills backgrounded apps fast |
| 2 | **Autostart ON** | service must be allowed to restart itself |
| 3 | **Don't optimize** (app info → battery) | prevents doze kill |
| 4 | **Lock in recents** (swipe up → lock icon) | prevents task-swipe kill |

The checklist buttons deep-link to the closest system/ColorOS pages and fall back to App Info if an OEM page doesn't exist on your build.

## 2. Daily use

- Bottom bar: **back · forward · address bar · refresh · tabs**; smart input (`example.com` → `https://example.com`, non-URL text → Google search).
- Tabs strip (up to 8), session tabs restored on relaunch.
- Bottom nav: **Browse / GF Activity / Settings**.
- Cookies/localStorage/IndexedDB are persistent (app-private WebView profile) — Instagram login survives app restart.

## 3. GF Mode (agent control)

Settings → **GF Mode** switch ON. Then from a terminal on the device or via the relay:

```bash
# health (no auth)
curl http://127.0.0.1:8787/health

# authenticated
TOKEN=$(... Settings → Copy master token ...)
curl -H "Authorization: Bearer $TOKEN" http://127.0.0.1:8787/v1/profiles/default/tabs

# humanized click, then screenshot
curl -X POST -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"selector":"button[type=submit]","seed":42}' \
  http://127.0.0.1:8787/v1/profiles/default/human/click
```

- **Scoped tokens** (Settings → Issue scoped token) — `abp_…`, shown once, stored only as SHA-256 fingerprint.
- **Relay** (Settings → Relay): paste `wss://…` URL + HMAC shared secret → device dials out with backoff and 30 s heartbeat. Envelope: `HMAC(key,"id|ts|op|argsJson")` → see `API.md`.
- **PAUSE GF** (GF Activity tab): every agent route instantly returns `423 paused_by_user`; page keeps your manual browsing unaffected.
- **GF OFF**: closes listener + WS, stops foreground service — privacy pass.

Full contract with example JSON: [`API.md`](API.md).

## 4. Kartoot Panel (GF Activity tab)

- **Activity feed** — one row per agent command, timestamped, filter All/Navigation/Media/Errors.
- **Live view strip** — last 3 screenshots as thumbnails (tap → fullscreen), refreshed at 1 fps while GF Mode ON.
- **Current state card** — title/URL, GF Mode, relay/API status, battery, RAM, tab count.
- **Panic controls** — **PAUSE GF**, **GF OFF**, **Clear log**.
- **Today's recap** — actions, sites, screenshots, media.

## 5. Backup (`.abb`)

Settings → **Export encrypted backup** → `GF_SHARE/backups/gf-backup-<ts>.abb` (AES-256-GCM + SHA-256 manifest, byte-compatible with the Python `agent_browser/backup.py` format). **Restore latest backup** verifies every hash, then swaps the profile dir atomically.

## 6. Build from source

```bash
cd android
# needs JDK 17+, Android SDK platform 35 + build-tools 35.0.0
echo "sdk.dir=/path/to/android-sdk" > local.properties
gradle wrapper --gradle-version 8.9   # once
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

- CI: `.github/workflows/android-ci.yml` — runs 17 JVM unit tests (pure-Kotlin command layer, no Android deps) + builds the APK (`releaseLike` signing config from the in-repo keystore `app/keystore/gf-debug.jks` so logins survive rebuilds).
- Unit tests cover: rate limiter, HMAC envelope, scoped tokens, URL policy, intervention detection, seeded Bezier/humanizer determinism, `.abb` round-trip + tamper rejection, metrics percentiles, and the full CommandLayer contract (health/auth/mode gate/pause, read-only scope, checkpoint guard, budget 429, humanized input, audio-first media, evaluate cap, file chunking).

## 7. Architecture

```
ui/        MainActivity (browser + Kartoot + settings), SetupActivity (ColorOS checklist)
service/   GfModeService (foreground dataSync notification, refcounted 10-min wakelock), PauseReceiver
web/       WebViewEngine implements EngineBridge — tabs, JS bridge, touch injection, screenshots, media, downloads
net/       HttpApi (loopback HTTP/1.1, loopback-only + Host check + Bearer auth), RelayClient (OkHttp WSS)
core/      Pure Kotlin: CommandLayer (single dispatcher), RateLimiter, AccessStore, Intervention,
           Humanize (Bezier + seeded RNG), Hmac, Backup (AES-256-GCM .abb), Metrics, ActivityLog, StateStore
```

**Engine swap plan (Phase 2):** everything agent-facing talks to `EngineBridge` (evaluate, goto, click/type, touch/wheel, elementBox, screenshot, mediaList, tab ops, file push/pull). Swapping WebView for a lean custom Chromium over CDP = one new `EngineBridge` implementation; `CommandLayer`, `HttpApi`, `RelayClient`, and the whole UI stay untouched.

## 8. Known limitations (honest)

- **Device-only acceptance tests not run yet** — see `GF_BROWSER_ACCEPTANCE.md`: IG login-persist, ColorOS 30-min battery soak, real relay over Supabase, port-scan privacy pass, and the m.instagram.com login/feed/reel/story flow need the physical OPPO device.
- WebView is Chromium-based; `setWebContentsDebuggingEnabled(true)` is on, and the engine talks to the page via the in-app JS bridge (`SnapshotScripts`, `GFBridge`), not raw CDP sockets (WebView doesn't expose a local CDP port to apps).
- Story upload on IG requires a real file chooser interaction (`<input type=file>`); handled via in-app picker + `file/push`. Verify on device.
- Screencast is JPEG-frame polling (`fps ≤ 2`), not a video stream.
- Downloading media relies on cookie-aware `fetch` inside the page context — DRM/blob-only streams are outside MVP scope.

## 9. Version

`1.0-mvp` · engine `webview-cdp` · package `com.gfbrowser` · tag `v1.0-mvp`.
