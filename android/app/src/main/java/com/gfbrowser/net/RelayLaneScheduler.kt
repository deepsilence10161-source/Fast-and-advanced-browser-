package com.gfbrowser.net

import com.gfbrowser.core.ApiError
import com.gfbrowser.core.DiagnosticSchedule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/** Lane selection is independent of per-tab ordering. */
internal enum class RelayLane { FAST, SLOW }

/** GLOBAL does not touch a page; CONTROL changes tab topology; STREAM schedules frames separately. */
internal enum class RelayWorkKind { GLOBAL, CONTROL, ORDERED, SNAPSHOT, STREAM }

internal data class RelayWorkSpec(
    val lane: RelayLane,
    val kind: RelayWorkKind,
    val tabId: String? = null,
    // Only consecutive, compatible screenshots may share a physical capture.
    val snapshotKey: String? = null,
)

internal class RelayWorkCancelled(val started: Boolean) : Exception("Relay work cancelled")
internal class RelayCaptureTimedOut : Exception("Snapshot capture barrier timed out")

/** Deadline progress does not depend on the UI looper or an occupied coroutine worker. */
private object SnapshotDeadlines {
    val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "GF-Snapshot-Deadline").apply { isDaemon = true }
    }
}

internal class RelayCaptureGroup<T>(val key: String) {
    val result = CompletableDeferred<T>()
    val closed = AtomicBoolean(false)
    var capturing = false // guarded by scheduler lock
}

internal class RelayOrdering<T>(val capture: RelayCaptureGroup<T>?, val diagnosticKind: RelayWorkKind) {
    val released = CompletableDeferred<Unit>()
    @Volatile var diagnosticReleasedNs = 0L
}

internal class RelayTaskEntry<T>(
    val spec: RelayWorkSpec,
    val acceptedAtNs: Long,
    val prior: List<RelayOrdering<T>>,
    val ordering: RelayOrdering<T>?,
    val capture: RelayCaptureGroup<T>?,
    val follower: Boolean,
    val work: suspend (RelayTaskGate<T>) -> T,
) {
    val result = CompletableDeferred<T>()
    @Volatile var entered = false
    @Volatile var cancelled = false
    var released = false // guarded by scheduler lock
    var captureDirty = false // a full-page capture may still mutate scroll; guarded by lock
    var rejectUnsafe = false // selected only to fail, without taking capacity
    var holdsPageSlot = false // guarded by scheduler lock
    var holdsSlowSlot = false // guarded by scheduler lock
    var holdsControl = false // guarded by scheduler lock
    var holdsSnapshotPipeline = false // capture/encoding memory permit; guarded by scheduler lock
    var lastAccountedNs = acceptedAtNs // guarded by scheduler lock
    var directBarrierWaitNs = 0L // guarded by scheduler lock
    @Volatile var dequeuedAtNs = 0L
    @Volatile var workerReadyAtNs = 0L
    // Diagnostic-only fields; no decisions depend on these timestamps.
    @Volatile var diagnosticEnqueuedNs = 0L
    @Volatile var diagnosticDependenciesReadyNs = 0L
    @Volatile var diagnosticSelectedNs = 0L
    @Volatile var diagnosticWorkerPickupNs = 0L
    @Volatile var diagnosticEnqueueLockRequestedNs = 0L
    @Volatile var diagnosticEnqueueLockAcquiredNs = 0L
    @Volatile var diagnosticWorkerLockRequestedNs = 0L
    @Volatile var diagnosticWorkerLockAcquiredNs = 0L
    @Volatile var diagnosticSelectionLockWaitNs = 0L
    @Volatile var diagnosticSelectionScanNs = 0L
    @Volatile var job: Job? = null
}

internal class RelayTaskTicket<T> internal constructor(
    private val scheduler: RelayLaneScheduler<T>,
    internal val entry: RelayTaskEntry<T>,
) {
    val result: Deferred<T> get() = entry.result
    val started: Boolean get() = entry.entered
    fun cancel() = scheduler.cancel(entry)
}

internal class RelayTaskGate<T> internal constructor(
    private val scheduler: RelayLaneScheduler<T>,
    private val entry: RelayTaskEntry<T>,
) {
    val dequeuedAtNs: Long get() = entry.dequeuedAtNs
    val workerReadyAtNs: Long get() = entry.workerReadyAtNs
    val coalesced: Boolean get() = entry.follower

    fun diagnosticSchedule(): DiagnosticSchedule = DiagnosticSchedule(
        enqueuedNs = entry.diagnosticEnqueuedNs,
        dependenciesReadyNs = entry.diagnosticDependenciesReadyNs,
        selectedNs = entry.diagnosticSelectedNs,
        workerPickupNs = entry.diagnosticWorkerPickupNs,
        enqueueLockRequestedNs = entry.diagnosticEnqueueLockRequestedNs,
        enqueueLockAcquiredNs = entry.diagnosticEnqueueLockAcquiredNs,
        workerLockRequestedNs = entry.diagnosticWorkerLockRequestedNs,
        workerLockAcquiredNs = entry.diagnosticWorkerLockAcquiredNs,
        selectionLockWaitNs = entry.diagnosticSelectionLockWaitNs,
        selectionScanNs = entry.diagnosticSelectionScanNs,
        priorKinds = entry.prior.map { it.diagnosticKind.name },
        lane = entry.spec.lane.name,
    )

    suspend fun sharedResult(): T {
        check(entry.follower) { "Only a coalesced screenshot may await a shared result" }
        return requireNotNull(entry.capture).result.await()
    }

    /** Start conservative barrier attribution only when the engine requests pixels. */
    fun captureStarted() = scheduler.beginCapture(entry)

    /** Mark before each full-page scroll request; a timed-out dirty tab fails closed. */
    fun captureMutationStarted() = scheduler.beginCaptureMutation(entry)

    /** Signal only after the original scroll has been confirmed restored. */
    fun captureMutationRestored() = scheduler.finishCaptureMutation(entry)

    /** Release per-tab ordering and page slots; encoding and response may continue. */
    fun pixelsSecured() = scheduler.pixelsSecured(entry)

    /**
     * Conservative direct-barrier credit: only a FAST task directly behind an
     * active same-tab capture, while a page slot was otherwise free. This may
     * undercount indirect barriers, but never subtracts the whole queue wait.
     */
    fun barrierWaitNanos(from: Long, until: Long): Long =
        entry.directBarrierWaitNs.coerceIn(0L, max(0L, until - from))
}

/**
 * Bounded ready-task scheduler. Admission never awaits execution. A task is
 * dequeued only when its tab predecessor and required capacity are ready;
 * selection alternates FAST/SLOW whenever both have a ready task. Scanning past
 * a blocked head avoids head-of-line blocking between unrelated tabs. One of
 * two page slots is reserved from SLOW work, so a SLOW task cannot consume all
 * page capacity. GLOBAL operations use no page slot.
 *
 * A snapshot's ordering ends at pixels-secured, not after JPEG encoding. At
 * most two physical snapshot pipelines retain pixels through encoding without
 * holding the tab barrier. A separate WebView pixel budget limits requested
 * bitmap sizes; neither limit covers total process memory. The caller must schedule each STREAM
 * frame separately. An independent timeout
 * returns an error even if Android work does not cooperate. If a full-page scroll
 * is still dirty at release, the tab is quarantined until restoration is
 * confirmed: same-tab work and tab controls fail without starting.
 */
internal class RelayLaneScheduler<T>(
    private val scope: CoroutineScope,
    private val capacity: Int = 64,
    private val captureTimeoutMs: Long = 2_000L,
    private val clock: () -> Long = { System.nanoTime() },
) {
    private class TabState<T> {
        var tail: RelayOrdering<T>? = null
        var lastCapture: RelayCaptureGroup<T>? = null
    }

    private val lock = Any()
    private val fast = ArrayDeque<RelayTaskEntry<T>>()
    private val slow = ArrayDeque<RelayTaskEntry<T>>()
    private val live = linkedSetOf<RelayTaskEntry<T>>()
    private val tabs = mutableMapOf<String, TabState<T>>()
    // A failed/unfinished scroll restoration must never race a later tab action.
    private val unsafeTabs = mutableMapOf<String, RelayTaskEntry<T>>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var accepting = true
    private var nextLane = RelayLane.FAST
    private var pageSlots = 0
    private var slowSlots = 0
    // Unlike a page slot, this remains held until the actual job completes,
    // even after the pixels-secured barrier releases or a timeout is reported.
    private var snapshotPipelines = 0
    private var controlActive = false
    private var controlTail: RelayOrdering<T>? = null

    fun hasPendingTabControl(): Boolean = synchronized(lock) { controlTail?.released?.isCompleted == false }

    private fun unsafeLocked(spec: RelayWorkSpec): Boolean =
        (spec.kind == RelayWorkKind.CONTROL && unsafeTabs.isNotEmpty()) ||
            (spec.tabId != null && unsafeTabs.containsKey(spec.tabId))

    private fun unsafeError() = ApiError(503, "unavailable",
        "Screenshot scroll restoration is not confirmed; this command was not started.",
        "screenshot_cleanup_pending_not_started")

    private fun restoreError() = ApiError(503, "unavailable",
        "Screenshot scroll restoration could not be confirmed.", "screenshot_restore_failed")

    private val dispatcher = scope.launch {
        for (ignored in wake) {
            while (isActive) {
                val diagnosticLockRequestedNs = System.nanoTime()
                val entry = synchronized(lock) {
                    val diagnosticLockAcquiredNs = System.nanoTime()
                    takeNextLocked(clock())?.also { selected ->
                        val productionSelectionFinishedNs = System.nanoTime()
                        selected.diagnosticSelectionLockWaitNs = diagnosticLockAcquiredNs - diagnosticLockRequestedNs
                        selected.diagnosticSelectionScanNs = productionSelectionFinishedNs - diagnosticLockAcquiredNs
                        var dependenciesReady = selected.diagnosticEnqueuedNs
                        for (prior in selected.prior) {
                            if (prior.diagnosticReleasedNs == 0L) { dependenciesReady = 0L; break }
                            dependenciesReady = maxOf(dependenciesReady, prior.diagnosticReleasedNs)
                        }
                        selected.diagnosticDependenciesReadyNs = dependenciesReady
                        selected.diagnosticSelectedNs = System.nanoTime()
                    }
                } ?: break
                val job = scope.launch(start = CoroutineStart.LAZY) { execute(entry) }
                synchronized(lock) {
                    entry.job = job
                    if (entry.cancelled || !accepting) job.cancel()
                }
                job.invokeOnCompletion {
                    synchronized(lock) {
                        if (entry.holdsSnapshotPipeline) {
                            snapshotPipelines--
                            entry.holdsSnapshotPipeline = false
                        }
                        // A LAZY job can be cancelled before execute() runs.
                        if (!entry.result.isCompleted) {
                            val error = RelayWorkCancelled(entry.entered)
                            entry.result.completeExceptionally(error)
                            if (!entry.follower) {
                                entry.capture?.closed?.set(true)
                                entry.capture?.result?.completeExceptionally(error)
                            }
                            releaseLocked(entry, clock())
                        }
                        live.remove(entry)
                    }
                    wake.trySend(Unit)
                }
                job.start()
            }
        }
    }

    /** Submission and dependency registration are one atomic, bounded action. */
    fun submit(spec: RelayWorkSpec, acceptedAtNs: Long, work: suspend (RelayTaskGate<T>) -> T): RelayTaskTicket<T>? {
        require(spec.kind == RelayWorkKind.GLOBAL || spec.kind == RelayWorkKind.CONTROL || !spec.tabId.isNullOrBlank())
        require(spec.kind != RelayWorkKind.SNAPSHOT || !spec.snapshotKey.isNullOrBlank())
        val diagnosticEnqueueLockRequestedNs = System.nanoTime()
        val entry = synchronized(lock) {
            val diagnosticEnqueueLockAcquiredNs = System.nanoTime()
            if (unsafeLocked(spec)) throw unsafeError()
            if (!accepting || !scope.isActive || live.size >= capacity) return null
            val registeredAt = clock()
            accountLocked(registeredAt)
            val pageWork = spec.kind != RelayWorkKind.GLOBAL && spec.kind != RelayWorkKind.CONTROL
            val state = if (pageWork) tabs.getOrPut(requireNotNull(spec.tabId)) { TabState() } else null
            val pendingControl = controlTail?.takeUnless { it.released.isCompleted }
            val compatible = if (spec.kind == RelayWorkKind.SNAPSHOT && pendingControl == null) state?.lastCapture?.takeIf {
                it.key == spec.snapshotKey && !it.closed.get()
            } else null
            val follower = compatible != null
            val capture = compatible ?: if (spec.kind == RelayWorkKind.SNAPSHOT) RelayCaptureGroup(requireNotNull(spec.snapshotKey)) else null
            val prior = when {
                follower || spec.kind == RelayWorkKind.GLOBAL -> emptyList()
                spec.kind == RelayWorkKind.CONTROL -> (tabs.values.mapNotNull { it.tail } + listOfNotNull(pendingControl)).distinct()
                else -> listOfNotNull(state?.tail, pendingControl).distinct()
            }
            val ordering = if (spec.kind == RelayWorkKind.CONTROL || (state != null && !follower)) RelayOrdering(capture, spec.kind) else null
            if (spec.kind == RelayWorkKind.CONTROL) {
                // A focus/open/close can change capture compatibility even if it later fails.
                tabs.values.forEach { it.lastCapture = null }
                controlTail = ordering
            } else if (state != null && !follower) {
                state.tail = ordering
                state.lastCapture = capture
            }
            RelayTaskEntry(spec, acceptedAtNs, prior, ordering, capture, follower, work).also {
                // Do not credit an interval before the scheduler observed the task.
                it.lastAccountedNs = max(acceptedAtNs, registeredAt)
                live.add(it)
                if (spec.lane == RelayLane.FAST) fast.addLast(it) else slow.addLast(it)
                it.diagnosticEnqueueLockRequestedNs = diagnosticEnqueueLockRequestedNs
                it.diagnosticEnqueueLockAcquiredNs = diagnosticEnqueueLockAcquiredNs
                it.diagnosticEnqueuedNs = System.nanoTime()
            }
        }
        wake.trySend(Unit)
        return RelayTaskTicket(this, entry)
    }

    private fun runnable(entry: RelayTaskEntry<T>): Boolean {
        if (entry.cancelled) return false
        // Fail previously queued work promptly if cleanup became unsafe later.
        if (unsafeLocked(entry.spec)) return true
        if (entry.prior.any { !it.released.isCompleted }) return false
        if (entry.follower) return true
        if (entry.spec.kind == RelayWorkKind.SNAPSHOT && snapshotPipelines >= 2) return false
        if (entry.spec.kind == RelayWorkKind.GLOBAL) return entry.spec.lane == RelayLane.FAST || slowSlots < 1
        if (entry.spec.kind == RelayWorkKind.CONTROL) return pageSlots == 0 && !controlActive
        return !controlActive && pageSlots < 2 && (entry.spec.lane != RelayLane.SLOW || slowSlots < 1)
    }

    private fun takeNextLocked(now: Long): RelayTaskEntry<T>? {
        accountLocked(now)
        val fi = fast.indexOfFirst(::runnable)
        val si = slow.indexOfFirst(::runnable)
        val lane = when {
            fi < 0 && si < 0 -> return null
            fi < 0 -> RelayLane.SLOW
            si < 0 -> RelayLane.FAST
            else -> nextLane
        }
        nextLane = if (lane == RelayLane.FAST) RelayLane.SLOW else RelayLane.FAST
        val entry = if (lane == RelayLane.FAST) fast.removeAt(fi) else slow.removeAt(si)
        entry.dequeuedAtNs = now
        entry.workerReadyAtNs = now
        if (unsafeLocked(entry.spec)) {
            entry.rejectUnsafe = true
            return entry // no capacity is consumed by a rejected command
        }
        if (entry.spec.kind == RelayWorkKind.CONTROL) {
            controlActive = true
            entry.holdsControl = true
        } else if (!entry.follower) {
            if (entry.spec.kind == RelayWorkKind.SNAPSHOT) {
                snapshotPipelines++
                entry.holdsSnapshotPipeline = true
            }
            if (entry.spec.kind != RelayWorkKind.GLOBAL) {
                pageSlots++
                entry.holdsPageSlot = true
            }
            if (entry.spec.lane == RelayLane.SLOW) {
                slowSlots++
                entry.holdsSlowSlot = true
            }
        }
        return entry
    }

    /** Account only intervals where this direct capture is the sole known blocker. */
    private fun accountLocked(now: Long) {
        for (entry in fast) {
            val delta = (now - entry.lastAccountedNs).coerceAtLeast(0L)
            val blocking = entry.prior.filterNot { it.released.isCompleted }
            if (blocking.size == 1 && blocking.single().capture?.capturing == true && !controlActive && pageSlots < 2) {
                entry.directBarrierWaitNs += delta
            }
            entry.lastAccountedNs = max(entry.lastAccountedNs, now)
        }
        for (entry in slow) entry.lastAccountedNs = max(entry.lastAccountedNs, now)
    }

    private suspend fun execute(entry: RelayTaskEntry<T>) {
        entry.diagnosticWorkerPickupNs = System.nanoTime()
        val gate = RelayTaskGate(this, entry)
        var watchdog: ScheduledFuture<*>? = null
        try {
            entry.diagnosticWorkerLockRequestedNs = System.nanoTime()
            synchronized(lock) {
                entry.diagnosticWorkerLockAcquiredNs = System.nanoTime()
                if (entry.cancelled || !accepting) throw RelayWorkCancelled(false)
                if (entry.rejectUnsafe || unsafeLocked(entry.spec)) throw unsafeError()
                entry.entered = true
            }
            if (entry.spec.kind == RelayWorkKind.STREAM) releaseOrdering(entry)
            if (entry.spec.kind == RelayWorkKind.SNAPSHOT && !entry.follower) {
                watchdog = SnapshotDeadlines.executor.schedule({
                    if (timeoutCapture(entry)) entry.job?.cancel(CancellationException("Snapshot barrier timed out"))
                }, captureTimeoutMs, TimeUnit.MILLISECONDS)
            }
            val result = entry.work(gate)
            if (entry.spec.kind == RelayWorkKind.SNAPSHOT && !entry.follower) {
                synchronized(lock) { if (entry.captureDirty) throw restoreError() }
                entry.capture?.closed?.set(true)
                entry.capture?.result?.complete(result)
            }
            entry.result.complete(result)
        } catch (error: Throwable) {
            if (entry.spec.kind == RelayWorkKind.SNAPSHOT && !entry.follower) {
                entry.capture?.closed?.set(true)
                entry.capture?.result?.completeExceptionally(error)
            }
            entry.result.completeExceptionally(error)
            if (error is Error) throw error
        } finally {
            watchdog?.cancel(false)
            releaseOrdering(entry)
        }
    }

    internal fun beginCapture(entry: RelayTaskEntry<T>) {
        synchronized(lock) {
            if (entry.released || entry.cancelled || !accepting) throw CancellationException("Capture is no longer active")
            check(!entry.follower && entry.capture != null)
            accountLocked(clock())
            entry.capture.capturing = true
        }
    }

    internal fun beginCaptureMutation(entry: RelayTaskEntry<T>) {
        synchronized(lock) {
            if (entry.released || entry.cancelled || !accepting) throw CancellationException("Capture is no longer active")
            check(!entry.follower && entry.capture != null)
            entry.captureDirty = true
        }
    }

    internal fun finishCaptureMutation(entry: RelayTaskEntry<T>) {
        synchronized(lock) {
            entry.captureDirty = false
            val tabId = entry.spec.tabId
            if (tabId != null && unsafeTabs[tabId] === entry) unsafeTabs.remove(tabId)
        }
        wake.trySend(Unit)
    }

    internal fun pixelsSecured(entry: RelayTaskEntry<T>) {
        synchronized(lock) {
            if (entry.released || entry.cancelled || !accepting) throw CancellationException("Capture is no longer active")
            if (entry.captureDirty) throw restoreError()
            releaseLocked(entry, clock())
        }
        wake.trySend(Unit)
    }

    /** Timeout, cancellation and PixelCopy completion may all race. */
    internal fun releaseOrdering(entry: RelayTaskEntry<T>) {
        synchronized(lock) { releaseLocked(entry, clock()) }
        wake.trySend(Unit)
    }

    private fun releaseLocked(entry: RelayTaskEntry<T>, now: Long) {
        if (entry.released) return
        accountLocked(now)
        entry.released = true
        if (entry.captureDirty) entry.spec.tabId?.let { unsafeTabs[it] = entry }
        entry.capture?.takeIf { !entry.follower }?.let { it.capturing = false; it.closed.set(true) }
        if (entry.holdsPageSlot) { pageSlots--; entry.holdsPageSlot = false }
        if (entry.holdsSlowSlot) { slowSlots--; entry.holdsSlowSlot = false }
        if (entry.holdsControl) { controlActive = false; entry.holdsControl = false }
        entry.ordering?.let { ordering ->
            ordering.diagnosticReleasedNs = System.nanoTime()
            ordering.released.complete(Unit)
        }
        if (entry.spec.kind == RelayWorkKind.CONTROL && controlTail === entry.ordering) controlTail = null
        val tabId = entry.spec.tabId ?: return
        val state = tabs[tabId] ?: return
        if (!entry.follower && state.lastCapture === entry.capture && entry.capture?.closed?.get() == true) state.lastCapture = null
        if (state.tail === entry.ordering && entry.ordering != null && state.lastCapture == null) tabs.remove(tabId)
    }

    private fun timeoutCapture(entry: RelayTaskEntry<T>): Boolean {
        val timedOut = synchronized(lock) {
            if (entry.released || entry.follower) false else {
                val error = RelayCaptureTimedOut()
                entry.result.completeExceptionally(error)
                entry.capture?.closed?.set(true)
                entry.capture?.result?.completeExceptionally(error)
                releaseLocked(entry, clock())
                true
            }
        }
        if (timedOut) wake.trySend(Unit)
        return timedOut
    }

    internal fun cancel(entry: RelayTaskEntry<T>) = cancelEntries(listOf(entry))
    fun cancelTickets(tickets: Collection<RelayTaskTicket<T>>) = cancelEntries(tickets.map { it.entry })

    /** Atomically mark the whole batch before any predecessor is cancelled. */
    fun cancelAll() = cancelEntries(null)

    private fun cancelEntries(only: List<RelayTaskEntry<T>>?) {
        val bridges = mutableListOf<RelayTaskEntry<T>>()
        val jobs = mutableListOf<Job>()
        synchronized(lock) {
            val targets = (only ?: live.toList()).filter { !it.cancelled && !it.result.isCompleted }
            // Otherwise releasing one predecessor can let a queued successor
            // start before stop reaches it.
            targets.forEach { it.cancelled = true }
            for (entry in targets) {
                val error = RelayWorkCancelled(entry.entered)
                entry.result.completeExceptionally(error)
                if (!entry.follower) {
                    entry.capture?.closed?.set(true)
                    entry.capture?.result?.completeExceptionally(error)
                }
                fast.remove(entry)
                slow.remove(entry)
                if (!entry.entered) {
                    if (entry.prior.any { !it.released.isCompleted }) {
                        bridges.add(entry)
                    } else {
                        releaseLocked(entry, clock())
                        if (entry.job == null) live.remove(entry)
                    }
                }
                // Started work retains ordering until finally. A hung snapshot
                // still has its independent two-second watchdog.
                entry.job?.let { jobs.add(it) }
            }
        }
        jobs.forEach { it.cancel(CancellationException("Agent work cancelled")) }
        for (entry in bridges) scope.launch {
            try { entry.prior.forEach { it.released.await() } }
            finally {
                releaseOrdering(entry)
                synchronized(lock) { live.remove(entry) }
            }
        }
        wake.trySend(Unit)
    }

    fun close() {
        synchronized(lock) { accepting = false }
        cancelAll()
        wake.close()
        dispatcher.cancel()
    }
}
