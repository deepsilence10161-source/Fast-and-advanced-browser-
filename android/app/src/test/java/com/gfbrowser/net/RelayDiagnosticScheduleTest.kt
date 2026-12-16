package com.gfbrowser.net

import com.gfbrowser.core.DiagnosticSchedule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class RelayDiagnosticScheduleTest {
    @Test fun sameTabDependencyAndRealWorkerPickupAreReportedWithoutChangingOrder() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = RelayLaneScheduler<String>(scope)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val observed = CompletableDeferred<DiagnosticSchedule>()
        try {
            val ordered = RelayWorkSpec(RelayLane.FAST, RelayWorkKind.ORDERED, "a")
            val first = scheduler.submit(ordered, System.nanoTime()) {
                entered.complete(Unit); release.await(); "first"
            }!!
            withTimeout(2_000) { entered.await() }
            val second = scheduler.submit(ordered, System.nanoTime()) { gate ->
                observed.complete(gate.diagnosticSchedule()); "second"
            }!!
            val health = scheduler.submit(RelayWorkSpec(RelayLane.FAST, RelayWorkKind.GLOBAL), System.nanoTime()) { "health" }!!
            assertEquals("health", withTimeout(2_000) { health.result.await() })
            delay(30)
            assertFalse(second.result.isCompleted)
            release.complete(Unit)
            assertEquals("first", withTimeout(2_000) { first.result.await() })
            assertEquals("second", withTimeout(2_000) { second.result.await() })
            val diagnostic = withTimeout(2_000) { observed.await() }
            assertEquals(listOf("ORDERED"), diagnostic.priorKinds)
            assertEquals("FAST", diagnostic.lane)
            assertTrue(diagnostic.enqueueLockRequestedNs <= diagnostic.enqueueLockAcquiredNs)
            assertTrue(diagnostic.enqueueLockAcquiredNs <= diagnostic.enqueuedNs)
            assertTrue(diagnostic.dependenciesReadyNs - diagnostic.enqueuedNs >= 1_000_000L)
            assertTrue(diagnostic.dependenciesReadyNs <= diagnostic.selectedNs)
            assertTrue(diagnostic.selectedNs <= diagnostic.workerPickupNs)
            assertTrue(diagnostic.workerPickupNs <= diagnostic.workerLockRequestedNs)
            assertTrue(diagnostic.workerLockRequestedNs <= diagnostic.workerLockAcquiredNs)
            assertTrue(diagnostic.selectionLockWaitNs >= 0L)
            assertTrue(diagnostic.selectionScanNs >= 0L)
        } finally {
            release.complete(Unit)
            scheduler.close()
            scope.cancel()
        }
    }

    @Test fun sameTabSnapshotReleaseIsIdentifiedByKind() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = RelayLaneScheduler<String>(scope)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val observed = CompletableDeferred<DiagnosticSchedule>()
        try {
            val capture = scheduler.submit(RelayWorkSpec(RelayLane.SLOW, RelayWorkKind.SNAPSHOT, "a", "key"), System.nanoTime()) { gate ->
                gate.captureStarted(); entered.complete(Unit); release.await(); gate.pixelsSecured(); "jpeg"
            }!!
            withTimeout(2_000) { entered.await() }
            val follow = scheduler.submit(RelayWorkSpec(RelayLane.FAST, RelayWorkKind.ORDERED, "a"), System.nanoTime()) { gate ->
                observed.complete(gate.diagnosticSchedule()); "ordered"
            }!!
            delay(20)
            assertFalse(follow.result.isCompleted)
            release.complete(Unit)
            assertEquals("ordered", withTimeout(2_000) { follow.result.await() })
            assertEquals("jpeg", withTimeout(2_000) { capture.result.await() })
            val diagnostic = withTimeout(2_000) { observed.await() }
            assertEquals(listOf("SNAPSHOT"), diagnostic.priorKinds)
            assertTrue(diagnostic.enqueuedNs <= diagnostic.dependenciesReadyNs)
            assertTrue(diagnostic.dependenciesReadyNs <= diagnostic.selectedNs)
        } finally {
            release.complete(Unit)
            scheduler.close()
            scope.cancel()
        }
    }
}
