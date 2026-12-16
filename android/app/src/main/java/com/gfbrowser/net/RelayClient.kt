package com.gfbrowser.net

import android.os.Looper
import com.gfbrowser.core.ApiError
import com.gfbrowser.core.AuthPrincipal
import com.gfbrowser.core.CommandLayer
import com.gfbrowser.core.HmacEnvelope
import com.gfbrowser.core.Json
import com.gfbrowser.core.RelayUrlPolicy
import com.gfbrowser.core.OriginPolicy
import com.gfbrowser.core.RelayOperationTrace
import com.gfbrowser.core.LiveFrame
import com.gfbrowser.core.LiveFrameDelivery
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Outbound WebSocket relay (survives carrier NAT — the phone dials out, the hub
 * never dials in). Envelopes are HMAC-SHA256 signed as `HMAC(key, "id|ts|op|argsJson")`.
 * Only runs while GF Mode is ON. The relay holds no master token: it is always
 * treated as a scoped "full" principal and cannot manage /v1/access.
 */
class RelayClient(
    private val layer: CommandLayer,
    private val url: String,
    private val hmacKey: String,
    testClient: OkHttpClient? = null,
    // Test-only observations contain no frame/key contents.
    private val testInboundThread: ((String) -> Unit)? = null,
    private val testBeforeStopLaunch: (() -> Unit)? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // A bounded serial inbox preserves frame order without doing authentication,
    // parsing or routing on a UI thread (or blocking OkHttp's reader callback).
    private val inboundDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "GF-Relay-Receive").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val inbound = Channel<InboundFrame>(64)
    private val inboundLock = Any()
    private var inboundChars = 0L
    private var inboundWorker: Job? = null
    private val client = testClient ?: OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .pingInterval(layer.config.heartbeatSeconds.toLong() * 2, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val relayPrincipal = AuthPrincipal(kind = "relay", scope = "full", label = "relay")
    private val connected = AtomicBoolean(false)
    private val socketLock = Any()
    @Volatile private var socket: WebSocket? = null
    @Volatile private var reconnectJob: Job? = null
    private val commandLock = Any()
    private val seen = LinkedHashMap<String, Long>()
    private var stopping = false
    private data class ActiveRelayCommand(val socket: WebSocket, val command: CoordinatedCommand)
    private val activeCommands = LinkedHashMap<String, ActiveRelayCommand>()

    private data class InboundFrame(val socket: WebSocket, val raw: String, val receivedAtNs: Long, val receivedOnMain: Boolean)
    @Volatile var lastConnectAtMs: Long = 0L
        private set
    @Volatile var connectAttempts: Int = 0
        private set

    val isConnected: Boolean get() = connected.get()

    @Synchronized fun start() {
        require(RelayUrlPolicy.isAllowed(url)) { "Relay requires WSS without URL credentials." }
        check(scope.isActive) { "A stopped relay client cannot be restarted." }
        if (reconnectJob?.isActive == true) return
        inboundWorker = scope.launch(inboundDispatcher) { consumeInbound() }
        reconnectJob = scope.launch {
            var backoffMs = 1_000L
            while (isActive) {
                connectAttempts += 1
                val opened = runCatching { dial() }.getOrDefault(false)
                if (opened) {
                    backoffMs = 1_000L
                    // Wait until the socket closes, then loop and redial.
                    while (isActive && connected.get()) delay(500)
                } else {
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
                }
            }
        }
    }

    @Synchronized fun stop() {
        // Cancel an in-progress connection as well as an open one. A late callback
        // must not reconnect or send a heartbeat after GF is OFF.
        val previous = synchronized(socketLock) {
            val current = socket
            socket = null
            connected.set(false)
            current
        }
        previous?.cancel()
        reconnectJob?.cancel()
        val outstanding = synchronized(commandLock) {
            stopping = true
            activeCommands.values.map { it.command }.also { activeCommands.clear() }
        }
        if (outstanding.isNotEmpty()) layer.coordinator.cancel(outstanding)
        inbound.cancel()
        inboundWorker?.cancel()
        scope.cancel()
        inboundDispatcher.close()
    }

    private fun dial(): Boolean {
        if (!RelayUrlPolicy.isAllowed(url) || !scope.isActive) return false
        val request = Request.Builder().url(url).build()
        val latch = java.util.concurrent.CountDownLatch(1)
        val opened = AtomicBoolean(false)
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (currentThreadIsMain()) {
                    latch.countDown()
                    webSocket.cancel()
                    return
                }
                val accepted = synchronized(socketLock) {
                    if (socket !== webSocket || !scope.isActive) false else {
                        connected.set(true)
                        lastConnectAtMs = System.currentTimeMillis()
                        opened.set(true)
                        true
                    }
                }
                latch.countDown()
                if (!accepted) {
                    webSocket.cancel()
                    return
                }
                sendHeartbeat(webSocket)
                scheduleHeartbeat(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val receivedAtNs = System.nanoTime()
                val receivedOnMain = currentThreadIsMain()
                if (receivedOnMain) {
                    abortOverflow(webSocket)
                    return
                }
                if (connected.get() && socket === webSocket && scope.isActive) enqueueInbound(webSocket, text, receivedAtNs, receivedOnMain)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                synchronized(socketLock) { if (socket === webSocket) connected.set(false) }
                cancelForSocket(webSocket)
                latch.countDown()
                webSocket.close(code, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                synchronized(socketLock) { if (socket === webSocket) connected.set(false) }
                cancelForSocket(webSocket)
                latch.countDown()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                synchronized(socketLock) { if (socket === webSocket) connected.set(false) }
                cancelForSocket(webSocket)
                latch.countDown()
            }
        }
        val fresh = synchronized(socketLock) {
            if (!scope.isActive) return false
            client.newWebSocket(request, listener).also { socket = it }
        }
        val completed = try { latch.await(20, TimeUnit.SECONDS) } catch (_: InterruptedException) { false }
        if (!completed) {
            val shouldCancel = synchronized(socketLock) {
                if (socket === fresh && !opened.get()) {
                    socket = null
                    connected.set(false)
                    true
                } else false
            }
            if (shouldCancel) fresh.cancel()
        }
        return opened.get() && connected.get() && socket === fresh
    }

    private fun scheduleHeartbeat(webSocket: WebSocket) {
        scope.launch {
            while (isActive && connected.get() && socket === webSocket) {
                delay(layer.config.heartbeatSeconds.toLong() * 1000)
                if (!connected.get() || socket !== webSocket) break
                sendHeartbeat(webSocket)
            }
        }
    }

    private fun sendHeartbeat(webSocket: WebSocket) {
        val id = "hb-" + UUID.randomUUID().toString().take(8)
        val now = System.currentTimeMillis()
        // Unsolicited heartbeat never includes page paths, queries, fragments or
        // titles. Other explicitly authorized page APIs can still reveal data.
        val origin = OriginPolicy.originOf(layer.state.url) ?: "about:blank"
        val args = Json.obj("url" to origin, "title" to "", "tabs" to layer.state.tabCount).toString()
        sendMeasured(webSocket, HmacEnvelope.envelopeJson(hmacKey, id, now, "heartbeat", args), "WS heartbeat")
    }

    private fun currentThreadIsMain(): Boolean = try {
        val current = Looper.myLooper()
        current != null && current === Looper.getMainLooper()
    } catch (_: RuntimeException) {
        // JVM unit tests use Android stubs without a real Looper.
        Thread.currentThread().name == "main"
    }

    private fun cancelForSocket(webSocket: WebSocket) {
        val outstanding = synchronized(commandLock) {
            activeCommands.values.filter { it.socket === webSocket }.map { it.command }
        }
        if (outstanding.isNotEmpty()) layer.coordinator.cancel(outstanding)
    }

    private fun abortOverflow(webSocket: WebSocket) {
        synchronized(socketLock) { if (socket === webSocket) connected.set(false) }
        cancelForSocket(webSocket)
        // Unverified frames cannot safely receive a command-specific response.
        // Close instead of silently dropping one; outstanding results are unknown.
        webSocket.cancel()
    }

    private fun enqueueInbound(webSocket: WebSocket, raw: String, receivedAtNs: Long, receivedOnMain: Boolean) {
        if (raw.length > 2_000_000) {
            abortOverflow(webSocket)
            return
        }
        val queued = synchronized(inboundLock) {
            if (inboundChars + raw.length > 4_000_000L) false else {
                inboundChars += raw.length
                val sent = inbound.trySend(InboundFrame(webSocket, raw, receivedAtNs, receivedOnMain)).isSuccess
                if (!sent) inboundChars -= raw.length
                sent
            }
        }
        if (!queued && scope.isActive) abortOverflow(webSocket)
    }

    private suspend fun consumeInbound() {
        for (frame in inbound) {
            synchronized(inboundLock) { inboundChars -= frame.raw.length }
            if (!scope.isActive || !connected.get() || socket !== frame.socket) continue
            val processingAtNs = System.nanoTime()
            val processingOnMain = currentThreadIsMain()
            if (processingOnMain) {
                abortOverflow(frame.socket)
                continue
            }
            try {
                testInboundThread?.invoke(Thread.currentThread().name)
                acceptEnvelope(frame.socket, frame.raw, frame.receivedAtNs, processingAtNs, frame.receivedOnMain, processingOnMain)
            } catch (_: Exception) {
                // Never log an untrusted frame; fail closed if the worker fails.
                abortOverflow(frame.socket)
            }
        }
    }

    /** Authenticate before enqueuing, and never repeat an ID with an ambiguous outcome. */
    private fun acceptEnvelope(webSocket: WebSocket, raw: String, receivedAtNs: Long, processingAtNs: Long, receivedOnMain: Boolean, processingOnMain: Boolean) {
        val envelope = RelayEnvelopeParser.parseEnvelope(raw) ?: return
        val id = envelope.id
        val ts = envelope.timestamp
        val op = envelope.operation
        // argsJson is the exact signed String; never serialize it after verification.
        val argsJson = envelope.argsJson ?: run {
            if (id.isNotEmpty()) reply(webSocket, id, ApiError.badRequest("args must be a JSON string or object."))
            return
        }
        val sig = envelope.signature
        val now = System.currentTimeMillis()
        if (id.isEmpty() || id.length > 256 || op.isEmpty() || op.length > 256 || '|' in id || '|' in op) return
        if (ts < now - 300_000L || ts > now + 300_000L) {
            reply(webSocket, id, ApiError.unauthorized("Envelope timestamp outside the ±5 minute window."))
            return
        }
        if (!HmacEnvelope.verify(hmacKey, id, ts, op, argsJson, sig)) {
            reply(webSocket, id, ApiError.unauthorized("Envelope signature mismatch."))
            return
        }
        if (op == "pong") {
            layer.state.lastHeartbeatMs = now
            return
        }
        val args = RelayEnvelopeParser.parseVerifiedArgs(argsJson)
        if (args == null) {
            reply(webSocket, id, ApiError.badRequest("args must contain a JSON object string."))
            return
        }
        val (method, path) = splitOp(op)
        val endpoint = "$method $path"
        val isStop = layer.coordinator.isStop(method, path)
        var failure: ApiError? = null
        var accepted: CoordinatedCommand? = null
        synchronized(commandLock) {
            if (!scope.isActive || !connected.get() || socket !== webSocket) return
            seen.entries.removeAll { now - it.value > 600_000L }
            when {
                seen.containsKey(id) -> failure = ApiError.forbidden("The command ID was already accepted; its result may be unknown.", "duplicate_command")
                stopping -> failure = notStarted("queue_stopping_not_started")
                // Reserve replay-guard space for stop even under normal saturation.
                seen.size >= (if (isStop) 1088 else 1024) -> failure = notStarted("replay_guard_full_not_started")
                else -> {
                    seen[id] = now
                    try {
                        if (isStop) {
                            layer.validateStopAdmission(path, relayPrincipal)
                            layer.coordinator.beginStop()
                            stopping = true
                        } else {
                            accepted = layer.coordinator.submit(method, path, emptyMap(), args, relayPrincipal,
                                RelayAdmissionTiming(receivedAtNs, processingAtNs, receivedOnMain, processingOnMain),
                                liveFrameSink = if (method == "POST" && path == "${layer.config.endpointProfiles}/screencast" &&
                                    Json.bool(args, "stream", false)) ({ frame -> sendLiveFrame(webSocket, id, frame, endpoint) }) else null)
                            activeCommands[id] = ActiveRelayCommand(webSocket, requireNotNull(accepted))
                        }
                    } catch (error: ApiError) {
                        seen.remove(id)
                        failure = error
                    } catch (error: Exception) {
                        seen.remove(id)
                        throw error
                    }
                }
            }
        }
        failure?.let { reply(webSocket, id, it, endpoint); return }
        if (isStop) {
            testBeforeStopLaunch?.invoke()
            // A relay shutdown can cancel this scope after beginStop() but before
            // the coroutine body starts. A completion handler runs in that case
            // too; a body-only finally could leave the shared HTTP scheduler stuck.
            val stopJob = scope.launch {
                try {
                    val result = layer.dispatch(method, path, emptyMap(), args, relayPrincipal)
                    replyWithResult(webSocket, id, result, endpoint)
                } catch (error: ApiError) {
                    reply(webSocket, id, error, endpoint)
                } catch (_: Exception) {
                    reply(webSocket, id, ApiError.upstream("Stop command failed; the current operation may have partially completed."), endpoint)
                }
            }
            stopJob.invokeOnCompletion {
                synchronized(commandLock) { layer.coordinator.endStop(); stopping = false }
            }
            return
        }
        val command = accepted ?: return
        // A separate waiter sends each response. The receive/acceptance loop
        // never awaits the operation and responses may arrive out of order.
        scope.launch {
            try {
                val result = command.ticket.result.await()
                replyWithResult(webSocket, id, result, endpoint, command.trace)
            } catch (_: RelayCaptureTimedOut) {
                reply(webSocket, id, ApiError(504, "timeout", "Screenshot capture timed out.", "screenshot_timeout"), endpoint, command.trace)
            } catch (cancelled: RelayWorkCancelled) {
                if (!cancelled.started) synchronized(commandLock) { seen.remove(id) }
                reply(webSocket, id, if (cancelled.started) unknownResult() else notStarted("queue_cancelled_not_started"), endpoint, command.trace)
            } catch (_: TimeoutCancellationException) {
                reply(webSocket, id, unknownResult(), endpoint, command.trace)
            } catch (error: ApiError) {
                if (error.reason?.endsWith("_not_started") == true) synchronized(commandLock) { seen.remove(id) }
                reply(webSocket, id, error, endpoint, command.trace)
            } catch (_: CancellationException) {
                command.ticket.cancel()
                if (scope.isActive) reply(webSocket, id, unknownResult(), endpoint, command.trace)
            } catch (error: Exception) {
                reply(webSocket, id, ApiError.upstream("Relay handler error: ${error.javaClass.simpleName}"), endpoint, command.trace)
            } finally {
                synchronized(commandLock) { if (activeCommands[id]?.command === command) activeCommands.remove(id) }
            }
        }
    }

    private fun notStarted(reason: String) = ApiError(503, "unavailable", "The command was not started.", reason)
    private fun unknownResult() = ApiError(503, "unavailable", "The command may have started; do not retry automatically.", "result_unknown")

    /** `op` is either "POST /v1/profiles/default/click" or a shorthand like "click". */
    private fun splitOp(op: String): Pair<String, String> {
        val trimmed = op.trim()
        if (trimmed.contains(' ')) {
            val parts = trimmed.split(" ", limit = 2)
            return parts[0].uppercase() to parts[1]
        }
        val mapped = SHORTHANDS[trimmed] ?: "POST /v1/profiles/default/$trimmed"
        val split = mapped.split(" ", limit = 2)
        return split[0] to split[1]
    }

    private companion object {
        // Keep this well below OkHttp's 16 MiB close-on-overflow threshold.
        const val LIVE_QUEUE_BYTES = 2 * 1024 * 1024L
        const val LIVE_MAX_JPEG_BYTES = 1_000_000
        private val SHORTHANDS = mapOf(
            "health" to "GET /health",
            "tabs" to "GET /v1/profiles/default/tabs",
            "snapshot" to "GET /v1/profiles/default/snapshot",
            "snapshot_delta" to "POST /v1/profiles/default/snapshot_delta",
            "media" to "GET /v1/profiles/default/media",
            "screenshot" to "POST /v1/profiles/default/screenshot",
            "goto" to "POST /v1/profiles/default/goto",
            "click" to "POST /v1/profiles/default/click",
            "type" to "POST /v1/profiles/default/type",
            "scroll" to "POST /v1/profiles/default/scroll",
            "human_click" to "POST /v1/profiles/default/human/click",
            "human_type" to "POST /v1/profiles/default/human/type",
            "human_scroll" to "POST /v1/profiles/default/human/scroll",
            "keyboard" to "POST /v1/profiles/default/keyboard",
            "media_download" to "POST /v1/profiles/default/media/download",
            "clear_intervention" to "POST /v1/profiles/default/clear-intervention",
            "activity_note" to "POST /v1/profiles/default/activity/note",
            "evaluate" to "POST /v1/profiles/default/evaluate",
            "screencast" to "POST /v1/profiles/default/screencast",
        )
    }

    private fun sendLiveFrame(webSocket: WebSocket, id: String, frame: LiveFrame, endpoint: String): LiveFrameDelivery {
        if (frame.jpeg.size > LIVE_MAX_JPEG_BYTES) return LiveFrameDelivery.DROPPED
        // Avoid Base64/JSON allocation when even the encoded JPEG alone cannot
        // fit. This is only a conservative early reject: recheck actual queue
        // occupancy and the complete UTF-8 payload under the lock before send.
        val early = synchronized(socketLock) {
            when {
                !scope.isActive || !connected.get() || socket !== webSocket || !layer.state.gfMode -> LiveFrameDelivery.DISCONNECTED
                !LiveFrameWire.mayFit(frame.jpeg.size, webSocket.queueSize(), LIVE_QUEUE_BYTES) -> LiveFrameDelivery.DROPPED
                else -> null
            }
        }
        if (early != null) return early
        val payload = Json.obj("type" to "screencast_frame", "id" to id, "sequence" to frame.sequence,
            "elapsed_ms" to frame.elapsedMs, "capture_to_encoded_ms" to frame.captureToEncodedMs,
            "capture_process_offset_ms" to frame.captureProcessOffsetMs,
            "mime" to "image/jpeg", "bytes" to frame.jpeg.size,
            "data_b64" to java.util.Base64.getEncoder().encodeToString(frame.jpeg)).toString()
        val payloadBytes = LiveFrameWire.utf8Size(payload)
        val delivery = synchronized(socketLock) {
            when {
                !scope.isActive || !connected.get() || socket !== webSocket || !layer.state.gfMode -> LiveFrameDelivery.DISCONNECTED
                payloadBytes + webSocket.queueSize() > LIVE_QUEUE_BYTES -> LiveFrameDelivery.DROPPED
                !runCatching { webSocket.send(payload) }.getOrDefault(false) -> LiveFrameDelivery.DISCONNECTED
                else -> LiveFrameDelivery.SENT
            }
        }
        if (delivery == LiveFrameDelivery.SENT) layer.metrics.recordEgress(endpoint, payloadBytes)
        return delivery
    }

    private fun sendMeasured(webSocket: WebSocket, payload: String, endpoint: String) {
        val accepted = synchronized(socketLock) {
            if (!scope.isActive || !connected.get() || socket !== webSocket || !layer.state.gfMode) false
            else runCatching { webSocket.send(payload) }.getOrDefault(false)
        }
        // This counts payload bytes accepted into OkHttp's queue, not network delivery.
        if (accepted) layer.metrics.recordEgress(endpoint, payload.toByteArray(Charsets.UTF_8).size.toLong())
    }

    private fun reply(webSocket: WebSocket, id: String, error: ApiError, endpoint: String = "WS protocol", trace: RelayOperationTrace? = null) {
        val payload = Json.obj("type" to "response", "id" to id, "status" to error.status, "error" to error.error, "detail" to error.detail, "reason" to error.reason, "retry_after" to error.retryAfterSeconds)
        trace?.sample()?.let { payload.put("timing", JSONObject(it.responseFields())) }
        sendMeasured(webSocket, payload.toString(), endpoint)
    }

    private fun replyWithResult(webSocket: WebSocket, id: String, result: Map<String, Any?>, endpoint: String, trace: RelayOperationTrace? = null) {
        val envelope = Json.obj("type" to "response", "id" to id, "status" to 200, "result" to result)
        trace?.sample()?.let { envelope.put("timing", JSONObject(it.responseFields())) }
        sendMeasured(webSocket, envelope.toString(), endpoint)
    }
}
