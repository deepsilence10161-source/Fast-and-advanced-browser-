package com.gfbrowser

import com.gfbrowser.core.MetricsTracker
import com.gfbrowser.core.RelayOperationTrace
import com.gfbrowser.core.RelayTimingSample
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RelayTimingTest {
    @Test fun startAndExecutionIntervalsUseDistinctMonotonicBoundaries() = runBlocking {
        val times = ArrayDeque(listOf(1_010_000_000L, 1_043_000_000L))
        val trace = RelayOperationTrace(1_000_000_000L) { times.removeFirst() }
        assertEquals("ok", trace.measure { "ok" })
        assertEquals(10.0, trace.sample()!!.dispatchMs, 0.000001)
        assertEquals(33.0, trace.sample()!!.executionMs, 0.000001)
    }

    @Test fun boundedMetricsUseMedianAndNearestRankP95AndDoNotKeepUnknownPaths() {
        val metrics = MetricsTracker(4)
        for (i in 1..5) metrics.recordRelayTiming("GET /health", RelayTimingSample(i.toDouble(), (i * 10).toDouble()))
        metrics.recordRelayTiming("GET /private-secret", RelayTimingSample(1.0, 1.0))
        val relay = metrics.snapshot()["relay_timing"] as Map<*, *>
        val dispatch = relay["dispatch"] as Map<*, *>
        val health = dispatch["GET /health"] as Map<*, *>
        assertEquals(4, health["count"])
        assertEquals(3.5, health["p50_ms"])
        assertEquals(5.0, health["p95_ms"])
        assertEquals(5.0, health["max_ms"])
        assertFalse(dispatch.containsKey("OTHER"))
        metrics.reset()
        val after = metrics.snapshot()["relay_timing"] as Map<*, *>
        assertTrue((after["dispatch"] as Map<*, *>).isEmpty())
    }
}
