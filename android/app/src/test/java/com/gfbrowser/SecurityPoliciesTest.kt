package com.gfbrowser

import com.gfbrowser.core.AgentSitePolicy
import com.gfbrowser.core.ApiError
import com.gfbrowser.core.BridgeMessagePolicy
import com.gfbrowser.core.FileRefPolicy
import com.gfbrowser.core.OriginPolicy
import com.gfbrowser.core.RelayBootstrap
import com.gfbrowser.core.HmacEnvelope
import com.gfbrowser.core.TabBudget
import com.gfbrowser.core.PrivateNetworkRoutes
import com.gfbrowser.core.RelayUrlPolicy
import com.gfbrowser.core.SecretMigration
import com.gfbrowser.core.SecretStore
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class SecurityPoliciesTest {
    private class Store : SecretStore {
        val data = linkedMapOf<String, String>()
        var failWrite: String? = null
        var failRemove = false
        override fun read(key: String): String? = data[key]
        override fun write(key: String, value: String): Boolean {
            if (key == failWrite) return false
            data[key] = value
            return true
        }
        override fun removeAll(keys: Set<String>): Boolean {
            if (failRemove) return false
            keys.forEach { data.remove(it) }
            return true
        }
    }

    @Test fun migrationCopiesVerifiesAndRemovesOnlyAfterSuccess() {
        val old = Store().apply { data.putAll(mapOf("one" to "value-a", "two" to "value-b")) }
        val secure = Store().apply { failWrite = "two" }
        assertNotNull(runCatching { SecretMigration.migrate(old, secure, linkedSetOf("one", "two")) }.exceptionOrNull())
        assertEquals(2, old.data.size)
        assertEquals("value-a", secure.data["one"])
        secure.failWrite = null
        SecretMigration.migrate(old, secure, linkedSetOf("one", "two"))
        assertTrue(old.data.isEmpty())
        assertEquals(mapOf("one" to "value-a", "two" to "value-b"), secure.data)
        SecretMigration.migrate(old, secure, linkedSetOf("one", "two"))
        assertEquals(2, secure.data.size)
    }

    @Test fun migrationConflictsAndDeletionFailuresKeepLegacyValues() {
        val old = Store().apply { data["one"] = "legacy" }
        val secure = Store().apply { data["one"] = "different" }
        assertNotNull(runCatching { SecretMigration.migrate(old, secure, setOf("one")) }.exceptionOrNull())
        assertEquals("legacy", old.data["one"])
        secure.data["one"] = "legacy"
        old.failRemove = true
        assertNotNull(runCatching { SecretMigration.migrate(old, secure, setOf("one")) }.exceptionOrNull())
        assertEquals("legacy", old.data["one"])
    }

    @Test fun relayAcceptsOnlyWellFormedWssWithoutAuthorityCredentials() {
        assertTrue(RelayUrlPolicy.isAllowed("wss://relay.example/path?version=1"))
        for (url in listOf("", "ws://relay.example", "https://relay.example", "wss://u:p@relay.example/", "wss://relay.example/#fragment", "wss://relay.example:0/", "wss:///path", " wss://relay.example/")) {
            assertFalse("Should reject $url", RelayUrlPolicy.isAllowed(url))
        }
    }

    @Test fun exactOriginPoliciesRejectWildcardsPathsCredentialsAndSubdomains() {
        assertEquals("https://example.org", OriginPolicy.originOf("https://EXAMPLE.org:443/a?secret=x"))
        assertEquals("http://example.org:8080", OriginPolicy.configuredOrigin("http://example.org:8080/"))
        assertNull(OriginPolicy.configuredOrigin("https://*.example.org"))
        assertNull(OriginPolicy.configuredOrigin("https://example.org/path"))
        assertNull(OriginPolicy.configuredOrigin("https://example.org/?x=1"))
        assertNull(OriginPolicy.configuredOrigin("https://name@example.org"))
        val policy = AgentSitePolicy("allowlist", setOf("https://example.org"))
        assertTrue(policy.allows("https://example.org/path"))
        assertFalse(policy.allows("https://sub.example.org/path"))
        assertFalse(policy.allows("http://example.org/path"))
        assertFalse(policy.allows("about:blank"))
        assertTrue(AgentSitePolicy("off").allows("about:blank"))
    }

    @Test fun bridgeRequiresBoundedKnownSchemaAndBooleanFocus() {
        assertTrue(BridgeMessagePolicy.accepts("{\"type\":\"password\",\"focused\":true}"))
        assertTrue(BridgeMessagePolicy.accepts("{\"type\":\"error\",\"message\":\"test\"}"))
        assertFalse(BridgeMessagePolicy.accepts("{\"type\":\"password\",\"focused\":\"true\"}"))
        assertFalse(BridgeMessagePolicy.accepts("{\"type\":\"error\",\"message\":\"test\",\"extra\":1}"))
        assertFalse(BridgeMessagePolicy.accepts("{\"type\":\"unknown\"}"))
        assertFalse(BridgeMessagePolicy.accepts("x".repeat(BridgeMessagePolicy.MAX_BYTES + 1)))
    }

    @Test fun fileRefsRejectRootAndSymlinkEscapeWhileRetainingLegacySanitization() {
        val parent = Files.createTempDirectory("gf-security-test").toFile()
        try {
            val root = parent.resolve("files").apply { mkdirs() }
            for (bad in listOf("", ".", "..")) {
                assertTrue(runCatching { FileRefPolicy.resolve(root, bad) }.exceptionOrNull() is ApiError)
            }
            assertEquals("safe-name.txt", FileRefPolicy.resolve(root, "safe/name.txt").second)
            val outside = parent.resolve("outside").apply { writeText("sentinel") }
            Files.createSymbolicLink(root.resolve("link").toPath(), outside.toPath())
            assertTrue(runCatching { FileRefPolicy.resolve(root, "link") }.exceptionOrNull() is ApiError)
        } finally { parent.deleteRecursively() }
    }

    @Test fun errorEnvelopeAddsRetryAfterWithoutChangingExistingFields() {
        val json = JSONObject(ApiError.tooManyRequests("busy", "action_budget_exhausted", 7).toJsonObject())
        assertEquals("rate_limited", json.getString("error"))
        assertEquals("action_budget_exhausted", json.getString("reason"))
        assertEquals(7, json.getInt("retry_after"))
    }
    @Test fun bootstrapVerifiesSignedWssAndRejectsTamperingRollbackAndBadConfigUrls() {
        assertTrue(RelayBootstrap.isConfigUrl("https://config.example/bootstrap.json"))
        assertFalse(RelayBootstrap.isConfigUrl("http://config.example/bootstrap.json"))
        assertFalse(RelayBootstrap.isConfigUrl("https://user@config.example/bootstrap.json"))
        val key = "fixture-key-not-used-outside-test"
        val ts = 1_700_000_000_000L
        val url = "wss://relay.example/device"
        val sig = HmacEnvelope.sign(key, "bootstrap", ts, "relay_url", url)
        val doc = JSONObject().put("url", url).put("ts", ts).put("sig", sig)
        assertEquals(url, RelayBootstrap.verify(doc.toString(), key, 0, ts)?.url)
        assertNull(RelayBootstrap.verify(doc.toString(), "wrong-key", 0, ts))
        assertNull(RelayBootstrap.verify(doc.toString(), key, ts + 1, ts))
        assertNull(RelayBootstrap.verify(doc.toString(), key, 0, ts - 300_001))
        doc.put("url", "wss://other.example/device")
        assertNull(RelayBootstrap.verify(doc.toString(), key, 0, ts))
        doc.put("extra", true)
        assertNull(RelayBootstrap.verify(doc.toString(), key, 0, ts))
    }

    @Test fun tabBudgetUsesPhysicalMemoryAndLowMemoryState() {
        assertEquals(5, TabBudget.limit(4L * 1024 * 1024 * 1024, false))
        assertEquals(8, TabBudget.limit(6L * 1024 * 1024 * 1024, false))
        assertEquals(5, TabBudget.limit(8L * 1024 * 1024 * 1024, true))
    }

    @Test fun networkMetadataIsBoundedAndDoesNotRetainIdentifiers() {
        val routes = PrivateNetworkRoutes()
        repeat(105) { routes.record("https://private.example/path/$it?query=private", "GET", it == 0, it.toLong()) }
        val result = routes.snapshot()
        assertEquals(100, result.size)
        assertEquals(5L, result.first()["at_ms"])
        val encoded = result.toString()
        assertFalse(encoded.contains("private.example"))
        assertFalse(encoded.contains("?query"))
        assertFalse(encoded.contains("/path/"))
        assertEquals("GET", result.first()["method"])
    }

}
