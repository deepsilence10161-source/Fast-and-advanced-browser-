package com.gfbrowser.core

/**
 * Monotonic timestamps inside the phone process. Receive is the first instruction
 * in OkHttp's complete-message callback; processing starts on the dedicated
 * background inbound worker; acceptance is immediately before successful queue
 * insertion; dequeue is when the serial command worker takes the command; start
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
    @Volatile private var startedNanos: Long? = null
    @Volatile private var finishedNanos: Long? = null

    suspend fun <T> measure(block: suspend () -> T): T {
        check(startedNanos == null) { "Operation trace was already started" }
        startedNanos = clockNanos()
        try { return block() } finally { finishedNanos = clockNanos() }
    }

    fun sample(): RelayTimingSample? {
        val start = startedNanos ?: return null
        val finish = finishedNanos ?: return null
        if (processingNanos < receivedNanos || acceptedNanos < processingNanos ||
            dequeuedNanos < acceptedNanos || start < dequeuedNanos || finish < start) return null
        return RelayTimingSample(
            (processingNanos - receivedNanos) / 1_000_000.0,
            (acceptedNanos - processingNanos) / 1_000_000.0,
            (dequeuedNanos - acceptedNanos) / 1_000_000.0,
            (start - dequeuedNanos) / 1_000_000.0,
            (finish - start) / 1_000_000.0,
            receivedOnMain,
            processingOnMain,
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
) {
    val receiveToAcceptedMs: Double get() = receiveToProcessingMs + processingToAcceptedMs
    // This is NOT pure thread-hop latency: it includes the serial queue wait.
    val acceptedToStartMs: Double get() = acceptedToDequeueMs + dequeuedToStartMs
    val dispatchMs: Double get() = receiveToAcceptedMs + acceptedToStartMs

    fun responseFields(): Map<String, Any?> = linkedMapOf(
        "received_to_processing_start_ms" to receiveToProcessingMs,
        "processing_start_to_accepted_ms" to processingToAcceptedMs,
        "received_to_accepted_ms" to receiveToAcceptedMs,
        "accepted_to_dequeued_ms" to acceptedToDequeueMs,
        "dequeued_to_operation_start_ms" to dequeuedToStartMs,
        "accepted_to_operation_start_ms" to acceptedToStartMs,
        // Retained for clients that consumed the earlier 1.2.1 candidate field.
        "received_to_operation_start_ms" to dispatchMs,
        "operation_execution_ms" to executionMs,
        "receive_callback_on_main_thread" to receivedOnMain,
        "acceptance_worker_on_main_thread" to processingOnMain,
        "clock" to "monotonic_on_device",
    )
}
