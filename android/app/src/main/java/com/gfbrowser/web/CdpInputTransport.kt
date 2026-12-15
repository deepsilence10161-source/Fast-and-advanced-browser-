package com.gfbrowser.web

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Private in-process WebView DevTools transport. It never opens TCP, accepts a
 * remote URL, logs messages, or exposes a generic CDP endpoint to agents.
 *
 * Enabling WebView debugging is process-wide, so the caller must have explicit
 * user opt-in, keep it short-lived, and turn it off in a finally block. A peer
 * must be the current app process. Unsupported providers fail closed.
 */
internal class CdpInputTransport {
    private val gate = CdpLeaseGate()
    private val random = SecureRandom()

    fun lease(): Long = gate.lease()
    fun check(lease: Long) = gate.check(lease)
    fun revoke(onlyIfCurrent: Long? = null): Boolean = gate.revokeAsync(onlyIfCurrent)

    private fun connect(lease: Long): LocalSocket {
        val socket = LocalSocket()
        try {
            // Register before connect, so GF OFF/opt-out can close an in-flight socket.
            gate.track(lease, socket)
            // Android's LocalSocket.connect(address, timeout) is unsupported on AOSP.
            // The operation watchdog revokes/closes the socket if discovery stalls.
            socket.connect(LocalSocketAddress("webview_devtools_remote_${Process.myPid()}", LocalSocketAddress.Namespace.ABSTRACT))
            gate.check(lease)
            socket.soTimeout = 4_000
            val peer = socket.peerCredentials
            if (peer.uid != Process.myUid() || peer.pid != Process.myPid()) throw IOException("Unexpected local peer")
            gate.check(lease)
            return socket
        } catch (error: Exception) {
            gate.release(socket)
            throw error
        }
    }

    private fun close(socket: LocalSocket) = gate.release(socket)

    fun targets(lease: Long): List<String> {
        val socket = connect(lease)
        try {
            gate.check(lease)
            val output = socket.outputStream
            output.write("GET /json/list HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            output.flush()
            val input = socket.inputStream
            val (status, headers) = readHeaders(input)
            if (status != 200) throw IOException("Target discovery failed")
            val body = readHttpBody(input, headers)
            val array = JSONArray(body.toString(Charsets.UTF_8))
            if (array.length() > 32) throw IOException("Too many targets")
            return (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val id = item.optString("id")
                val description = runCatching { JSONObject(item.optString("description")) }.getOrNull()
                if (item.optString("type") != "page" || !TARGET_ID.matches(id) || description == null ||
                    !description.optBoolean("attached", false) || !description.optBoolean("visible", false) ||
                    description.optBoolean("empty", true)) null else id
            }
        } finally {
            close(socket)
        }
    }

    fun attach(lease: Long, target: String): Session {
        if (!TARGET_ID.matches(target)) throw IOException("Invalid target")
        val socket = connect(lease)
        try {
            val keyBytes = ByteArray(16).also { random.nextBytes(it) }
            val key = Base64.getEncoder().encodeToString(keyBytes)
            val request = "GET /devtools/page/$target HTTP/1.1\r\n" +
                "Host: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n\r\n"
            gate.check(lease)
            socket.outputStream.write(request.toByteArray(Charsets.US_ASCII))
            socket.outputStream.flush()
            val (status, headers) = readHeaders(socket.inputStream)
            val expected = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + WEBSOCKET_GUID).toByteArray(Charsets.US_ASCII)))
            if (status != 101 || headers["sec-websocket-accept"] != expected) throw IOException("DevTools handshake failed")
            gate.check(lease)
            return Session(socket, { close(socket) }, random, { gate.check(lease) })
        } catch (error: Exception) {
            close(socket)
            throw error
        }
    }

    internal class Session(
        private val socket: LocalSocket,
        private val closer: () -> Unit,
        private val random: SecureRandom,
        private val checkLease: () -> Unit,
    ) : Closeable {
        private var nextId = 0
        private val input get() = socket.inputStream
        private val output get() = socket.outputStream

        /** Only the browser engine calls this with its own fixed methods and params. */
        fun call(method: String, params: JSONObject): JSONObject {
            checkLease()
            val id = ++nextId
            val request = JSONObject().put("id", id).put("method", method).put("params", params).toString()
            writeFrame(output, 1, request.toByteArray(Charsets.UTF_8), random)
            repeat(256) {
                checkLease()
                val message = JSONObject(readMessage(input, output, random).toString(Charsets.UTF_8))
                if (message.optInt("id", -1) == id) {
                    if (message.has("error")) throw IOException("DevTools command failed")
                    return message.optJSONObject("result") ?: JSONObject()
                }
            }
            throw IOException("DevTools response not received")
        }

        override fun close() = closer()
    }

    companion object {
        private val TARGET_ID = Regex("^[A-Za-z0-9_-]{1,128}$")
        private const val MAX_BODY = 512 * 1024
        private const val MAX_HEADER = 32 * 1024
        private const val WEBSOCKET_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        private fun readLine(input: InputStream, max: Int = 8192): String {
            val bytes = ByteArrayOutputStream()
            while (bytes.size() <= max) {
                val next = input.read()
                if (next < 0) throw EOFException("Unexpected end of local response")
                if (next == 10) {
                    val raw = bytes.toByteArray()
                    if (raw.isEmpty() || raw.last() != 13.toByte()) throw IOException("Malformed local response")
                    return raw.copyOf(raw.size - 1).toString(Charsets.US_ASCII)
                }
                bytes.write(next)
            }
            throw IOException("Local response header too large")
        }

        private fun readHeaders(input: InputStream): Pair<Int, Map<String, String>> {
            val statusLine = readLine(input)
            val status = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("Malformed local response")
            val headers = LinkedHashMap<String, String>()
            var total = statusLine.length
            while (true) {
                val line = readLine(input)
                total += line.length
                if (total > MAX_HEADER) throw IOException("Local response header too large")
                if (line.isEmpty()) break
                val index = line.indexOf(':')
                if (index <= 0) throw IOException("Malformed local response")
                headers[line.substring(0, index).trim().lowercase()] = line.substring(index + 1).trim()
            }
            return status to headers
        }

        private fun exact(input: InputStream, length: Int): ByteArray {
            if (length < 0 || length > MAX_BODY) throw IOException("Local response too large")
            val data = ByteArray(length)
            var offset = 0
            while (offset < length) {
                val count = input.read(data, offset, length - offset)
                if (count < 0) throw EOFException("Unexpected end of local response")
                offset += count
            }
            return data
        }

        private fun readHttpBody(input: InputStream, headers: Map<String, String>): ByteArray {
            val length = headers["content-length"]?.toIntOrNull()
            if (length != null) return exact(input, length)
            if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) {
                val body = ByteArrayOutputStream()
                while (true) {
                    val size = readLine(input).substringBefore(';').trim().toIntOrNull(16) ?: throw IOException("Malformed chunk")
                    if (size == 0) {
                        while (readLine(input).isNotEmpty()) Unit
                        return body.toByteArray()
                    }
                    if (size < 0 || body.size().toLong() + size > MAX_BODY) throw IOException("Local response too large")
                    body.write(exact(input, size))
                    if (readLine(input).isNotEmpty()) throw IOException("Malformed chunk")
                }
            }
            val body = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) return body.toByteArray()
                if (body.size() + count > MAX_BODY) throw IOException("Local response too large")
                body.write(buffer, 0, count)
            }
        }

        private fun readByte(input: InputStream): Int = input.read().takeIf { it >= 0 } ?: throw EOFException("Local socket closed")

        private fun writeFrame(output: OutputStream, opcode: Int, data: ByteArray, random: SecureRandom) {
            if (data.size > MAX_BODY) throw IOException("Local message too large")
            output.write(0x80 or opcode)
            when {
                data.size < 126 -> output.write(0x80 or data.size)
                data.size <= 65535 -> { output.write(0x80 or 126); output.write(data.size shr 8); output.write(data.size and 255) }
                else -> {
                    output.write(0x80 or 127)
                    for (shift in 56 downTo 0 step 8) output.write(((data.size.toLong() shr shift) and 255).toInt())
                }
            }
            val mask = ByteArray(4).also { random.nextBytes(it) }
            output.write(mask)
            val masked = ByteArray(data.size) { index -> (data[index].toInt() xor mask[index % 4].toInt()).toByte() }
            output.write(masked)
            output.flush()
        }

        private fun readMessage(input: InputStream, output: OutputStream, random: SecureRandom): ByteArray {
            val body = ByteArrayOutputStream()
            var started = false
            repeat(256) {
                val first = readByte(input)
                val second = readByte(input)
                if (first and 0x70 != 0 || second and 0x80 != 0) throw IOException("Malformed local WebSocket frame")
                val final = first and 0x80 != 0
                val opcode = first and 0x0f
                val marker = second and 0x7f
                val length = when (marker) {
                    126 -> (readByte(input).toLong() shl 8) or readByte(input).toLong()
                    127 -> {
                        var n = 0L
                        repeat(8) { n = (n shl 8) or readByte(input).toLong() }
                        n
                    }
                    else -> marker.toLong()
                }
                if (length < 0 || length > MAX_BODY || body.size().toLong() + length > MAX_BODY) throw IOException("Local message too large")
                val payload = exact(input, length.toInt())
                when (opcode) {
                    8 -> throw EOFException("Local WebSocket closed")
                    9 -> { if (!final || length > 125) throw IOException("Malformed ping"); writeFrame(output, 10, payload, random) }
                    10 -> Unit
                    1 -> { if (started) throw IOException("Malformed local WebSocket frame"); started = true; body.write(payload); if (final) return body.toByteArray() }
                    0 -> { if (!started) throw IOException("Malformed local WebSocket frame"); body.write(payload); if (final) return body.toByteArray() }
                    else -> throw IOException("Unsupported local WebSocket frame")
                }
            }
            throw IOException("Local WebSocket message incomplete")
        }
    }
}
