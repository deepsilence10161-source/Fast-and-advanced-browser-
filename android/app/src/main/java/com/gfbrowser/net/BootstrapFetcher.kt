package com.gfbrowser.net

import com.gfbrowser.core.RelayBootstrap
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/** Fetches without redirects or URL logging; only verified WSS results are returned. */
class BootstrapFetcher {
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    fun fetch(configUrl: String, key: String, latestTimestamp: Long): RelayBootstrap.Verified? {
        if (!RelayBootstrap.isConfigUrl(configUrl)) return null
        return runCatching {
            val request = Request.Builder().url(configUrl).header("Cache-Control", "no-cache").build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body ?: return null
                val out = ByteArrayOutputStream()
                body.byteStream().use { input ->
                    val buffer = ByteArray(4096)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (out.size() + count > RelayBootstrap.MAX_DOCUMENT_BYTES) return null
                        out.write(buffer, 0, count)
                    }
                }
                RelayBootstrap.verify(out.toString("UTF-8"), key, latestTimestamp, System.currentTimeMillis())
            }
        }.getOrNull()
    }
}
