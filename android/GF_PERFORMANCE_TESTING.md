# GF 1.2.1 relay performance: reproducible boundaries

The acceptance targets are **receive-to-accepted <10 ms**, **all 30** strict
receive-to-operation-start dispatches **<60 ms**, and nearest-rank **p95 <40 ms**.
These are separate from the real-relay screenshot round-trip p50 <500 ms target.
A green build/functional run is **not** a latency pass.

## What the CI emulator actually measures

The non-debuggable CI-only package has a distinct package ID and trusts a one-run
localhost CA. A fixture runs on the CI host, connected over `adb reverse`; there
is no production relay, real network or physical phone. The on-device monotonic
clock begins at the first instruction of OkHttp's **complete-message** `onMessage`
callback, not at the first network byte. Start remains immediately before the
intended handler/engine call (health's handler entry). WebView methods can then
hop to the Android UI thread. Response transmission and execution duration are
separate; no clock from a different machine is subtracted from the device clock.

The report names four non-overlapping components:

1. receive → dedicated worker start: inbox/scheduling wait;
2. worker start → accepted: verification, parse, route and queue insertion;
3. accepted → dequeue: serial command queue wait;
4. dequeue → operation start: remaining checks/routing and possible scheduling or
   necessary WebView-thread waits.

**(a)** is 1+2; **(b)** is 3+4; strict dispatch is (a)+(b). In particular,
(b) is not an isolated thread-hop measurement. For each dispatch ≥40 ms or
acceptance ≥10 ms the report names the largest *measured segment* and retains
all raw samples. That is not a proof of why the segment was slow. Do not infer
main-thread contention, crypto, GC or scheduler causes without additional evidence.

## Protocol

1. Start the app, fixture and one WSS connection; verify its signed heartbeat.
   Measure the first WSS command after an explicitly stopped and newly started Android app
   process, immediately after its signed heartbeat. App data are not cleared.
   The OS caches and heartbeat are already warm, so this is not a cold OS boot.
2. Run exactly five sequential warm-ups; store but exclude all five from statistics.
3. Send 30 signed mixed health/tabs/evaluate/screenshot commands on the same WSS
   connection without awaiting replies. Verify all 30 ordered replies and their
   on-device split fields. Report n/p50/nearest-rank p95/max, raw sample data,
   per-operation values, every threshold spike and all three target booleans.
4. Start a separate local HTTP screenshot loop with a 24-hour **read-only** token
   issued in the disposable emulator. Capture its UI hierarchy in memory only,
   overwrite the token display, and never write the token/image to artifacts.
   The token is independently checked to reject evaluate. Wait for a successful
   screenshot, perform five more excluded warm-ups **under load**, then one more
   30-command burst. Require at least one successful HTTP request interval to
   overlap the host-side burst interval. This proves request overlap, **not** that
   actual PixelCopy/WebView UI-thread work overlapped every dispatch.
5. Stop the loop and measure ten separate local screenshot WSS round trips. These
   are local E2E controls, **not** the real-relay/physical-phone E2E measurement.

The test collects a performance report even when a target is missed. CI can be
functionally green with target booleans false. Report all misses, not just retries
or selected samples. No extra retries or sample exclusions are allowed beyond
the five explicitly recorded warm-ups per burst and the separate first command.

## Compatibility and safety

The ordinary string-args protocol signs and verifies the decoded exact args string,
then parses the same string using reflection-free kotlinx JSON. The compatibility
path retains Android org.json's earlier object canonicalization, relaxed syntax and
primitive coercions. The signature algorithm has not changed. Nesting beyond 128
levels is now rejected; a text frame over 2,000,000 UTF-16 code units or an inbound
inbox overflow closes the connection. These bounds are compatibility constraints,
not performance wins to conceal. No frame-specific answer is safe before verifying
the signature. Disconnect/in-flight work can be ambiguous: do not auto-retry.
FIFO, the 32-command serial queue, stop preemption and bounded replay guard remain.

The phone guide's optional user-run isolated relay reports its first post-fixture
command, five warm-ups and one 30-command burst, plus sequential screenshot E2E.
It does **not** measure process-cold launch or an independent concurrent screenshot
loop. A user must verify those separately on their own phone. **REAL-RELAY =
PENDING (user-run)** until actually checked; never substitute emulator numbers.
