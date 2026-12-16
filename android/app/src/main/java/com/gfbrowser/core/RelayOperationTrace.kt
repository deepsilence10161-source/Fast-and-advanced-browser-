package com.gfbrowser.core

import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class RelayTraceContext(val trace: RelayOperationTrace) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RelayTraceContext>
}

internal class RelayMainHop(val postedNanos: Long, private val clock: () -> Long) {
    @Volatile var enteredNanos: Long? = null
        private set
    fun entered() { enteredNanos = clock() }
}

/**
 * Monotonic timestamps inside the phone process. Receive is the first instruction
 * in OkHttp's complete-message callback; processing starts on the dedicated
 * background inbound worker; acceptance is immediately before successful queue
 * insertion; dequeue is when a ready scheduler lane selects the command; start
 * is immediately before the intended operation/engine call. Payloads, URLs,
 * credentials and wall-clock timestamps are never stored here.
 */
class RelayOperationTrace(
    private val receivedNanos: Long,
    private val processingNanos: Long,
    private val acceptedNanos: Long,
    private val dequeuedNanos: Long,
    private val receivedOnMain: Boolean = false,
    private val processingOnMain: Boolean = false,
    private val clockNanos: () -> Long = { System.nanoTime() },
) {
    companion object {
        // Shared process-relative origin permits cross-command ordering checks
        // without exposing a wall-clock timestamp or raw device uptime.
        private val processOriginNanos = System.nanoTime() - 60_000_000_000L
        internal fun processOffsetMs(nanos: Long): Double? =
            nanos.takeIf { it >= processOriginNanos }?.let { (it - processOriginNanos) / 1_000_000.0 }
    }

    @Volatile private var startedNanos: Long? = null
    @Volatile private var finishedNanos: Long? = null
    @Volatile private var workerReadyNanos: Long? = null
    @Volatile private var barrierOverlap: ((Long, Long) -> Long)? = null
    @Volatile private var pixelsSecuredNanos: Long? = null
    @Volatile private var jpegEncodingNanos: Long? = null
    @Volatile private var coalesced = false
    @Volatile private var enqueuedNanos: Long? = null
    @Volatile private var predecessorsReadyNanos: Long? = null
    @Volatile private var workerPickupNanos: Long? = null
    private val firstMainHop = AtomicReference<RelayMainHop?>(null)

    internal fun recordSchedulerBreakdown(enqueued: Long, predecessorsReady: Long?, workerPickup: Long) {
        enqueuedNanos = enqueued
        predecessorsReadyNanos = predecessorsReady
        workerPickupNanos = workerPickup
    }

    /** Record the first main-thread post and entry only; never records page data. */
    internal fun beginMainHop(): RelayMainHop? {
        if (firstMainHop.get() != null) return null
        val hop = RelayMainHop(clockNanos(), clockNanos)
        return if (firstMainHop.compareAndSet(null, hop)) hop else null
    }

    fun markCoalesced() { coalesced = true }
    fun recordPixelsSecured() { pixelsSecuredNanos = clockNanos() }
    fun recordJpegEncoding(durationNanos: Long) { if (durationNanos >= 0L) jpegEncodingNanos = durationNanos }

    /** Lane dequeue and actual worker readiness remain visible even when a barrier is excluded. */
    fun recordSchedulerWait(readyNanos: Long, barrierOverlapNanos: (Long, Long) -> Long) {
        workerReadyNanos = readyNanos
        barrierOverlap = barrierOverlapNanos
    }

    suspend fun <T> measure(block: suspend () -> T): T {
        check(startedNanos == null) { "Operation trace was already started" }
        startedNanos = clockNanos()
        try { return block() } finally { finishedNanos = clockNanos() }
    }

    fun sample(): RelayTimingSample? {
        val start = startedNanos ?: return null
        val finish = finishedNanos ?: return null
        val ready = workerReadyNanos ?: dequeuedNanos
        if (processingNanos < receivedNanos || acceptedNanos < processingNanos ||
            dequeuedNanos < acceptedNanos || ready < dequeuedNanos || start < ready || finish < start) return null
        val barrierNanos = (barrierOverlap?.invoke(acceptedNanos, start) ?: 0L).coerceIn(0L, start - acceptedNanos)
        val enqueued = enqueuedNanos
        val dependenciesReady = predecessorsReadyNanos
        val pickup = workerPickupNanos
        val validBreakdown = enqueued != null && dependenciesReady != null && pickup != null &&
            enqueued >= acceptedNanos && dependenciesReady >= enqueued && dependenciesReady <= dequeuedNanos &&
            pickup >= dequeuedNanos && pickup <= start
        val hop = firstMainHop.get()
        val mainEnter = hop?.enteredNanos
        return RelayTimingSample(
            (processingNanos - receivedNanos) / 1_000_000.0,
            (acceptedNanos - processingNanos) / 1_000_000.0,
            (dequeuedNanos - acceptedNanos) / 1_000_000.0,
            (start - dequeuedNanos) / 1_000_000.0,
            (finish - start) / 1_000_000.0,
            receivedOnMain,
            processingOnMain,
            (ready - acceptedNanos) / 1_000_000.0,
            barrierNanos / 1_000_000.0,
            pixelsSecuredNanos?.takeIf { it in start..finish }?.let { (it - start) / 1_000_000.0 },
            jpegEncodingNanos?.let { it / 1_000_000.0 },
            coalesced,
            receivedNanos.takeIf { it >= processOriginNanos }?.let { (it - processOriginNanos) / 1_000_000.0 },
            start.takeIf { it >= processOriginNanos }?.let { (it - processOriginNanos) / 1_000_000.0 },
            pixelsSecuredNanos?.takeIf { it in start..finish && it >= processOriginNanos }?.let { (it - processOriginNanos) / 1_000_000.0 },
            acceptedToEnqueueMs = if (validBreakdown) (enqueued!! - acceptedNanos) / 1_000_000.0 else null,
            predecessorWaitMs = if (validBreakdown) (dependenciesReady!! - enqueued!!) / 1_000_000.0 else null,
            readyToDequeueMs = if (validBreakdown) (dequeuedNanos - dependenciesReady!!) / 1_000_000.0 else null,
            dequeueToPickupMs = if (validBreakdown) (pickup!! - dequeuedNanos) / 1_000_000.0 else null,
            pickupToStartMs = if (validBreakdown) (start - pickup!!) / 1_000_000.0 else null,
            firstMainHopQueueMs = if (hop != null && mainEnter != null && mainEnter >= hop.postedNanos)
                (mainEnter - hop.postedNanos) / 1_000_000.0 else null,
            firstMainEnterRelativeToStartMs = mainEnter?.let { (it - start) / 1_000_000.0 },
        )
    }
}

data class RelayTimingSample(
    val receiveToProcessingMs: Double,
    val processingToAcceptedMs: Double,
    val acceptedToDequeueMs: Double,
    val dequeuedToStartMs: Double,
    val executionMs: Double,
    val receivedOnMain: Boolean = false,
    val processingOnMain: Boolean = false,
    val schedulerQueueWaitMs: Double = acceptedToDequeueMs,
    val snapshotBarrierWaitMs: Double = 0.0,
    val screenshotCaptureToPixelsMs: Double? = null,
    val screenshotJpegEncodeMs: Double? = null,
    val screenshotCoalesced: Boolean = false,
    val receiveProcessOffsetMs: Double? = null,
    val operationStartProcessOffsetMs: Double? = null,
    val screenshotPixelsProcessOffsetMs: Double? = null,
    val acceptedToEnqueueMs: Double? = null,
    val predecessorWaitMs: Double? = null,
    val readyToDequeueMs: Double? = null,
    val dequeueToPickupMs: Double? = null,
    val pickupToStartMs: Double? = null,
    val firstMainHopQueueMs: Double? = null,
    val firstMainEnterRelativeToStartMs: Double? = null,
) {
    val receiveToAcceptedMs: Double get() = receiveToProcessingMs + processingToAcceptedMs
    // This is actual acceptance-to-operation-start, including every wait.
    val acceptedToStartMs: Double get() = acceptedToDequeueMs + dequeuedToStartMs
    val dispatchMs: Double get() = receiveToAcceptedMs + acceptedToStartMs
    val dispatchExcludingBarrierMs: Double get() = dispatchMs - snapshotBarrierWaitMs
    val dispatchExcludingSchedulerQueueMs: Double get() = dispatchMs - schedulerQueueWaitMs
    val dispatchExcludingPredecessorMs: Double? get() = predecessorWaitMs?.let { dispatchMs - it }

    fun responseFields(): Map<String, Any?> = linkedMapOf(
        "received_to_processing_start_ms" to receiveToProcessingMs,
        "processing_start_to_accepted_ms" to processingToAcceptedMs,
        "received_to_accepted_ms" to receiveToAcceptedMs,
        "accepted_to_dequeued_ms" to acceptedToDequeueMs,
        "accepted_to_enqueued_ms" to acceptedToEnqueueMs,
        "predecessor_wait_ms" to predecessorWaitMs,
        "predecessor_wait_scope" to "registered_dependencies_while_enqueued",
        "predecessors_ready_to_dequeued_ms" to readyToDequeueMs,
        "dequeued_to_worker_pickup_ms" to dequeueToPickupMs,
        "worker_pickup_to_operation_start_ms" to pickupToStartMs,
        "first_main_hop_queue_ms" to firstMainHopQueueMs,
        "first_main_enter_relative_to_operation_start_ms" to firstMainEnterRelativeToStartMs,
        "received_to_operation_start_excluding_predecessor_ms" to dispatchExcludingPredecessorMs,
        "dequeued_to_operation_start_ms" to dequeuedToStartMs,
        "accepted_to_operation_start_ms" to acceptedToStartMs,
        // Retained for clients that consumed the earlier 1.2.1 candidate field.
        "received_to_operation_start_ms" to dispatchMs,
        "scheduler_queue_wait_ms" to schedulerQueueWaitMs,
        "snapshot_barrier_wait_ms" to snapshotBarrierWaitMs,
        "received_to_operation_start_excluding_barrier_ms" to dispatchExcludingBarrierMs,
        "received_to_operation_start_excluding_scheduler_queue_ms" to dispatchExcludingSchedulerQueueMs,
        "operation_execution_ms" to executionMs,
        "screenshot_capture_to_pixels_ms" to screenshotCaptureToPixelsMs,
        "screenshot_jpeg_encode_ms" to screenshotJpegEncodeMs,
        "screenshot_coalesced" to screenshotCoalesced,
        "receive_process_offset_ms" to receiveProcessOffsetMs,
        "operation_start_process_offset_ms" to operationStartProcessOffsetMs,
        "screenshot_pixels_process_offset_ms" to screenshotPixelsProcessOffsetMs,
        "receive_callback_on_main_thread" to receivedOnMain,
        "acceptance_worker_on_main_thread" to processingOnMain,
        "clock" to "monotonic_on_device",
    )
}
