package com.gfbrowser.core

import java.util.ArrayDeque

/** In-memory response-payload and latency counters for `GET /metrics`. */
class MetricsTracker(private val capacity: Int = 2000) {
    private val lock = Any()
    private val latencySamples = LinkedHashMap<String, ArrayDeque<Double>>()
    private val egressByEndpoint = LinkedHashMap<String, Long>()
    private val callsByEndpoint = LinkedHashMap<String, Long>()
    private var egressTotal = 0L
    private var actions = 0L

    val totalEgressBytes: Long get() = synchronized(lock) { egressTotal }
    val actionCount: Long get() = synchronized(lock) { actions }

    fun recordLatency(endpoint: String, milliseconds: Double) = synchronized(lock) {
        val bucket = latencySamples.getOrPut(endpointLabel(endpoint)) { ArrayDeque() }
        bucket.addLast(milliseconds)
        while (bucket.size > capacity) bucket.pollFirst()
    }

    fun recordEgress(endpoint: String, bytes: Long) = synchronized(lock) {
        if (bytes <= 0) return@synchronized
        val label = endpointLabel(endpoint)
        egressTotal += bytes
        egressByEndpoint[label] = (egressByEndpoint[label] ?: 0L) + bytes
        callsByEndpoint[label] = (callsByEndpoint[label] ?: 0L) + 1L
    }

    fun countAction() = synchronized(lock) { actions += 1 }

    /** Reset and individual counter updates are serialized, not interleaved. */
    fun reset() = synchronized(lock) {
        latencySamples.clear()
        egressByEndpoint.clear()
        callsByEndpoint.clear()
        egressTotal = 0
        actions = 0
    }

    fun recentLatencySamples(endpoint: String, limit: Int = 100): List<Double> = synchronized(lock) {
        (latencySamples[endpointLabel(endpoint)]?.toList() ?: emptyList()).takeLast(limit.coerceIn(0, 200)).map { round3(it) }
    }

    fun snapshot(): Map<String, Any?> {
        // Copy under the same lock as updates/resets, then sort outside it.
        val copy = synchronized(lock) {
            Snapshot(egressTotal, actions, egressByEndpoint.toMap(), callsByEndpoint.toMap(),
                latencySamples.mapValues { it.value.toList() })
        }
        val latency = LinkedHashMap<String, Any?>()
        for ((endpoint, samples) in copy.latency) {
            val values = samples.sorted()
            if (values.isEmpty()) continue
            latency[endpoint] = linkedMapOf(
                "count" to values.size,
                "min_ms" to round3(values.first()),
                "median_ms" to round3(values[values.size / 2]),
                "p95_ms" to round3(values[((values.size - 1) * 0.95).toInt().coerceIn(0, values.size - 1)]),
                "max_ms" to round3(values.last()),
            )
        }
        val top = copy.egress.entries.sortedByDescending { it.value }.take(20)
        return linkedMapOf(
            "total_egress_bytes" to copy.total,
            "total_egress_megabytes" to round3(copy.total / 1_048_576.0),
            "action_count" to copy.actions,
            "calls" to copy.calls,
            "top_endpoints" to top.map { linkedMapOf("endpoint" to it.key, "bytes" to it.value) },
            "latency" to latency,
        )
    }

    private data class Snapshot(
        val total: Long,
        val actions: Long,
        val egress: Map<String, Long>,
        val calls: Map<String, Long>,
        val latency: Map<String, List<Double>>,
    )

    companion object {
        private const val PREFIX = "/v1/profiles/default"
        private val globalPaths = setOf("/health", "/v1/metrics", "/v1/access", "/v1/access/revoke")
        private val profilePaths = setOf(
            "/health", "/tabs", "/goto", "/back", "/forward", "/reload", "/stop", "/click", "/type",
            "/scroll", "/keyboard", "/select", "/check", "/hover", "/human/click", "/human/type",
            "/human/scroll", "/screenshot", "/snapshot", "/console", "/errors", "/dialogs", "/evaluate",
            "/network", "/media", "/media/download", "/screencast", "/downloads", "/file/push", "/file/pull",
            "/intervention", "/clear-intervention", "/activity/note", "/upload",
        )

        /** Unknown paths are neither stored nor allowed to create unbounded metric keys. */
        fun endpointLabel(endpoint: String): String {
            if (endpoint == "WS heartbeat" || endpoint == "WS protocol") return endpoint
            val split = endpoint.indexOf(' ')
            if (split <= 0) return "OTHER"
            val method = endpoint.substring(0, split)
            if (method != "GET" && method != "POST" && method != "HEAD") return "OTHER"
            val path = endpoint.substring(split + 1).trimEnd('/').ifEmpty { "/" }
            val allowed = path in globalPaths || (path.startsWith(PREFIX + "/") && path.removePrefix(PREFIX) in profilePaths)
            return if (allowed) "$method $path" else "OTHER"
        }
    }

    private fun round3(value: Double): Double = Math.round(value * 1000.0) / 1000.0
}
