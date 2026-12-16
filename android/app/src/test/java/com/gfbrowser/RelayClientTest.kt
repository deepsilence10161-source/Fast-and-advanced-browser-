package com.gfbrowser

import com.gfbrowser.core.AgentState
import com.gfbrowser.core.CommandLayer
import com.gfbrowser.core.EngineBridge
import com.gfbrowser.core.GfConfig
import com.gfbrowser.core.HmacEnvelope
import com.gfbrowser.net.RelayClient
import com.gfbrowser.net.HttpApi
import com.gfbrowser.web.CaptureFrameMoved
import com.gfbrowser.web.captureStableFrame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicLong

/** Real RelayClient on WSS with a fake engine and an isolated, ephemeral TLS certificate. */
class RelayClientTest {
    private class TestTarget(val id: String) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<TestTarget>
    }

    private class Fixture(engine: EngineBridge, initialUrl: String = "about:blank", initialTitle: String = "",
                          inboundObserver: ((String) -> Unit)? = null, beforeStopLaunch: (() -> Unit)? = null) : AutoCloseable {
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val server = MockWebServer()
        val messages = LinkedBlockingQueue<JSONObject>()
        private val bufferedResponses = mutableMapOf<String, JSONObject>()
        val outboundBytes = AtomicLong(0)
        val opened = CountDownLatch(1)
        val socket = AtomicReference<WebSocket>()
        val layer = CommandLayer(GfConfig(), engine, AgentState(gfMode = true, url = initialUrl, title = initialTitle), sleeper = {})
        lateinit var heartbeatArgs: JSONObject
        val client: RelayClient

        init {
            val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
            val serverCert = HandshakeCertificates.Builder().heldCertificate(cert).build()
            val clientCert = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
            server.useHttps(serverCert.sslSocketFactory(), false)
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    socket.set(webSocket)
                    opened.countDown()
                }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    outboundBytes.addAndGet(text.toByteArray(Charsets.UTF_8).size.toLong())
                    messages.offer(JSONObject(text))
                }
            }))
            server.start()
            val http = OkHttpClient.Builder().sslSocketFactory(clientCert.sslSocketFactory(), clientCert.trustManager).build()
            val address = server.url("/device").toString().replaceFirst("https://", "wss://")
            client = RelayClient(layer, address, key, http, inboundObserver, beforeStopLaunch)
            client.start()
            assertTrue("WSS fixture did not connect", opened.await(20, TimeUnit.SECONDS))
            val heartbeat = messages.poll(10, TimeUnit.SECONDS) ?: error("Heartbeat not received")
            assertEquals("heartbeat", heartbeat.getString("op"))
            heartbeatArgs = JSONObject(heartbeat.getString("args"))
            assertTrue(HmacEnvelope.verify(key, heartbeat.getString("id"), heartbeat.getLong("ts"), "heartbeat", heartbeat.getString("args"), heartbeat.getString("sig")))
        }

        fun send(id: String, op: String, args: JSONObject = JSONObject(), ts: Long = System.currentTimeMillis(), bad: Boolean = false) {
            val rawArgs = args.toString()
            val sig = if (bad) "0".repeat(64) else HmacEnvelope.sign(key, id, ts, op, rawArgs)
            socket.get().send(JSONObject().put("id", id).put("ts", ts).put("op", op).put("args", rawArgs).put("sig", sig).toString())
        }

        fun response(id: String): JSONObject {
            bufferedResponses.remove(id)?.let { return it }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while (System.nanoTime() < deadline) {
                val item = messages.poll(1, TimeUnit.SECONDS) ?: continue
                if (item.optString("type") == "response") {
                    val itemId = item.optString("id")
                    if (itemId == id) return item
                    bufferedResponses[itemId] = item
                }
            }
            error("Response not received for $id")
        }

        override fun close() {
            client.stop()
            server.shutdown()
        }
    }

    @Test fun signedSingleWssConnectionProcessesBatchAndRejectsBadEnvelopes() {
        Fixture(CoreLogicTest.FakeEngine()).use { f ->
            val sequence = listOf("health", "screenshot", "human_scroll", "media", "activity_note")
            sequence.forEachIndexed { i, op ->
                val args = if (op == "activity_note") JSONObject().put("text", "fixture") else JSONObject()
                f.send("item-$i", op, args)
            }
            val replies = mutableMapOf<String, JSONObject>()
            sequence.indices.forEach { _ ->
                val reply = f.messages.poll(20, TimeUnit.SECONDS) ?: error("Batch response missing")
                replies[reply.getString("id")] = reply
            }
            sequence.indices.forEach { i -> assertEquals(200, replies.getValue("item-$i").getInt("status")) }
            f.send("bad-signature", "health", bad = true)
            assertEquals(401, f.response("bad-signature").getInt("status"))
            f.send("expired", "health", ts = System.currentTimeMillis() - 301_000)
            assertEquals(401, f.response("expired").getInt("status"))
            f.send("item-0", "health")
            val duplicate = f.response("item-0")
            assertEquals(403, duplicate.getInt("status"))
            assertEquals("duplicate_command", duplicate.getString("reason"))
        }
    }

    @Test fun unsolicitedHeartbeatNeverContainsPathQueryFragmentOrPageTitle() {
        Fixture(CoreLogicTest.FakeEngine(), "https://example.test/private?token=fixture-value#fragment", "fixture-title-sensitive").use { f ->
            assertEquals("https://example.test", f.heartbeatArgs.getString("url"))
            assertEquals("", f.heartbeatArgs.getString("title"))
            assertEquals(1, f.heartbeatArgs.getInt("tabs"))
            assertFalse(f.heartbeatArgs.toString().contains("fixture-value"))
            assertFalse(f.heartbeatArgs.toString().contains("fixture-title-sensitive"))
        }
    }

    @Test fun legacyObjectAndAbsentArgsUseTheirSignedRepresentation() {
        Fixture(CoreLogicTest.FakeEngine()).use { f ->
            val ts = System.currentTimeMillis()
            val objectArgs = JSONObject().put("fixture", "harmless")
            val objectSig = HmacEnvelope.sign(f.key, "legacy-object", ts, "health", objectArgs.toString())
            f.socket.get().send(JSONObject().put("id", "legacy-object").put("ts", ts).put("op", "health")
                .put("args", objectArgs).put("sig", objectSig).toString())
            assertEquals(200, f.response("legacy-object").getInt("status"))

            val emptySig = HmacEnvelope.sign(f.key, "legacy-empty", ts, "health", "{}")
            f.socket.get().send(JSONObject().put("id", "legacy-empty").put("ts", ts).put("op", "health")
                .put("sig", emptySig).toString())
            assertEquals(200, f.response("legacy-empty").getInt("status"))

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while ((f.layer.metrics.snapshot()["calls"] as Map<*, *>)["GET /health"] != 2L && System.nanoTime() < deadline) Thread.yield()
            assertEquals(2L, (f.layer.metrics.snapshot()["calls"] as Map<*, *>)["GET /health"])
            assertTrue(f.layer.metrics.totalEgressBytes > 0)
        }
    }

    @Test fun websocketPayloadMetricsMatchMessagesAcceptedByTheTestPeer() {
        Fixture(CoreLogicTest.FakeEngine()).use { f ->
            f.send("measured", "health")
            assertEquals(200, f.response("measured").getInt("status"))
            val expected = f.outboundBytes.get()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (f.layer.metrics.totalEgressBytes < expected && System.nanoTime() < deadline) Thread.yield()
            assertEquals(expected, f.layer.metrics.totalEgressBytes)
        }
    }

    @Test fun delimiterInAnIdIsRejectedAndTamperedObjectArgsFailAuthentication() {
        Fixture(CoreLogicTest.FakeEngine()).use { f ->
            val ts = System.currentTimeMillis()
            f.send("not|allowed", "health", ts = ts)
            assertNull("Delimiter-bearing ID must not receive a response", f.messages.poll(1, TimeUnit.SECONDS))
            val args = JSONObject().put("fixture", "actual")
            val wrong = HmacEnvelope.sign(f.key, "tampered-object", ts, "health", JSONObject().put("fixture", "other").toString())
            f.socket.get().send(JSONObject().put("id", "tampered-object").put("ts", ts).put("op", "health")
                .put("args", args).put("sig", wrong).toString())
            assertEquals(401, f.response("tampered-object").getInt("status"))
        }
    }

    @Test fun globalHealthDoesNotWaitForAnExecutingPageOperation() {
        val started = CountDownLatch(1)
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val delegate = CoreLogicTest.FakeEngine()
        val slow = object : EngineBridge by delegate {
            override suspend fun evaluate(expression: String): Any? {
                started.countDown()
                release.await()
                return "ok"
            }
        }
        Fixture(slow).use { f ->
            try {
                f.send("timing-slow", "evaluate", JSONObject().put("js", "1"))
                assertTrue(started.await(5, TimeUnit.SECONDS))
                f.send("timing-health", "health")
                val health = f.response("timing-health")
                assertEquals(200, health.getInt("status"))
                assertFalse("Health should finish while page execution is blocked", release.isCompleted)
                val timing = health.getJSONObject("timing")
                assertEquals(timing.getDouble("received_to_accepted_ms") + timing.getDouble("accepted_to_operation_start_ms"),
                    timing.getDouble("received_to_operation_start_ms"), 0.00001)
                assertFalse(timing.getBoolean("receive_callback_on_main_thread"))
                assertFalse(timing.getBoolean("acceptance_worker_on_main_thread"))
                assertEquals(0.0, timing.getDouble("snapshot_barrier_wait_ms"), 0.00001)
                assertEquals("monotonic_on_device", timing.getString("clock"))
            } finally { release.complete(Unit) }
            assertEquals(200, f.response("timing-slow").getInt("status"))
            val timing = f.layer.metrics.snapshot()["relay_timing"] as Map<*, *>
            val dispatch = timing["dispatch"] as Map<*, *>
            assertTrue(dispatch.containsKey("GET /health"))
            assertTrue(dispatch.containsKey("POST /v1/profiles/default/evaluate"))
        }
    }

    @Test fun acceptanceRunsOnDedicatedBackgroundWorkerWithSplitTiming() {
        val workerNames = LinkedBlockingQueue<String>()
        Fixture(CoreLogicTest.FakeEngine(), inboundObserver = { workerNames.offer(it) }).use { f ->
            f.send("thread-check", "health")
            val timing = f.response("thread-check").getJSONObject("timing")
            val workerName = workerNames.poll(10, TimeUnit.SECONDS)
            assertTrue("Acceptance must use the dedicated worker", workerName != null &&
                (workerName == "GF-Relay-Receive" || workerName.startsWith("GF-Relay-Receive @coroutine#")))
            assertFalse(timing.getBoolean("receive_callback_on_main_thread"))
            assertFalse(timing.getBoolean("acceptance_worker_on_main_thread"))
            assertEquals(timing.getDouble("received_to_accepted_ms") + timing.getDouble("accepted_to_operation_start_ms"),
                timing.getDouble("received_to_operation_start_ms"), 0.00001)
        }
    }

    @Test fun boundedInboundOverflowClosesSocketWithoutAssumingResultsAreSafeToRetry() {
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        Fixture(CoreLogicTest.FakeEngine(), inboundObserver = {
            blocked.countDown()
            release.await(8, TimeUnit.SECONDS)
        }).use { f ->
            try {
                f.send("hold-worker", "health")
                assertTrue(blocked.await(5, TimeUnit.SECONDS))
                repeat(160) { f.send("overflow-$it", "health") }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
                while (f.client.isConnected && System.nanoTime() < deadline) Thread.sleep(10)
                assertFalse("Inbox overflow must close the connection, not silently drop a frame", f.client.isConnected)
            } finally {
                release.countDown()
            }
        }
    }

    @Test fun screenshotDuplicatesShareCaptureAndSameTabReadResumesBeforeEncoding() {
        val captureBegan = CountDownLatch(1)
        val pixels = CompletableDeferred<Unit>()
        val encode = CompletableDeferred<Unit>()
        val readStarted = CountDownLatch(1)
        val captures = AtomicInteger()
        val delegate = CoreLogicTest.FakeEngine()
        val engine = object : EngineBridge by delegate {
            override suspend fun screenshotJpegWithBarrier(quality: Int, maxWidth: Int, fullPage: Boolean,
                pixelsSecured: () -> Unit, encodingNanos: (Long) -> Unit, captureStarted: () -> Unit,
                captureMutationStarted: () -> Unit, captureMutationRestored: () -> Unit): ByteArray {
                captures.incrementAndGet(); captureStarted(); captureBegan.countDown(); pixels.await()
                pixelsSecured(); encode.await(); encodingNanos(3_000_000L)
                return byteArrayOf(1, 2, 3)
            }
            override suspend fun evaluate(expression: String): Any? { readStarted.countDown(); return 2 }
        }
        Fixture(engine).use { f ->
            try {
                f.send("shot-1", "screenshot")
                assertTrue(captureBegan.await(5, TimeUnit.SECONDS))
                f.send("shot-2", "screenshot")
                f.send("shot-3", "screenshot")
                f.send("after-shot", "evaluate", JSONObject().put("js", "1+1"))
                f.send("free-health", "health")
                assertEquals(200, f.response("free-health").getInt("status"))
                assertEquals("Read crossed an unfinished snapshot", 1L, readStarted.count)
                pixels.complete(Unit)
                assertTrue(readStarted.await(5, TimeUnit.SECONDS))
                assertEquals(200, f.response("after-shot").getInt("status"))
                assertFalse("Encoding must still be blocked in this test", encode.isCompleted)
                encode.complete(Unit)
                val replies = (1..3).associate { index ->
                    val id = "shot-$index"
                    id to f.response(id)
                }
                assertEquals(1, captures.get())
                val images = replies.values.map { it.getJSONObject("result").getString("image_b64") }
                assertEquals(1, images.distinct().size)
                assertFalse(replies.getValue("shot-1").getJSONObject("timing").getBoolean("screenshot_coalesced"))
                assertTrue(replies.getValue("shot-2").getJSONObject("timing").getBoolean("screenshot_coalesced"))
                assertTrue(replies.getValue("shot-3").getJSONObject("timing").getBoolean("screenshot_coalesced"))
            } finally { pixels.complete(Unit); encode.complete(Unit) }
        }
    }

    @Test fun transientPixelCopyRetryKeepsSameTabBarrier() {
        val retryWaiting = CountDownLatch(1)
        val releaseRetry = CompletableDeferred<Unit>()
        val readStarted = CountDownLatch(1)
        val attempts = AtomicInteger()
        val delegate = CoreLogicTest.FakeEngine()
        val engine = object : EngineBridge by delegate {
            override suspend fun screenshotJpegWithBarrier(quality: Int, maxWidth: Int, fullPage: Boolean,
                pixelsSecured: () -> Unit, encodingNanos: (Long) -> Unit, captureStarted: () -> Unit,
                captureMutationStarted: () -> Unit, captureMutationRestored: () -> Unit): ByteArray {
                captureStarted()
                return captureStableFrame(wait = { retryWaiting.countDown(); releaseRetry.await() }) {
                    if (attempts.incrementAndGet() == 1) throw CaptureFrameMoved()
                    pixelsSecured()
                    byteArrayOf(1, 2, 3)
                }
            }
            override suspend fun evaluate(expression: String): Any? { readStarted.countDown(); return 2 }
        }
        Fixture(engine).use { f ->
            try {
                f.send("retry-shot", "screenshot")
                assertTrue(retryWaiting.await(5, TimeUnit.SECONDS))
                f.send("retry-read", "evaluate", JSONObject().put("js", "1+1"))
                assertFalse("Read crossed the snapshot while its retry waited", readStarted.await(150, TimeUnit.MILLISECONDS))
                releaseRetry.complete(Unit)
                assertEquals(200, f.response("retry-shot").getInt("status"))
                assertTrue(readStarted.await(5, TimeUnit.SECONDS))
                assertEquals(200, f.response("retry-read").getInt("status"))
                assertEquals(2, attempts.get())
            } finally { releaseRetry.complete(Unit) }
        }
    }

    @Test fun nativePreviewSharesSnapshotBarrierAndCancellation() = runBlocking {
        val captureBegan = CountDownLatch(1)
        val pixels = CompletableDeferred<Unit>()
        val encode = CompletableDeferred<Unit>()
        val cancelledPreviewBegan = CountDownLatch(1)
        val previewBegan = CountDownLatch(1)
        val attempted = CountDownLatch(1)
        val delegate = CoreLogicTest.FakeEngine()
        val engine = object : EngineBridge by delegate {
            override suspend fun screenshotJpegWithBarrier(quality: Int, maxWidth: Int, fullPage: Boolean,
                pixelsSecured: () -> Unit, encodingNanos: (Long) -> Unit, captureStarted: () -> Unit,
                captureMutationStarted: () -> Unit, captureMutationRestored: () -> Unit): ByteArray {
                captureStarted(); captureBegan.countDown(); pixels.await(); pixelsSecured(); encode.await()
                return byteArrayOf(1)
            }
        }
        Fixture(engine).use { f ->
            try {
                f.send("preview-shot", "screenshot")
                assertTrue(captureBegan.await(5, TimeUnit.SECONDS))
                val cancelled = async(Dispatchers.Default) {
                    attempted.countDown()
                    f.layer.coordinator.scheduleFrame("main") { secured, started ->
                        cancelledPreviewBegan.countDown(); started(); secured(); byteArrayOf(2)
                    }
                }
                assertTrue(attempted.await(5, TimeUnit.SECONDS))
                cancelled.cancelAndJoin()
                val preview = async(Dispatchers.Default) {
                    f.layer.coordinator.scheduleFrame("main") { secured, started ->
                        started(); previewBegan.countDown(); secured(); byteArrayOf(3)
                    }
                }
                assertFalse("Native preview crossed an unfinished snapshot", previewBegan.await(150, TimeUnit.MILLISECONDS))
                pixels.complete(Unit)
                assertTrue(previewBegan.await(5, TimeUnit.SECONDS))
                assertArrayEquals(byteArrayOf(3), withTimeout(5_000) { preview.await() })
                assertEquals("Cancelled preview must not start", 1L, cancelledPreviewBegan.count)
                assertFalse("Preview must not wait for prior JPEG encoding", encode.isCompleted)
                encode.complete(Unit)
                assertEquals(200, f.response("preview-shot").getInt("status"))
            } finally { pixels.complete(Unit); encode.complete(Unit) }
        }
        Unit
    }

    @Test fun independentExplicitTabReadCanRunDuringCaptureOnAnotherTab() {
        val captureBegan = CountDownLatch(1)
        val pixels = CompletableDeferred<Unit>()
        val delegate = CoreLogicTest.FakeEngine()
        val engine = object : EngineBridge by delegate {
            override fun activeTabIdSnapshot(): String = "a"
            override suspend fun <T> withTargetTab(tabId: String?, block: suspend () -> T): T =
                if (tabId == null) block() else withContext(TestTarget(tabId)) { block() }
            override suspend fun screenshotJpegWithBarrier(quality: Int, maxWidth: Int, fullPage: Boolean,
                pixelsSecured: () -> Unit, encodingNanos: (Long) -> Unit, captureStarted: () -> Unit,
                captureMutationStarted: () -> Unit, captureMutationRestored: () -> Unit): ByteArray {
                assertEquals("a", currentCoroutineContext()[TestTarget]?.id)
                captureStarted(); captureBegan.countDown(); pixels.await(); pixelsSecured(); return byteArrayOf(4)
            }
            override suspend fun evaluate(expression: String): Any? = currentCoroutineContext()[TestTarget]?.id
        }
        Fixture(engine).use { f ->
            try {
                f.send("tab-a-shot", "screenshot", JSONObject().put("tab_id", "a"))
                assertTrue(captureBegan.await(5, TimeUnit.SECONDS))
                f.send("tab-b-read", "evaluate", JSONObject().put("tab_id", "b").put("js", "1"))
                val response = f.response("tab-b-read")
                assertEquals(200, response.getInt("status"))
                assertEquals("b", response.getJSONObject("result").getString("result"))
                assertEquals(0.0, response.getJSONObject("timing").getDouble("snapshot_barrier_wait_ms"), 0.0)
                assertFalse(pixels.isCompleted)
            } finally { pixels.complete(Unit) }
            assertEquals(200, f.response("tab-a-shot").getInt("status"))
        }
    }

    @Test fun backgroundInterventionReadDoesNotClearVisibleTabSafetyState() {
        val delegate = CoreLogicTest.FakeEngine()
        val engine = object : EngineBridge by delegate {
            override fun activeTabIdSnapshot(): String = "a"
            override suspend fun <T> withTargetTab(tabId: String?, block: suspend () -> T): T =
                if (tabId == null) block() else withContext(TestTarget(tabId)) { block() }
            private suspend fun target() = currentCoroutineContext()[TestTarget]?.id ?: "a"
            override suspend fun currentUrl(): String = "https://${target()}.example.test/"
            override suspend fun currentTitle(): String = "title-${target()}"
            override suspend fun pageText(): String = if (target() == "a") "captcha" else "welcome"
            override suspend fun interventionVerdict(): com.gfbrowser.core.Verdict =
                com.gfbrowser.core.Intervention.detect(currentUrl(), currentTitle(), pageText())
        }
        Fixture(engine).use { f ->
            f.layer.state.interventionMarkers = listOf("captcha")
            f.layer.state.intervention = true
            f.send("other-tab-intervention", "GET /v1/profiles/default/intervention", JSONObject().put("tab_id", "b"))
            val response = f.response("other-tab-intervention")
            assertEquals(200, response.getInt("status"))
            assertFalse(response.getJSONObject("result").getBoolean("required"))
            assertTrue(f.layer.state.intervention)
            assertEquals(listOf("captcha"), f.layer.state.interventionMarkers)
            f.send("other-tab-snapshot", "GET /v1/profiles/default/snapshot", JSONObject().put("tab_id", "b"))
            val snapshot = f.response("other-tab-snapshot").getJSONObject("result")
            assertEquals("https://b.example.test/", snapshot.getString("url"))
            assertEquals("title-b", snapshot.getString("title"))
            assertFalse(snapshot.getJSONObject("intervention").getBoolean("required"))
            f.send("visible-tab-click", "click", JSONObject().put("tab_id", "a").put("selector", "#x"))
            assertEquals("manual_intervention", f.response("visible-tab-click").getString("reason"))
            assertTrue(delegate.clicks.isEmpty())
        }
    }

    @Test fun screencastFramesAreAtomicAndAllowWritesBetweenFrames() {
        val firstFrameStarted = CountDownLatch(1)
        val pixels = CompletableDeferred<Unit>()
        val encode = CompletableDeferred<Unit>()
        val writeStarted = CountDownLatch(1)
        val frameCount = AtomicInteger()
        val pageValue = AtomicInteger()
        val secondObserved = AtomicInteger(-1)
        val delegate = CoreLogicTest.FakeEngine()
        val engine = object : EngineBridge by delegate {
            override suspend fun screencastFrameWithBarrier(quality: Int, maxWidth: Int, pixelsSecured: () -> Unit, captureStarted: () -> Unit): ByteArray? {
                return when (frameCount.incrementAndGet()) {
                    1 -> { captureStarted(); firstFrameStarted.countDown(); pixels.await(); pixelsSecured(); encode.await(); byteArrayOf(1) }
                    2 -> { captureStarted(); secondObserved.set(pageValue.get()); pixelsSecured(); byteArrayOf(2) }
                    else -> null
                }
            }
            override suspend fun evaluate(expression: String): Any? {
                pageValue.set(7); writeStarted.countDown(); return 7
            }
        }
        Fixture(engine).use { f ->
            try {
                f.send("stream", "screencast", JSONObject().put("durationMs", 30000).put("fps", 2))
                assertTrue(firstFrameStarted.await(5, TimeUnit.SECONDS))
                f.send("frame-write", "evaluate", JSONObject().put("js", "window.x=7"))
                f.send("frame-health", "health")
                assertEquals(200, f.response("frame-health").getInt("status"))
                assertEquals(1L, writeStarted.count)
                pixels.complete(Unit)
                assertTrue(writeStarted.await(5, TimeUnit.SECONDS))
                assertEquals(200, f.response("frame-write").getInt("status"))
                encode.complete(Unit)
                val result = f.response("stream")
                assertEquals(200, result.getInt("status"))
                assertEquals(2, result.getJSONObject("result").getInt("frame_count"))
                assertEquals(7, secondObserved.get())
            } finally { pixels.complete(Unit); encode.complete(Unit) }
        }
    }

    @Test fun liveScreencastDeliversEachFrameBeforeTheFinalResponse() {
        val secondFrameStarted = CountDownLatch(1)
        val releaseSecond = CompletableDeferred<Unit>()
        val frameCount = AtomicInteger()
        val delegate = CoreLogicTest.FakeEngine()
        val engine = object : EngineBridge by delegate {
            override suspend fun screencastFrameWithBarrier(quality: Int, maxWidth: Int, pixelsSecured: () -> Unit, captureStarted: () -> Unit): ByteArray? {
                assertEquals(65, quality)
                assertEquals(720, maxWidth)
                captureStarted()
                if (frameCount.incrementAndGet() == 2) { secondFrameStarted.countDown(); releaseSecond.await() }
                pixelsSecured()
                return byteArrayOf(1, 2, 3)
            }
        }
        Fixture(engine).use { f ->
            try {
                f.send("live", "screencast", JSONObject().put("stream", true).put("durationMs", 1000).put("fps", 5))
                val first = f.messages.poll(5, TimeUnit.SECONDS) ?: error("No live frame")
                assertEquals("screencast_frame", first.getString("type"))
                assertEquals("live", first.getString("id"))
                assertEquals(1, first.getInt("sequence"))
                assertEquals("AQID", first.getString("data_b64"))
                assertTrue(secondFrameStarted.await(5, TimeUnit.SECONDS))
                // The second capture is held open: the first frame has already arrived,
                // the final response cannot yet exist, and global work remains usable.
                f.send("live-health", "health")
                assertEquals(200, f.response("live-health").getInt("status"))
                assertFalse(releaseSecond.isCompleted)
                releaseSecond.complete(Unit)
                var frames = 1
                var finalResponse: JSONObject? = null
                val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
                while (finalResponse == null && System.nanoTime() < end) {
                    val msg = f.messages.poll(2, TimeUnit.SECONDS) ?: continue
                    if (msg.optString("id") != "live") continue
                    if (msg.optString("type") == "screencast_frame") frames++
                    if (msg.optString("type") == "response") finalResponse = msg
                }
                val response = finalResponse ?: error("Live final response missing")
                assertEquals(200, response.getInt("status"))
                assertTrue(frames >= 2)
                assertEquals(frames, response.getJSONObject("result").getInt("frame_count"))
                assertFalse(response.getJSONObject("result").has("frames"))
            } finally { releaseSecond.complete(Unit) }
        }
    }

    @Test fun liveFrameByteMetricsMatchWireWithUnicodeRequestId() {
        Fixture(CoreLogicTest.FakeEngine()).use { f ->
            val id = "live-नमस्ते-😀"
            f.send(id, "screencast", JSONObject().put("stream", true).put("durationMs", 500).put("fps", 5))
            var frames = 0
            var result: JSONObject? = null
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            while (result == null && System.nanoTime() < deadline) {
                val item = f.messages.poll(1, TimeUnit.SECONDS) ?: continue
                if (item.optString("id") != id) continue
                when (item.optString("type")) {
                    "screencast_frame" -> frames++
                    "response" -> result = item
                }
            }
            val finalResponse = result ?: error("Live response missing")
            assertEquals(200, finalResponse.getInt("status"))
            assertTrue(frames > 0)
            assertEquals(frames, finalResponse.getJSONObject("result").getInt("frame_count"))
            val expected = f.outboundBytes.get()
            val metricDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (f.layer.metrics.totalEgressBytes < expected && System.nanoTime() < metricDeadline) Thread.yield()
            assertEquals(expected, f.layer.metrics.totalEgressBytes)
        }
    }

    @Test fun hungCaptureReturnsOperationTimeoutAndUnblocksSameTab() {
        val captureBegan = CountDownLatch(1)
        val delegate = CoreLogicTest.FakeEngine()
        val engine = object : EngineBridge by delegate {
            override suspend fun screenshotJpegWithBarrier(quality: Int, maxWidth: Int, fullPage: Boolean,
                pixelsSecured: () -> Unit, encodingNanos: (Long) -> Unit, captureStarted: () -> Unit,
                captureMutationStarted: () -> Unit, captureMutationRestored: () -> Unit): ByteArray {
                captureStarted(); captureBegan.countDown(); return CompletableDeferred<ByteArray>().await()
            }
            override suspend fun evaluate(expression: String): Any? = 2
        }
        Fixture(engine).use { f ->
            f.send("hung-shot", "screenshot")
            assertTrue(captureBegan.await(5, TimeUnit.SECONDS))
            f.send("after-hang", "evaluate", JSONObject().put("js", "1+1"))
            val replies = mutableMapOf<String, JSONObject>()
            repeat(2) {
                val item = f.messages.poll(8, TimeUnit.SECONDS) ?: error("Timeout response missing")
                replies[item.getString("id")] = item
            }
            assertEquals(504, replies.getValue("hung-shot").getInt("status"))
            assertEquals("screenshot_timeout", replies.getValue("hung-shot").getString("reason"))
            assertEquals(200, replies.getValue("after-hang").getInt("status"))
        }
    }

    @Test fun unauthenticatedScreenshotCannotJoinAnAuthorizedCapture() {
        val began = CountDownLatch(1)
        val pixels = CompletableDeferred<Unit>()
        val captures = AtomicInteger()
        val delegate = CoreLogicTest.FakeEngine()
        val engine = object : EngineBridge by delegate {
            override suspend fun screenshotJpegWithBarrier(quality: Int, maxWidth: Int, fullPage: Boolean,
                pixelsSecured: () -> Unit, encodingNanos: (Long) -> Unit, captureStarted: () -> Unit,
                captureMutationStarted: () -> Unit, captureMutationRestored: () -> Unit): ByteArray {
                captures.incrementAndGet(); captureStarted(); began.countDown(); pixels.await(); pixelsSecured()
                return byteArrayOf(1)
            }
        }
        Fixture(engine).use { f ->
            val api = HttpApi(f.layer) { "synthetic-test-master" }
            try {
                val port = api.start("127.0.0.1", 0)
                f.send("authorized-shot", "screenshot")
                assertTrue(began.await(8, TimeUnit.SECONDS))
                val connection = URL("http://127.0.0.1:$port/v1/profiles/default/screenshot").openConnection() as HttpURLConnection
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.outputStream.use { it.write("{}".toByteArray()) }
                try { assertEquals(401, connection.responseCode) } finally { connection.disconnect() }
                f.send("invalid-shot", "screenshot", bad = true)
                assertEquals(401, f.response("invalid-shot").getInt("status"))
                assertEquals(1, captures.get())
                pixels.complete(Unit)
                assertEquals(200, f.response("authorized-shot").getInt("status"))
                assertEquals(1, captures.get())
            } finally { pixels.complete(Unit); api.stop() }
        }
    }

    @Test fun pauseCancelsQueuedCommandsEvenIfResumedImmediately() {
        val firstStarted = CountDownLatch(1)
        val calls = AtomicInteger()
        val delegate = CoreLogicTest.FakeEngine()
        val engine = object : EngineBridge by delegate {
            override suspend fun evaluate(expression: String): Any? {
                if (calls.incrementAndGet() == 1) {
                    firstStarted.countDown()
                    CompletableDeferred<Unit>().await()
                }
                return 2
            }
        }
        Fixture(engine).use { f ->
            f.send("pause-first", "evaluate", JSONObject().put("js", "1"))
            assertTrue(firstStarted.await(8, TimeUnit.SECONDS))
            f.send("pause-queued", "evaluate", JSONObject().put("js", "2"))
            f.send("pause-control", "health")
            assertEquals(200, f.response("pause-control").getInt("status"))
            f.layer.setPaused(true)
            f.layer.setPaused(false)
            assertEquals("result_unknown", f.response("pause-first").getString("reason"))
            assertEquals("queue_cancelled_not_started", f.response("pause-queued").getString("reason"))
            assertEquals(1, calls.get())
            f.send("after-resume", "evaluate", JSONObject().put("js", "3"))
            assertEquals(200, f.response("after-resume").getInt("status"))
            assertEquals(2, calls.get())
        }
    }

    @Test fun indexedMediaDownloadWaitsForTheTargetTabSnapshot() {
        val captureBegan = CountDownLatch(1)
        val mediaRead = CountDownLatch(1)
        val pixels = CompletableDeferred<Unit>()
        val encode = CompletableDeferred<Unit>()
        val delegate = CoreLogicTest.FakeEngine()
        val engine = object : EngineBridge by delegate {
            override suspend fun screenshotJpegWithBarrier(quality: Int, maxWidth: Int, fullPage: Boolean,
                pixelsSecured: () -> Unit, encodingNanos: (Long) -> Unit, captureStarted: () -> Unit,
                captureMutationStarted: () -> Unit, captureMutationRestored: () -> Unit): ByteArray {
                captureStarted(); captureBegan.countDown(); pixels.await(); pixelsSecured(); encode.await(); return byteArrayOf(1)
            }
            override suspend fun mediaList(): List<Map<String, Any?>> {
                mediaRead.countDown(); return listOf(mapOf("url" to "https://fixture.invalid/media"))
            }
            override suspend fun downloadMedia(url: String, maxBytes: Long, filename: String?): Map<String, Any?> =
                mapOf("file_ref" to "fixture", "bytes" to 1)
        }
        Fixture(engine).use { f ->
            try {
                f.send("media-shot", "screenshot")
                assertTrue(captureBegan.await(8, TimeUnit.SECONDS))
                f.send("media-index", "media_download", JSONObject().put("index", 0))
                f.send("media-health", "health")
                assertEquals(200, f.response("media-health").getInt("status"))
                assertEquals(1L, mediaRead.count)
                pixels.complete(Unit)
                assertTrue(mediaRead.await(8, TimeUnit.SECONDS))
                assertEquals(200, f.response("media-index").getInt("status"))
                assertFalse(encode.isCompleted)
                encode.complete(Unit)
                assertEquals(200, f.response("media-shot").getInt("status"))
            } finally { pixels.complete(Unit); encode.complete(Unit) }
        }
    }

    @Test fun httpCaptureAndRelayCommandsShareTheSameTabBarrier() {
        val captureBegan = CountDownLatch(1)
        val pixels = CompletableDeferred<Unit>()
        val encoding = CompletableDeferred<Unit>()
        val readStarted = CountDownLatch(1)
        val delegate = CoreLogicTest.FakeEngine()
        val engine = object : EngineBridge by delegate {
            override suspend fun screenshotJpegWithBarrier(quality: Int, maxWidth: Int, fullPage: Boolean,
                pixelsSecured: () -> Unit, encodingNanos: (Long) -> Unit, captureStarted: () -> Unit,
                captureMutationStarted: () -> Unit, captureMutationRestored: () -> Unit): ByteArray {
                captureStarted(); captureBegan.countDown(); pixels.await(); pixelsSecured(); encoding.await(); return byteArrayOf(1)
            }
            override suspend fun evaluate(expression: String): Any? { readStarted.countDown(); return 2 }
        }
        Fixture(engine).use { f ->
            val api = HttpApi(f.layer) { "synthetic-test-master" }
            val executor = Executors.newSingleThreadExecutor()
            try {
                val port = api.start("127.0.0.1", 0)
                val response = executor.submit<Int> {
                    val connection = URL("http://127.0.0.1:$port/v1/profiles/default/screenshot").openConnection() as HttpURLConnection
                    connection.requestMethod = "POST"
                    connection.setRequestProperty("Authorization", "Bearer synthetic-test-master")
                    connection.doOutput = true
                    connection.outputStream.use { it.write("{}".toByteArray()) }
                    try { connection.responseCode } finally { connection.disconnect() }
                }
                assertTrue(captureBegan.await(5, TimeUnit.SECONDS))
                f.send("relay-read", "evaluate", JSONObject().put("js", "1+1"))
                f.send("relay-health", "health")
                assertEquals(200, f.response("relay-health").getInt("status"))
                assertEquals(1L, readStarted.count)
                pixels.complete(Unit)
                assertTrue(readStarted.await(5, TimeUnit.SECONDS))
                assertEquals(200, f.response("relay-read").getInt("status"))
                assertFalse(response.isDone)
                encoding.complete(Unit)
                assertEquals(200, response.get(5, TimeUnit.SECONDS))
            } finally { pixels.complete(Unit); encoding.complete(Unit); api.stop(); executor.shutdownNow() }
        }
    }

    @Test fun relayShutdownBeforeStopCoroutineStartsReleasesSharedHttpAdmission() {
        val registered = CountDownLatch(1)
        val launch = CountDownLatch(1)
        Fixture(CoreLogicTest.FakeEngine(), beforeStopLaunch = {
            registered.countDown()
            launch.await(5, TimeUnit.SECONDS)
        }).use { f ->
            val api = HttpApi(f.layer) { "synthetic-test-master" }
            try {
                val port = api.start("127.0.0.1", 0)
                f.send("shutdown-stop-race", "stop")
                assertTrue("Stop was not registered", registered.await(5, TimeUnit.SECONDS))
                f.client.stop() // cancel its scope before the stop coroutine is launched
                launch.countDown()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                var status = 0
                while (status != 200 && System.nanoTime() < deadline) {
                    val connection = URL("http://127.0.0.1:$port/health").openConnection() as HttpURLConnection
                    try { status = connection.responseCode } finally { connection.disconnect() }
                    if (status != 200) Thread.sleep(10)
                }
                assertEquals("Relay shutdown left shared admission stopping", 200, status)
            } finally { launch.countDown(); api.stop() }
        }
    }

    @Test fun stopWhileHandshakeIsPendingDoesNotReconnect() {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverCert = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val clientCert = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val server = MockWebServer()
        server.useHttps(serverCert.sslSocketFactory(), false)
        server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE))
        server.start()
        val layer = CommandLayer(GfConfig(), CoreLogicTest.FakeEngine(), AgentState(gfMode = true))
        val http = OkHttpClient.Builder().sslSocketFactory(clientCert.sslSocketFactory(), clientCert.trustManager).build()
        val client = RelayClient(layer, server.url("/device").toString().replaceFirst("https://", "wss://"), "test-key", http)
        try {
            client.start()
            assertNotNull("Handshake did not reach isolated server", server.takeRequest(10, TimeUnit.SECONDS))
            layer.state.gfMode = false
            client.stop()
            assertFalse(client.isConnected)
            assertNull("Relay redialed after stop", server.takeRequest(3, TimeUnit.SECONDS))
            assertFalse(client.isConnected)
        } finally {
            client.stop()
            server.shutdown()
        }
    }

    @Test fun stopCancelsQueuedWorkWithoutPretendingInFlightIsSafeToRetry() {
        val started = CountDownLatch(1)
        val delegate = CoreLogicTest.FakeEngine()
        val slow = object : EngineBridge by delegate {
            override suspend fun evaluate(expression: String): Any? {
                started.countDown()
                delay(10_000)
                return "late"
            }
        }
        Fixture(slow).use { f ->
            f.layer.rate.limit = 1 // The running evaluate exhausts the budget; stop must still work.
            f.send("slow", "evaluate", JSONObject().put("js", "1"))
            assertTrue(started.await(5, TimeUnit.SECONDS))
            f.send("queued", "evaluate", JSONObject().put("js", "2"))
            f.send("stop", "stop")
            // Responses may arrive in a different order when stop preempts the queue.
            val replies = mutableMapOf<String, JSONObject>()
            repeat(3) {
                val item = f.messages.poll(20, TimeUnit.SECONDS) ?: error("Cancellation response missing")
                replies[item.getString("id")] = item
            }
            assertEquals("result_unknown", replies.getValue("slow").getString("reason"))
            assertEquals("queue_cancelled_not_started", replies.getValue("queued").getString("reason"))
            assertEquals(200, replies.getValue("stop").getInt("status"))
        }
    }
}
