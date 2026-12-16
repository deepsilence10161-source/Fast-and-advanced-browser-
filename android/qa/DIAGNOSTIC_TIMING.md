# Disposable relay-timing diagnosis — NOT a release

This branch is based on `50a69acb6cf2ed92a471531c78989f85272d9f70`. It adds observational timing only; it does not change lane policy, same-tab ordering, authentication, intervention checks, screenshot barriers, or restoration. Timing calls, allocation and added response fields can nevertheless perturb execution. This diagnostic build must not be shipped as the candidate or treated as bit-identical to that commit.

All values in `diagnostic_timing` are monotonic `System.nanoTime()` milliseconds relative to one process-local origin, not wall-clock times. The legacy `timing` object and raw dispatch definition are unchanged. No URLs, operation arguments, page contents, keys, or tokens are added to this telemetry.

| Field | Exact observation |
|---|---|
| `t0_frame_received_ms` | Entry to OkHttp's **complete text-message callback**, after network delivery and reassembly—not first network frame arrival. |
| `t1_accepted_ms` | Existing acceptance instant, immediately before scheduler submission, after authentication and routing/admission preparation. Successful commands only. |
| `t2_lane_enqueue_ms` | Immediately after insertion into the selected lane under the scheduler lock. |
| `t_dependencies_ready_ms` | Latest direct registered predecessor release, clamped to enqueue; if there is no unresolved predecessor at enqueue, equals enqueue. It does **not** mean capacity or a worker is available. |
| `t_legacy_dequeued_ms` | Existing timestamp taken when the scheduler starts selecting; used by the original metric. |
| `t_scheduler_selected_ms` | End of successful selection and diagnostic bookkeeping, while the scheduler lock is held. |
| `t3_worker_pickup_ms` | First instruction of the selected coroutine's `execute` body, not the earlier dequeue. |
| `t4_first_main_post_ms`, `t4_first_main_enter_ms` | First observed main-helper request and execution entry, respectively; nullable. `main_hops` contains all observed `onMainResult`, WebView-script and PixelCopy-request helper events and callbacks. `posted_on_main` says if the request was already on main. Other main-thread mechanisms are not exhaustively traced. |
| `t5_exec_start_ms` | Existing `RelayOperationTrace.measure` boundary, immediately before the operation/engine invocation. It can be **before or after** t4, and health has no main hop. Do not force t4 before t5 or count it twice. |
| `t6_exec_finish_ms` | Existing end of the measured operation; it excludes later response transport. |

Additional enqueue and worker lock request/acquire times and the successful selection attempt's lock wait/scan duration are samples of those specific acquisitions. They do not measure every unsuccessful scan or all locks. `prior_kinds` describes direct registered predecessor kinds, including any already released at enqueue; it is not proof that each caused a wait. Indirect snapshot effects may propagate through an `ORDERED` predecessor. `snapshot_barrier_wait_ms` in the legacy object is only conservative direct barrier credit and is not subtracted for acceptance.

The QA harness requires ordered, finite timestamps and checks they reproduce the original raw receive-to-accept, dequeue-to-start, dispatch and execution intervals. It accepts a null main hop and a main hop on either side of the legacy start. Burst samples include both the unchanged legacy metrics and the per-command diagnostic record; images, keys and request payloads are not archived.

The dedicated workflow runs two separately named non-debuggable APKs, `com.gfbrowser.cibench` (traced) and `com.gfbrowser.cicontrol` (uninstrumented), sequentially on one disposable GitHub-hosted Android **user** emulator. Both are signed with a freshly generated one-run test key and independently checked for CI/emulator/package/debuggability before installation. The control app source is exact candidate commit `50a69ac`, except that the CI-only application ID suffix, matching QA package and ephemeral localhost test CA differ; it has no diagnostic timestamps. The traced workload runs first, the control second, on the same emulator; this is one non-randomized pair, so warmth, time-varying load and order remain confounders and their difference is not a measured instrumentation cost. Only the isolated first package is force-stopped between runs; there is no debug APK installation, app uninstall, data clearing, phone, or real relay. The earlier 55–240 ms baseline used screenshots in its nominal idle burst and different operations/warmups, so it is not a controlled like-for-like estimate of dual-lane regression.
