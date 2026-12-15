package com.gfbrowser

import com.gfbrowser.core.AgentState
import com.gfbrowser.core.CommandLayer
import com.gfbrowser.core.EngineBridge
import com.gfbrowser.core.GfConfig
import com.gfbrowser.core.HmacEnvelope
import com.gfbrowser.net.RelayClient
import kotlinx.coroutines.delay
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
    private class Fixture(engine: EngineBridge, initialUrl: String = "about:blank", initialTitle: String = "",
                          inboundObserver: ((String) -> Unit)? = null) : AutoCloseable {
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val server = MockWebServer()
        val messages = LinkedBlockingQueue<JSONObject>()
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
            client = RelayClient(layer, address, key, http, inboundObserver)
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
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while (System.nanoTime() < deadline) {
                val item = messages.poll(1, TimeUnit.SECONDS) ?: continue
                if (item.optString("id") == id && item.optString("type") == "response") return item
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
            sequence.indices.forEach { i ->
                val reply = f.messages.poll(20, TimeUnit.SECONDS) ?: error("Batch response missing")
                assertEquals("item-$i", reply.getString("id"))
                assertEquals(200, reply.getInt("status"))
            }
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

    @Test fun websocketTimingIncludesTimeQueuedBehindAnExecutingOperation() {
        val started = CountDownLatch(1)
        val delegate = CoreLogicTest.FakeEngine()
        val slow = object : EngineBridge by delegate {
            override suspend fun evaluate(expression: String): Any? {
                started.countDown()
                delay(250)
                return "ok"
            }
        }
        Fixture(slow).use { f ->
            f.send("timing-slow", "evaluate", JSONObject().put("js", "1"))
            assertTrue(started.await(5, TimeUnit.SECONDS))
            f.send("timing-health", "health")
            val first = f.response("timing-slow")
            val second = f.response("timing-health")
            val firstTiming = first.getJSONObject("timing")
            val secondTiming = second.getJSONObject("timing")
            assertTrue(firstTiming.getDouble("operation_execution_ms") >= 200.0)
            assertTrue("Receive-to-start must include queue wait", secondTiming.getDouble("received_to_operation_start_ms") >= 150.0)
            assertTrue("Queue wait must be visible in segment b", secondTiming.getDouble("accepted_to_dequeued_ms") >= 150.0)
            assertEquals(secondTiming.getDouble("received_to_accepted_ms") + secondTiming.getDouble("accepted_to_operation_start_ms"),
                secondTiming.getDouble("received_to_operation_start_ms"), 0.00001)
            assertFalse(secondTiming.getBoolean("receive_callback_on_main_thread"))
            assertFalse(secondTiming.getBoolean("acceptance_worker_on_main_thread"))
            assertTrue(secondTiming.getDouble("operation_execution_ms") < firstTiming.getDouble("operation_execution_ms"))
            assertEquals("monotonic_on_device", secondTiming.getString("clock"))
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
            f.send("slow", "evaluate", JSONObject().put("js", "1"))
            assertTrue(started.await(5, TimeUnit.SECONDS))
            f.send("queued", "health")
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
