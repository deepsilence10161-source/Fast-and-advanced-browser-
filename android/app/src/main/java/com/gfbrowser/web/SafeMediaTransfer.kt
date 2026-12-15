package com.gfbrowser.web

import com.gfbrowser.core.ApiError
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Stream limits and redirect policy for cookie-aware media downloads. */
internal object SafeMediaTransfer {
    const val MAX_BYTES = 52_428_800L
    private const val MAX_REDIRECTS = 5
    private val downloadRef = Regex("^gf-dl-[0-9a-f]{32}$")

    fun client(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    fun validateLimit(limit: Long) {
        if (limit !in 1..MAX_BYTES) throw ApiError.badRequest("maxBytes must be between 1 and $MAX_BYTES.")
    }

    data class CopyResult(val bytes: Long, val sha256: String)

    /** The caller must delete the partial output on any exception. */
    fun copyBounded(input: InputStream, output: OutputStream, limit: Long, ensureActive: () -> Unit = {}): CopyResult {
        validateLimit(limit)
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            ensureActive()
            val count = input.read(buffer)
            ensureActive()
            if (count < 0) break
            total += count
            if (total > limit) throw ApiError.payloadTooLarge("Media exceeds maxBytes.")
            output.write(buffer, 0, count)
            hash.update(buffer, 0, count)
        }
        return CopyResult(total, hash.digest().joinToString("") { "%02x".format(it) })
    }

    /**
     * Follow bounded GET redirects manually: cookies are reselected for each
     * URL on the original origin only, never copied to another origin. HTTPS
     * downgrades and URL credentials are rejected. The caller closes the reply.
     */
    fun execute(
        client: OkHttpClient,
        initial: HttpUrl,
        userAgent: String?,
        onCall: (Call) -> Unit = {},
        cookiesFor: (HttpUrl) -> String?,
    ): Response {
        require(!client.followRedirects && !client.followSslRedirects) { "Media client must not follow redirects automatically." }
        validateUrl(initial)
        var current = initial
        var redirects = 0
        while (true) {
            val request = Request.Builder().url(current)
            userAgent?.let { request.header("User-Agent", it) }
            if (sameOrigin(initial, current)) {
                cookiesFor(current)?.takeIf { it.isNotBlank() }?.let { request.header("Cookie", it) }
            }
            val call = client.newCall(request.build())
            onCall(call)
            val response = call.execute()
            if (!response.isRedirect) return response
            val next = try {
                if (redirects >= MAX_REDIRECTS) throw ApiError.badRequest("Too many media redirects.")
                val location = response.header("Location") ?: throw ApiError.badRequest("Media redirect has no location.")
                val resolved = current.resolve(location) ?: throw ApiError.badRequest("Invalid media redirect.")
                validateUrl(resolved)
                if (current.isHttps && !resolved.isHttps) throw ApiError.badRequest("Insecure media redirect is blocked.")
                resolved
            } finally {
                response.close()
            }
            redirects += 1
            current = next
        }
    }

    private fun validateUrl(url: HttpUrl) {
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) throw ApiError.badRequest("Media URL credentials are not allowed.")
    }

    private fun sameOrigin(a: HttpUrl, b: HttpUrl): Boolean =
        a.scheme == b.scheme && a.host == b.host && a.port == b.port

    fun newRef(): String = "gf-dl-" + UUID.randomUUID().toString().replace("-", "")
    fun isDownloadRef(ref: String): Boolean = downloadRef.matches(ref)
}
