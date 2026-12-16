package com.gfbrowser

import com.gfbrowser.core.AgentState
import com.gfbrowser.core.ApiError
import com.gfbrowser.core.AuthPrincipal
import com.gfbrowser.core.CommandLayer
import com.gfbrowser.core.EngineBridge
import com.gfbrowser.core.GfConfig
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SnapshotDeltaTest {
    @Test fun deltaReturnsChangedSafetyMetadataWithoutRepeatingUnchangedFields() = runBlocking {
        val fake = CoreLogicTest.FakeEngine()
        var revision = 1
        val engine = object : EngineBridge by fake {
            override suspend fun evaluate(expression: String): Any? {
                return if (expression.contains("var WANT_DELTA = true")) {
                    """{"reset":false,"snapshot_id":"doc:${++revision}","metadata_changes":{},"nodes_added":[],"nodes_changed":[],"node_ids_removed":[]}"""
                } else """{"snapshot_id":"doc:1","nodes":[],"accessibility":[]}"""
            }
        }
        val layer = CommandLayer(GfConfig(), engine, AgentState(gfMode = true), sleeper = {})
        val read = AuthPrincipal("scoped", "read")
        val full = layer.dispatch("GET", "/v1/profiles/default/snapshot", emptyMap(), null, read)
        assertEquals("doc:1", full["snapshot_id"])
        val first = layer.dispatch("POST", "/v1/profiles/default/snapshot_delta", emptyMap(), JSONObject().put("base_snapshot_id", "doc:1"), read)
        assertEquals(0, (first["metadata_changes"] as JSONObject).length())
        fake.body = "captcha"
        val second = layer.dispatch("POST", "/v1/profiles/default/snapshot_delta", emptyMap(), JSONObject().put("base_snapshot_id", "doc:2"), read)
        val changes = second["metadata_changes"] as JSONObject
        assertTrue(changes.getJSONObject("intervention").getBoolean("required"))
        assertFalse(changes.has("title"))
        val missing = runCatching { layer.dispatch("POST", "/v1/profiles/default/snapshot_delta", emptyMap(), JSONObject(), read) }.exceptionOrNull() as ApiError
        assertEquals("snapshot_base_required", missing.reason)
    }

    @Test fun invalidDeltaFailsInsteadOfInventingAnEmptySnapshot() = runBlocking {
        val layer = CommandLayer(GfConfig(), CoreLogicTest.FakeEngine(), AgentState(gfMode = true), sleeper = {})
        val principal = AuthPrincipal("master", "full")
        val error = runCatching {
            layer.dispatch("POST", "/v1/profiles/default/snapshot_delta", emptyMap(), JSONObject().put("base_snapshot_id", "x"), principal)
        }.exceptionOrNull() as ApiError
        assertEquals("snapshot_unavailable", error.reason)
    }
}
