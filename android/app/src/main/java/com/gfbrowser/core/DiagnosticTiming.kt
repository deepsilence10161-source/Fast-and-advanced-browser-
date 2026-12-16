package com.gfbrowser.core

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Diagnostic-only build: no dispatch, admission or ordering policy is changed. */
internal data class DiagnosticSchedule(
    val enqueuedNs: Long,
    val dependenciesReadyNs: Long,
    val selectedNs: Long,
    val workerPickupNs: Long,
    val enqueueLockRequestedNs: Long,
    val enqueueLockAcquiredNs: Long,
    val workerLockRequestedNs: Long,
    val workerLockAcquiredNs: Long,
    val selectionLockWaitNs: Long,
    val selectionScanNs: Long,
    val priorKinds: List<String>,
    val lane: String,
)

/** Carries the existing trace through the existing target context, without a dispatcher change. */
internal class DiagnosticTraceContext(val trace: RelayOperationTrace) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<DiagnosticTraceContext>
}

/** Only fixed labels and monotonic timestamps; never record page data or credentials. */
internal class DiagnosticMainHop(val kind: String, val postedOnMain: Boolean) {
    val postedNs: Long = System.nanoTime()
    @Volatile var enteredNs: Long = 0L
        private set
    @Volatile var returnedNs: Long = 0L
        private set
    @Volatile var callbackNs: Long = 0L
        private set

    fun entered() { enteredNs = System.nanoTime() }
    fun returned() { returnedNs = System.nanoTime() }
    fun callback() { callbackNs = System.nanoTime() }
}
