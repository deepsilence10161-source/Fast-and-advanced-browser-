package com.gfbrowser

import com.gfbrowser.core.AgentWorkTracker
import com.gfbrowser.core.AgentState
import com.gfbrowser.core.AuthPrincipal
import com.gfbrowser.core.CommandLayer
import com.gfbrowser.core.EngineBridge
import com.gfbrowser.core.GfConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AgentWorkTrackerTest {
    @Test fun overlappingWorkSignalsOnlyFirstStartAndLastFinish() {
        val tracker = AgentWorkTracker()
        val transitions = mutableListOf<Boolean>()
        val observer: (Boolean) -> Unit = { transitions += it }
        tracker.attach(observer)
        val ready = CountDownLatch(8)
        val release = CountDownLatch(1)
        val workers = (0 until 8).map {
            Thread {
                tracker.begin()
                ready.countDown()
                release.await(5, TimeUnit.SECONDS)
                tracker.end()
            }.also { it.start() }
        }
        try {
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(false, true), transitions)
        } finally { release.countDown() }
        workers.forEach { it.join(5_000); assertFalse(it.isAlive) }
        assertEquals(listOf(false, true, false), transitions)
        tracker.detach(observer)
        tracker.begin()
        tracker.end()
        assertEquals(listOf(false, true, false), transitions)
    }

    @Test fun cancelledCommandReleasesItsWorkState() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val engine = object : EngineBridge by CoreLogicTest.FakeEngine() {
            override suspend fun evaluate(expression: String): Any? {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        val layer = CommandLayer(GfConfig(), engine, AgentState(gfMode = true))
        val transitions = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        layer.workTracker.attach { transitions += it }
        // Public unauthenticated health reads do not keep an idle service awake.
        layer.dispatch("GET", "/health", emptyMap(), null, null)
        val job = launch(Dispatchers.Default) {
            layer.dispatch("POST", "/v1/profiles/default/evaluate", emptyMap(), JSONObject().put("js", "1"), AuthPrincipal("master", "full"))
        }
        withTimeout(5_000) { started.await() }
        job.cancelAndJoin()
        assertEquals(listOf(false, true, false), transitions.toList())
    }

    @Test fun lateObserverSeesActiveWorkAndBrokenObserverDoesNotBreakCommands() {
        val tracker = AgentWorkTracker()
        tracker.begin()
        val transitions = mutableListOf<Boolean>()
        tracker.attach { transitions += it }
        tracker.end()
        assertEquals(listOf(true, false), transitions)
        tracker.attach { throw IllegalStateException("fixture") }
        tracker.begin()
        tracker.end()
    }
}
