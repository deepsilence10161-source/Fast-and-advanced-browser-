package com.gfbrowser.core

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Scoped relay ("device") tokens. Only a SHA-256 fingerprint is ever persisted;
 * the raw token is shown once and never stored or logged. Pure logic, JVM-testable.
 */
class AccessStore(initialJson: String? = null) {
    private val random = SecureRandom()
    private val entries = mutableListOf<AccessEntry>()

    init {
        if (!initialJson.isNullOrBlank()) {
            runCatching {
                val array = JSONArray(initialJson)
                for (index in 0 until array.length()) {
                    val item = array.getJSONObject(index)
                    entries += AccessEntry(
                        label = item.optString("label"),
                        scope = item.optString("scope", "full"),
                        fingerprint = item.optString("fingerprint"),
                        createdAt = item.optLong("created_at", 0L),
                        expiresAt = item.optLong("expires_at", 0L),
                        tokenHashPrefix = item.optString("prefix", ""),
                    )
                }
            }
        }
    }

    @Synchronized fun serialize(): String {
        val array = JSONArray()
        for (entry in entries) {
            array.put(
                JSONObject().apply {
                    put("label", entry.label)
                    put("scope", entry.scope)
                    put("fingerprint", entry.fingerprint)
                    put("created_at", entry.createdAt)
                    put("expires_at", entry.expiresAt)
                    put("prefix", entry.tokenHashPrefix)
                }
            )
        }
        return array.toString()
    }

    @Synchronized fun issue(label: String, scope: String, ttlHours: Double, nowMs: Long = System.currentTimeMillis()): IssuedToken {
        require(scope == "full" || scope == "read") { "scope must be 'full' or 'read'" }
        require(ttlHours > 0) { "ttlHours must be positive" }
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        val raw = PREFIX + base64Url(bytes)
        prune(nowMs)
        entries += AccessEntry(
            label = label,
            scope = scope,
            fingerprint = fingerprint(raw),
            createdAt = nowMs,
            expiresAt = nowMs + (ttlHours * 3_600_000.0).toLong(),
            tokenHashPrefix = fingerprint(raw).take(12),
        )
        return IssuedToken(raw, label, scope, nowMs, nowMs + (ttlHours * 3_600_000.0).toLong())
    }

    @Synchronized fun revoke(raw: String): Boolean {
        val target = fingerprint(raw)
        return entries.removeAll { constantTimeEquals(it.fingerprint, target) }
    }

    @Synchronized fun list(nowMs: Long = System.currentTimeMillis()): List<Map<String, Any?>> =
        entries.map {
            linkedMapOf(
                "label" to it.label,
                "scope" to it.scope,
                "prefix" to it.tokenHashPrefix,
                "created_at" to it.createdAt,
                "expires_at" to it.expiresAt,
                "expired" to (it.expiresAt <= nowMs),
            )
        }

    @Synchronized fun resolve(raw: String, nowMs: Long = System.currentTimeMillis()): AccessEntry? {
        if (!raw.startsWith("abp_")) return null
        val target = fingerprint(raw)
        return entries.firstOrNull { constantTimeEquals(it.fingerprint, target) && it.expiresAt > nowMs }
    }

    private fun prune(nowMs: Long) {
        entries.removeAll { it.expiresAt <= nowMs }
    }

    companion object {
        const val PREFIX = "abp_"

        fun fingerprint(raw: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

        fun constantTimeEquals(a: String, b: String): Boolean {
            val left = a.toByteArray(Charsets.UTF_8)
            val right = b.toByteArray(Charsets.UTF_8)
            if (left.size != right.size) return false
            var diff = 0
            for (index in left.indices) diff = diff or (left[index].toInt() xor right[index].toInt())
            return diff == 0
        }

        private fun base64Url(bytes: ByteArray): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}

data class AccessEntry(
    val label: String,
    val scope: String,
    val fingerprint: String,
    val createdAt: Long,
    val expiresAt: Long,
    val tokenHashPrefix: String,
)

data class IssuedToken(
    val token: String,
    val label: String,
    val scope: String,
    val createdAt: Long,
    val expiresAt: Long,
)
