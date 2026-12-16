package com.gfbrowser.core

import java.util.ArrayDeque

/** In-memory response-payload and latency counters for `GET /metrics`. */
class MetricsTracker(private val capacity: Int = 2000) {
    private val lock = Any()
    private val latencySamples = LinkedHashMap<String, ArrayDeque<Double>>()
    private val relayDispatchSamples = LinkedHashMap<String, ArrayDeque<Double>>()
    private val relayAcceptSamples = LinkedHashMap<String, ArrayDeque<Double>>()
    private val relayWaitSamples = LinkedHashMap<String, ArrayDeque<Double>>()
    private val relayQueueSamples = LinkedHashMap<String, ArrayDeque<Double>>()
    private val relayPostDequeueSamples = LinkedHashMap<String, ArrayDeque<Double>>()
    private val relaySchedulerQueueSamples = LinkedHashMap<String, ArrayDeque<Double>>()
    private val relayBarrierSamples = LinkedHashMap<String, ArrayDeque<Double>>()
    private val relayAdjustedDispatchSamples = LinkedHashMap<String, ArrayDeque<Double>>()
    private val relayPredecessorSamples = LinkedHashMap<String, ArrayDeque<Double>>()
    private val relayExcludingPredecessorSamples = LinkedHashMap<String, ArrayDeque<Double>>()
    private val relayPickupSamples = LinkedHashMap<String, ArrayDeque<Double>>()
    private val relayMainHopSamples = LinkedHashMap<String, ArrayDeque<Double>>()
    private val relayExecutionSamples = LinkedHashMap<String, ArrayDeque<Double>>()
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

    fun recordRelayTiming(endpoint: String, sample: RelayTimingSample) = synchronized(lock) {
        val label = endpointLabel(endpoint)
        val components = listOf(sample.receiveToProcessingMs, sample.processingToAcceptedMs,
            sample.acceptedToDequeueMs, sample.dequeuedToStartMs, sample.executionMs,
            sample.schedulerQueueWaitMs, sample.snapshotBarrierWaitMs)
        if (label == "OTHER" || components.any { it < 0 || !it.isFinite() } ||
            sample.schedulerQueueWaitMs > sample.acceptedToStartMs ||
            sample.snapshotBarrierWaitMs > sample.acceptedToStartMs) return@synchronized
        fun add(map: MutableMap<String, ArrayDeque<Double>>, value: Double) {
            val bucket = map.getOrPut(label) { ArrayDeque() }
            bucket.addLast(value)
            while (bucket.size > capacity) bucket.pollFirst()
        }
        add(relayDispatchSamples, sample.dispatchMs)
        add(relayAcceptSamples, sample.receiveToAcceptedMs)
        add(relayWaitSamples, sample.acceptedToStartMs)
        add(relayQueueSamples, sample.acceptedToDequeueMs)
        add(relayPostDequeueSamples, sample.dequeuedToStartMs)
        add(relaySchedulerQueueSamples, sample.schedulerQueueWaitMs)
        add(relayBarrierSamples, sample.snapshotBarrierWaitMs)
        add(relayAdjustedDispatchSamples, sample.dispatchExcludingBarrierMs)
        sample.predecessorWaitMs?.takeIf { it >= 0 && it.isFinite() }?.let { add(relayPredecessorSamples, it) }
        sample.dispatchExcludingPredecessorMs?.takeIf { it >= 0 && it.isFinite() }?.let { add(relayExcludingPredecessorSamples, it) }
        sample.dequeueToPickupMs?.takeIf { it >= 0 && it.isFinite() }?.let { add(relayPickupSamples, it) }
        sample.firstMainHopQueueMs?.takeIf { it >= 0 && it.isFinite() }?.let { add(relayMainHopSamples, it) }
        add(relayExecutionSamples, sample.executionMs)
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
        relayDispatchSamples.clear()
        relayAcceptSamples.clear()
        relayWaitSamples.clear()
        relayQueueSamples.clear()
        relayPostDequeueSamples.clear()
        relaySchedulerQueueSamples.clear()
        relayBarrierSamples.clear()
        relayAdjustedDispatchSamples.clear()
        relayPredecessorSamples.clear()
        relayExcludingPredecessorSamples.clear()
        relayPickupSamples.clear()
        relayMainHopSamples.clear()
        relayExecutionSamples.clear()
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
                latencySamples.mapValues { it.value.toList() }, relayDispatchSamples.mapValues { it.value.toList() },
                relayAcceptSamples.mapValues { it.value.toList() }, relayWaitSamples.mapValues { it.value.toList() },
                relayQueueSamples.mapValues { it.value.toList() }, relayPostDequeueSamples.mapValues { it.value.toList() },
                relaySchedulerQueueSamples.mapValues { it.value.toList() }, relayBarrierSamples.mapValues { it.value.toList() },
                relayAdjustedDispatchSamples.mapValues { it.value.toList() }, relayExecutionSamples.mapValues { it.value.toList() },
                relayPredecessorSamples.mapValues { it.value.toList() }, relayExcludingPredecessorSamples.mapValues { it.value.toList() },
                relayPickupSamples.mapValues { it.value.toList() }, relayMainHopSamples.mapValues { it.value.toList() })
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
            "relay_timing" to linkedMapOf(
                "definition" to "receive is the complete-message callback; raw dispatch includes all waits. Predecessor adjustment covers registered dependencies only while enqueued. Mixed/burst samples are diagnostic, not an idle single-command SLA.",
                "dispatch" to summarize(copy.relayDispatch),
                "dispatch_excluding_snapshot_barrier" to summarize(copy.relayAdjustedDispatch),
                "receive_to_accepted" to summarize(copy.relayAccept),
                "accepted_to_start" to summarize(copy.relayWait),
                "accepted_to_dequeue" to summarize(copy.relayQueue),
                "dequeue_to_start" to summarize(copy.relayPostDequeue),
                "scheduler_queue_wait" to summarize(copy.relaySchedulerQueue),
                "snapshot_barrier_wait" to summarize(copy.relayBarrier),
                "predecessor_wait" to summarize(copy.relayPredecessor),
                "dispatch_excluding_predecessor_all_workloads" to summarize(copy.relayExcludingPredecessor),
                "dequeue_to_worker_pickup" to summarize(copy.relayPickup),
                "first_main_hop_queue" to summarize(copy.relayMainHop),
                "execution" to summarize(copy.relayExecution),
            ),
        )
    }

    private data class Snapshot(
        val total: Long,
        val actions: Long,
        val egress: Map<String, Long>,
        val calls: Map<String, Long>,
        val latency: Map<String, List<Double>>,
        val relayDispatch: Map<String, List<Double>>,
        val relayAccept: Map<String, List<Double>>,
        val relayWait: Map<String, List<Double>>,
        val relayQueue: Map<String, List<Double>>,
        val relayPostDequeue: Map<String, List<Double>>,
        val relaySchedulerQueue: Map<String, List<Double>>,
        val relayBarrier: Map<String, List<Double>>,
        val relayAdjustedDispatch: Map<String, List<Double>>,
        val relayExecution: Map<String, List<Double>>,
        val relayPredecessor: Map<String, List<Double>>,
        val relayExcludingPredecessor: Map<String, List<Double>>,
        val relayPickup: Map<String, List<Double>>,
        val relayMainHop: Map<String, List<Double>>,
    )

    private fun summarize(samples: Map<String, List<Double>>): Map<String, Any?> = samples.mapValues { (_, values) ->
        val sorted = values.sorted()
        val n = sorted.size
        val median = if (n % 2 == 0) (sorted[n / 2 - 1] + sorted[n / 2]) / 2 else sorted[n / 2]
        val p95Index = (kotlin.math.ceil(n * 0.95).toInt() - 1).coerceIn(0, n - 1)
        linkedMapOf("count" to n, "p50_ms" to round3(median),
            "p95_ms" to round3(sorted[p95Index]), "max_ms" to round3(sorted.last()))
    }

    companion object {
        private const val PREFIX = "/v1/profiles/default"
        private val globalPaths = setOf("/health", "/v1/metrics", "/v1/access", "/v1/access/revoke")
        private val profilePaths = setOf(
            "/health", "/tabs", "/goto", "/back", "/forward", "/reload", "/stop", "/click", "/type",
            "/scroll", "/keyboard", "/select", "/check", "/hover", "/human/click", "/human/type",
            "/human/scroll", "/screenshot", "/snapshot", "/snapshot_delta", "/console", "/errors", "/dialogs", "/evaluate",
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
