package com.gfbrowser.core

import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

object TabBudget {
    private const val FIVE_AND_HALF_GIB = 5_905_580_032L
    fun limit(totalMemoryBytes: Long, systemLowMemory: Boolean): Int =
        if (!systemLowMemory && totalMemoryBytes >= FIVE_AND_HALF_GIB) 8 else 5
}

/** Volatile, bounded network metadata. No URL, host, path, query, headers or body is retained. */
class PrivateNetworkRoutes(private val capacity: Int = 100) {
    private val salt = ByteArray(32).also { SecureRandom().nextBytes(it) }
    private val events = ArrayDeque<Map<String, Any?>>()

    private fun opaque(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(salt)
        digest.update(value.toByteArray(Charsets.UTF_8))
        return digest.digest().take(12).joinToString("") { "%02x".format(it) }
    }

    @Synchronized fun record(url: String, method: String, mainFrame: Boolean, atMs: Long = System.currentTimeMillis()) {
        val origin = OriginPolicy.originOf(url) ?: return
        val uri = runCatching { URI(url) }.getOrNull() ?: return
        val safeMethod = method.uppercase(Locale.ROOT).takeIf { it in setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS") } ?: "OTHER"
        events.addLast(linkedMapOf(
            "at_ms" to atMs, "scheme" to uri.scheme.lowercase(Locale.ROOT), "method" to safeMethod,
            "origin_hash" to opaque(origin), "path_hash" to opaque(uri.rawPath.orEmpty()), "main_frame" to mainFrame,
        ))
        while (events.size > capacity.coerceAtLeast(1)) events.removeFirst()
    }

    @Synchronized fun snapshot(): List<Map<String, Any?>> = events.toList()
}
