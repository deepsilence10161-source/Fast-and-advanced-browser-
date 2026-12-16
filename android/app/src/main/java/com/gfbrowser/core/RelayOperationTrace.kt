package com.gfbrowser.core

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
    }

    @Volatile private var startedNanos: Long? = null
    @Volatile private var finishedNanos: Long? = null
    @Volatile private var workerReadyNanos: Long? = null
    @Volatile private var barrierOverlap: ((Long, Long) -> Long)? = null
    @Volatile private var pixelsSecuredNanos: Long? = null
    @Volatile private var jpegEncodingNanos: Long? = null
    @Volatile private var coalesced = false
    @Volatile private var diagnosticSchedule: DiagnosticSchedule? = null
    private val diagnosticHops = mutableListOf<DiagnosticMainHop>()

    internal fun recordDiagnosticSchedule(value: DiagnosticSchedule) { diagnosticSchedule = value }

    internal fun diagnosticMainHop(kind: String, postedOnMain: Boolean): DiagnosticMainHop =
        DiagnosticMainHop(kind, postedOnMain).also { synchronized(diagnosticHops) { diagnosticHops.add(it) } }

    /** Fixed labels and monotonic process-relative timing only; no page or user data. */
    internal fun diagnosticFields(): Map<String, Any?>? {
        val schedule = diagnosticSchedule ?: return null
        val started = startedNanos ?: return null
        val finished = finishedNanos ?: return null
        fun offset(value: Long): Double? = value.takeIf { it > 0L }?.let { (it - processOriginNanos) / 1_000_000.0 }
        val hops = synchronized(diagnosticHops) { diagnosticHops.toList() }
        val first = hops.minByOrNull { it.postedNs }
        return linkedMapOf(
            "schema" to "diagnostic_timing_v1",
            "clock" to "system_nano_process_offset_ms",
            "t0_frame_received_ms" to offset(receivedNanos),
            "t1_accepted_ms" to offset(acceptedNanos),
            "t2_lane_enqueue_ms" to offset(schedule.enqueuedNs),
            "t_dependencies_ready_ms" to offset(schedule.dependenciesReadyNs),
            "t_legacy_dequeued_ms" to offset(dequeuedNanos),
            "t_scheduler_selected_ms" to offset(schedule.selectedNs),
            "t3_worker_pickup_ms" to offset(schedule.workerPickupNs),
            "t4_first_main_post_ms" to first?.let { offset(it.postedNs) },
            "t4_first_main_enter_ms" to first?.let { offset(it.enteredNs) },
            "t5_exec_start_ms" to offset(started),
            "t6_exec_finish_ms" to offset(finished),
            "t_enqueue_lock_requested_ms" to offset(schedule.enqueueLockRequestedNs),
            "t_enqueue_lock_acquired_ms" to offset(schedule.enqueueLockAcquiredNs),
            "t_worker_lock_requested_ms" to offset(schedule.workerLockRequestedNs),
            "t_worker_lock_acquired_ms" to offset(schedule.workerLockAcquiredNs),
            "selection_lock_wait_ms" to schedule.selectionLockWaitNs / 1_000_000.0,
            "selection_scan_ms" to schedule.selectionScanNs / 1_000_000.0,
            "prior_kinds" to schedule.priorKinds,
            "lane" to schedule.lane,
            "main_hops" to hops.map { hop -> linkedMapOf(
                "kind" to hop.kind, "posted_on_main" to hop.postedOnMain,
                "post_ms" to offset(hop.postedNs), "enter_ms" to offset(hop.enteredNs),
                "return_ms" to offset(hop.returnedNs), "callback_ms" to offset(hop.callbackNs),
            ) },
        )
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
) {
    val receiveToAcceptedMs: Double get() = receiveToProcessingMs + processingToAcceptedMs
    // This is actual acceptance-to-operation-start, including every wait.
    val acceptedToStartMs: Double get() = acceptedToDequeueMs + dequeuedToStartMs
    val dispatchMs: Double get() = receiveToAcceptedMs + acceptedToStartMs
    val dispatchExcludingBarrierMs: Double get() = dispatchMs - snapshotBarrierWaitMs
    val dispatchExcludingSchedulerQueueMs: Double get() = dispatchMs - schedulerQueueWaitMs

    fun responseFields(): Map<String, Any?> = linkedMapOf(
        "received_to_processing_start_ms" to receiveToProcessingMs,
        "processing_start_to_accepted_ms" to processingToAcceptedMs,
        "received_to_accepted_ms" to receiveToAcceptedMs,
        "accepted_to_dequeued_ms" to acceptedToDequeueMs,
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
