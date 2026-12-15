package com.gfbrowser.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.net.URLDecoder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Only bounded navigation metadata is kept. Never pass WebView saved-state bundles here. */
data class SavedBrowserTab(val id: String, val title: String, val history: List<String>, val index: Int)
data class SavedBrowserSession(val tabs: List<SavedBrowserTab>, val activeId: String)
data class RecoveryTab(val title: String, val url: String)

object BrowserSessionCodec {
    const val MAX_TABS = 8
    const val MAX_HISTORY = 30
    const val MAX_DOCUMENT_BYTES = 256 * 1024
    private val tabId = Regex("^(main|tab-[1-9][0-9]{0,8})$")
    private val sensitivePart = Regex("(?i)^(?:auth|authorization|login|logout|signin|signout|session|sessions|token|tokens|access[_-]?token|refresh[_-]?token|password|passwd|reset|reset-password|verify|verification|otp|secret|credential|credentials|magic|callback)$")
    private val opaquePart = Regex("^[A-Za-z0-9_=-]{32,}$")
    private val jwtPart = Regex("^[A-Za-z0-9_-]{12,}\\.[A-Za-z0-9_-]{12,}\\.[A-Za-z0-9_-]{12,}$")

    /**
     * Query, fragment and user-info are intentionally discarded; suspicious path
     * components are reduced to the origin. No generic heuristic can recognize
     * every possible secret embedded in a URL or page title.
     */
    fun safeUrl(raw: String): String? {
        if (raw == "about:blank") return raw
        if (raw.length > 4096) return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host ?: return null
        if (host.isBlank() || uri.port !in -1..65535 || uri.port == 0) return null
        val formattedHost = if (':' in host && !host.startsWith("[")) "[$host]" else host
        val origin = "$scheme://$formattedHost" + if (uri.port == -1) "" else ":${uri.port}"
        val rawPath = uri.rawPath.orEmpty().ifEmpty { "/" }
        if (!rawPath.startsWith('/') || rawPath.length > 2048) return null
        val suspicious = rawPath.split('/').any { part ->
            val decoded = runCatching { URLDecoder.decode(part, "UTF-8") }.getOrElse { return null }
            sensitivePart.matches(decoded) || opaquePart.matches(decoded) || jwtPart.matches(decoded) ||
                decoded.any { it == '/' || it == '\\' || it.isISOControl() }
        }
        return origin + if (suspicious) "/" else rawPath
    }

    private fun safeTitle(title: String): String = title.filterNot { it.isISOControl() }.take(200)

    /** Apply sanitization at the serialization boundary, not just at the caller. */
    fun sanitize(session: SavedBrowserSession): SavedBrowserSession? {
        if (session.tabs.isEmpty() || session.tabs.size > MAX_TABS) return null
        val ids = mutableSetOf<String>()
        val tabs = session.tabs.map { tab ->
            if (!tabId.matches(tab.id) || !ids.add(tab.id) || tab.history.isEmpty() ||
                tab.history.size > MAX_HISTORY || tab.index !in tab.history.indices) return null
            val urls = tab.history.map { safeUrl(it) ?: return null }
            SavedBrowserTab(tab.id, safeTitle(tab.title), urls, tab.index)
        }
        if (session.activeId !in ids) return null
        return SavedBrowserSession(tabs, session.activeId)
    }

    fun encode(session: SavedBrowserSession): ByteArray {
        val safe = sanitize(session) ?: throw IllegalArgumentException("Invalid browser session metadata")
        val tabs = JSONArray()
        safe.tabs.forEach { tab ->
            tabs.put(JSONObject().put("id", tab.id).put("title", tab.title)
                .put("history", JSONArray(tab.history)).put("index", tab.index))
        }
        return JSONObject().put("version", 1).put("active", safe.activeId).put("tabs", tabs)
            .toString().toByteArray(Charsets.UTF_8).also { require(it.size <= MAX_DOCUMENT_BYTES) }
    }

    fun decode(bytes: ByteArray): SavedBrowserSession? = runCatching {
        if (bytes.size > MAX_DOCUMENT_BYTES) return null
        val root = JSONObject(bytes.toString(Charsets.UTF_8))
        if (root.keys().asSequence().toSet() != setOf("version", "active", "tabs") || root.optInt("version", -1) != 1) return null
        val array = root.getJSONArray("tabs")
        if (array.length() !in 1..MAX_TABS) return null
        val tabs = (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            if (item.keys().asSequence().toSet() != setOf("id", "title", "history", "index")) return null
            val history = item.getJSONArray("history")
            if (history.length() !in 1..MAX_HISTORY) return null
            SavedBrowserTab(item.getString("id"), item.getString("title"),
                (0 until history.length()).map { history.getString(it) }, item.getInt("index"))
        }
        sanitize(SavedBrowserSession(tabs, root.getString("active")))
    }.getOrNull()

    fun encodeRecovery(session: SavedBrowserSession): ByteArray {
        val safe = sanitize(session) ?: throw IllegalArgumentException("Invalid browser session metadata")
        val tabs = JSONArray()
        safe.tabs.forEach { tab -> tabs.put(JSONObject().put("title", tab.title).put("url", tab.history[tab.index])) }
        return JSONObject().put("version", 1).put("tabs", tabs).toString().toByteArray(Charsets.UTF_8)
    }

    fun decodeRecovery(bytes: ByteArray): List<RecoveryTab>? = runCatching {
        if (bytes.size > MAX_DOCUMENT_BYTES) return null
        val root = JSONObject(bytes.toString(Charsets.UTF_8))
        if (root.keys().asSequence().toSet() != setOf("version", "tabs") || root.optInt("version", -1) != 1) return null
        val array = root.getJSONArray("tabs")
        if (array.length() !in 1..MAX_TABS) return null
        (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            if (item.keys().asSequence().toSet() != setOf("title", "url")) return null
            RecoveryTab(safeTitle(item.getString("title")), safeUrl(item.getString("url")) ?: return null)
        }
    }.getOrNull()
}

/** Must return null, rather than creating a new key, when existing data lost its key. */
fun interface BrowserSessionKeyProvider { fun get(createIfMissing: Boolean): SecretKey? }

sealed class BrowserSessionLoad {
    data object Empty : BrowserSessionLoad()
    data class Restored(val session: SavedBrowserSession) : BrowserSessionLoad()
    data class Recovery(val tabs: List<RecoveryTab>) : BrowserSessionLoad()
    data object Unavailable : BrowserSessionLoad()
}

/**
 * Two independent authenticated, app-private files. The recovery file holds only
 * current tab URLs/titles and is offered, never automatically opened, on corruption.
 * Atomic replacement prevents partial plaintext or partial ciphertext becoming current.
 */
class BrowserSessionRepository(private val dir: File, private val keys: BrowserSessionKeyProvider) {
    private val current = File(dir, "session.v1")
    private val recovery = File(dir, "recovery.v1")
    private val magic = "GFSESSION1".toByteArray(Charsets.US_ASCII)
    private val maxCipherBytes = BrowserSessionCodec.MAX_DOCUMENT_BYTES + 128

    @Synchronized fun load(): BrowserSessionLoad {
        if (!current.exists() && !recovery.exists()) return BrowserSessionLoad.Empty
        val key = runCatching { keys.get(false) }.getOrNull() ?: return BrowserSessionLoad.Unavailable
        val primary = runCatching { readEncrypted(current, key, "current") }.getOrNull()
        if (primary != null) {
            val decoded = try { BrowserSessionCodec.decode(primary) } finally { primary.fill(0) }
            if (decoded != null) return BrowserSessionLoad.Restored(decoded)
        }
        val rescue = runCatching { readEncrypted(recovery, key, "recovery") }.getOrNull()
        if (rescue != null) {
            val decoded = try { BrowserSessionCodec.decodeRecovery(rescue) } finally { rescue.fill(0) }
            if (decoded != null) return BrowserSessionLoad.Recovery(decoded)
        }
        return BrowserSessionLoad.Unavailable
    }

    @Synchronized fun save(session: SavedBrowserSession) {
        val key = keys.get(!current.exists() && !recovery.exists())
            ?: throw IllegalStateException("Session encryption key unavailable")
        val primary = BrowserSessionCodec.encode(session)
        val rescue = BrowserSessionCodec.encodeRecovery(session)
        try {
            // Never write JSON/plaintext to disk. Independent IV and AAD per file.
            writeAtomic(recovery, encrypt(rescue, key, "recovery"))
            writeAtomic(current, encrypt(primary, key, "current"))
        } finally {
            primary.fill(0)
            rescue.fill(0)
        }
    }

    private fun encrypt(plain: ByteArray, key: SecretKey, purpose: String): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(magic + purpose.toByteArray(Charsets.US_ASCII))
        val nonce = cipher.iv
        require(nonce.size == 12)
        return magic + nonce + cipher.doFinal(plain)
    }

    private fun readEncrypted(file: File, key: SecretKey, purpose: String): ByteArray {
        if (!file.isFile || file.length() !in (magic.size + 12 + 16).toLong()..maxCipherBytes.toLong()) error("Invalid session file")
        val bytes = file.readBytes()
        if (!bytes.copyOfRange(0, magic.size).contentEquals(magic)) error("Unknown session file")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes.copyOfRange(magic.size, magic.size + 12)))
        cipher.updateAAD(magic + purpose.toByteArray(Charsets.US_ASCII))
        return cipher.doFinal(bytes, magic.size + 12, bytes.size - magic.size - 12)
    }

    private fun writeAtomic(file: File, ciphertext: ByteArray) {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) error("Session directory unavailable")
        val temporary = File(dir, file.name + ".new")
        try {
            FileOutputStream(temporary).use { stream ->
                stream.write(ciphertext)
                stream.fd.sync()
            }
            try {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            temporary.delete()
        }
    }
}
