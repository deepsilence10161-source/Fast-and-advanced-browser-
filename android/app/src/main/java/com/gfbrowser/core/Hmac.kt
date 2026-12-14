package com.gfbrowser.core

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** HMAC envelope helpers for the outbound relay channel. */
object HmacEnvelope {
    fun sign(key: String, id: String, ts: Long, op: String, argsJson: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val payload = "$id|$ts|$op|$argsJson"
        return mac.doFinal(payload.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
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
        AccessStore.constantTimeEquals(sign(key, id, ts, op, argsJson), sig)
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
