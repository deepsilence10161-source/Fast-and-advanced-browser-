package com.gfbrowser.web

import com.gfbrowser.core.ApiError
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class SafeMediaTransferTest {
    @Test fun streamIsBoundedEvenWithoutContentLength() {
        val output = ByteArrayOutputStream()
        val input = ByteArrayInputStream(ByteArray(101) { 7 })
        val error = runCatching { SafeMediaTransfer.copyBounded(input, output, 100) }.exceptionOrNull() as ApiError
        assertEquals(413, error.status)
        assertTrue(output.size() <= 100)
        val bytes = ByteArray(100) { 3 }
        val result = SafeMediaTransfer.copyBounded(ByteArrayInputStream(bytes), ByteArrayOutputStream(), 100)
        assertEquals(100L, result.bytes)
        assertEquals(MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }, result.sha256)
        assertTrue(runCatching { SafeMediaTransfer.validateLimit(SafeMediaTransfer.MAX_BYTES + 1) }.exceptionOrNull() is ApiError)
    }

    @Test fun redirectToAnotherOriginDoesNotForwardAnyCookies() {
        val first = MockWebServer()
        val second = MockWebServer()
        first.start()
        second.start()
        try {
            first.enqueue(MockResponse().setResponseCode(302).setHeader("Location", second.url("/other")))
            second.enqueue(MockResponse().setBody("ok"))
            SafeMediaTransfer.execute(SafeMediaTransfer.client(), first.url("/media"), "fixture-ua") { "fixture=session" }.use { response ->
                assertEquals(200, response.code)
                assertEquals("ok", response.body?.string())
            }
            assertEquals("fixture=session", first.takeRequest(5, TimeUnit.SECONDS)?.getHeader("Cookie"))
            val redirected = second.takeRequest(5, TimeUnit.SECONDS)
            assertNotNull(redirected)
            assertNull("Cookie crossed origin", redirected?.getHeader("Cookie"))
            assertNull("Referer exposed page data", redirected?.getHeader("Referer"))
        } finally {
            first.shutdown()
            second.shutdown()
        }
    }

    @Test fun sameOriginRedirectReselectsCookiesForTheNewPath() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/new"))
            server.enqueue(MockResponse().setBody("ok"))
            SafeMediaTransfer.execute(SafeMediaTransfer.client(), server.url("/old"), null) { "path=" + it.encodedPath }.close()
            assertEquals("path=/old", server.takeRequest(5, TimeUnit.SECONDS)?.getHeader("Cookie"))
            assertEquals("path=/new", server.takeRequest(5, TimeUnit.SECONDS)?.getHeader("Cookie"))
        } finally { server.shutdown() }
    }

    @Test fun credentialedAndExcessiveRedirectsAreRejected() {
        val server = MockWebServer()
        server.start()
        try {
            val credentialed = "https://name:password@example.com/file".toHttpUrl()
            assertTrue(runCatching { SafeMediaTransfer.execute(SafeMediaTransfer.client(), credentialed, null) { null } }.exceptionOrNull() is ApiError)
            repeat(6) { server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/loop")) }
            val failure = runCatching { SafeMediaTransfer.execute(SafeMediaTransfer.client(), server.url("/loop"), null) { null } }.exceptionOrNull()
            assertTrue(failure is ApiError)
            assertEquals(6, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test fun generatedReferencesHaveAReservedSafeShape() {
        val a = SafeMediaTransfer.newRef()
        val b = SafeMediaTransfer.newRef()
        assertTrue(SafeMediaTransfer.isDownloadRef(a))
        assertTrue(SafeMediaTransfer.isDownloadRef(b))
        assertNotEquals(a, b)
        assertFalse(SafeMediaTransfer.isDownloadRef("../$a"))
    }
}
