package com.gfbrowser.net

import com.gfbrowser.core.AccessStore
import com.gfbrowser.core.ApiError
import com.gfbrowser.core.AuthPrincipal
import com.gfbrowser.core.CommandLayer
import com.gfbrowser.core.Json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Loopback-only REST server (127.0.0.1:8787) with zero third-party dependencies.
 * Parses HTTP/1.1 manually, guards against header/body abuse, and delegates every
 * route to the pure [CommandLayer].
 */
class HttpApi(
    private val layer: CommandLayer,
    private val masterTokenProvider: () -> String,
) {
    @Volatile private var server: ServerSocket? = null
    @Volatile private var running = false
    @Volatile var port: Int = 0
        private set
    private var executor: ExecutorService? = null
    private val maxBodyBytes = 16 * 1024 * 1024
    private val maxHeaderBytes = 32 * 1024

    fun start(host: String, requestedPort: Int): Int {
        if (running) return port
        val address = InetAddress.getByName(host)
        require(address.isLoopbackAddress) { "HttpApi must bind to a loopback address." }
        val socket = ServerSocket(requestedPort, 32, address)
        server = socket
        port = socket.localPort
        running = true
        executor = Executors.newFixedThreadPool(6)
        Thread({ acceptLoop(socket) }, "gf-http-accept").apply { isDaemon = true }.start()
        return port
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
        runCatching { executor?.shutdownNow() }
        server = null
        executor = null
    }

    val isRunning: Boolean get() = running

    private fun acceptLoop(socket: ServerSocket) {
        while (running) {
            val client = try {
                socket.accept()
            } catch (_: IOException) {
                break
            }
            runCatching { executor?.execute { handle(client) } }.onFailure { runCatching { client.close() } }
        }
    }

    private fun handle(client: Socket) {
        client.use { socket ->
            runCatching {
                socket.soTimeout = 20_000
                val input = BufferedInputStream(socket.getInputStream())
                val request = readRequest(input) ?: return
                val response = try {
                    route(request)
                } catch (error: ApiError) {
                    HttpResponse(error.status, error.toJsonObject(), "application/json", error.retryAfterSeconds)
                } catch (error: Exception) {
                    val apiError = ApiError.upstream("Unhandled error: ${error.javaClass.simpleName}")
                    HttpResponse(apiError.status, apiError.toJsonObject(), "application/json")
                }
                val bodyBytes = writeResponse(socket.getOutputStream(), request.method == "HEAD", response)
                layer.metrics.recordEgress("${request.method} ${request.path}", bodyBytes)
            }.onFailure { runCatching { client.close() } }
        }
    }

    private fun readRequest(input: InputStream): HttpRequest? {
        val headerBytes = ByteArrayOutputStream()
        var state = 0
        while (state < 4) {
            val next = input.read()
            if (next < 0) return null
            headerBytes.write(next)
            if (headerBytes.size() > maxHeaderBytes) return null
            state = when {
                state == 0 && next == '\r'.code -> 1
                state == 1 && next == '\n'.code -> 2
                state == 2 && next == '\r'.code -> 3
                state == 3 && next == '\n'.code -> 4
                next == '\r'.code -> 1
                else -> 0
            }
        }
        val lines = headerBytes.toString("ISO-8859-1").split("\r\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        val requestLine = lines[0].split(" ")
        if (requestLine.size < 2) return null
        val method = requestLine[0].uppercase()
        val target = requestLine[1]
        val headers = HashMap<String, String>()
        for (line in lines.drop(1)) {
            val index = line.indexOf(':')
            if (index <= 0) continue
            headers[line.substring(0, index).trim().lowercase()] = line.substring(index + 1).trim()
        }
        val path = target.substringBefore('?')
        val query = parseQuery(target.substringAfter('?', ""))
        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        if (contentLength < 0 || contentLength > maxBodyBytes) {
            return HttpRequest(method, path, query, headers, ByteArray(0), oversized = true)
        }
        val body = ByteArray(contentLength)
        var read = 0
        while (read < contentLength) {
            val count = input.read(body, read, contentLength - read)
            if (count < 0) break
            read += count
        }
        return HttpRequest(method, path, query, headers, body.copyOf(read))
    }

    private fun route(request: HttpRequest): HttpResponse {
        if (request.oversized) {
            val error = ApiError.payloadTooLarge("Request body exceeds $maxBodyBytes bytes.")
            return HttpResponse(error.status, error.toJsonObject(), "application/json")
        }
        // DNS-rebinding defence: only loopback Host headers are accepted.
        val host = request.headers["host"]?.substringBefore(':')
        if (host != null && host != "127.0.0.1" && host != "localhost" && host != "::1") {
            val error = ApiError.forbidden("Host header must be loopback.", "bad_host")
            return HttpResponse(error.status, error.toJsonObject(), "application/json")
        }
        val principal = authenticate(request.headers["authorization"])
        val body = when {
            request.body.isEmpty() -> null
            else -> runCatching { JSONObject(String(request.body, Charsets.UTF_8)) }.getOrNull()
        }
        if (request.body.isNotEmpty() && body == null && request.method != "GET") {
            val error = ApiError.badRequest("Request body must be a JSON object.")
            return HttpResponse(error.status, error.toJsonObject(), "application/json")
        }
        val coordinator = layer.coordinator
        val result = runBlocking {
            if (coordinator.isStop(request.method, request.path)) {
                layer.validateStopAdmission(request.path, principal)
                coordinator.beginStop()
                try { layer.dispatch(request.method, request.path, request.query, body, principal) }
                finally { coordinator.endStop() }
            } else {
                val command = coordinator.submit(request.method, request.path, request.query, body, principal)
                try { command.ticket.result.await() }
                catch (_: RelayCaptureTimedOut) {
                    throw ApiError(504, "timeout", "Screenshot capture timed out.", "screenshot_timeout")
                } catch (cancelled: RelayWorkCancelled) {
                    throw if (cancelled.started) ApiError(503, "unavailable", "The command may have started; do not retry automatically.", "result_unknown")
                    else ApiError(503, "unavailable", "The command was not started.", "queue_cancelled_not_started")
                } catch (_: TimeoutCancellationException) {
                    throw ApiError(503, "unavailable", "The command may have started; do not retry automatically.", "result_unknown")
                } catch (cancelled: CancellationException) {
                    command.ticket.cancel()
                    throw cancelled
                }
            }
        }
        val json = Json.objOf(result).toString()
        return HttpResponse(200, json, "application/json; charset=utf-8")
    }

    private fun authenticate(header: String?): AuthPrincipal? {
        if (header == null) return null
        val parts = header.trim().split(" ")
        if (parts.size != 2 || !parts[0].equals("Bearer", ignoreCase = true)) return null
        val token = parts[1]
        if (AccessStore.constantTimeEquals(token, masterTokenProvider())) {
            return AuthPrincipal(kind = "master", scope = "full", label = "master")
        }
        val entry = layer.access.resolve(token)
        if (entry != null) return AuthPrincipal(kind = "scoped", scope = entry.scope, label = entry.label)
        return null
    }

    private fun writeResponse(output: OutputStream, headOnly: Boolean, response: HttpResponse): Long {
        val bodyBytes = response.body.toByteArray(Charsets.UTF_8)
        val builder = StringBuilder()
        builder.append("HTTP/1.1 ${response.status} ${reason(response.status)}\r\n")
        builder.append("Content-Type: ${response.contentType}\r\n")
        builder.append("Content-Length: ${bodyBytes.size}\r\n")
        builder.append("Cache-Control: no-store\r\n")
        builder.append("Connection: close\r\n")
        if (response.retryAfterSeconds != null) {
            builder.append("Retry-After: ${response.retryAfterSeconds}\r\n")
        }
        builder.append("\r\n")
        output.write(builder.toString().toByteArray(Charsets.ISO_8859_1))
        if (!headOnly) output.write(bodyBytes)
        output.flush()
        return if (headOnly) 0L else bodyBytes.size.toLong()
    }

    private fun reason(status: Int): String = when (status) {
        200 -> "OK"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        413 -> "Payload Too Large"
        423 -> "Locked"
        429 -> "Too Many Requests"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        504 -> "Gateway Timeout"
        else -> "Status"
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in raw.split("&")) {
            if (pair.isEmpty()) continue
            val key = URLDecoder.decode(pair.substringBefore('='), "UTF-8")
            val value = URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
            out[key] = value
        }
        return out
    }

    data class HttpRequest(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val body: ByteArray,
        val oversized: Boolean = false,
    )

    data class HttpResponse(
        val status: Int,
        val body: String,
        val contentType: String,
        val retryAfterSeconds: Int? = null,
    )
}
