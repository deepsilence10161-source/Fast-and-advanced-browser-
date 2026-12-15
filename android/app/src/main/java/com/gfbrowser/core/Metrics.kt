package com.gfbrowser.core

import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

/** Egress + latency + action counters for `GET /metrics`. */
class MetricsTracker(private val capacity: Int = 2000) {
    private val latencySamples = ConcurrentHashMap<String, ArrayDeque<Double>>()
    private val egressByEndpoint = ConcurrentHashMap<String, Long>()
    private val callsByEndpoint = ConcurrentHashMap<String, Long>()

    @Volatile var totalEgressBytes: Long = 0
        private set

    @Volatile var actionCount: Long = 0
        private set

    fun recordLatency(endpoint: String, milliseconds: Double) {
        val bucket = latencySamples.getOrPut(endpoint) { ArrayDeque() }
        synchronized(bucket) {
            bucket.addLast(milliseconds)
            while (bucket.size > capacity) bucket.pollFirst()
        }
    }

    fun recordEgress(endpoint: String, bytes: Long) {
        if (bytes <= 0) return
        totalEgressBytes += bytes
        egressByEndpoint.merge(endpoint, bytes) { old, new -> old + new }
        callsByEndpoint.merge(endpoint, 1L) { old, new -> old + new }
    }

    fun countAction() {
        actionCount += 1
    }

    fun reset() {
        latencySamples.clear()
        egressByEndpoint.clear()
        callsByEndpoint.clear()
        totalEgressBytes = 0
        actionCount = 0
    }

    fun recentLatencySamples(endpoint: String, limit: Int = 100): List<Double> {
        val bucket = latencySamples[endpoint] ?: return emptyList()
        return synchronized(bucket) { bucket.toList().takeLast(limit.coerceIn(0, 200)).map { round3(it) } }
    }

    fun snapshot(): Map<String, Any?> {
        val latency = LinkedHashMap<String, Any?>()
        for ((endpoint, bucket) in latencySamples) {
            val values = synchronized(bucket) { bucket.toList() }.sorted()
            if (values.isEmpty()) continue
            latency[endpoint] = linkedMapOf(
                "count" to values.size,
                "min_ms" to round3(values.first()),
                "median_ms" to round3(values[values.size / 2]),
                "p95_ms" to round3(values[((values.size - 1) * 0.95).toInt().coerceIn(0, values.size - 1)]),
                "max_ms" to round3(values.last()),
            )
        }
        val top = egressByEndpoint.entries.sortedByDescending { it.value }.take(20)
        return linkedMapOf(
            "total_egress_bytes" to totalEgressBytes,
            "total_egress_megabytes" to round3(totalEgressBytes / 1_048_576.0),
            "action_count" to actionCount,
            "calls" to callsByEndpoint.toMap(),
            "top_endpoints" to top.map { linkedMapOf("endpoint" to it.key, "bytes" to it.value) },
            "latency" to latency,
        )
    }

    private fun round3(value: Double): Double = Math.round(value * 1000.0) / 1000.0
}
