# P0 live view, snapshots and signing safety

## Important release warning

The old Drive APK's SHA-256 is `afdf963e1008b7e18d3da8bc1f5539d29cbb61c7d4412dc3673177d78a2750ed`; its package is `com.gfbrowser`, version code 1, and its signing certificate SHA-256 is `683e16a7815311d2dbefbfede7396d1c1a43846f6cad49eb02c810b65ae0fce5`. It is debuggable. The authorized SWIFTRA signer inspected in CI has certificate SHA-256 `029de0fab8f35ee0990ced814d38ab47d6a1be9bc49ffea9bbf4dc190010fe06`: **MISMATCH**. No signing lineage connecting these certificates has been established.

The Drive APK's hash and certificate do **not** prove what is installed on the phone. A SWIFTRA-signed candidate is not an in-place update for an installation signed only by the old Drive signer. Do not install it over that installation expecting success. **Never uninstall or clear data to get around a rejection.** Any future signer change or uninstall needs an owner-approved, tested backup/restore plan first; such a plan is not established here.

Before an owner considers an in-place update, independently check the phone's installed signer and package/version, the new APK's verified signer and version, and any valid signing lineage. Even a match is necessary, not sufficient; Android or device policy can still reject the update. Only the owner may attempt an update, without uninstalling or clearing data. If rejected: **stop** and report back; do not bypass the error.

An optional owner-only, read-only ADB inspection (no install, uninstall, or data clearing) is:

```sh
p=$(adb shell pm path com.gfbrowser | tr -d '\r' | sed -n 's/^package://p' | grep '/base.apk$' | head -n 1)
[ -n "$p" ] || { echo 'Installed base APK not found; stop'; exit 1; }
adb pull "$p" installed-gf-base.apk
apksigner verify --print-certs installed-gf-base.apk
adb shell dumpsys package com.gfbrowser | grep -m1 versionCode
```

Run locally on the owner's computer; share only the certificate fingerprint and version if needed, never app data or secrets. Split APKs, signing rotation, multiple devices, work profiles, or an absent `apksigner` require additional care. Do not assume the command checked the intended device unless the owner confirms it.

## Live WebSocket protocol

An authenticated relay command `screencast` can pass:

```json
{"stream":true,"fps":5,"quality":65,"maxWidth":720,"durationMs":30000}
```

The phone sends separate `type: "screencast_frame"` messages with the request `id`, a sequence number, JPEG Base64 data, and capture timing, **before** the final `type: "response"`. The final response has counts, not a `frames` array. The recipient must route these frame messages to the agent immediately; an intermediary that only forwards final responses does not support this protocol. Real-relay forwarding and phone performance remain **PENDING (user-run)** until verified.

Live requests clamp FPS to 4–6, JPEG quality to 60–70, width to at most 720 px, and duration to at most five minutes. Start a new stream to continue after its limit. One live stream is allowed at once. The existing per-frame PixelCopy/barrier and capture-memory safeguards remain in force. The sender limits individual JPEGs to 1 MB and the WebSocket outbound queue to 2 MiB; it drops frames under backpressure instead of accumulating a batch. A count of messages accepted into the socket queue is **not** proof of agent receipt. Disconnect, pause, mode-off, and capture failure end the stream. The old `stream:false`/omitted API is the legacy delayed batch, capped at 2 fps; HTTP live streaming is not provided and explicitly returns `stream_transport_unavailable`.

Timing evidence should distinguish (1) on-device capture-to-JPEG encoding, (2) socket enqueue, and (3) actual agent receipt. For isolated QA, the agent immediately sends a signed health acknowledgement after receiving a frame. On-device capture-request to on-device acknowledgement-receipt is a conservative **upper bound** on capture-to-agent time, including the return trip. It does not require synchronizing host and device clocks, but it is not a physical-phone or real-relay result.

## Snapshot and interaction contract

`GET /v1/profiles/default/snapshot` returns a `snapshot_id` and document-scoped `element_id` per node. Unique light-DOM `id` or `data-testid` anchors retain identity across a same-kind re-render; duplicate/ambiguous anchors fall back to per-node weak identities. Semantic type/role changes, navigation, duplicate IDs, missing anchors, shadow DOM replacement and other ambiguous cases can yield new IDs. Explicit anchors can themselves be reused by a website, so identity is best-effort, not authorization or proof that the target has not changed. Where safe, a unique CSS `selector` is also returned; human actions still accept selectors, not element IDs.

A relay command `snapshot_delta` (or `POST /v1/profiles/default/snapshot_delta`) accepts:

```json
{"base_snapshot_id":"<snapshot_id from last response>","max_nodes":2000}
```

A matching baseline returns added/changed/removed nodes and accessibility records, plus changed metadata and ordering when necessary. `reset:true` includes a full fresh `snapshot` when the baseline is missing/stale or the limit changes; consume the new `snapshot_id` before the next delta. Baselines are document-scoped and shared per tab; interleaved clients may need a reset. The current implementation scans the bounded DOM to calculate the diff, so lower wire size does **not** establish lower CPU time or a fast-device latency guarantee. Cross-origin frames and closed shadow roots are not fully inspectable.

Human click rechecks visibility, the current selector and hit point before touch; coordinate-only clicks cannot establish target identity. Human typing rechecks target focus and credential guards during insertion, and will not silently type into a different focused input. Human scroll reports no observed movement when bounded scroll-state observation is unchanged; dynamic/virtualized pages can still make observation ambiguous. Success describes dispatch or the stated verification, not a guarantee of the site's resulting action. Error responses include reason codes such as `target_not_found`, `target_obscured`, `target_moved`, `target_focus_lost`, `target_disabled`, `scroll_no_movement`, `credential_field_focused`, and `result_unknown`. If an operation might have started, do not retry automatically. A dropped connection cannot deliver an error response.

## Dispatch and performance measurements

Receive means entry to the phone's complete-message WebSocket callback, not arrival at the network interface. The response reports receive-to-accept, accept-to-enqueue/dequeue, registered predecessor wait, ready-to-dequeue, worker pickup, first observed main-thread hop and operation invocation. Predecessor attribution covers dependencies registered while the task is enqueued; missing attribution is null, not assumed zero. A main hop may occur before or after operation invocation. The scheduler's FIFO and snapshot barriers are not replaced by the metrics.

The P0 dispatch experiment sends one command at a time to an idle tab, waits for its response and a quiet interval, and evaluates receive-to-operation-start excluding measured predecessor wait: p95 <10 ms and max <20 ms. A 30-command simultaneous burst is separately judged as throughput (<1 s); its per-command p95 is diagnostic, not the idle SLA. Single screenshots use local send-to-complete-response p50 <300 ms and p95 <500 ms. Targets are targets, not claims: consult the actual CI report and physical-device/real-relay results.

## Future production signing: owner-only setup steps

These names are for the **future dedicated** production signing line; they are not the SWIFTRA signer and are not wired into the current candidate workflow. Only the owner creates the four GitHub Actions repository or protected-environment secrets under **Settings → Secrets and variables → Actions**:

- `GF_RELEASE_KEYSTORE_B64` — Base64 of the owner's intended production keystore.
- `GF_RELEASE_STORE_PASS` — that keystore's password.
- `GF_RELEASE_KEY_ALIAS` — the intended signing-key alias (for the planned key, `mab`, if that is actually its alias).
- `GF_RELEASE_KEY_PASS` — that key's password.

Never post values, keystore contents, Base64 or passwords in chat, issues, logs or artifacts. Use private local tooling and the GitHub secret-entry UI; avoid shell history and remove any temporary files securely. A future reviewed workflow must decode the keystore only on a protected ephemeral runner, map these four secrets to its signing configuration, check the public certificate **before** signing, verify the signed APK certificate/package/version afterward, and remove temporary material. The existing Gradle release configuration expects a staged file path and password environment variables and currently uses the `mab` alias; merely adding the four named secrets does not make that workflow operational.

Switching from SWIFTRA to another signer will not ordinarily permit an in-place update without a valid Android signing lineage. Do not switch or uninstall until the owner has a tested backup/restore and an explicit migration decision.
