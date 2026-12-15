package com.gfbrowser.core

import java.net.URI
import java.util.Locale
import org.json.JSONObject

/** Signed bootstrap document: HMAC over bootstrap|timestamp|relay_url|exact URL. */
object RelayBootstrap {
    const val MAX_DOCUMENT_BYTES = 64 * 1024
    data class Verified(val url: String, val timestamp: Long)

    fun isConfigUrl(raw: String?): Boolean {
        if (raw.isNullOrBlank() || raw != raw.trim()) return false
        val uri = runCatching { URI(raw) }.getOrNull() ?: return false
        return uri.scheme?.lowercase(Locale.ROOT) == "https" && !uri.host.isNullOrBlank() &&
            uri.rawUserInfo == null && uri.rawFragment == null && uri.port in -1..65535 && uri.port != 0
    }

    fun verify(document: String, key: String, latestTimestamp: Long, now: Long): Verified? {
        if (document.toByteArray(Charsets.UTF_8).size > MAX_DOCUMENT_BYTES || key.isBlank()) return null
        val json = runCatching { JSONObject(document) }.getOrNull() ?: return null
        val keys = json.keys().asSequence().toSet()
        if (keys != setOf("url", "ts", "sig")) return null
        val url = json.opt("url") as? String ?: return null
        val ts = (json.opt("ts") as? Number)?.toLong() ?: return null
        val sig = json.opt("sig") as? String ?: return null
        if (!RelayUrlPolicy.isAllowed(url) || ts <= 0 || ts < latestTimestamp || ts > now + 300_000L) return null
        if (!Regex("^[0-9a-f]{64}$").matches(sig)) return null
        if (!HmacEnvelope.verify(key, "bootstrap", ts, "relay_url", url, sig)) return null
        return Verified(url, ts)
    }
}
