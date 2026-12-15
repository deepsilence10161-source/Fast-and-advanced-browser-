package com.gfbrowser

import com.gfbrowser.core.MetricsTracker
import com.gfbrowser.core.RelayOperationTrace
import com.gfbrowser.core.RelayTimingSample
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RelayTimingTest {
    @Test fun monotonicBoundariesSplitAcceptanceQueueAndExecutionExactly() = runBlocking {
        val times = ArrayDeque(listOf(1_017_000_000L, 1_050_000_000L))
        val trace = RelayOperationTrace(1_000_000_000L, 1_001_000_000L, 1_004_000_000L, 1_014_000_000L) { times.removeFirst() }
        assertEquals("ok", trace.measure { "ok" })
        val sample = trace.sample()!!
        assertEquals(1.0, sample.receiveToProcessingMs, 0.000001)
        assertEquals(3.0, sample.processingToAcceptedMs, 0.000001)
        assertEquals(4.0, sample.receiveToAcceptedMs, 0.000001)
        assertEquals(10.0, sample.acceptedToDequeueMs, 0.000001)
        assertEquals(3.0, sample.dequeuedToStartMs, 0.000001)
        assertEquals(13.0, sample.acceptedToStartMs, 0.000001)
        assertEquals(17.0, sample.dispatchMs, 0.000001)
        assertEquals(33.0, sample.executionMs, 0.000001)
        val fields = sample.responseFields()
        assertEquals(17.0, fields["received_to_operation_start_ms"] as Double, 0.000001)
        assertEquals(4.0, fields["received_to_accepted_ms"] as Double, 0.000001)
        assertEquals(13.0, fields["accepted_to_operation_start_ms"] as Double, 0.000001)
    }

    @Test fun invalidMonotonicOrderIsNotReported() = runBlocking {
        val trace = RelayOperationTrace(100L, 90L, 110L, 120L) { 130L }
        trace.measure { Unit }
        assertNull(trace.sample())
    }

    @Test fun boundedMetricsUseMedianAndNearestRankP95AndDoNotKeepUnknownPaths() {
        val metrics = MetricsTracker(4)
        for (i in 1..5) metrics.recordRelayTiming("GET /health", RelayTimingSample(0.0, i.toDouble(), 0.0, 0.0, (i * 10).toDouble()))
        metrics.recordRelayTiming("GET /private-secret", RelayTimingSample(0.0, 1.0, 0.0, 0.0, 1.0))
        metrics.recordRelayTiming("GET /health", RelayTimingSample(0.0, -1.0, 0.0, 0.0, 1.0))
        val relay = metrics.snapshot()["relay_timing"] as Map<*, *>
        val dispatch = relay["dispatch"] as Map<*, *>
        val health = dispatch["GET /health"] as Map<*, *>
        assertEquals(4, health["count"])
        assertEquals(3.5, health["p50_ms"])
        assertEquals(5.0, health["p95_ms"])
        assertEquals(5.0, health["max_ms"])
        assertFalse(dispatch.containsKey("OTHER"))
        assertTrue((relay["receive_to_accepted"] as Map<*, *>).containsKey("GET /health"))
        assertTrue((relay["accepted_to_dequeue"] as Map<*, *>).containsKey("GET /health"))
        metrics.reset()
        val after = metrics.snapshot()["relay_timing"] as Map<*, *>
        assertTrue((after["dispatch"] as Map<*, *>).isEmpty())
        assertTrue((after["accepted_to_start"] as Map<*, *>).isEmpty())
    }
}
