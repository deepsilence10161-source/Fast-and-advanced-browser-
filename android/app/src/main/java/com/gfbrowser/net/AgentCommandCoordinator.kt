package com.gfbrowser.net

import com.gfbrowser.core.AgentExecutionHooks
import com.gfbrowser.core.ApiError
import com.gfbrowser.core.AuthPrincipal
import com.gfbrowser.core.CommandLayer
import com.gfbrowser.core.FrameCapture
import com.gfbrowser.core.Json
import com.gfbrowser.core.LiveFrameSink
import com.gfbrowser.core.RelayOperationTrace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal data class RelayAdmissionTiming(
    val receivedAtNs: Long,
    val processingAtNs: Long,
    val receivedOnMain: Boolean,
    val processingOnMain: Boolean,
)

internal class CoordinatedCommand(
    val ticket: RelayTaskTicket<Map<String, Any?>>,
    private val traceRef: AtomicReference<RelayOperationTrace?>,
) {
    val trace: RelayOperationTrace? get() = traceRef.get()
}

/** Shared admission and per-tab ordering for the relay and loopback HTTP transports. */
internal class AgentCommandCoordinator(private val layer: CommandLayer) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val scheduler = RelayLaneScheduler<Map<String, Any?>>(scope)
    private val admissionLock = Any()
    private var stopping = false
    private val frameId = AtomicLong()

    fun isStop(method: String, path: String): Boolean = method == "POST" &&
        path.trimEnd('/') == "${layer.config.endpointProfiles}/stop"

    /** Reject new submissions while stop preempts outstanding work. */
    fun beginStop() = synchronized(admissionLock) {
        if (stopping) throw notStarted("queue_stopping_not_started")
        stopping = true
        scheduler.cancelAll()
    }

    fun endStop() = synchronized(admissionLock) { stopping = false }
    fun cancelAll() = synchronized(admissionLock) { scheduler.cancelAll() }
    fun cancel(commands: Collection<CoordinatedCommand>) = synchronized(admissionLock) {
        scheduler.cancelTickets(commands.map { it.ticket })
    }

    /** This is non-suspending: acceptance never waits for operation completion. */
    fun submit(
        method: String,
        rawPath: String,
        query: Map<String, String>,
        body: JSONObject?,
        principal: AuthPrincipal?,
        relayTiming: RelayAdmissionTiming? = null,
        liveFrameSink: LiveFrameSink? = null,
    ): CoordinatedCommand {
        val path = rawPath.trimEnd('/').ifEmpty { "/" }
        layer.validateAdmission(path, principal)
        val relative = path.removePrefix(layer.config.endpointProfiles)
        val globalRead = method == "GET" && (path == "/health" || path == "/v1/metrics" ||
            relative in setOf("/health", "/tabs", "/console", "/errors", "/dialogs", "/network", "/downloads"))
        val control = method == "POST" && relative == "/tabs"
        // Index-based media downloads first read the target page's media list.
        val fileOrTransfer = relative in setOf("/file/push", "/file/pull") ||
            (relative == "/media/download" && Json.str(body, "url") != null)
        val slow = relative in setOf("/screenshot", "/screencast", "/media", "/media/download", "/file/push", "/file/pull")
        val kind = when {
            control -> RelayWorkKind.CONTROL
            globalRead || fileOrTransfer || !path.startsWith(layer.config.endpointProfiles + "/") -> RelayWorkKind.GLOBAL
            method == "POST" && relative == "/screenshot" -> RelayWorkKind.SNAPSHOT
            method == "POST" && relative == "/screencast" -> RelayWorkKind.STREAM
            else -> RelayWorkKind.ORDERED
        }
        val lane = if (slow) RelayLane.SLOW else RelayLane.FAST
        val explicitTarget = if (kind == RelayWorkKind.GLOBAL || control) null else targetFrom(body, query)
        val traceRef = AtomicReference<RelayOperationTrace?>()
        return synchronized(admissionLock) {
            if (stopping) throw notStarted("queue_stopping_not_started")
            if (kind != RelayWorkKind.GLOBAL && kind != RelayWorkKind.CONTROL && explicitTarget == null && scheduler.hasPendingTabControl()) {
                // Guessing an implicit active tab during a pending focus/open/close
                // could send a command to the wrong page.
                throw notStarted("tab_change_pending_not_started")
            }
            val tabId = when (kind) {
                RelayWorkKind.GLOBAL, RelayWorkKind.CONTROL -> null
                else -> explicitTarget ?: layer.activeTabIdSnapshot()
            }
            val key = if (kind == RelayWorkKind.SNAPSHOT) {
                val quality = Json.int(body, "quality", layer.config.screenshotDefaultQuality).coerceIn(10, 100)
                val width = Json.int(body, "maxWidth", layer.config.screenshotDefaultMaxWidth).coerceIn(160, 2048)
                val fullPage = Json.bool(body, "fullPage", false)
                // No response is shared across principal classes/scopes.
                "$quality:$width:$fullPage:${principal?.kind}:${principal?.scope}:${layer.captureRevisionSnapshot()}"
            } else null
            val spec = RelayWorkSpec(lane, kind, tabId, key)
            // The last instant before bounded scheduler insertion is acceptance.
            val acceptedAtNs = System.nanoTime()
            val ticket = scheduler.submit(spec, acceptedAtNs) { gate ->
                val trace = relayTiming?.let { timing ->
                    RelayOperationTrace(timing.receivedAtNs, timing.processingAtNs, acceptedAtNs,
                        gate.dequeuedAtNs, timing.receivedOnMain, timing.processingOnMain).also {
                        it.recordSchedulerWait(gate.workerReadyAtNs, gate::barrierWaitNanos)
                        it.recordSchedulerBreakdown(gate.enqueuedAtNs, gate.predecessorReadyAtNs(), gate.workerPickupAtNs)
                        if (gate.coalesced) it.markCoalesced()
                        traceRef.set(it)
                    }
                }
                val elapsed = ((System.nanoTime() - acceptedAtNs) / 1_000_000L).coerceAtLeast(0L)
                val remaining = 30_000L - elapsed
                if (remaining <= 0L) throw notStarted("queue_expired_not_started")
                val duration = when {
                    relative == "/evaluate" -> minOf(remaining, 10_000L)
                    relative == "/screencast" && Json.bool(body, "stream", false) ->
                        Json.int(body, "durationMs", 30_000).coerceIn(100, layer.config.liveStreamMaxDurationMs).toLong() + 10_000L
                    else -> remaining
                }
                val hooks = AgentExecutionHooks(
                    pixelsSecured = if (kind == RelayWorkKind.SNAPSHOT && !gate.coalesced) gate::pixelsSecured else null,
                    captureStarted = if (kind == RelayWorkKind.SNAPSHOT && !gate.coalesced) gate::captureStarted else null,
                    captureMutationStarted = if (kind == RelayWorkKind.SNAPSHOT && !gate.coalesced) gate::captureMutationStarted else null,
                    captureMutationRestored = if (kind == RelayWorkKind.SNAPSHOT && !gate.coalesced) gate::captureMutationRestored else null,
                    sharedSnapshot = if (gate.coalesced) ({ gate.sharedResult() }) else null,
                    scheduleFrame = if (kind == RelayWorkKind.STREAM) ({ capture ->
                        scheduleFrame(requireNotNull(tabId), capture)
                    }) else null,
                    liveFrameSink = if (kind == RelayWorkKind.STREAM) liveFrameSink else null,
                )
                withTimeout(duration) { layer.dispatchCoordinated(method, path, query, body, principal, trace, tabId, hooks) }
            } ?: throw notStarted("queue_full_not_started")
            CoordinatedCommand(ticket, traceRef)
        }
    }

    /** Shared by agent streams and the native activity-panel preview. */
    internal suspend fun scheduleFrame(tabId: String, capture: FrameCapture): ByteArray? {
        currentCoroutineContext().ensureActive()
        val key = "frame-${frameId.incrementAndGet()}"
        val ticket = synchronized(admissionLock) {
            if (stopping) return null
            scheduler.submit(RelayWorkSpec(RelayLane.SLOW, RelayWorkKind.SNAPSHOT, tabId, key), System.nanoTime()) { gate ->
                layer.withTarget(tabId) { mapOf("frame" to capture(gate::pixelsSecured, gate::captureStarted)) }
            }
        } ?: return null
        return try {
            ticket.result.await()["frame"] as? ByteArray
        } catch (cancelled: CancellationException) {
            ticket.cancel()
            throw cancelled
        } catch (_: RelayCaptureTimedOut) {
            null
        } catch (_: RelayWorkCancelled) {
            currentCoroutineContext().ensureActive()
            null
        }
    }

    private fun targetFrom(body: JSONObject?, query: Map<String, String>): String? {
        val bodyValues = listOf("tab_id", "tabId").mapNotNull { key ->
            if (body == null || !body.has(key) || body.isNull(key)) null else {
                (body.opt(key) as? String)?.takeIf { it.isNotBlank() && it.length <= 256 }
                    ?: throw ApiError.badRequest("$key must be a non-empty tab ID.")
            }
        }
        val queryValue = query["tab_id"]?.also {
            if (it.isBlank() || it.length > 256) throw ApiError.badRequest("tab_id must be a non-empty tab ID.")
        }
        val values = bodyValues + listOfNotNull(queryValue)
        if (values.distinct().size > 1) throw ApiError.badRequest("Conflicting tab IDs.")
        return values.firstOrNull()
    }

    private fun notStarted(reason: String) = ApiError(503, "unavailable", "The command was not started.", reason)
}
