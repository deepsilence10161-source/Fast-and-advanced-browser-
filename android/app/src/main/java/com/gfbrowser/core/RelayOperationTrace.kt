package com.gfbrowser.core

/**
 * Monotonic timestamps inside the phone process. `received` is captured at the
 * first instruction of OkHttp's complete WebSocket onMessage callback. `start`
 * is immediately before the operation/engine call, after verification, parsing,
 * routing and any queue wait. No payload, URL, key or wall-clock time is stored.
 */
class RelayOperationTrace(
    private val receivedNanos: Long,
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
        if (start < receivedNanos || finish < start) return null
        return RelayTimingSample((start - receivedNanos) / 1_000_000.0, (finish - start) / 1_000_000.0)
    }
}

data class RelayTimingSample(val dispatchMs: Double, val executionMs: Double) {
    fun responseFields(): Map<String, Any?> = linkedMapOf(
        "received_to_operation_start_ms" to dispatchMs,
        "operation_execution_ms" to executionMs,
        "clock" to "monotonic_on_device",
    )
}
