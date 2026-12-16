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

class HumanInputSafetyTest {
    private val principal = AuthPrincipal("master", "full")
    private fun layer(engine: EngineBridge) = CommandLayer(GfConfig(), engine, AgentState(gfMode = true), sleeper = {})
    private suspend fun failure(layer: CommandLayer, action: String, body: JSONObject): ApiError =
        runCatching { layer.dispatch("POST", "/v1/profiles/default/human/$action", emptyMap(), body, principal) }
            .exceptionOrNull() as? ApiError ?: error("Expected ApiError")

    @Test fun unlocatedAndOutsideClickPointsFailBeforeTouchDown() = runBlocking {
        val fake = CoreLogicTest.FakeEngine()
        val engine = object : EngineBridge by fake {
            override suspend fun elementBox(selector: String): Map<String, Double>? = null
        }
        val l = layer(engine)
        assertEquals("target_not_found", failure(l, "click", JSONObject().put("selector", "#missing")).reason)
        assertEquals("target_required", failure(l, "click", JSONObject()).reason)
        assertEquals("target_outside_viewport", failure(l, "click", JSONObject().put("x", -1).put("y", 50)).reason)
        assertFalse(fake.touches.contains("down"))
    }

    @Test fun changedOrObscuredSelectorIsRecheckedImmediatelyBeforeTouch() = runBlocking {
        val fake = CoreLogicTest.FakeEngine()
        val engine = object : EngineBridge by fake {
            override suspend fun validateHumanClickTarget(selector: String, x: Double, y: Double) {
                throw ApiError(409, "conflict", "Target obstructed.", "target_obscured")
            }
        }
        val error = failure(layer(engine), "click", JSONObject().put("selector", "#target").put("seed", 7))
        assertEquals("target_obscured", error.reason)
        assertFalse(fake.touches.contains("down"))
        assertFalse(fake.touches.contains("up"))
    }

    @Test fun scrollReportsInvalidInputAndNoObservedMovement() = runBlocking {
        val fake = CoreLogicTest.FakeEngine()
        val engine = object : EngineBridge by fake {
            override suspend fun scrollObservation(): String = "[[0,0]]"
        }
        val l = layer(engine)
        assertEquals("scroll_kind_invalid", failure(l, "scroll", JSONObject().put("kind", "unexpected")).reason)
        assertEquals("scroll_direction_invalid", failure(l, "scroll", JSONObject().put("direction", 0)).reason)
        assertEquals("scroll_no_movement", failure(l, "scroll", JSONObject().put("kind", "reel").put("direction", 1)).reason)
    }

    @Test fun missingTypeSelectorAndGenericErrorsHaveReasonCodes() = runBlocking {
        val error = failure(layer(CoreLogicTest.FakeEngine()), "type", JSONObject().put("text", "x"))
        assertEquals("target_required", error.reason)
        assertEquals("bad_request", JSONObject(ApiError.badRequest("bad").toJsonObject()).getString("reason"))
        assertEquals("upstream_error", JSONObject(ApiError.upstream("bad").toJsonObject()).getString("reason"))
        assertEquals("unauthorized", JSONObject(ApiError.unauthorized().toJsonObject()).getString("reason"))
    }
}
