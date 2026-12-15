package com.gfbrowser

import com.gfbrowser.core.BrowserSessionCodec
import com.gfbrowser.core.BrowserSessionKeyProvider
import com.gfbrowser.core.BrowserSessionLoad
import com.gfbrowser.core.BrowserSessionRepository
import com.gfbrowser.core.SavedBrowserSession
import com.gfbrowser.core.SavedBrowserTab
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec

class BrowserSessionTest {
    private fun sample(): SavedBrowserSession = SavedBrowserSession(
        (0 until 5).map { i ->
            SavedBrowserTab(if (i == 0) "main" else "tab-$i", "Fixture tab $i",
                if (i == 3) listOf("https://example.test/a", "https://example.test/b", "https://example.test/c")
                else listOf("https://example.test/tab$i?token=fixture-secret#fragment"),
                if (i == 3) 1 else 0)
        }, "tab-3")

    @Test fun metadataRoundTripPreservesFiveTabsActiveIndexAndNavigationOrder() {
        val encoded = BrowserSessionCodec.encode(sample())
        val session = BrowserSessionCodec.decode(encoded)!!
        assertEquals(5, session.tabs.size)
        assertEquals("tab-3", session.activeId)
        assertEquals(listOf("https://example.test/a", "https://example.test/b", "https://example.test/c"), session.tabs[3].history)
        assertEquals(1, session.tabs[3].index)
        assertEquals("Fixture tab 3", session.tabs[3].title)
        val json = encoded.toString(Charsets.UTF_8)
        assertFalse(json.contains("fixture-secret"))
        assertFalse(json.contains("fragment"))
        assertFalse(json.contains("cookie", ignoreCase = true))
        assertFalse(json.contains("password", ignoreCase = true))
        assertFalse(json.contains("form", ignoreCase = true))
    }

    @Test fun urlsDropUserInfoQueryFragmentAndKnownSensitivePaths() {
        assertEquals("https://example.test/watch", BrowserSessionCodec.safeUrl("https://name:dummy@example.test/watch?v=fixture#abc"))
        assertEquals("https://example.test/", BrowserSessionCodec.safeUrl("https://example.test/reset/dummy"))
        assertEquals("https://example.test/", BrowserSessionCodec.safeUrl("https://example.test/abcdefghijklmnopqrstuvwxyz0123456789"))
        assertEquals("http://127.0.0.1:1234/path", BrowserSessionCodec.safeUrl("http://127.0.0.1:1234/path?a=b"))
        assertNull(BrowserSessionCodec.safeUrl("javascript:alert(1)"))
        assertNull(BrowserSessionCodec.safeUrl("file:///private/cookies"))
    }

    @Test fun authenticatedFilesContainNoPlaintextAndPrimaryCorruptionOffersSeparateList() {
        val dir = Files.createTempDirectory("gf-session-test").toFile()
        val key = SecretKeySpec(ByteArray(32) { (it + 3).toByte() }, "AES")
        val repo = BrowserSessionRepository(dir, BrowserSessionKeyProvider { key })
        try {
            assertTrue(repo.load() is BrowserSessionLoad.Empty)
            repo.save(sample())
            val current = dir.resolve("session.v1")
            val recovery = dir.resolve("recovery.v1")
            assertTrue(current.isFile && recovery.isFile)
            for (file in listOf(current, recovery)) {
                val bytes = file.readBytes().toString(Charsets.ISO_8859_1)
                assertFalse(bytes.contains("Fixture tab"))
                assertFalse(bytes.contains("example.test"))
                assertFalse(bytes.contains("fixture-secret"))
            }
            assertEquals(sample().tabs.size, (repo.load() as BrowserSessionLoad.Restored).session.tabs.size)
            val broken = current.readBytes()
            broken[broken.lastIndex] = (broken.last().toInt() xor 1).toByte()
            current.writeBytes(broken)
            val result = repo.load() as BrowserSessionLoad.Recovery
            assertEquals(5, result.tabs.size)
            assertEquals("https://example.test/b", result.tabs[3].url)
            assertEquals("Fixture tab 3", result.tabs[3].title)
            assertFalse(result.tabs.any { it.url.contains('?') || it.url.contains('#') })
            // Damaging both files never opens arbitrary pages or creates a new key.
            recovery.writeBytes(byteArrayOf(1, 2, 3))
            assertTrue(repo.load() is BrowserSessionLoad.Unavailable)
        } finally { dir.deleteRecursively() }
    }

    @Test fun missingOrWrongKeyCannotTurnOldCiphertextIntoANewSession() {
        val dir = Files.createTempDirectory("gf-session-key-test").toFile()
        val key = SecretKeySpec(ByteArray(32) { 7 }, "AES")
        try {
            BrowserSessionRepository(dir, BrowserSessionKeyProvider { key }).save(sample())
            var requestedCreation = false
            val missing = BrowserSessionRepository(dir, BrowserSessionKeyProvider { create ->
                if (create) requestedCreation = true
                null
            })
            assertTrue(missing.load() is BrowserSessionLoad.Unavailable)
            assertTrue(runCatching { missing.save(sample()) }.isFailure)
            assertFalse(requestedCreation)
            val wrong = BrowserSessionRepository(dir, BrowserSessionKeyProvider { SecretKeySpec(ByteArray(32) { 8 }, "AES") })
            assertTrue(wrong.load() is BrowserSessionLoad.Unavailable)
        } finally { dir.deleteRecursively() }
    }

    @Test fun unknownFieldsDuplicateIdsAndInvalidIndexesFailClosed() {
        val encoded = BrowserSessionCodec.encode(sample()).toString(Charsets.UTF_8)
        assertNull(BrowserSessionCodec.decode(encoded.replace("\"version\":1", "\"extra\":true,\"version\":1").toByteArray()))
        val duplicate = SavedBrowserSession(listOf(sample().tabs[0], sample().tabs[0]), "main")
        assertNull(BrowserSessionCodec.sanitize(duplicate))
        assertNull(BrowserSessionCodec.sanitize(SavedBrowserSession(listOf(SavedBrowserTab("main", "", listOf("about:blank"), 2)), "main")))
    }
}
