package com.gfbrowser.core

import java.io.File
import java.net.URI
import java.util.Locale
import org.json.JSONObject

/** Parsing and comparisons are deliberately exact; wildcard origins are not supported. */
object OriginPolicy {
    fun originOf(raw: String): String? = runCatching {
        val uri = URI(raw)
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() && !it.contains('*') } ?: return null
        if (uri.rawUserInfo != null || uri.port !in -1..65535 || uri.port == 0) return null
        val printableHost = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        val port = uri.port
        val suffix = if (port == -1 || (scheme == "https" && port == 443) || (scheme == "http" && port == 80)) "" else ":$port"
        "$scheme://$printableHost$suffix"
    }.getOrNull()

    fun configuredOrigin(raw: String): String? {
        val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: return null
        if (!(uri.rawPath.isNullOrEmpty() || uri.rawPath == "/") || uri.rawQuery != null || uri.rawFragment != null) return null
        return originOf(raw.trim())
    }

    fun parseLines(lines: String): Set<String>? {
        val result = linkedSetOf<String>()
        for (line in lines.split('\n', ',', ';')) {
            val part = line.trim()
            if (part.isEmpty()) continue
            result += configuredOrigin(part) ?: return null
        }
        return result
    }
}

data class AgentSitePolicy(val mode: String = "off", val allowedOrigins: Set<String> = emptySet()) {
    fun allows(url: String): Boolean = when (mode) {
        "off" -> true
        "allowlist" -> OriginPolicy.originOf(url)?.let { it in allowedOrigins } ?: false
        else -> false
    }
}

object RelayUrlPolicy {
    /** Credentials in the authority, malformed ports, fragments and non-WSS schemes fail closed. */
    fun isAllowed(raw: String?): Boolean {
        if (raw.isNullOrBlank() || raw != raw.trim()) return false
        val uri = runCatching { URI(raw) }.getOrNull() ?: return false
        return uri.scheme?.lowercase(Locale.ROOT) == "wss" && !uri.host.isNullOrBlank() &&
            uri.rawUserInfo == null && uri.rawFragment == null && uri.port in -1..65535 && uri.port != 0
    }
}

object FileRefPolicy {
    fun resolve(root: File, ref: String): Pair<File, String> {
        val safe = ref.replace(Regex("[^A-Za-z0-9._-]"), "-")
        if (safe.isEmpty() || safe == "." || safe == "..") throw ApiError.badRequest("fileRef is invalid")
        val canonicalRoot = root.canonicalFile
        val candidate = File(canonicalRoot, safe).canonicalFile
        if (!candidate.path.startsWith(canonicalRoot.path + File.separator)) throw ApiError.badRequest("fileRef is invalid")
        return candidate to safe
    }
}

object BridgeMessagePolicy {
    const val MAX_BYTES = 64 * 1024
    /** The bridge is only an event input: page-provided messages never authorize actions. */
    fun accepts(payload: String): Boolean {
        if (payload.toByteArray(Charsets.UTF_8).size > MAX_BYTES) return false
        val json = runCatching { JSONObject(payload) }.getOrNull() ?: return false
        val keys = json.keys().asSequence().toSet()
        return when (json.optString("type")) {
            "error" -> keys.all { it in setOf("type", "message", "url") } && json.opt("message") is String &&
                (json.opt("message") as String).length <= 500 && (!json.has("url") || json.opt("url") is String)
            "password" -> keys == setOf("type", "focused") && json.opt("focused") is Boolean
            else -> false
        }
    }
}
