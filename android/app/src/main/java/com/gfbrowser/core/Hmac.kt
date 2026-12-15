package com.gfbrowser.core

import java.security.MessageDigest
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.Arrays
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** HMAC envelope helpers for the outbound relay channel. */
object HmacEnvelope {
    private const val ALGORITHM = "HmacSHA256"
    private val separator = byteArrayOf('|'.code.toByte())
    private val hex = "0123456789abcdef".toCharArray()
    // Reuse one Mac/UTF-8 staging buffer per *thread*, never across threads.
    // Reinitialize for every key; no cached key or concatenated payload String.
    private class Context {
        val mac: Mac = Mac.getInstance(ALGORITHM)
        val utf8 = Charsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        val buffer: ByteBuffer = ByteBuffer.allocate(8192)

        fun update(value: String) {
            utf8.reset()
            val chars = CharBuffer.wrap(value)
            while (true) {
                val result = utf8.encode(chars, buffer, true)
                buffer.flip()
                mac.update(buffer)
                buffer.clear()
                if (result.isError) result.throwException()
                if (result.isUnderflow) break
            }
            while (true) {
                val result = utf8.flush(buffer)
                buffer.flip()
                mac.update(buffer)
                buffer.clear()
                if (result.isError) result.throwException()
                if (result.isUnderflow) break
            }
        }

        fun clearBuffer() {
            Arrays.fill(buffer.array(), 0.toByte())
            buffer.clear()
        }
    }
    private val contexts = object : ThreadLocal<Context>() {
        override fun initialValue(): Context = Context()
    }

    fun sign(key: String, id: String, ts: Long, op: String, argsJson: String): String {
        val context = contexts.get() ?: error("HMAC context unavailable")
        val keyBytes = key.toByteArray(Charsets.UTF_8)
        try {
            context.mac.init(SecretKeySpec(keyBytes, ALGORITHM))
            context.update(id)
            context.mac.update(separator)
            context.update(ts.toString())
            context.mac.update(separator)
            context.update(op)
            context.mac.update(separator)
            context.update(argsJson)
            val digest = context.mac.doFinal()
            val output = CharArray(digest.size * 2)
            for (i in digest.indices) {
                val value = digest[i].toInt() and 0xff
                output[i * 2] = hex[value ushr 4]
                output[i * 2 + 1] = hex[value and 0x0f]
            }
            digest.fill(0)
            return String(output)
        } finally {
            keyBytes.fill(0)
            context.clearBuffer()
            // Replacing the initialized key reduces its lifetime in a pooled
            // thread's Mac. JCE/provider internals cannot promise memory erasure.
            context.mac.init(SecretKeySpec(byteArrayOf(0), ALGORITHM))
        }
    }

    fun envelopeJson(key: String, id: String, ts: Long, op: String, argsJson: String): String {
        return Json.obj(
            "id" to id,
            "ts" to ts,
            "op" to op,
            "args" to argsJson,
            "sig" to sign(key, id, ts, op, argsJson),
        ).toString()
    }

    fun verify(key: String, id: String, ts: Long, op: String, argsJson: String, sig: String): Boolean =
        sig.length == 64 && AccessStore.constantTimeEquals(sign(key, id, ts, op, argsJson), sig)
}

object UrlPolicy {
    private val allowedSchemes = setOf("http", "https", "about")

    fun isWebUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed == "about:blank") return true
        val scheme = trimmed.substringBefore("://", "").lowercase()
        if (scheme !in setOf("http", "https")) return false
        val rest = trimmed.substringAfter("://")
        if (rest.isEmpty() || rest.startsWith("/")) return false
        val authority = rest.substringBefore("/").substringBefore("?")
        if (authority.contains("@")) return false // credentials in URL are rejected
        return authority.isNotEmpty()
    }

    /** Smart address-bar input: returns a full URL or null when invalid. */
    fun normalizeInput(input: String): String? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null
        if (isWebUrl(trimmed)) return trimmed
        if (trimmed.startsWith("about:")) return "about:blank"
        if (trimmed.contains(" ") || !trimmed.contains(".")) {
            return "https://www.google.com/search?q=" + java.net.URLEncoder.encode(trimmed, "UTF-8")
        }
        return "https://$trimmed"
    }

    fun schemeOrEmpty(url: String): String = url.substringBefore("://", "").lowercase()
}
