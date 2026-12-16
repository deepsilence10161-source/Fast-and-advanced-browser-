# GF Browser — Agent API Contract

> **v1.2.1 / P0 candidate:** live-frame, snapshot-delta, input and signing details are in [P0_LIVE_SIGNING.md](P0_LIVE_SIGNING.md). Real-relay verification: PENDING (user-run). Treat emulator/JVM evidence separately from a physical device. Never publish credentials or private relay addresses.

> **Safety and implementation note:** this document describes the MVP contract, not a security certification. Password/OTP typing checks are best-effort; screenshots, page text and arbitrary JavaScript evaluation can still expose sensitive information. Connect only a trusted agent and do not rely on this browser to keep credentials hidden from an authorized agent. File-chooser uploads and WebView cookie/profile export or cross-install login restore are not implemented. Physical-device and relay tests remain pending.

Two transports, one command layer (`com.gfbrowser.core.CommandLayer`):

| Channel | Direction | Endpoint |
|---|---|---|
| **Primary** — outbound WebSocket relay | device → Supabase Edge Function relay | `wss://<relay>/device` |
| **Secondary** — local REST | loopback only | `http://127.0.0.1:8787` |

GF Mode OFF closes the loopback listener and requests relay disconnection; a previously started operation may already have had an effect. When auto relay bootstrap is configured, a startup HTTPS configuration lookup may occur even while GF is OFF; it does not open a WebSocket. Physical-phone behavior remains to be tested.

---

## 1. Auth

- Header: `Authorization: Bearer <token>` (constant-time compare).
- `GET /health` is the only unauthenticated route (minimal payload).
- **Master token** (`gf_…`): generated once on first launch, shown only in-app (Settings → Copy). Never stored in logs, never sent to a relay.
- **Scoped tokens** (`abp_…`): issued via `POST /v1/access {label, scope, ttlHours}`. Only the SHA-256 fingerprint is stored; the raw token is shown **once**. `scope: "read"` allows the documented read-only profile routes and metrics; `/v1/access` management/listing is master-only.
- **Password/OTP typing guard** → `/type` and `/human/type` check for a focused or targeted credential field and return `403 {reason:"credential_field_focused"}` when detected. Detection is best-effort; screenshots and `/evaluate` can still expose page data.
- **Checkpoint guard** — CAPTCHA / login-wall / 2FA markers detected on the page → `state.intervention=true`; click/type/human-\* return `429 {error:"rate_limited", reason:"manual_intervention"}`, navigation stays allowed; `POST /clear-intervention` returns `true` **only if the page is clean**.
- **Action budget** — 240 actions / 60 s sliding window → `429` + `Retry-After` header. An authorized `stop` remains available even when this budget is exhausted.
- **PAUSE GF** → protected profile command routes return `423 {error:"paused", reason:"paused_by_user"}` until resumed.

---

## 2. REST routes

Base prefix: `/v1/profiles/default`. JSON in/out, UTF-8.

### Health & control

| Method | Path | Body | Response |
|---|---|---|---|
| GET | `/health` | — | `{status, app_version, engine, battery_percent, ram_used_mb, tab_count, gf_mode, paused, intervention}` |
| GET | `/v1/metrics` | — | `{latency:{endpoint:{count,min_ms,median_ms,p95_ms,max_ms}}, total_egress_bytes, action_count, rate:{limit,remaining,window_seconds}, recent_commands}` |
| GET | `/v1/access` | — | Master only; `{tokens:[{label,scope,prefix,created_at,expires_at,expired}]}` |
| POST | `/v1/access` | `{label, scope: "full"\|"read", ttlHours}` | `{token:"abp_…", label, scope, expires_at}` — token shown ONCE |
| POST | `/v1/access/revoke` | `{token}` | `{revoked:true\|false}` |

### Profile routes (`/v1/profiles/default/...`)

| Method | Path | Body / Query | Notes |
|---|---|---|---|
| GET | `/health` | — | profile health: `{profile, app_version, engine, gf_mode, paused, url, title, tabs, battery_percent, ram_used_mb}` |
| GET | `/tabs` | — | `{tabs:[{id,title,url,active}], active, limit}`; limit 5 or 8 from memory state |
| POST | `/tabs` | `{action:"open"\|"close"\|"focus", url?, name?, tab_id?}` | opens a tab |
| POST | `/goto` | `{url, wait:"load"\|"networkidle"\|"commit", timeoutMs?}` | http/https/about:blank only; `javascript:`/`file://`/`user:pass@` rejected |
| POST | `/back` `/forward` `/reload` `/stop` | — | `{url,status,title}` |
| POST | `/click` | `{selector?\|x?,y?}` | CSS px coordinates |
| POST | `/type` | `{selector, text, perKeyDelayMs?, clear?}` | 403 when password/OTP focused |
| POST | `/scroll` | `{dy, dx?, smooth?}` | returns scroll position |
| POST | `/keyboard` | `{key}` | Enter, Tab, Backspace, Escape, ArrowDown…; response includes `input_backend` |
| POST | `/select` | `{selector, values:[…]}` | `<select>` / multi-select |
| POST | `/check` | `{selector, checked?}` | checkbox / radio |
| POST | `/hover` | `{selector}` | mouseover |
| POST | `/human/click` | `{selector?\|x?,y?, seed?}` | Seeded path/pacing and touch hold; mobile pre-touch moves are pacing only, not a visible mouse cursor |
| POST | `/human/type` | `{selector, text, perKeyDelayMs?, seed?}` | 55–135 ms per key default |
| POST | `/human/scroll` | `{kind:"reel"\|"wheel", direction:1\|-1, seed?}` | reel = touch swipe with variable steps + dwell; wheel = wheel delta steps |
| POST | `/screenshot` | `{fullPage?, quality?, maxWidth?, format?}` | JPEG base64 (default 720px wide, q=75) |
| GET | `/snapshot` | `?max_nodes=` | Full snapshot with `snapshot_id`, document-scoped `element_id`, best-effort unique selector, boxes and safety metadata |
| POST | `/snapshot_delta` | `{base_snapshot_id, max_nodes?}` | Changed/added/removed records; stale baseline or changed limit returns a full reset |
| GET | `/console` | `?limit=` | `{entries:[{ts,level,text}]}` |
| GET | `/errors` | `?limit=` | `{entries:[{ts,message,source,line}]}` |
| GET | `/dialogs` | `?limit=` | `{entries:[{ts,type,message,handled}]}` |
| POST | `/evaluate` | `{js}` | timeout 10 s; result > 256 KB → 413 |
| GET | `/network` | — | Last 100 volatile, salted hashes of origins and paths; method/scheme/time/main-frame only, without raw URL, query, headers or body |
| GET | `/media` | — | `{media:[{url,content_type,kind,source}]}` — **audio-first ordering** |
| POST | `/media/download` | `{url?\|index?, maxBytes?, filename?}` | Cookie-free HTTP(S) fetch to app-private storage; returns `file_ref`, `display_name`, `bytes`, `sha256` and `content_type` |
| POST | `/screencast` | `{stream?, durationMs?, fps?, quality?, maxWidth?}` | Default/false: legacy batch ≤2 fps. `stream:true`: WebSocket-only incremental frames; see P0 guide. HTTP live requests fail explicitly. |
| GET | `/downloads` | — | In-memory recent entries including `file_ref`, `display_name`, `bytes`, `content_type`, and `completed_at_ms` |
| POST | `/file/push` | `{fileRef, chunk(base64 ≤1MB), offset}` | `{written}` |
| POST | `/file/pull` | `{fileRef, offset?, length?≤1MB}` | `{file_ref, offset, bytes, total_bytes, chunk_b64, eof}`; new `gf-dl-…` media refs can be pulled |
| GET | `/intervention` | — | `{required, markers}` |
| POST | `/clear-intervention` | — | `{cleared:true\|false, markers}` |
| POST | `/activity/note` | `{text}` | agent narrates into the Kartoot feed |
| POST | `/upload` | — | desktop file-chooser upload is not implemented; `file/push` stores a file but does not attach it to a web form |

### Download, interruption, and metrics limits

- Media downloads stream to private files with a **1–52,428,800 byte** `maxBytes` limit; the app attempts to delete oversized and partial files when the transfer fails. Blob/DRM media is unsupported. Up to five redirects are followed manually; the app no longer extracts WebView cookies for these downloads, and HTTPS-to-HTTP redirects are blocked. Authenticated downloads or sites/CDNs requiring cookies or Referer may consequently fail. Normal WebView site requests still use WebView's own cookie store. Previously saved files are not deleted; old download references were not guaranteed pullable.
- GF OFF or PAUSE requests best-effort cancellation of agent media calls and interrupts multi-step typing/gestures. An already dispatched input, in-flight network request, WebView script, or frame cannot be retracted. This is not an instantaneous, all-operations cancellation guarantee; never automatically retry an ambiguous operation.
- Egress metrics count UTF-8 **HTTP response-body bytes after flush** and WebSocket payload bytes accepted into OkHttp's send queue. They exclude headers, framing, TLS/network overhead, failed/partial writes and proof of delivery; the current metrics response itself appears only in a later snapshot. Unknown paths collapse into `OTHER` rather than being retained as metric keys. Counts reset with the process. Latencies are in-process dispatch timings, not end-to-end phone or relay timings.
- While the foreground service is running, authenticated commands notify it of active work; a partial wake lock is requested only while at least one tracked command runs, with a ten-minute safety timeout. The app can restore GF Mode and restart agent channels during process initialization without explicitly starting that service; its notification, wake-lock coverage and survival after process restart are not guaranteed. This is not a battery result. A startup bootstrap fetch can occur with GF OFF as described below.

### Example — humanized click + screenshot

```json
POST /v1/profiles/default/human/click
{"selector":"button[type=submit]","seed":42}
→ 200 {"ok":true,"humanized":true,"steps":14}
```

```json
POST /v1/profiles/default/screenshot
{"quality":70,"maxWidth":720}
→ 200 {"mime":"image/jpeg","quality":70,"max_width":720,"bytes":48213,"image_b64":"/9j/4AAQ..."}
```

### Error envelope

```json
{"error":"rate_limited","detail":"Action budget exhausted (240 actions / 60s). Retry after 12s.","reason":"action_budget_exhausted","retry_after":12}
```

| Status | error | When |
|---|---|---|
| 400 | `bad_request` | missing/invalid field |
| 401 | `unauthorized` | no/invalid Bearer token |
| 403 | `forbidden` | read token on mutating route; credential field focused |
| 404 | `not_found` | unknown route / selector not found |
| 413 | `payload_too_large` | evaluate result > 256 KB; chunk > 1 MB |
| 423 | `paused` | GF paused by user |
| 429 | `rate_limited` | budget exhausted (`retry_after`) or checkpoint (`manual_intervention`) |
| 502/503 | `upstream_error` / `unavailable` | page error / GF Mode OFF |

---

## 3. WebSocket relay envelope (primary channel)

HMAC-SHA256 over the **exact UTF-8 bytes** `id|ts|op|argsJson`; `sig` is lowercase hex. Prefer `args` as a JSON **string** and sign that exact string. Legacy object-form `args` is accepted only if the sender signs the Android `JSONObject.toString()` representation; object serialization is not a cross-language canonical form, so use strings for reliable interoperability. Omitted or null `args` signs as `{}`. `id` and `op` must be nonempty, at most 256 characters, and must not contain `|`. The following illustrative signature is not valid:

```json
{"id":"c-0001","ts":1765700000000,"op":"goto","args":"{\"url\":\"https://example.org/\"}","sig":"<hex HMAC>"}
```

The reply is not the old documentation's `{ok:...}` envelope. It is:

```json
{"type":"response","id":"c-0001","status":200,"result":{"url":"https://example.org/"}}
{"type":"response","id":"c-0002","status":429,"error":"rate_limited","detail":"...","reason":"manual_intervention","retry_after":5}
```

`op` supports existing shorthands including `health`, `tabs`, `snapshot`, `snapshot_delta`, `media`, `screenshot`, `goto`, `click`, `type`, `scroll`, `human_click`, `human_type`, `human_scroll`, `evaluate` and `screencast`. The additive names `keyboard`, `media_download`, `clear_intervention` and `activity_note` are mapped explicitly. A complete `METHOD /v1/profiles/default/path` is also accepted. The timestamp must be within ±5 minutes; a bad signature or timestamp receives 401. A signed `pong` is accepted; a signed `heartbeat` is sent immediately on connection and every 30 seconds. In 1.2.1 it contains the active **origin only** in `url`, an empty `title`, and the tab count (or `about:blank` when no valid HTTP(S) origin exists). Earlier 1.2 builds sent the full URL and title. Origin-only heartbeat does not prove which page is open, and can affect existing relay consumers. HMAC authenticates data but does not hide it from the relay. Authorized `/tabs`, `/snapshot`, `/evaluate`, screenshots, and page responses can still reveal sensitive data. Use an inert fixture, check its exact location before capture, and keep real-relay interoperability PENDING until user-tested.

For successful relay `health`, `tabs`, `evaluate`, and `screenshot` replies, optional `timing` uses the device's monotonic clock, in milliseconds:

- `received_to_processing_start_ms`: complete-text OkHttp `onMessage` entry to the dedicated background acceptance worker; includes its bounded inbox and scheduling wait.
- `processing_start_to_accepted_ms`: worker start through signature verification, JSON parsing and routing to immediately before successful command-queue insertion.
- `received_to_accepted_ms`: sum of the two above, segment **(a)**.
- `accepted_to_dequeued_ms`: residence until a ready lane is selected, including ordering, capacity and scheduler waits.
- `dequeued_to_operation_start_ms`: lane selection through remaining authorization/routing to intended handler/engine invocation; may include worker scheduling and necessary WebView-thread waits.
- `accepted_to_operation_start_ms`: sum of those last two, segment **(b)**. It is **not** pure thread-hop time.
- `received_to_operation_start_ms`: existing **raw** field, equal to **(a)+(b)**; the boundary is unchanged. For health, start is handler entry. WebView work may subsequently switch to Android's main thread.
- `scheduler_queue_wait_ms`: acceptance to ready-lane selection; it overlaps the accepted-to-start interval and is **not** additive to it.
- `snapshot_barrier_wait_ms`: conservative credit only for a direct same-tab snapshot blocker while a page slot was otherwise free; indirect effects are not credited. `received_to_operation_start_excluding_barrier_ms` subtracts only this credit from raw dispatch. `received_to_operation_start_excluding_scheduler_queue_ms` is another diagnostic. For the P0 idle-tab SLA use sequential single-command receive-to-start excluding registered predecessor wait; report burst throughput separately. Do not subtract barrier and predecessor credits twice.
- `screenshot_capture_to_pixels_ms` is operation-start to secured pixels, including any full-page scroll/restoration; `screenshot_jpeg_encode_ms` is measured encoding time. `screenshot_coalesced` identifies shared captures. Process-relative receive/start/pixels offsets allow ordering checks between commands without a wall-clock timestamp.
- `operation_execution_ms`: invocation through return, excluding reply serialization/transmission. `receive_callback_on_main_thread` and `acceptance_worker_on_main_thread` are thread controls. The client fails closed if either callback/acceptance worker is on the main Looper.

Network time and byte arrival before the complete-message callback are excluded. `/v1/metrics` provides bounded `relay_timing` summaries for raw and adjusted dispatch, receive-to-accepted, queue/barrier, accepted-to-start, dequeue-to-start and execution (count/p50/nearest-rank p95/max); older `latency` and `dispatch_samples_ms` are different measurements. Failures before operation start have no sample. Batch end-to-end totals are separate; raw dispatch includes all ordering and queue waits. See `GF_PERFORMANCE_TESTING.md` for the different workloads and limitations.

The ordinary JSON path uses reflection-free kotlinx JSON trees and forwards the exact decoded signed `args` string to HMAC and, only after verification, parsing. No signed string is reserialized. Legacy object `args` still uses the old Android `JSONObject` representation before verification; old Android `org.json` syntax/coercion is retained as a slower compatibility path. To bound parser exhaustion, nesting above 128 levels is now rejected. The outer text frame is limited to 2,000,000 UTF-16 code units; the dedicated inbound inbox has 64 frames and a 4,000,000-code-unit queued budget. An oversized frame or inbox overflow closes the connection rather than silently discarding an unauthenticated frame; outcomes without a reply are ambiguous. These new bounds may affect extreme legacy clients.

**P0 live frames:** With `stream:true`, the phone emits individual `screencast_frame` messages for the request ID before its final response. A relay and agent must explicitly forward/consume those messages as they arrive; socket enqueue alone is not proof of receipt. The legacy no-stream response still batches frames. See [P0_LIVE_SIGNING.md](P0_LIVE_SIGNING.md) for bounds, metrics and limitations; production-relay interoperability remains PENDING.

**Ordering and queue safety:** relay and loopback HTTP share a bounded 64-entry scheduler with fast and slow lanes. Ready work on different tabs can overlap (at most two page slots, at most one slow slot); global health can bypass page work. Same-tab page operations retain admission order. A screenshot releases its tab barrier only after pixels are secured and any full-page scroll is confirmed restored, before JPEG encoding. Consecutive compatible screenshots admitted *before* pixels are secured may share one capture; a later request gets a new capture. At most two physical snapshot pipelines, including native activity-panel previews, can retain pixels through encoding, without holding the same-tab barrier once pixels are secured. A non-cooperative timed-out pipeline retains its memory permit until it actually terminates. Screencast and native preview frames acquire individual snapshot barriers. Replies can arrive out of order; match them by ID. Tab open/close/focus waits for prior page work; an implicit-target command arriving while such a control is pending is rejected rather than guessed.

Page routes accept an optional `tab_id` (or body `tabId`); GET routes may use query `tab_id`. Without one, the active tab is bound at admission. An unknown/background-unloaded target fails rather than falling back; input and PixelCopy require the visible active view. Global health is cached; before guarded input the bound page is checked for known intervention markers, and an unavailable safety read fails closed. Detection is heuristic and cannot identify every challenge. Background-tab intervention reads do not clear the visible tab's guard. A detected user touch, navigation or visible-view change interrupts full-page capture and prevents posting a new restoration into the changed view; an already dispatched WebView script cannot be retracted. A successful PixelCopy invalidated only by scroll or geometry movement in the same guarded visible context may be retried up to three times within the existing capture deadline; page actions and changed contexts are never retried. The process-local screenshot deadline is nominally 2 seconds and can be delayed by OS scheduling. If timeout/cancellation leaves full-page scroll restoration unconfirmed, the affected tab and tab controls fail closed with `screenshot_cleanup_pending_not_started` until restoration is confirmed; if it cannot be confirmed, restart the app process and re-check page state manually. A `screenshot_timeout` or `screenshot_restore_failed` capture may already have scrolled; it is not a no-effects guarantee. Full-page stitching is best-effort from the current scroll position, capped at 12 viewports and the capture deadline; it can time out or omit content above the starting position and is not a full-document fidelity guarantee.

**Capture memory limits:** Across the process, requested dimensions of in-flight PixelCopy destinations, retained viewport frames and stitched bitmaps share a maximum of **12,582,912 pixels** (nominally 48 MiB of ARGB_8888 pixels), with each bitmap side limited to 16,384 pixels. The stitched destination is counted in addition to retained frames. If the budget is unavailable, a screenshot fails with 503 `screenshot_memory_limit`; it is not silently truncated to fit. Bitmap allocation failure returns `screenshot_allocation_failed` when recoverable, and an individual JPEG over 8 MiB returns `screenshot_output_limit`. An over-budget full-page capture may already have scrolled: the usual restoration and fail-closed quarantine apply. After cancellation the pixel reservation remains until the PixelCopy callback can safely recycle its bitmap; a callback that never arrives can reduce available budget until process restart. Best-effort screencast/preview frames can stop early when capture fails.

These are bounds on *requested capture pixels* and an individual encoded JPEG, not on Android bitmap row padding, allocator/encoder scratch space, WebView/GPU buffers, Base64 strings, accumulated screencast/transport responses, or total app memory. They cannot guarantee that Android will not kill an app under memory pressure. Larger full-page captures can now fail even when a viewport capture succeeds; use a smaller `maxWidth` when appropriate.

The nominal execution budget is 30 s from admission (evaluate at most 10 s after it starts); a blocked queue is not a hard real-time deadline. Stop and PAUSE preempt queued work. `queue_full_not_started`, `queue_cancelled_not_started`, `queue_expired_not_started`, `queue_stopping_not_started`, `tab_change_pending_not_started`, `screenshot_cleanup_pending_not_started` and `replay_guard_full_not_started` assert that the command did **not** start. `result_unknown` and `duplicate_command` mean it may have run; a WebView script timeout also reports `result_unknown`; duplicate IDs are remembered only for a bounded time within a single client instance. Never retry an ambiguous action automatically, and do not retry 429, 423 or 403. A disconnected or partially executed command can still have changed a page; no exactly-once guarantee is made.

---

## 4. Kartoot Panel ↔ API mapping

| Panel element | Source |
|---|---|
| Activity feed row | Implemented actions generate timestamped rows; not every route produces one. New entries are persisted in Keystore-backed encrypted preferences; routine entries omit URL paths/queries, selectors, typed text and key values, but origins can still be sensitive. `/activity/note` text is visible in the app and transient memory; its notification is generic. Never send secrets in notes. An older plaintext `gf/activity.json`, if present, is retained unchanged, not securely erased; clearing the displayed feed does not erase that legacy file. |
| `GF paused by you` | `POST` any route → `423 paused_by_user`; feed row on PAUSE |
| Daily recap | `ActivityLog.todayRecap()` — actions, navigation, screenshots, media, sites visited |
| Live view strip | up to 3 thumbnails; attempted on the activity panel every 2 seconds; visible-window PixelCopy may be unavailable while the browser view is hidden |
| Current state card | `/health` + `/v1/metrics` + battery + RAM + tab count |
| Agent narration | `POST /activity/note {text}` |

---

## 5. Same-install session recovery and legacy archives

Only bounded tab IDs, titles, sanitized HTTP(S) URLs, active tab and navigation order are serialized. AES-256-GCM files in app-private storage use an installation-scoped Android Keystore key, separate random nonces and authenticated purposes. Two independent atomic ciphertext files provide a primary snapshot and a fallback current-URL/title list. When the primary is damaged, the app starts with an empty tab and offers the fallback list; it opens only addresses the user selects. If both files or the key are unavailable, no list can be offered and files are retained. Snapshot writes are asynchronous: a very sudden kill can lose recent changes.

User-info, **all query strings and fragments** are removed; some sensitive-looking or long opaque path segments are reduced to the origin. This is deliberate data minimization, so exact URLs (including YouTube `?v=` and searches) are not always recoverable. These heuristics cannot identify every secret hidden in a path or title. The metadata is encrypted at rest but is used transiently in memory. Neither a WebView `saveState` bundle nor form drafts, passwords, cookies, session tokens, DOM/JS state, POST bodies or WebView-profile files are intentionally serialized. The active tab reloads; inactive tabs load lazily and only a selected history entry is loaded. Forward/back history is best-effort URL navigation, not reconstruction of the original page state. URL reloads can themselves have site-side effects.

Same-install WebView handles its own cookie store; on Activity pause the app requests an asynchronous WebView cookie-store flush without reading, copying or exporting cookie values. `CookieManager.flush()` asks WebView to write cookies to its own persistent storage; it may affect session-cookie durability as well. It is best effort if the process dies before completion, not a guarantee for any login. A dummy persistent HttpOnly cookie is a narrower test than a real login. Session cookies, server revocation, site policies and updates can require manual re-login. Uninstall/app-data clear removes the app key and store. No cross-install recovery or P2 export is provided. The old `.abb` create/restore UI is disabled; legacy archives, if present, are not deleted or inspected. Never use them to export cookies. Authorized page APIs and `/activity/note` can still expose or store arbitrary sensitive text. The legacy activity JSON may remain plaintext; new activity entries use encrypted preferences. Credential-free app-wide plaintext memory cannot be guaranteed by Android/WebView.


## 6. v1.2 additions and restrictions

- Relay manual override accepts only valid `wss://` without authority credentials. A separately configured HTTPS bootstrap document contains exactly `{url, ts, sig}` and is verified with HMAC-SHA256 over `bootstrap|ts|relay_url|<exact WSS URL>`. `android/qa/write_bootstrap.py` reads both key and URL from private files. Bootstrap signatures protect integrity, not confidentiality; a public config reveals its relay endpoint. Redirects are disabled; stale timestamps lower than the last accepted one are rejected. GF OFF never opens a WebSocket; one startup HTTPS bootstrap lookup may still occur when auto mode is configured.
- Existing manual relay configuration wins until the user explicitly activates auto mode. A manual save switches back to manual mode. Raw saved relay/configuration URLs and keys are not repopulated into settings; settings use a secure window.
- `sitePolicy=off|allowlist` is persisted. In allowlist mode, page-mutating routes, including arbitrary `/evaluate`, require an exact allowed origin and otherwise return 403 `site_not_allowed`. Reads and `/stop` remain available. Origin checks do not constrain redirects, page network traffic or arbitrary JavaScript, and screenshots can expose credentials; this is not a network or confidentiality boundary.
- GFBridge uses the origin-aware WebMessageListener only, default-empty exact origins, main frame only, known event schemas, 64 KiB maximum and rate limiting; unsupported WebViews fail closed. Page-supplied focus messages never grant authorization. Credential/challenge detection is best-effort and is not a substitute for trusted agents.
- File references are canonically constrained to the private file directory; empty, `.` and `..` are rejected.
- A visible WebView is captured using `PixelCopy` from its window. Hidden/background views cannot safely be captured and return an unavailable/error result rather than a blank success. Window copies can still miss separate protected/video surfaces. Screenshot success returns `mime`, `quality`, `max_width`, `bytes`, and `image_b64`; full-page stitching and separate video/protected surfaces have not been verified on a phone.
- Keyboard defaults to native Android `KeyEvent` dispatch. An **experimental, explicit opt-in** can use CDP `Input.dispatchKeyEvent` for supported keys, briefly enabling debugging for every WebView in the process. This is a security tradeoff, not a production-hardening guarantee. No silent native retry occurs on CDP failure. Read `CDP_INPUT_SECURITY.md`; CI and phone results must be checked separately. Text insertion uses `execCommand`, not CDP `Input.insertText`.
- `GET /network` never stores plaintext domains, URLs, paths, query strings, headers or bodies. Hashes are salted per process, are limited to 100 entries and are not persisted.
- Profiles are not proven isolated. The old `.abb` UI is disabled; same-install navigation recovery does not restore an active WebView profile. Avoid uninstalling or clearing app data to test restoration.
