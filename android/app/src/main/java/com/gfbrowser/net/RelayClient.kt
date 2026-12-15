package com.gfbrowser.net

import com.gfbrowser.core.ApiError
import com.gfbrowser.core.AuthPrincipal
import com.gfbrowser.core.CommandLayer
import com.gfbrowser.core.HmacEnvelope
import com.gfbrowser.core.Json
import com.gfbrowser.core.RelayUrlPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Outbound WebSocket relay (survives carrier NAT — the phone dials out, the hub
 * never dials in). Envelopes are HMAC-SHA256 signed as `HMAC(key, "id|ts|op|argsJson")`.
 * Only runs while GF Mode is ON. The relay holds no master token: it is always
 * treated as a scoped "full" principal so it can never touch /v1/access or /v1/metrics.
 */
class RelayClient(
    private val layer: CommandLayer,
    private val url: String,
    private val hmacKey: String,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .pingInterval(layer.config.heartbeatSeconds.toLong() * 2, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val relayPrincipal = AuthPrincipal(kind = "relay", scope = "full", label = "relay")
    private val connected = AtomicBoolean(false)
    @Volatile private var socket: WebSocket? = null
    @Volatile private var reconnectJob: Job? = null
    @Volatile var lastConnectAtMs: Long = 0L
        private set
    @Volatile var connectAttempts: Int = 0
        private set

    val isConnected: Boolean get() = connected.get()

    fun start() {
        require(RelayUrlPolicy.isAllowed(url)) { "Relay requires WSS without URL credentials." }
        if (reconnectJob?.isActive == true) return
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

    fun stop() {
        runCatching { socket?.close(1000, "gf_mode_off") }
        socket = null
        connected.set(false)
        reconnectJob?.cancel()
        scope.cancel()
    }

    private fun dial(): Boolean {
        if (!RelayUrlPolicy.isAllowed(url)) return false
        val request = Request.Builder().url(url).build()
        val latch = java.util.concurrent.CountDownLatch(1)
        val opened = AtomicBoolean(false)
        val fresh = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                connected.set(true)
                lastConnectAtMs = System.currentTimeMillis()
                opened.set(true)
                latch.countDown()
                sendHeartbeat(webSocket)
                scheduleHeartbeat(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                scope.launch { handleEnvelope(webSocket, text) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                connected.set(false)
                latch.countDown()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                connected.set(false)
                latch.countDown()
            }
        })
        socket = fresh
        latch.await(20, TimeUnit.SECONDS)
        return opened.get()
    }

    private fun scheduleHeartbeat(webSocket: WebSocket) {
        scope.launch {
            while (isActive && connected.get()) {
                delay(layer.config.heartbeatSeconds.toLong() * 1000)
                if (!connected.get()) break
                sendHeartbeat(webSocket)
            }
        }
    }

    private fun sendHeartbeat(webSocket: WebSocket) {
        val id = "hb-" + UUID.randomUUID().toString().take(8)
        val now = System.currentTimeMillis()
        val args = Json.obj("url" to layer.state.url, "title" to layer.state.title, "tabs" to layer.state.tabCount).toString()
        runCatching { webSocket.send(HmacEnvelope.envelopeJson(hmacKey, id, now, "heartbeat", args)) }
    }

    private suspend fun handleEnvelope(webSocket: WebSocket, raw: String) {
        val envelope = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val id = envelope.optString("id")
        val ts = envelope.optLong("ts")
        val op = envelope.optString("op")
        val argsJson = envelope.optString("args", "{}")
        val sig = envelope.optString("sig")
        val now = System.currentTimeMillis()
        if (id.isEmpty() || op.isEmpty()) return
        if (kotlin.math.abs(now - ts) > 300_000L) {
            reply(webSocket, id, ApiError.unauthorized("Envelope timestamp outside the ±5 minute window."))
            return
        }
        if (!HmacEnvelope.verify(hmacKey, id, ts, op, argsJson, sig)) {
            reply(webSocket, id, ApiError.unauthorized("Envelope signature mismatch."))
            return
        }
        val (opName, opPath) = splitOp(op)
        val args = runCatching { JSONObject(argsJson) }.getOrNull() ?: JSONObject()
        try {
            val result = layer.dispatch(opName, opPath, emptyMap(), args, relayPrincipal)
            replyWithResult(webSocket, id, result)
        } catch (error: ApiError) {
            reply(webSocket, id, error)
        } catch (error: Exception) {
            reply(webSocket, id, ApiError.upstream("Relay handler error: ${error.javaClass.simpleName}"))
        }
    }

    /** `op` is either "POST /v1/profiles/default/click" or a shorthand like "click". */
    private fun splitOp(op: String): Pair<String, String> {
        val trimmed = op.trim()
        if (trimmed.contains(' ')) {
            val parts = trimmed.split(" ", limit = 2)
            return parts[0].uppercase() to parts[1]
        }
        val shorthands = mapOf(
            "health" to "GET /health",
            "tabs" to "GET /v1/profiles/default/tabs",
            "snapshot" to "GET /v1/profiles/default/snapshot",
            "media" to "GET /v1/profiles/default/media",
            "screenshot" to "POST /v1/profiles/default/screenshot",
            "goto" to "POST /v1/profiles/default/goto",
            "click" to "POST /v1/profiles/default/click",
            "type" to "POST /v1/profiles/default/type",
            "scroll" to "POST /v1/profiles/default/scroll",
            "human_click" to "POST /v1/profiles/default/human/click",
            "human_type" to "POST /v1/profiles/default/human/type",
            "human_scroll" to "POST /v1/profiles/default/human/scroll",
            "evaluate" to "POST /v1/profiles/default/evaluate",
            "screencast" to "POST /v1/profiles/default/screencast",
        )
        val mapped = shorthands[trimmed] ?: "POST /v1/profiles/default/$trimmed"
        val split = mapped.split(" ", limit = 2)
        return split[0] to split[1]
    }

    private fun reply(webSocket: WebSocket, id: String, error: ApiError) {
        val payload = Json.obj("type" to "response", "id" to id, "status" to error.status, "error" to error.error, "detail" to error.detail, "reason" to error.reason, "retry_after" to error.retryAfterSeconds).toString()
        runCatching { webSocket.send(payload) }
    }

    private fun replyWithResult(webSocket: WebSocket, id: String, result: Map<String, Any?>) {
        val payload = Json.obj("type" to "response", "id" to id, "status" to 200, "result" to result).toString()
        runCatching { webSocket.send(payload) }
    }
}
