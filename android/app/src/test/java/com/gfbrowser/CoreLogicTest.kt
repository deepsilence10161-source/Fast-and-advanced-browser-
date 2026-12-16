package com.gfbrowser

import com.gfbrowser.core.AbbBackup
import com.gfbrowser.core.AccessStore
import com.gfbrowser.core.ApiError
import com.gfbrowser.core.AuthPrincipal
import com.gfbrowser.core.Bezier
import com.gfbrowser.core.EngineBridge
import com.gfbrowser.core.GfConfig
import com.gfbrowser.core.HmacEnvelope
import com.gfbrowser.core.Humanizer
import com.gfbrowser.core.Intervention
import com.gfbrowser.core.MetricsTracker
import com.gfbrowser.core.Point
import com.gfbrowser.core.RateLimiter
import com.gfbrowser.core.UrlPolicy
import com.gfbrowser.core.CommandLayer
import com.gfbrowser.core.AgentState
import com.gfbrowser.core.AgentSitePolicy
import com.gfbrowser.core.ActivitySink
import com.gfbrowser.core.Json
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.random.Random

class CoreLogicTest {

    @Test
    fun jsonRecursivelySerializesObjectsInsideArrays() {
        val encoded = Json.objOf(mapOf("tabs" to listOf(
            mapOf("id" to "main", "active" to true, "history" to listOf(mapOf("url" to "about:blank"))),
            mapOf("id" to "tab-1", "active" to false, "history" to emptyList<Any>()),
        ), "nullable" to listOf(null, listOf(mapOf("count" to 3)), JSONObject.NULL))).toString()
        val root = JSONObject(encoded)
        val tabs = root.getJSONArray("tabs")
        assertEquals(2, tabs.length())
        assertEquals("main", tabs.getJSONObject(0).getString("id"))
        assertTrue(tabs.getJSONObject(0).getBoolean("active"))
        assertEquals("about:blank", tabs.getJSONObject(0).getJSONArray("history").getJSONObject(0).getString("url"))
        assertEquals("tab-1", tabs.getJSONObject(1).getString("id"))
        assertTrue(root.getJSONArray("nullable").isNull(0))
        assertEquals(3, root.getJSONArray("nullable").getJSONArray(1).getJSONObject(0).getInt("count"))
        assertTrue(root.getJSONArray("nullable").isNull(2))
    }

    @Test
    fun rateLimiterSlidingWindow() {
        val limiter = RateLimiter(limit = 2, windowSeconds = 10.0)
        assertTrue(limiter.check(0).allowed)
        assertTrue(limiter.check(1_000).allowed)
        val third = limiter.check(2_000)
        assertFalse(third.allowed)
        assertEquals(0, third.remaining)
        assertTrue(third.retryAfterSeconds >= 1)
        assertTrue(limiter.check(11_000).allowed)
    }

    @Test
    fun hmachEnvelopeRoundTrip() {
        val sig = HmacEnvelope.sign("secret-key", "id1", 1_700_000_000_000, "goto", "{\"url\":\"https://example.com\"}")
        assertTrue(HmacEnvelope.verify("secret-key", "id1", 1_700_000_000_000, "goto", "{\"url\":\"https://example.com\"}", sig))
        assertFalse(HmacEnvelope.verify("other-key", "id1", 1_700_000_000_000, "goto", "{\"url\":\"https://example.com\"}", sig))
        assertFalse(HmacEnvelope.verify("secret-key", "id1", 1_700_000_000_000, "goto", "{\"url\":\"https://evil.com\"}", sig))
    }

    @Test
    fun scopedTokensStoreOnlyFingerprint() {
        val store = AccessStore()
        val issued = store.issue("phone", "read", 24.0)
        assertTrue(issued.token.startsWith("abp_"))
        assertFalse(store.serialize().contains(issued.token))
        val resolved = store.resolve(issued.token)
        assertNotNull(resolved)
        assertEquals("read", resolved!!.scope)
        assertFalse(store.resolve(issued.token + "x") != null)
        assertTrue(store.revoke(issued.token))
        assertNull(store.resolve(issued.token))
    }

    @Test
    fun urlPolicyBlocksBadSchemesAndCredentials() {
        assertTrue(UrlPolicy.isWebUrl("https://example.com/x"))
        assertTrue(UrlPolicy.isWebUrl("about:blank"))
        assertFalse(UrlPolicy.isWebUrl("javascript:alert(1)"))
        assertFalse(UrlPolicy.isWebUrl("file:///etc/passwd"))
        assertFalse(UrlPolicy.isWebUrl("https://user:pass@example.com"))
        assertEquals("https://example.com", UrlPolicy.normalizeInput("example.com"))
        assertTrue(UrlPolicy.normalizeInput("hello world")!!.startsWith("https://www.google.com/search?q="))
    }

    @Test
    fun javascriptStringEncodingPreservesControlCharactersAndUnicode() {
        val text = "tabs\t\nquotes\" slash\\ emoji 🌟 line\u2028sep"
        val quoted = com.gfbrowser.core.SnapshotScripts.jsonString(text)
        assertEquals(text, org.json.JSONArray("[$quoted]").getString(0))
        assertFalse(quoted.contains('\u2028'))
    }

    @Test
    fun interventionDetectsCheckpointMarkers() {
        assertFalse(Intervention.detect("https://example.com", "Example", "Welcome home").required)
        val verdict = Intervention.detect("https://instagram.com/challenge", "Challenge", "Verify you are human — CAPTCHA")
        assertTrue(verdict.required)
        assertTrue(verdict.markers.contains("captcha"))
    }

    @Test
    fun bezierIsSeededAndCurved() {
        val first = Bezier.path(Point(0.0, 0.0), Point(300.0, 200.0), 12, Random(7))
        val second = Bezier.path(Point(0.0, 0.0), Point(300.0, 200.0), 12, Random(7))
        assertEquals(first, second)
        assertEquals(13, first.size)
        assertTrue(kotlin.math.abs(first.last().x - 300.0) < 1e-6)
        val human = Humanizer(GfConfig(), seed = 42)
        val plan = human.reelSwipe(800.0, 1)
        assertTrue(plan.steps in 7..13)
        assertTrue(plan.totalDy in 656.0..784.0)
    }

    @Test
    fun abbBackupRoundTripAndTamperRejection() {
        val key = ByteArray(32) { it.toByte() }
        val root = File(System.getProperty("java.io.tmpdir"), "gf-abb-test-${System.nanoTime()}")
        val source = File(root, "profile/Default")
        source.mkdirs()
        File(source, "Cookies").writeBytes("cookie-database-placeholder".toByteArray())
        File(source, "Preferences").writeText("{\"homepage\":\"https://example.com\"}")
        val backup = File(root, "profile.abb")
        val created = AbbBackup.create(listOf(File(root, "profile") to ""), backup, key)
        assertEquals(2, created.files)
        assertFalse(String(backup.readBytes(), Charsets.ISO_8859_1).contains("cookie-database-placeholder"))
        val verified = AbbBackup.verify(backup, key)
        assertEquals(2, verified.files)
        val restoredDir = File(root, "restored")
        AbbBackup.restore(backup, key, restoredDir)
        assertTrue(File(restoredDir, "Default/Cookies").exists())
        // Tamper one byte -> authentication must fail.
        val bytes = backup.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 1).toByte()
        val tampered = File(root, "tampered.abb").apply { writeBytes(bytes) }
        var failed = false
        try {
            AbbBackup.verify(tampered, key)
        } catch (error: Exception) {
            failed = true
        }
        assertTrue(failed)
    }

    @Test
    fun metricsPercentiles() {
        val tracker = MetricsTracker()
        listOf(10.0, 20.0, 30.0, 40.0).forEach { tracker.recordLatency("GET /health", it) }
        tracker.recordEgress("GET /health", 100)
        tracker.recordEgress("GET /health", 50)
        val snapshot = tracker.snapshot()
        assertEquals(150L, snapshot["total_egress_bytes"])
        assertEquals(listOf(20.0, 30.0, 40.0), tracker.recentLatencySamples("GET /health", 3))
        @Suppress("UNCHECKED_CAST")
        val latency = (snapshot["latency"] as Map<String, Any?>)["GET /health"] as Map<String, Any?>
        assertEquals(4, latency["count"])
        assertEquals(40.0, latency["max_ms"])
    }

    // ---------------- CommandLayer contract tests with a fake engine ----------------

    class FakeEngine : EngineBridge {
        var evalResult: Any? = null
        val clicks = ArrayList<String>()
        val touches = ArrayList<String>()
        var lastUrl = "about:blank"
        var body = "hello"
        var passwordFocused = false
        override suspend fun evaluate(expression: String): Any? {
            if (expression.contains("JSON.stringify")) return "{}"
            return evalResult ?: body
        }
        override suspend fun goto(url: String, waitFor: String, timeoutMs: Int): Map<String, Any?> {
            lastUrl = url
            return mapOf("url" to url, "status" to 200, "title" to "Fake")
        }
        override suspend fun back() = mapOf("url" to lastUrl, "status" to 200)
        override suspend fun forward() = mapOf("url" to lastUrl, "status" to 200)
        override suspend fun reload() = mapOf("url" to lastUrl, "status" to 200)
        override suspend fun stop() = mapOf("url" to lastUrl, "status" to 200)
        override suspend fun click(selector: String?, x: Double?, y: Double?, frame: String?) {
            clicks += (selector ?: "xy")
        }
        override suspend fun doubleClick(x: Double, y: Double) {}
        override suspend fun typeText(selector: String, text: String, perKeyDelayMs: Long, clear: Boolean) {}
        override suspend fun select(selector: String, values: List<String>): List<String> = values
        override suspend fun check(selector: String, checked: Boolean) {}
        override suspend fun hover(selector: String) {}
        override suspend fun scroll(dy: Double, dx: Double, smooth: Boolean) = mapOf("x" to 0.0, "y" to dy)
        override suspend fun pressKey(key: String): String = "fake"
        override suspend fun touchDown(x: Double, y: Double) { touches += "down" }
        override suspend fun touchMove(x: Double, y: Double) { touches += "move" }
        override suspend fun touchUp(x: Double, y: Double) { touches += "up" }
        override suspend fun touchCancel(x: Double, y: Double) { touches += "cancel" }
        override suspend fun wheelAt(x: Double, y: Double, dy: Double) {}
        override suspend fun elementBox(selector: String): Map<String, Double>? = mapOf("x" to 10.0, "y" to 20.0, "width" to 100.0, "height" to 40.0)
        override suspend fun validateHumanClickTarget(selector: String, x: Double, y: Double) = Unit
        override suspend fun viewport(): Map<String, Double> = mapOf("width" to 390.0, "height" to 800.0, "dpr" to 2.0)
        override suspend fun currentUrl(): String = lastUrl
        override suspend fun currentTitle(): String = "Fake"
        override suspend fun pageText(): String = if (passwordFocused) "enter the code" else body
        override suspend fun screenshotJpeg(quality: Int, maxWidth: Int, fullPage: Boolean): ByteArray = ByteArray(64) { 1 }
        override suspend fun screencastFrame(quality: Int, maxWidth: Int): ByteArray? = ByteArray(32) { 2 }
        override suspend fun mediaList(): List<Map<String, Any?>> = listOf(
            mapOf("url" to "https://cdn.example/video.mp4", "content_type" to "video/mp4"),
            mapOf("url" to "https://cdn.example/audio.m4a", "content_type" to "audio/mp4"),
        )
        override suspend fun downloadMedia(url: String, maxBytes: Long, filename: String?): Map<String, Any?> =
            mapOf("file_ref" to "gf-test", "bytes" to 1234, "content_type" to "audio/mp4")
        override suspend fun listTabs(): List<Map<String, Any?>> = listOf(mapOf("id" to "main", "title" to "Fake", "url" to lastUrl, "active" to true))
        override suspend fun openTab(url: String, name: String?): Map<String, Any?> = mapOf<String, Any?>("id" to "tab-1", "url" to url, "title" to (name ?: "New"))
        override suspend fun closeTab(tabId: String) {}
        override suspend fun focusTab(tabId: String): Map<String, Any?> = mapOf("id" to tabId, "title" to "Fake", "url" to lastUrl, "active" to true)
        override suspend fun pollEvents(): Map<String, Any?> = mapOf("console" to emptyList<Map<String, Any?>>())
        override suspend fun pushFile(fileRef: String, base64Chunk: String, offset: Long): Map<String, Any?> = mapOf("written" to 0)
        override suspend fun pullFile(fileRef: String, offset: Long, length: Int): Map<String, Any?> = mapOf("bytes" to 0, "eof" to true)
    }

    private fun layer(engine: FakeEngine = FakeEngine(), state: AgentState = AgentState(gfMode = true), policy: AgentSitePolicy = AgentSitePolicy()): CommandLayer =
        CommandLayer(
            config = GfConfig(),
            engine = engine,
            state = state,
            rate = RateLimiter(240, 60.0),
            metrics = MetricsTracker(),
            access = AccessStore(),
            sleeper = { },
            sitePolicy = { policy },
        )

    private val master = AuthPrincipal("master", "full")

    @Test
    fun healthIsPublicAndReportsModeAndBattery() = runBlocking {
        val state = AgentState(gfMode = true, batteryPercent = 77, ramUsedMb = 300, tabCount = 3)
        val out = layer(state = state).dispatch("GET", "/health", emptyMap(), null, null)
        assertEquals("ok", out["status"])
        assertEquals("1.2.1", out["app_version"])
        assertEquals("webview", out["engine"])
        assertEquals(77, out["battery_percent"])
        assertEquals(300, out["ram_used_mb"])
        assertEquals(3, out["tab_count"])
        assertEquals(true, out["gf_mode"])
    }

    @Test
    fun authIsRequiredAndModesGateEverything() = runBlocking {
        val engine = FakeEngine()
        val state = AgentState(gfMode = false)
        val l = layer(engine, state)
        val noAuth = runCatching { l.dispatch("GET", "/v1/profiles/default/tabs", emptyMap(), null, null) }.exceptionOrNull() as ApiError
        assertEquals(401, noAuth.status)
        val modeOff = runCatching { l.dispatch("GET", "/v1/profiles/default/tabs", emptyMap(), null, master) }.exceptionOrNull() as ApiError
        assertEquals(503, modeOff.status)
        l.setGfMode(true)
        val ok = l.dispatch("GET", "/v1/profiles/default/tabs", emptyMap(), null, master)
        assertEquals(1, (ok["tabs"] as List<*>).size)
        l.setPaused(true)
        val paused = runCatching { l.dispatch("POST", "/v1/profiles/default/click", emptyMap(), JSONObject().put("selector", "#x"), master) }.exceptionOrNull() as ApiError
        assertEquals(423, paused.status)
        assertEquals("paused_by_user", paused.reason)
        l.setPaused(false)
        l.dispatch("POST", "/v1/profiles/default/click", emptyMap(), JSONObject().put("selector", "#x"), master)
        assertEquals(listOf("#x"), engine.clicks)
    }

    @Test
    fun readOnlyTokenCanReadButNotMutate() = runBlocking {
        val l = layer()
        val issued = l.access.issue("phone", "read", 24.0)
        val readPrincipal = AuthPrincipal("scoped", "read", "phone")
        val tabs = l.dispatch("GET", "/v1/profiles/default/tabs", emptyMap(), null, readPrincipal)
        assertNotNull(tabs["tabs"])
        val denied = runCatching {
            l.dispatch("POST", "/v1/profiles/default/click", emptyMap(), JSONObject().put("selector", "#x"), readPrincipal)
        }.exceptionOrNull() as ApiError
        assertEquals(403, denied.status)
        assertNotNull(issued.token)
    }

    @Test
    fun checkpointGuardBlocksInputButAllowsNavigation() = runBlocking {
        val engine = FakeEngine().apply { body = "Please solve the captcha to continue" }
        val l = layer(engine, AgentState(gfMode = true))
        // goto detects the checkpoint markers on the page
        l.dispatch("POST", "/v1/profiles/default/goto", emptyMap(), JSONObject().put("url", "https://example.com/challenge"), master)
        assertEquals(true, l.state.intervention)
        val blocked = runCatching {
            l.dispatch("POST", "/v1/profiles/default/click", emptyMap(), JSONObject().put("selector", "#x"), master)
        }.exceptionOrNull() as ApiError
        assertEquals(429, blocked.status)
        assertEquals("manual_intervention", blocked.reason)
        val typedBlocked = runCatching {
            l.dispatch("POST", "/v1/profiles/default/human/type", emptyMap(), JSONObject().put("selector", "#q").put("text", "hi"), master)
        }.exceptionOrNull() as ApiError
        assertEquals(429, typedBlocked.status)
        // navigation stays allowed so the human can leave the challenge page
        engine.body = "still captcha here"
        l.dispatch("POST", "/v1/profiles/default/goto", emptyMap(), JSONObject().put("url", "https://example.com/other"), master)
        // clear-intervention is false while the page is still dirty
        val notCleared = l.dispatch("POST", "/v1/profiles/default/clear-intervention", emptyMap(), null, master)
        assertEquals(false, notCleared["cleared"])
        engine.body = "welcome home"
        val cleared = l.dispatch("POST", "/v1/profiles/default/clear-intervention", emptyMap(), null, master)
        assertEquals(true, cleared["cleared"])
        l.dispatch("POST", "/v1/profiles/default/click", emptyMap(), JSONObject().put("selector", "#x"), master)
        assertEquals(listOf("#x"), engine.clicks)
        // password field focused (state is set by the WebView JsBridge on focus) -> typed secrets refused with 403
        l.state.passwordFieldFocused = true
        val secretBlocked = runCatching {
            l.dispatch("POST", "/v1/profiles/default/type", emptyMap(), JSONObject().put("selector", "#pw").put("text", "hunter2"), master)
        }.exceptionOrNull() as ApiError
        assertEquals(403, secretBlocked.status)
        assertEquals("credential_field_focused", secretBlocked.reason)
    }

    @Test
    fun cachedHealthDoesNotBypassChallengeDetectionBeforeInput() = runBlocking {
        val engine = FakeEngine()
        val l = layer(engine, AgentState(gfMode = true))
        // The page changes independently of an agent navigation or health poll.
        engine.body = "Please solve the captcha to continue"
        l.dispatch("GET", "/health", emptyMap(), null, null)
        val blocked = runCatching {
            l.dispatch("POST", "/v1/profiles/default/click", emptyMap(), JSONObject().put("selector", "#x"), master)
        }.exceptionOrNull() as ApiError
        assertEquals("manual_intervention", blocked.reason)
        assertTrue(engine.clicks.isEmpty())
    }

    @Test
    fun failedChallengeReadDoesNotBecomeACleanPage() = runBlocking {
        val delegate = FakeEngine()
        val engine = object : EngineBridge by delegate {
            override suspend fun interventionVerdict(): com.gfbrowser.core.Verdict =
                throw ApiError(503, "unavailable", "Cannot check page.", "page_safety_unavailable")
        }
        val l = CommandLayer(GfConfig(), engine, AgentState(gfMode = true), sleeper = {})
        val blocked = runCatching {
            l.dispatch("POST", "/v1/profiles/default/click", emptyMap(), JSONObject().put("selector", "#x"), master)
        }.exceptionOrNull() as ApiError
        assertEquals("page_safety_unavailable", blocked.reason)
        assertTrue(delegate.clicks.isEmpty())
    }

    @Test
    fun actionBudgetReturns429WithRetryAfter() = runBlocking {
        val l = layer()
        l.rate.limit = 3
        l.rate.reset()
        repeat(3) { l.dispatch("POST", "/v1/profiles/default/click", emptyMap(), JSONObject().put("selector", "#x"), master) }
        val limited = runCatching {
            l.dispatch("POST", "/v1/profiles/default/click", emptyMap(), JSONObject().put("selector", "#x"), master)
        }.exceptionOrNull() as ApiError
        assertEquals(429, limited.status)
        assertEquals("action_budget_exhausted", limited.reason)
        assertTrue((limited.retryAfterSeconds ?: 0) > 0)
        assertNotNull(l.metrics.snapshot()["action_count"])
        assertEquals(3L, l.metrics.snapshot()["action_count"])
    }

    @Test
    fun humanizedInputIsSeededAndDeterministic() = runBlocking {
        val engine = FakeEngine()
        val l = layer(engine)
        val body = JSONObject().put("selector", "#go").put("seed", 99)
        val first = l.dispatch("POST", "/v1/profiles/default/human/click", emptyMap(), body, master)
        val second = l.dispatch("POST", "/v1/profiles/default/human/click", emptyMap(), Json.parse(body.toString()), master)
        assertEquals(true, first["humanized"])
        assertEquals(first["steps"], second["steps"])
        val typed = l.dispatch("POST", "/v1/profiles/default/human/type", emptyMap(), JSONObject().put("selector", "#name").put("text", "Gf").put("seed", 5), master)
        assertEquals(true, typed["humanized"])
        val scrolled = l.dispatch("POST", "/v1/profiles/default/human/scroll", emptyMap(), JSONObject().put("kind", "reel").put("direction", 1).put("seed", 3), master)
        assertEquals("reel", scrolled["kind"])
        assertTrue((scrolled["steps"] as Int) in 7..13)
    }

    @Test
    fun activityDoesNotRecordUrlPathSelectorOrTypedValues() = runBlocking {
        val rows = mutableListOf<String>()
        val sink = object : ActivitySink {
            override fun publish(kind: String, label: String, detail: String, ok: Boolean) { rows += "$label $detail" }
        }
        val engine = FakeEngine()
        val layer = CommandLayer(GfConfig(), engine, AgentState(gfMode = true), activity = sink, sleeper = {})
        val marker = "private-fixture-marker"
        layer.dispatch("POST", "/v1/profiles/default/goto", emptyMap(), JSONObject().put("url", "https://example.org/$marker?token=$marker"), master)
        layer.dispatch("POST", "/v1/profiles/default/click", emptyMap(), JSONObject().put("selector", "[data-private='$marker']"), master)
        layer.dispatch("POST", "/v1/profiles/default/type", emptyMap(), JSONObject().put("selector", "#$marker").put("text", marker), master)
        layer.dispatch("POST", "/v1/profiles/default/keyboard", emptyMap(), JSONObject().put("key", marker), master)
        val invalidScroll = runCatching { layer.dispatch("POST", "/v1/profiles/default/human/scroll", emptyMap(), JSONObject().put("kind", marker), master) }.exceptionOrNull() as ApiError
        assertEquals("scroll_kind_invalid", invalidScroll.reason)
        runCatching { layer.dispatch("GET", "/unknown/$marker", emptyMap(), null, master) }
        assertTrue(rows.any { it.contains("https://example.org") })
        assertFalse(rows.toString().contains(marker))
        assertFalse(layer.recentCommands().toString().contains(marker))
    }

    @Test
    fun gfOffCancelsAnInProgressHumanGesture() = runBlocking {
        val engine = FakeEngine()
        val state = AgentState(gfMode = true)
        val layer = CommandLayer(GfConfig(), engine, state, sleeper = { state.gfMode = false })
        val error = runCatching {
            layer.dispatch("POST", "/v1/profiles/default/human/scroll", emptyMap(),
                JSONObject().put("kind", "reel").put("seed", 5), master)
        }.exceptionOrNull() as ApiError
        assertEquals(503, error.status)
        assertEquals(listOf("down", "move", "cancel"), engine.touches)
    }

    @Test
    fun mediaIsAudioFirstAndDownloadReturnsFileRef() = runBlocking {
        val l = layer()
        val listed = l.dispatch("GET", "/v1/profiles/default/media", emptyMap(), null, master)
        @Suppress("UNCHECKED_CAST")
        val media = listed["media"] as List<Map<String, Any?>>
        assertEquals("audio/mp4", media.first()["content_type"])
        val downloaded = l.dispatch("POST", "/v1/profiles/default/media/download", emptyMap(), JSONObject().put("index", 0), master)
        assertEquals("gf-test", downloaded["file_ref"])
        assertEquals(1234, downloaded["bytes"])
    }

    @Test
    fun evaluateCapsResultSizeAndFilesChunk() = runBlocking {
        val engine = FakeEngine()
        val l = layer(engine)
        val small = l.dispatch("POST", "/v1/profiles/default/evaluate", emptyMap(), JSONObject().put("js", "1+1"), master)
        assertNotNull(small["result"])
        engine.evalResult = "x".repeat(300_000)
        val tooBig = runCatching {
            l.dispatch("POST", "/v1/profiles/default/evaluate", emptyMap(), JSONObject().put("js", "big()"), master)
        }.exceptionOrNull() as ApiError
        assertEquals(413, tooBig.status)
        assertEquals("payload_too_large", tooBig.error)
        engine.evalResult = "🌟".repeat(100_000) // <256k UTF-16 units, >256k UTF-8 bytes
        val unicodeTooBig = runCatching {
            l.dispatch("POST", "/v1/profiles/default/evaluate", emptyMap(), JSONObject().put("js", "bigUnicode()"), master)
        }.exceptionOrNull() as ApiError
        assertEquals(413, unicodeTooBig.status)
        val pushed = l.dispatch("POST", "/v1/profiles/default/file/push", emptyMap(), JSONObject().put("fileRef", "a.bin").put("chunk", "AAAA").put("offset", 0), master)
        assertNotNull(pushed["written"])
        val pulled = l.dispatch("POST", "/v1/profiles/default/file/pull", emptyMap(), JSONObject().put("fileRef", "a.bin"), master)
        assertNotNull(pulled["bytes"])
    }

    @Test
    fun metricsEndpointIncludesRateAndCommandLog() = runBlocking {
        val l = layer()
        l.dispatch("POST", "/v1/profiles/default/click", emptyMap(), JSONObject().put("selector", "#x"), master)
        val metrics = l.dispatch("GET", "/v1/metrics", emptyMap(), null, master)
        assertNotNull(metrics["rate"])
        assertTrue((metrics["recent_commands"] as List<*>).isNotEmpty())
    }
    @Test
    fun sitePolicyBlocksMutationsButNotReadsOrStop() = runBlocking {
        val engine = FakeEngine().apply { lastUrl = "https://denied.example/path" }
        val policy = AgentSitePolicy("allowlist", setOf("https://allowed.example"))
        val l = layer(engine, AgentState(gfMode = true, url = engine.lastUrl), policy)
        val denied = runCatching { l.dispatch("POST", "/v1/profiles/default/click", emptyMap(), JSONObject().put("selector", "#x"), master) }.exceptionOrNull() as ApiError
        assertEquals(403, denied.status)
        assertEquals("site_not_allowed", denied.reason)
        assertTrue(engine.clicks.isEmpty())
        assertNotNull(l.dispatch("GET", "/v1/profiles/default/tabs", emptyMap(), null, master)["tabs"])
        l.dispatch("POST", "/v1/profiles/default/stop", emptyMap(), JSONObject(), master)
        val goto = JSONObject().put("url", "https://allowed.example/home")
        l.dispatch("POST", "/v1/profiles/default/goto", emptyMap(), goto, master)
        l.dispatch("POST", "/v1/profiles/default/click", emptyMap(), JSONObject().put("selector", "#x"), master)
        assertEquals(listOf("#x"), engine.clicks)
    }

    @Test
    fun onlyMasterMayManageScopedTokensAndMutationsArePersisted() = runBlocking {
        var persisted = ""
        val store = AccessStore()
        val l = CommandLayer(GfConfig(), FakeEngine(), AgentState(gfMode = true), access = store,
            accessChanged = { persisted = it.serialize() })
        val scoped = AuthPrincipal("scoped", "full")
        val denied = runCatching { l.dispatch("POST", "/v1/access", emptyMap(), JSONObject(), scoped) }.exceptionOrNull() as ApiError
        assertEquals(403, denied.status)
        assertEquals("master_required", denied.reason)
        val issued = l.dispatch("POST", "/v1/access", emptyMap(), JSONObject().put("scope", "read"), master)
        val token = issued["token"] as String
        assertTrue(persisted.isNotBlank())
        assertFalse(persisted.contains(token))
        val restored = AccessStore(persisted)
        assertNotNull(restored.resolve(token))
        l.dispatch("POST", "/v1/access/revoke", emptyMap(), JSONObject().put("token", token), master)
        assertNull(AccessStore(persisted).resolve(token))
    }

    @Test fun networkRouteIsAdditiveAndReadOnlyAndTabsExposeLimit() = runBlocking {
        val l = layer()
        val read = AuthPrincipal("scoped", "read")
        val tabs = l.dispatch("GET", "/v1/profiles/default/tabs", emptyMap(), null, read)
        assertEquals(8, tabs["limit"])
        val network = l.dispatch("GET", "/v1/profiles/default/network", emptyMap(), null, read)
        assertEquals(100, network["limit"])
        assertEquals(emptyList<Any>(), network["routes"])
    }

}
