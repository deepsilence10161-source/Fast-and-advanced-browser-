package com.gfbrowser

import com.gfbrowser.core.AgentState
import com.gfbrowser.core.CommandLayer
import com.gfbrowser.core.GfConfig
import com.gfbrowser.core.MetricsTracker
import com.gfbrowser.net.HttpApi
import org.junit.Assert.*
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TransportMetricsTest {
    @Test fun concurrentTotalsDoNotLoseIncrements() {
        val metrics = MetricsTracker()
        val ready = CountDownLatch(8)
        val start = CountDownLatch(1)
        val workers = (0 until 8).map {
            Thread {
                ready.countDown()
                start.await()
                repeat(1_000) { metrics.recordEgress("GET /health", 3); metrics.countAction() }
            }.also { it.start() }
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        start.countDown()
        workers.forEach { it.join(5_000); assertFalse(it.isAlive) }
        assertEquals(24_000L, metrics.totalEgressBytes)
        assertEquals(8_000L, metrics.actionCount)
    }

    @Test fun arbitraryPathsCannotGrowMetricsOrExposeTheirContents() {
        val metrics = MetricsTracker()
        repeat(1_000) {
            val path = "GET /unknown/private-fixture-$it"
            metrics.recordLatency(path, 1.0)
            metrics.recordEgress(path, 3)
        }
        val snapshot = metrics.snapshot()
        assertEquals(3_000L, snapshot["total_egress_bytes"])
        assertEquals(setOf("OTHER"), (snapshot["calls"] as Map<*, *>).keys)
        assertEquals(setOf("OTHER"), (snapshot["latency"] as Map<*, *>).keys)
        assertFalse(snapshot.toString().contains("private-fixture"))
    }

    @Test fun successfulHttpResponseCountsItsUtf8BodyExactlyOnce() {
        val layer = CommandLayer(GfConfig(), CoreLogicTest.FakeEngine(), AgentState(gfMode = true))
        val http = HttpApi(layer) { "unused" }
        val port = http.start("127.0.0.1", 0)
        try {
            val connection = URL("http://127.0.0.1:$port/health").openConnection() as HttpURLConnection
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            val bytes = connection.inputStream.use { it.readBytes() }
            connection.disconnect()
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (((layer.metrics.snapshot()["calls"] as Map<*, *>)["GET /health"] != 1L) && System.nanoTime() < end) Thread.yield()
            assertEquals(bytes.size.toLong(), layer.metrics.totalEgressBytes)
            val counts = layer.metrics.snapshot()["calls"] as Map<*, *>
            assertEquals(1L, counts["GET /health"])
        } finally {
            http.stop()
        }
    }
}
