# GF Browser — Agent API Contract (MVP)

> **Safety and implementation note:** this document describes the MVP contract, not a security certification. Password/OTP typing checks are best-effort; screenshots, page text and arbitrary JavaScript evaluation can still expose sensitive information. Connect only a trusted agent and do not rely on this browser to keep credentials hidden from an authorized agent. File-chooser uploads and WebView-profile restore are not implemented. Physical-device and relay tests remain pending.

Two transports, one command layer (`com.gfbrowser.core.CommandLayer`):

| Channel | Direction | Endpoint |
|---|---|---|
| **Primary** — outbound WebSocket relay | device → Supabase Edge Function relay | `wss://<relay>/device` |
| **Secondary** — local REST | loopback only | `http://127.0.0.1:8787` |

Both channels are **dead unless GF Mode is ON** (in-app switch). When OFF the TCP listener is
`close()`d and no WebSocket is open — that is the privacy pass (`GF Mode OFF → port closed`).

---

## 1. Auth

- Header: `Authorization: Bearer <token>` (constant-time compare).
- `GET /health` is the only unauthenticated route (minimal payload).
- **Master token** (`gf_…`): generated once on first launch, shown only in-app (Settings → Copy). Never stored in logs, never sent to a relay.
- **Scoped tokens** (`abp_…`): issued via `POST /v1/access {label, scope, ttlHours}`. Only the SHA-256 fingerprint is stored; the raw token is shown **once**. `scope: "read"` allows only screenshots / snapshot / tabs GET / console / errors / dialogs / media / downloads / metrics / access list.
- **Password/OTP typing guard** → `/type` and `/human/type` check for a focused or targeted credential field and return `403 {reason:"credential_field_focused"}` when detected. Detection is best-effort; screenshots and `/evaluate` can still expose page data.
- **Checkpoint guard** — CAPTCHA / login-wall / 2FA markers detected on the page → `state.intervention=true`; click/type/human-\* return `429 {error:"rate_limited", reason:"manual_intervention"}`, navigation stays allowed; `POST /clear-intervention` returns `true` **only if the page is clean**.
- **Action budget** — 240 actions / 60 s sliding window → `429` + `Retry-After` header.
- **PAUSE GF** → protected profile command routes return `423 {error:"paused", reason:"paused_by_user"}` until resumed.

---

## 2. REST routes

Base prefix: `/v1/profiles/default`. JSON in/out, UTF-8.

### Health & control

| Method | Path | Body | Response |
|---|---|---|---|
| GET | `/health` | — | `{status, app_version, engine, battery_percent, ram_used_mb, tab_count, gf_mode, paused, intervention}` |
| GET | `/v1/metrics` | — | `{latency:{endpoint:{count,min_ms,median_ms,p95_ms,max_ms}}, total_egress_bytes, action_count, rate:{limit,remaining,window_seconds}, recent_commands}` |
| GET | `/v1/access` | — | `{tokens:[{label,scope,prefix,created_at,expires_at,expired}]}` |
| POST | `/v1/access` | `{label, scope: "full"\|"read", ttlHours}` | `{token:"abp_…", label, scope, expires_at}` — token shown ONCE |
| POST | `/v1/access/revoke` | `{token}` | `{revoked:true\|false}` |

### Profile routes (`/v1/profiles/default/...`)

| Method | Path | Body / Query | Notes |
|---|---|---|---|
| GET | `/health` | — | profile health: `{profile, app_version, engine, gf_mode, paused, url, title, tabs, battery_percent, ram_used_mb}` |
| GET | `/tabs` | — | `{tabs:[{id,title,url,active}], active}` |
| POST | `/tabs` | `{action:"open"\|"close"\|"focus", url?, name?, tab_id?}` | opens a tab |
| POST | `/goto` | `{url, wait:"load"\|"networkidle"\|"commit", timeoutMs?}` | http/https/about:blank only; `javascript:`/`file://`/`user:pass@` rejected |
| POST | `/back` `/forward` `/reload` `/stop` | — | `{url,status,title}` |
| POST | `/click` | `{selector?\|x?,y?}` | CSS px coordinates |
| POST | `/type` | `{selector, text, perKeyDelayMs?, clear?}` | 403 when password/OTP focused |
| POST | `/scroll` | `{dy, dx?, smooth?}` | returns scroll position |
| POST | `/keyboard` | `{key}` | Enter, Tab, Backspace, Escape, ArrowDown… |
| POST | `/select` | `{selector, values:[…]}` | `<select>` / multi-select |
| POST | `/check` | `{selector, checked?}` | checkbox / radio |
| POST | `/hover` | `{selector}` | mouseover |
| POST | `/human/click` | `{selector?\|x?,y?, seed?}` | Bezier pointer path, organic hold time; seeded → deterministic |
| POST | `/human/type` | `{selector, text, perKeyDelayMs?, seed?}` | 55–135 ms per key default |
| POST | `/human/scroll` | `{kind:"reel"\|"wheel", direction:1\|-1, seed?}` | reel = touch swipe with variable steps + dwell; wheel = wheel delta steps |
| POST | `/screenshot` | `{fullPage?, quality?, maxWidth?, format?}` | JPEG base64 (default 720px wide, q=75) |
| GET | `/snapshot` | `?max_nodes=` | `{url, title, nodes:[{id,role,name,text,selector,bounds}], intervention:{required,markers}}` |
| GET | `/console` | `?limit=` | `{entries:[{ts,level,text}]}` |
| GET | `/errors` | `?limit=` | `{entries:[{ts,message,source,line}]}` |
| GET | `/dialogs` | `?limit=` | `{entries:[{ts,type,message,handled}]}` |
| POST | `/evaluate` | `{js}` | timeout 10 s; result > 256 KB → 413 |
| GET | `/media` | — | `{media:[{url,content_type,kind,source}]}` — **audio-first ordering** |
| POST | `/media/download` | `{url?\|index?, maxBytes?, filename?}` | cookie-aware fetch → fileRef in app-private `gf/downloads/` |
| POST | `/screencast` | `{durationMs≤30000, fps≤2, quality?, maxWidth?}` | `{frames:[{at_ms,bytes,data_b64}]}` ≤240 frames |
| GET | `/downloads` | — | `{downloads:[{file_ref,url,bytes,content_type,saved_at_ms}]}` |
| POST | `/file/push` | `{fileRef, chunk(base64 ≤1MB), offset}` | `{written}` |
| POST | `/file/pull` | `{fileRef, offset?, length?≤1MB}` | `{bytes_b64, eof}` |
| GET | `/intervention` | — | `{required, markers}` |
| POST | `/clear-intervention` | — | `{cleared:true\|false, markers}` |
| POST | `/activity/note` | `{text}` | agent narrates into the Kartoot feed |
| POST | `/upload` | — | desktop file-chooser upload is not implemented; `file/push` stores a file but does not attach it to a web form |

### Example — humanized click + screenshot

```json
POST /v1/profiles/default/human/click
{"selector":"button[type=submit]","seed":42}
→ 200 {"ok":true,"humanized":true,"steps":14}
```

```json
POST /v1/profiles/default/screenshot
{"quality":70,"maxWidth":720}
→ 200 {"ok":true,"format":"jpeg","width":720,"height":1600,"bytes":48213,"data_b64":"/9j/4AAQ..."}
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

HMAC-SHA256 over `"id|ts|op|argsJson"` — hex digest in `sig`.

**Agent → relay → device**

```json
{"id":"c-0001","ts":1765700000000,"op":"goto","args":{"url":"https://m.instagram.com"},"sig":"3f9c…"}
```

`op` shorthands map to REST routes: `health, tabs, goto, back, forward, reload, stop, click, type, scroll, keyboard, screenshot, snapshot, console, errors, evaluate, media, media_download, screencast, human_click, human_type, human_scroll, clear_intervention, activity_note`.

**Device → relay**

```json
{"id":"c-0001","ts":1765700000000,"ok":true,"result":{"url":"https://m.instagram.com/","status":200,"title":"Instagram"}}
{"id":"c-0001","ts":1765700000000,"ok":false,"error":{"status":429,"error":"rate_limited","reason":"manual_intervention","detail":"…"}}
```

- `ts` older than ±5 min or bad signature → dropped.
- Heartbeat every 30 s: `{"op":"heartbeat","ts":…,"sig":"…"}`; relay answers `pong`.
- Reconnect: exponential backoff 1 s → 2 s → 4 s → … capped 60 s; survives WiFi↔data switches.
- Relay principal: `kind=relay, scope=full` (still bound by checkpoint guard, budget and pause).

---

## 4. Kartoot Panel ↔ API mapping

| Panel element | Source |
|---|---|
| Activity feed row | `ActivityLog.publish(kind, label, detail)` — one row per command, timestamped, filter All/Navigation/Media/Errors |
| `GF paused by you` | `POST` any route → `423 paused_by_user`; feed row on PAUSE |
| Daily recap | `ActivityLog.todayRecap()` — actions, navigation, screenshots, media, sites visited |
| Live view strip | last 3 `screencastFrame()` thumbnails, polled at 1 fps while GF Mode ON |
| Current state card | `/health` + `/v1/metrics` + battery + RAM + tab count |
| Agent narration | `POST /activity/note {text}` |

---

## 5. Persistence & backup format (`.abb`)

Byte-compatible with the Python stack (`src/agent_browser/backup.py`):
`MAGIC "AGENT-BROWSER-BACKUP\x01"` + 12-byte nonce + AES-256-GCM ciphertext of a zip
(`manifest.json` v1 with per-file SHA-256 + size, files). Restore verifies every hash then
swaps the staging dir atomically. Key: 32 bytes hex, stored in app-private prefs.
