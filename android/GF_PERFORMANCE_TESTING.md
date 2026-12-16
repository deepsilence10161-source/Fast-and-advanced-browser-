# GF 1.2.1 dual-lane relay performance: reproducible boundaries

The historical strict goals are **receive-to-accepted <10 ms**, every measured
receive-to-operation-start dispatch **<60 ms**, and nearest-rank **p95 <40 ms**.
The report preserves those **raw** results and separately shows a conservative
snapshot-barrier-adjusted diagnostic. An adjusted pass does not turn a raw miss
into a historical pass. The separate real-relay screenshot round-trip p50 goal
is <500 ms. Functional CI is not a latency pass.

## What the CI emulator measures

The non-debuggable CI-only package has a distinct package ID and trusts a one-run
localhost CA. A fixture runs on the CI host, connected over `adb reverse`; no
production relay, real network, physical phone or private account is involved.
The device monotonic clock starts at the first instruction of OkHttp's
**complete-message** callback, not at the first network byte. Operation start is
immediately before the intended handler or engine call (health's handler entry).
A WebView call can subsequently switch to Android's UI thread. Execution and
reply transmission are separate; clocks from different machines are never
subtracted.

The four non-overlapping components are (1) receive → acceptance-worker start,
(2) worker start → authenticated scheduler acceptance, (3) acceptance → ready
lane selection, and (4) selection → operation start. **(a)** is 1+2; **(b)** is
3+4; raw dispatch is (a)+(b), including all waits. Segment (b) is not merely a
thread hop. Queue wait and snapshot-barrier credit overlap those components and
must not be added to them.

A fast operation receives barrier credit only while its *direct* same-tab
snapshot predecessor is actively capturing and a page slot is otherwise free.
Indirect blockers and other waits are not credited. The adjusted diagnostic is
raw dispatch minus this conservative credit, not raw dispatch minus the entire
queue. Results include fast-only raw and adjusted p50/p95/max and threshold
booleans, plus raw statistics, thresholds and spikes for **all commands** in
each burst, including screenshots. All samples and every corresponding ≥40 ms
dispatch or ≥10 ms acceptance spike are retained. The
largest measured segment is not proof of a cause such as UI contention, GC or
cryptography.

## Protocol

1. Start the disposable app, fixture and isolated WSS; verify the signed
   heartbeat. Record the first command after force-stopping and restarting the
   Android app process, without clearing app data. The OS cache and heartbeat are
   already warm; this is not a cold OS boot.
2. Run the two-tab/full-page semantics probe. It first confirms the exact
   scrollable fixture, then records observed same-tab read and write ordering,
   cross-tab and global-health overlap, scroll restoration and cleanup. An
   unobserved overlap is **NOT VERIFIED**, not PASS; a failed or unverified
   required control fails the benchmark while preserving the partial report.
   Screencast per-frame behavior has a JVM fake-engine test, not yet a
   real-device proof.
3. Exclude exactly five warm-ups, then send 30 fast health/tabs/evaluate/type/click
   commands without awaiting replies. Match replies by ID and report all 30.
4. Exclude five more warm-ups and send a separate 30-command mixed burst: 24
   fast operations and six screenshots on the same WSS. Fast-target statistics
   use the 24 fast operations; separate **all-command raw** thresholds cover all
   30. Screenshot phase and local end-to-end statistics are reported separately.
   Different workloads cannot be compared as identical.
5. Start a separate local HTTP screenshot loop using a disposable 24-hour
   **read-only** token. Its display is captured in memory only and overwritten;
   neither token nor screenshot image is saved. Verify it cannot evaluate.
   Exclude five more warm-ups under load, then send 30 fast WSS commands. Require
   at least one successful HTTP request interval to overlap the host burst. This
   demonstrates host-request overlap, **not** exact PixelCopy/WebView UI overlap.
6. After stopping the load, exclude five screenshot warm-ups and measure ten
   sequential local WSS screenshot round trips. These are local controls, not
   real-relay screenshot E2E.

The report is collected even when performance targets are missed. If a later
operation fails, `relay-batch-partial.json` preserves completed stages and is
explicitly marked incomplete; fixed, allowlisted rejection categories are saved
without response text or credentials. Partial observations do not make the
workflow a pass. Report every miss, not just retries or selected samples. A
functional test can be green while any performance target is false. Never
substitute emulator numbers for phone or real-relay measurements.

## Compatibility and safety

The authenticated string-args protocol verifies the exact decoded args string;
legacy object args retain Android org.json serialization compatibility. The
signature algorithm is unchanged. Nesting above 128 levels is rejected; an
oversized text frame or bounded inbox overflow closes the connection. Stop and
PAUSE preempt queued work. The shared 64-entry scheduler has fast/slow lanes,
per-tab ordering, at most two retained capture/encoding pipelines, individual
screencast-frame barriers and out-of-order replies. Matching IDs is mandatory;
disconnect or partial execution remains ambiguous and
must not be retried automatically. See `API.md` for snapshot timeout, scroll
restoration and fail-closed quarantine behavior.

The optional user-run phone harness retains its own historical 30-operation
health/tabs/evaluate/screenshot workload and strictly evaluates raw dispatch for
all 30. It verifies an exact inert fixture before capture, records the first
post-fixture command, excludes five warm-ups and separately measures ten
screenshot round trips. It does **not** measure a process-cold launch or an
independent concurrent screenshot load. Keep **REAL-RELAY = PENDING (user-run)**
until actually checked on the user's phone; an isolated test relay is not proof
of production-relay interoperability.
