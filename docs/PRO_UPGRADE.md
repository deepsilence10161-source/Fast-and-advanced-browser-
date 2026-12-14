# PRO Upgrade — v0.2.0 (2026-12-14)

Yeh `BROWSER_REVIEW_AND_NEXT.md` ke PART C (N6–N14) ka LITE→PRO upgrade hai.
Sab kuch additive hai: purana API/CLI/tests waisa hi chalta hai, sirf naye
endpoints, nayi safety layer aur naya client tooling add hua hai.

## Kya add hua (mapping)

| N# | Kaam | Kahan |
| --- | --- | --- |
| N6 | Humanization / pacing layer (bezier mouse, 55–135 ms keystrokes, reel-jaisa scroll) | `src/agent_browser/humanize.py`, `/human/click`, `/human/type`, `/human/scroll` |
| N7 | IG/reel thin-API (`reel/open`, `reel/grab`) | `src/agent_browser/api.py`, `tools/gf_client.py` |
| N8 | Egress budget tracker + rate limiter + latency metrics | `src/agent_browser/pacing.py`, `GET /v1/metrics` |
| N9 | Checkpoint guard (`429` + `/clear-intervention`) | `runtime._guard_intervention`, `/intervention`, `/clear-intervention` |
| N12 | Screencast frames (CDP `Page.startScreencast`, bounded, in-memory) | `POST /tabs/{tab}/screencast` |
| N11 (partial) | Relay access tokens — per-profile, scoped, TTL, revocable | `src/agent_browser/access.py`, `/v1/access` |
| N2 | Workbench CLI (token file se, argv me kabhi nahi) | `tools/gf_client.py` |

## Naye endpoints (sab bearer-protected)

| Method | Path | Kaam |
| --- | --- | --- |
| POST | `/v1/profiles/{p}/tabs/{t}/human/click` | Bezier pointer path + real click |
| POST | `/v1/profiles/{p}/tabs/{t}/human/type` | Paced keystrokes (seed reproducible) |
| POST | `/v1/profiles/{p}/tabs/{t}/human/scroll` | Reel-jaisa feed swipe (`kind=reel|wheel`) |
| POST | `/v1/profiles/{p}/tabs/{t}/reel/open` | Navigate + video.play + media list + intervention check |
| POST | `/v1/profiles/{p}/tabs/{t}/reel/grab` | Audio-first candidate download (session-cookie aware) |
| POST | `/v1/profiles/{p}/tabs/{t}/screencast` | `duration_ms` tak JPEG frames (max 240 frames, in-memory) |
| POST | `/v1/profiles/{p}/tabs/{t}/clear-intervention` | Guard clear (sirf jab page clean ho) |
| GET | `/v1/metrics` | Rate limit + egress bytes + per-endpoint latency percentiles |
| GET/POST | `/v1/access`, `/v1/access/revoke` | Per-profile relay tokens (master token only) |

## Safety additions (honest, no stealth)

- **Action budget**: sliding-window rate limiter (default 240 actions / 60 s, env se configurable). Exhaust hone par `429` + `Retry-After`.
- **Checkpoint guard**: `/click`, `/type`, `/human/*` se pehle intervention scan; CAPTCHA/2FA/checkpoint mile toh `429 InterventionBlocked`. Navigation allowed rehta hai taaki operator challenge page chhod sake; `clear-intervention` tab hi `true` deta hai jab page clean ho.
- **Relay tokens**: `abp_` prefix, sirf SHA-256 fingerprint disk par, per-profile scope (`full`/`read`), TTL, revoke. Master token kabhi device ko nahi jaata.
- **Identity pinning**: locale/timezone/viewport per run CDP `Emulation.*` se apply hote hain (profile me persist nahi, taaki user ke manual Chrome changes overwrite na ho).
- **No spoofing**: `navigator.webdriver` patch, fingerprint spoof, stealth flags — kuch nahi. `--disable-blink-features=AutomationControlled` deliberately **nahi** (test isko assert karta hai). Humanization = pacing only.

## Config (sab optional)

```
AGENT_BROWSER_LOCALE=en-US
AGENT_BROWSER_TIMEZONE=Asia/Kolkata
AGENT_BROWSER_WINDOW_WIDTH=1366
AGENT_BROWSER_WINDOW_HEIGHT=860
AGENT_BROWSER_VIEWPORT_WIDTH=0
AGENT_BROWSER_VIEWPORT_HEIGHT=0
AGENT_BROWSER_FORCE_COLOR_SCHEME=
AGENT_BROWSER_ACTION_RATE_LIMIT=240
AGENT_BROWSER_ACTION_RATE_WINDOW=60
AGENT_BROWSER_QPS_LIMIT=0
AGENT_BROWSER_BLOCK_PRIVATE_NAVIGATION=false
```

## Workbench CLI (N2)

```bash
export AGENT_BROWSER_API_TOKEN_FILE="$HOME/.secrets/agent-browser-api-token"
python tools/gf_client.py -p gf-instagram launch
python tools/gf_client.py -p gf-instagram goto https://www.instagram.com/reels/
python tools/gf_client.py -p gf-instagram reel-grab --limit 2
python tools/gf_client.py -p gf-instagram human-scroll --direction 1
python tools/gf_client.py -p gf-instagram screenshot --output reel.jpg
python tools/gf_client.py metrics
python tools/gf_client.py -p gf-instagram issue-access --label phone --scope read --ttl-hours 12
```

Token sirf `~/.secrets/agent-browser-api-token` (0600) ya env se padha jaata hai — argv/help/log me kabhi nahi.

## Verification (is sandbox me chalaya)

| Check | Result |
| --- | --- |
| `ruff check src tests tools` | pass |
| `python scripts/secret_scan.py` | pass (39 files) |
| `pytest -m 'not browser'` | **19 passed** |
| `pytest -m browser` (real Chromium 160 headless) | **3 passed** (detach/restart + full HTTP API + naya PRO E2E) |
| Benchmark (12 samples, headless) | cold 872 ms, warm reconnect 430 ms, screenshot median 49.5 ms / p95 63.5 ms |

Naya browser E2E (`test_pro_endpoints_humanized_reel_screencast_and_intervention_guard`) real Chrome par verify karta hai:
humanized click/type (value DOM me actually badli), reel scroll report, screencast frames (`frame_count >= 1`, bytes > 0),
metrics me egress + latency, aur challenge page par `429` + `clear-intervention` semantics.

## Ab bhi manual (sandbox me possible nahi)

- Headful GPU desktop + residential IP par IG login/session (N3) — user ke PC par.
- Tailscale Serve tunnel (N1) — user ke PC par.
- `chrome.tabCapture` audio (N12 ka audio part) — extension chahiye, isliye screencast (video frames) diya.
- Steel PRO live view / WebRTC replay (N15) — future.
