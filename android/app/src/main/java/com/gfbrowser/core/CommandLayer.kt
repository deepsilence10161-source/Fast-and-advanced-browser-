package com.gfbrowser.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import com.gfbrowser.net.AgentCommandCoordinator
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong

/** Side-channel events (Kartoot Panel feed, activity notes). */
interface ActivitySink {
    fun publish(kind: String, label: String, detail: String = "", ok: Boolean = true)
}

object NullActivitySink : ActivitySink {
    override fun publish(kind: String, label: String, detail: String, ok: Boolean) = Unit
}

internal typealias FrameCapture = suspend (pixelsSecured: () -> Unit, captureStarted: () -> Unit) -> ByteArray?
internal typealias FrameScheduler = suspend (capture: FrameCapture) -> ByteArray?
internal data class AgentExecutionHooks(
    val pixelsSecured: (() -> Unit)? = null,
    val captureStarted: (() -> Unit)? = null,
    val captureMutationStarted: (() -> Unit)? = null,
    val captureMutationRestored: (() -> Unit)? = null,
    val jpegEncodingNanos: ((Long) -> Unit)? = null,
    val sharedSnapshot: (suspend () -> Map<String, Any?>)? = null,
    val scheduleFrame: FrameScheduler? = null,
)

data class AuthPrincipal(
    val kind: String, // "master" | "scoped" | "relay"
    val scope: String, // "full" | "read"
    val label: String? = null,
)

/**
 * Pure command layer: the whole agent contract lives here, independent of Android.
 * `HttpApi` (loopback REST) and `RelayClient` (outbound WebSocket) both call `dispatch`.
 */
class CommandLayer(
    val config: GfConfig,
    private val engine: EngineBridge,
    val state: AgentState,
    val rate: RateLimiter = RateLimiter(config.actionRateLimit, config.actionRateWindowSeconds),
    val metrics: MetricsTracker = MetricsTracker(),
    val access: AccessStore = AccessStore(),
    private val activity: ActivitySink = NullActivitySink,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val sleeper: suspend (Double) -> Unit = { delay(it.toLong()) },
    private val sitePolicy: () -> AgentSitePolicy = { AgentSitePolicy() },
    private val accessChanged: (AccessStore) -> Unit = {},
) {
    private val idCounter = AtomicLong(0L)
    private var humanizer = Humanizer(config)
    private val commandLog = ArrayDeque<String>()
    // A single WebView touch stream cannot safely interleave multiple gestures.
    private val gestureMutex = Mutex()
    val workTracker = AgentWorkTracker()
    private val coordinatorLazy = lazy { AgentCommandCoordinator(this) }
    internal val coordinator: AgentCommandCoordinator get() = coordinatorLazy.value

    private class CommandTarget(val id: String?) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<CommandTarget>
    }

    internal fun activeTabIdSnapshot(): String = engine.activeTabIdSnapshot()
    internal fun captureRevisionSnapshot(): Long = engine.captureRevisionSnapshot()

    /** Cheap checks before a request consumes bounded shared scheduler capacity. */
    internal fun validateAdmission(rawPath: String, principal: AuthPrincipal?) {
        requireAuth(rawPath.trimEnd('/').ifEmpty { "/" }, principal)
        checkMode()
    }

    internal fun validateStopAdmission(rawPath: String, principal: AuthPrincipal?) {
        validateAdmission(rawPath, principal)
        authorize(principal, "stop")
    }

    internal suspend fun <T> withTarget(tabId: String?, diagnosticTrace: RelayOperationTrace? = null, block: suspend () -> T): T =
        withContext(CommandTarget(tabId) + (diagnosticTrace?.let(::DiagnosticTraceContext) ?: kotlin.coroutines.EmptyCoroutineContext)) {
            engine.withTargetTab(tabId) { block() }
        }

    internal suspend fun dispatchCoordinated(
        method: String, rawPath: String, query: Map<String, String>, body: JSONObject?,
        principal: AuthPrincipal?, trace: RelayOperationTrace?, tabId: String?, hooks: AgentExecutionHooks,
    ): Map<String, Any?> = withTarget(tabId, trace) { dispatchImpl(method, rawPath, query, body, principal, trace, hooks) }

    private suspend fun targetIsActive(): Boolean {
        val target = currentCoroutineContext()[CommandTarget]?.id ?: return true
        return target == engine.activeTabIdSnapshot()
    }

    fun newRunId(prefix: String): String = prefix + "-" + idCounter.incrementAndGet().toString().padStart(4, '0')

    fun recentCommands(limit: Int = 20): List<String> = synchronized(commandLog) { commandLog.takeLast(limit) }

    @Suppress("unused")
    val commandLogSize: Int get() = synchronized(commandLog) { commandLog.size }

    suspend fun dispatch(method: String, rawPath: String, query: Map<String, String>, body: JSONObject?, principal: AuthPrincipal?, trace: RelayOperationTrace? = null): Map<String, Any?> =
        dispatchImpl(method, rawPath, query, body, principal, trace, null)

    private suspend fun dispatchImpl(method: String, rawPath: String, query: Map<String, String>, body: JSONObject?, principal: AuthPrincipal?, trace: RelayOperationTrace?, hooks: AgentExecutionHooks?): Map<String, Any?> {
        val started = System.nanoTime()
        val path = rawPath.trimEnd('/').ifEmpty { "/" }
        val endpoint = MetricsTracker.endpointLabel("$method $path")
        var tracking = false
        try {
            requireAuth(path, principal)
            checkMode()
            if (principal != null) {
                workTracker.begin()
                tracking = true
            }
            enforceSitePolicy(method, path, body, principal)
            val result = route(method, path, query, body, principal, trace, hooks)
            finish(endpoint, started)
            return result
        } catch (error: ApiError) {
            metrics.recordLatency(endpoint, elapsedMs(started))
            activity.publish(
                kind = if (error.status >= 500) ActivityKinds.ERROR else ActivityKinds.SYSTEM,
                label = "API $endpoint → ${error.status} ${error.error}",
                detail = error.reason ?: "",
                ok = false,
            )
            throw error
        } finally {
            if (tracking) workTracker.end()
            trace?.sample()?.let { metrics.recordRelayTiming(endpoint, it) }
        }
    }

    private suspend fun <T> measuredOperation(trace: RelayOperationTrace?, block: suspend () -> T): T =
        if (trace == null) block() else trace.measure(block)

    private fun elapsedMs(started: Long): Double = (System.nanoTime() - started) / 1_000_000.0

    private fun finish(endpoint: String, started: Long) {
        metrics.recordLatency(endpoint, elapsedMs(started))
        synchronized(commandLog) {
            commandLog.addLast(endpoint)
            while (commandLog.size > 500) commandLog.removeFirst()
        }
    }

    private fun requireAuth(path: String, principal: AuthPrincipal?) {
        if (path == "/health") return
        if (principal == null) throw ApiError.unauthorized()
    }

    private fun checkMode() {
        if (!state.gfMode) throw ApiError.unavailable("GF Mode is OFF. Agent channels are disabled.")
        if (state.paused) throw ApiError.paused()
    }

    private suspend fun enforceSitePolicy(method: String, path: String, body: JSONObject?, principal: AuthPrincipal?) {
        if (method != "POST" || principal?.scope == "read") return
        val prefix = config.endpointProfiles
        if (!path.startsWith("$prefix/")) return
        val action = path.removePrefix(prefix)
        val pageMutations = setOf("/goto", "/back", "/forward", "/reload", "/click", "/type", "/scroll", "/keyboard", "/select", "/check", "/hover", "/human/click", "/human/type", "/human/scroll", "/evaluate")
        val target = when {
            action == "/tabs" && Json.str(body, "action") == "open" -> Json.str(body, "url") ?: "about:blank"
            action == "/goto" -> {
                val url = Json.str(body, "url") ?: return
                if (UrlPolicy.isWebUrl(url)) url else UrlPolicy.normalizeInput(url) ?: url
            }
            action in pageMutations -> engine.currentUrl()
            else -> return // STOP, reads, and non-page operations stay available.
        }
        if (!sitePolicy().allows(target)) {
            throw ApiError.forbidden("This origin is not in the agent site allowlist.", "site_not_allowed")
        }
    }

    private fun requireMaster(principal: AuthPrincipal?) {
        if (principal?.kind != "master") throw ApiError.forbidden("Only the master token may manage access tokens.", "master_required")
    }

    private fun authorize(principal: AuthPrincipal?, endpoint: String): String {
        val scope = if (principal == null) "master" else principal.scope
        if (scope == "read" && !isReadOnlyEndpoint(endpoint)) {
            throw ApiError.forbidden("Read-only token cannot call $endpoint.", "read_only_token")
        }
        return scope
    }

    private fun isReadOnlyEndpoint(endpoint: String): Boolean {
        return endpoint in setOf(
            "tabs_get", "snapshot", "console", "errors", "dialogs", "media", "downloads",
            "screenshot", "metrics", "access_list", "network",
        )
    }

    private suspend fun route(
        method: String,
        path: String,
        query: Map<String, String>,
        body: JSONObject?,
        principal: AuthPrincipal?,
        trace: RelayOperationTrace?,
        hooks: AgentExecutionHooks?,
    ): Map<String, Any?> {
        // Health has no engine call; handler entry is its operation start.
        if (path == "/health" && method == "GET") {
            return measuredOperation(trace) { linkedMapOf(
                "status" to "ok",
                "app_version" to config.versionName,
                "engine" to config.engine,
                "battery_percent" to state.batteryPercent,
                "ram_used_mb" to state.ramUsedMb,
                "tab_count" to state.tabCount,
                "gf_mode" to state.gfMode,
                "paused" to state.paused,
                "intervention" to state.intervention,
            ) }
        }

        // --- master-only control ---
        if (path == "/v1/access" && method == "GET") {
            requireMaster(principal)
            authorize(principal, "access_list")
            return mapOf("tokens" to access.list(clock()))
        }
        if (path == "/v1/access" && method == "POST") {
            requireMaster(principal)
            authorize(principal, "access_issue")
            return issueAccess(body)
        }
        if (path == "/v1/access/revoke" && method == "POST") {
            requireMaster(principal)
            authorize(principal, "access_revoke")
            val token = Json.str(body, "token") ?: throw ApiError.badRequest("token is required")
            val revoked = access.revoke(token)
            if (revoked) accessChanged(access)
            return mapOf("revoked" to revoked)
        }
        if (path == "/v1/metrics" && method == "GET") {
            authorize(principal, "metrics")
            val snapshot = metrics.snapshot().toMutableMap()
            snapshot["rate"] = linkedMapOf(
                "limit" to rate.snapshot(clock()).limit,
                "remaining" to rate.snapshot(clock()).remaining,
                "window_seconds" to rate.windowSeconds,
            )
            snapshot["recent_commands"] = recentCommands()
            // Raw, bounded samples of the inexpensive health dispatch path, in milliseconds.
            snapshot["dispatch_samples_ms"] = mapOf("GET /health" to metrics.recentLatencySamples("GET /health"))
            return snapshot
        }

        // --- profile-scoped routes ---
        val prefix = config.endpointProfiles
        if (!path.startsWith(prefix)) throw ApiError.notFound("Unknown route.", "unknown_route")
        val rest = path.removePrefix(prefix).ifEmpty { "/" }

        return when {
            rest == "/health" && method == "GET" -> health(principal, trace)
            rest == "/tabs" && method == "GET" -> tabsList(principal, trace)
            rest == "/tabs" && method == "POST" -> tabsMutate(body, principal)
            rest == "/goto" && method == "POST" -> goto(body, principal)
            rest == "/back" && method == "POST" -> navAction(principal, "back") { engine.back() }
            rest == "/forward" && method == "POST" -> navAction(principal, "forward") { engine.forward() }
            rest == "/reload" && method == "POST" -> navAction(principal, "reload") { engine.reload() }
            rest == "/stop" && method == "POST" -> navAction(principal, "stop") { engine.stop() }
            rest == "/click" && method == "POST" -> gestureMutex.withLock { checkMode(); click(body, principal, trace) }
            rest == "/type" && method == "POST" -> type(body, principal, trace)
            rest == "/scroll" && method == "POST" -> scroll(body, principal)
            rest == "/keyboard" && method == "POST" -> keyboard(body, principal)
            rest == "/select" && method == "POST" -> select(body, principal)
            rest == "/check" && method == "POST" -> check(body, principal)
            rest == "/hover" && method == "POST" -> hover(body, principal)
            rest == "/human/click" && method == "POST" -> gestureMutex.withLock { checkMode(); humanClick(body, principal) }
            rest == "/human/type" && method == "POST" -> humanType(body, principal)
            rest == "/human/scroll" && method == "POST" -> gestureMutex.withLock { checkMode(); humanScroll(body, principal) }
            rest == "/screenshot" && method == "POST" -> if (hooks?.sharedSnapshot != null) {
                authorize(principal, "screenshot")
                measuredOperation(trace) { hooks.sharedSnapshot.invoke() }
            } else screenshot(body, principal, trace, hooks)
            rest == "/snapshot" && method == "GET" -> snapshot(principal, query)
            rest == "/console" && method == "GET" -> mapOf("entries" to state.consoleLog.takeLast(query["limit"]?.toIntOrNull() ?: 200))
            rest == "/errors" && method == "GET" -> mapOf("entries" to state.errors.takeLast(query["limit"]?.toIntOrNull() ?: 200))
            rest == "/dialogs" && method == "GET" -> mapOf("entries" to state.dialogs.takeLast(query["limit"]?.toIntOrNull() ?: 100))
            rest == "/evaluate" && method == "POST" -> evaluate(body, principal, trace)
            rest == "/network" && method == "GET" -> network(principal)
            rest == "/media" && method == "GET" -> media(principal)
            rest == "/media/download" && method == "POST" -> mediaDownload(body, principal)
            rest == "/screencast" && method == "POST" -> screencast(body, principal, hooks)
            rest == "/downloads" && method == "GET" -> mapOf("downloads" to state.downloads)
            rest == "/file/push" && method == "POST" -> filePush(body, principal)
            rest == "/file/pull" && method == "POST" -> filePull(body, principal)
            rest == "/intervention" && method == "GET" -> interventionGet(principal)
            rest == "/clear-intervention" && method == "POST" -> clearIntervention(principal)
            rest == "/activity/note" && method == "POST" -> activityNote(body, principal)
            rest == "/upload" && method == "POST" -> throw ApiError.badRequest("Upload requires a file chooser; use the in-app picker.")
            else -> throw ApiError.notFound("Unknown route.", "unknown_route")
        }
    }

    // ---------------- control (gf mode / pause) ----------------

    fun setGfMode(enabled: Boolean) {
        state.modeGeneration.incrementAndGet()
        state.gfMode = enabled
        if (!enabled) {
            state.paused = false
            if (coordinatorLazy.isInitialized()) coordinator.cancelAll()
        }
        activity.publish(ActivityKinds.SYSTEM, if (enabled) "GF Mode ON" else "GF Mode OFF")
    }

    fun setPaused(paused: Boolean) {
        state.modeGeneration.incrementAndGet()
        state.paused = paused
        if (paused && coordinatorLazy.isInitialized()) coordinator.cancelAll()
        activity.publish(
            ActivityKinds.SYSTEM,
            if (paused) "GF paused by you" else "GF resumed",
            ok = true,
        )
    }

    // ---------------- auth + budget helpers ----------------

    private fun authorizeAndBudget(principal: AuthPrincipal?, actionName: String): Unit {
        authorize(principal, actionName)
        val decision = rate.check(clock())
        if (!decision.allowed) {
            throw ApiError.tooManyRequests(
                "Action budget exhausted (${decision.limit} actions / ${decision.windowSeconds.toInt()}s). Retry after ${decision.retryAfterSeconds}s.",
                "action_budget_exhausted",
                decision.retryAfterSeconds,
            )
        }
        metrics.countAction()
    }

    private suspend fun requireClean(principal: AuthPrincipal?, action: String) {
        authorizeAndBudget(principal, action)
        if (state.intervention) {
            throw ApiError.intervention()
        }
        if (state.passwordFieldFocused || engine.credentialFieldFocused()) {
            throw ApiError.forbidden(
                "A password/OTP field is focused; this action is blocked.",
                "credential_field_focused",
            )
        }
        // Global health is deliberately cached so it can bypass a snapshot.
        // Re-check the actual bound page before input rather than relying on a
        // health poll to have noticed a user-initiated navigation or challenge.
        // A failed page read propagates instead of being treated as clean.
        if (targetIntervention().required) throw ApiError.intervention()
    }

    private suspend fun targetIntervention(): Verdict = engine.interventionVerdict()

    private suspend fun refreshInterventionFromPage(): Verdict {
        val target = currentCoroutineContext()[CommandTarget]?.id ?: engine.activeTabIdSnapshot()
        val wasActive = target == engine.activeTabIdSnapshot()
        val revision = engine.captureRevisionSnapshot()
        val verdict = targetIntervention()
        // A background-tab read must not clear or overwrite the visible tab's
        // safety state. A tab switch/navigation during the read invalidates it.
        if (wasActive && target == engine.activeTabIdSnapshot() && revision == engine.captureRevisionSnapshot()) {
            state.interventionMarkers = verdict.markers
            state.intervention = verdict.required
        }
        return verdict
    }

    // ---------------- routes: profiles ----------------

    private suspend fun health(principal: AuthPrincipal?, trace: RelayOperationTrace?): Map<String, Any?> = measuredOperation(trace) {
        // A global health read must not enter a page snapshot barrier. These
        // are cached active-tab values, not a fresh DOM/intervention scan.
        linkedMapOf(
            "profile" to config.defaultProfile,
            "app_version" to config.versionName,
            "engine" to config.engine,
            "gf_mode" to state.gfMode,
            "paused" to state.paused,
            "url" to state.url,
            "title" to state.title,
            "tabs" to state.tabCount,
            "battery_percent" to state.batteryPercent,
            "ram_used_mb" to state.ramUsedMb,
        )
    }

    private suspend fun tabsList(principal: AuthPrincipal?, trace: RelayOperationTrace?): Map<String, Any?> {
        authorize(principal, "tabs_get")
        val tabs = measuredOperation(trace) { engine.listTabs() }
        return mapOf("tabs" to tabs, "active" to tabs.firstOrNull { it["active"] == true }?.get("id"), "limit" to engine.tabLimit())
    }

    private suspend fun tabsMutate(body: JSONObject?, principal: AuthPrincipal?): Map<String, Any?> {
        authorizeAndBudget(principal, "tabs_mutate")
        val action = Json.str(body, "action") ?: "list"
        when (action) {
            "open" -> {
                val url = Json.str(body, "url") ?: "about:blank"
                if (!UrlPolicy.isWebUrl(url) && url != "about:blank") throw ApiError.badRequest("Only http/https/about:blank tabs are allowed.")
                val tab = engine.openTab(url, Json.str(body, "name"))
                state.tabCount = engine.listTabs().size
                activity.publish(ActivityKinds.NAVIGATION, "GF opened a new tab", OriginPolicy.originOf(url) ?: "")
                return mapOf("tab" to tab)
            }
            "close" -> {
                val id = Json.str(body, "tab_id") ?: throw ApiError.badRequest("tab_id is required")
                engine.closeTab(id)
                state.tabCount = engine.listTabs().size
                activity.publish(ActivityKinds.NAVIGATION, "GF closed a tab")
                return mapOf("closed" to id)
            }
            "focus", "switch" -> {
                val id = Json.str(body, "tab_id") ?: throw ApiError.badRequest("tab_id is required")
                val tab = engine.focusTab(id)
                activity.publish(ActivityKinds.NAVIGATION, "GF switched tabs")
                return mapOf("tab" to tab)
            }
            else -> throw ApiError.badRequest("action must be open|close|focus")
        }
    }

    // ---------------- routes: navigation ----------------

    private suspend fun goto(body: JSONObject?, principal: AuthPrincipal?): Map<String, Any?> {
        authorizeAndBudget(principal, "goto")
        val url = Json.str(body, "url") ?: throw ApiError.badRequest("url is required")
        val candidate = if (UrlPolicy.isWebUrl(url)) url else (UrlPolicy.normalizeInput(url) ?: throw ApiError.badRequest("Only http/https/about:blank navigation is allowed."))
        if (!UrlPolicy.isWebUrl(candidate) && candidate != "about:blank") {
            throw ApiError.badRequest("Only http/https/about:blank navigation is allowed.")
        }
        val wait = Json.str(body, "wait", "load") ?: "load"
        val timeout = Json.int(body, "timeoutMs", 30_000)
        val result = engine.goto(candidate, wait, timeout)
        if (targetIsActive()) {
            state.url = (result["url"] as? String) ?: candidate
            state.title = (result["title"] as? String) ?: ""
            refreshInterventionFromPage()
        }
        activity.publish(ActivityKinds.NAVIGATION, "GF opened a page", OriginPolicy.originOf((result["url"] as? String) ?: candidate) ?: "")
        return result
    }

    private suspend fun navAction(principal: AuthPrincipal?, name: String, block: suspend () -> Map<String, Any?>): Map<String, Any?> {
        // An authorized stop must remain usable even when the action budget is exhausted.
        if (name == "stop") { authorize(principal, name); metrics.countAction() }
        else authorizeAndBudget(principal, name)
        val result = block()
        if (targetIsActive()) {
            state.url = (result["url"] as? String) ?: state.url
            refreshInterventionFromPage()
        }
        activity.publish(ActivityKinds.NAVIGATION, "GF did $name")
        return result
    }

    // ---------------- routes: input ----------------

    private suspend fun click(body: JSONObject?, principal: AuthPrincipal?, trace: RelayOperationTrace?): Map<String, Any?> {
        requireClean(principal, "click")
        val selector = Json.str(body, "selector")
        val x = if (Json.exists(body, "x")) Json.double(body, "x", 0.0) else null
        val y = if (Json.exists(body, "y")) Json.double(body, "y", 0.0) else null
        if (selector == null && (x == null || y == null)) throw ApiError.badRequest("selector or x/y is required")
        measuredOperation(trace) { engine.click(selector, x, y) }
        activity.publish(ActivityKinds.INPUT, "GF clicked ${if (selector != null) "an element" else "a point"}")
        return Responses.ok()
    }

    private suspend fun type(body: JSONObject?, principal: AuthPrincipal?, trace: RelayOperationTrace?): Map<String, Any?> {
        requireClean(principal, "type")
        val selector = Json.str(body, "selector") ?: throw ApiError.badRequest("selector is required")
        val text = Json.str(body, "text") ?: ""
        val delayMs = Json.long(body, "perKeyDelayMs", 0L)
        measuredOperation(trace) { engine.typeText(selector, text, delayMs, Json.bool(body, "clear", true)) }
        activity.publish(ActivityKinds.INPUT, "GF typed ${text.length} chars")
        return Responses.ok()
    }

    private suspend fun humanType(body: JSONObject?, principal: AuthPrincipal?): Map<String, Any?> {
        requireClean(principal, "human_type")
        val selector = Json.str(body, "selector") ?: throw ApiError.badRequest("selector is required")
        val text = Json.str(body, "text") ?: ""
        val seed = if (Json.exists(body, "seed")) Json.long(body, "seed", 0L) else null
        val humanizer = if (seed != null) Humanizer(config, seed) else this.humanizer
        val delay = Json.long(body, "perKeyDelayMs", -1L).let { if (it >= 0) it.toDouble() else humanizer.keyDelayMs() }
        engine.typeText(selector, text, delay.toLong(), Json.bool(body, "clear", true))
        activity.publish(ActivityKinds.INPUT, "GF typed ${text.length} chars (humanized)")
        return Responses.ok(linkedMapOf("humanized" to true, "delay_ms" to delay.toLong()))
    }

    private suspend fun humanClick(body: JSONObject?, principal: AuthPrincipal?): Map<String, Any?> {
        requireClean(principal, "human_click")
        val seed = if (Json.exists(body, "seed")) Json.long(body, "seed", 0L) else null
        val humanizer = if (seed != null) Humanizer(config, seed) else this.humanizer
        val selector = Json.str(body, "selector")
        val (targetX, targetY) = clickTargets(body, humanizer, selector)
        val rng = humanizer.random()
        val from = Point(rng.nextDouble(40.0, 160.0), rng.nextDouble(40.0, 160.0))
        val to = Point(targetX, targetY)
        val steps = humanizer.stepsFor(from, to)
        val path = Bezier.path(from, to, steps, rng)
        for (point in path) {
            checkMode()
            engine.touchMove(point.x, point.y)
            sleeper(humanizer.moveDelayMs())
        }
        checkMode()
        engine.touchDown(targetX, targetY)
        var pointerDown = true
        try {
            sleeper(humanizer.holdMs())
            checkMode()
            engine.touchUp(targetX, targetY)
            pointerDown = false
        } finally {
            if (pointerDown) withContext(NonCancellable) { runCatching { engine.touchCancel(targetX, targetY) } }
        }
        activity.publish(ActivityKinds.INPUT, "GF clicked (humanized)")
        return Responses.ok(linkedMapOf("humanized" to true, "steps" to steps))
    }

    private suspend fun clickTargets(body: JSONObject?, humanizer: Humanizer, selector: String?): Pair<Double, Double> {
        if (selector != null) {
            val box = engine.elementBox(selector)
                ?: throw ApiError.notFound("Element not found for selector: $selector")
            val point = humanizer.clickPoint(box["x"] ?: 0.0, box["y"] ?: 0.0, box["width"] ?: 0.0, box["height"] ?: 0.0)
            return point.x to point.y
        }
        val x = Json.double(body, "x", Double.NaN)
        val y = Json.double(body, "y", Double.NaN)
        if (x.isNaN() || y.isNaN()) throw ApiError.badRequest("selector or x/y is required")
        return x to y
    }

    private suspend fun scroll(body: JSONObject?, principal: AuthPrincipal?): Map<String, Any?> {
        requireClean(principal, "scroll")
        val dy = Json.double(body, "dy", 0.0)
        val dx = Json.double(body, "dx", 0.0)
        val result = engine.scroll(dy, dx, Json.bool(body, "smooth", false))
        activity.publish(ActivityKinds.INPUT, "GF scrolled ${dy.toInt()}px")
        return result
    }

    private suspend fun humanScroll(body: JSONObject?, principal: AuthPrincipal?): Map<String, Any?> {
        requireClean(principal, "human_scroll")
        val kind = Json.str(body, "kind", "reel") ?: "reel"
        val direction = Json.int(body, "direction", 1)
        val seed = if (Json.exists(body, "seed")) Json.long(body, "seed", 0L) else null
        val humanizer = if (seed != null) Humanizer(config, seed) else this.humanizer
        val viewport = engine.viewport()
        val height = viewport["height"] ?: 800.0
        val width = viewport["width"] ?: 400.0
        val plan = if (kind == "reel") humanizer.reelSwipe(height, direction) else humanizer.wheelSwipe(height, direction)
        val centerX = width / 2.0
        val centerY = height / 2.0
        val stepDy = plan.totalDy / plan.steps
        if (kind == "reel") {
            val startY = if (direction > 0) height * 0.78 else height * 0.22
            var currentY = startY
            checkMode()
            engine.touchDown(centerX, currentY)
            var pointerDown = true
            try {
                for (index in 0 until plan.steps) {
                    checkMode()
                    currentY += -stepDy
                    engine.touchMove(centerX, currentY)
                    sleeper(plan.perStepMs)
                }
                checkMode()
                engine.touchUp(centerX, currentY)
                pointerDown = false
            } finally {
                if (pointerDown) withContext(NonCancellable) { runCatching { engine.touchCancel(centerX, currentY) } }
            }
        } else {
            for (index in 0 until plan.steps) {
                checkMode()
                engine.wheelAt(centerX, centerY, stepDy)
                sleeper(plan.perStepMs)
            }
        }
        if (plan.dwellMs > 0) sleeper(plan.dwellMs)
        activity.publish(ActivityKinds.INPUT, if (kind == "reel") "GF swiped (humanized reel)" else "GF scrolled (humanized wheel)")
        return linkedMapOf("humanized" to true, "kind" to kind, "steps" to plan.steps, "total_dy" to plan.totalDy, "dwell_ms" to plan.dwellMs)
    }

    private suspend fun keyboard(body: JSONObject?, principal: AuthPrincipal?): Map<String, Any?> {
        requireClean(principal, "keyboard")
        val key = Json.str(body, "key") ?: throw ApiError.badRequest("key is required")
        val backend = engine.pressKey(key)
        activity.publish(ActivityKinds.INPUT, "GF pressed a key")
        return Responses.ok(mapOf("input_backend" to backend))
    }

    private suspend fun select(body: JSONObject?, principal: AuthPrincipal?): Map<String, Any?> {
        requireClean(principal, "select")
        val selector = Json.str(body, "selector") ?: throw ApiError.badRequest("selector is required")
        val values = body?.optJSONArray("values")?.let { array ->
            (0 until array.length()).map { array.optString(it) }
        } ?: listOfNotNull(Json.str(body, "value"))
        if (values.isEmpty()) throw ApiError.badRequest("values is required")
        val selected = engine.select(selector, values)
        activity.publish(ActivityKinds.INPUT, "GF selected ${selected.size} option(s)")
        return mapOf("selected" to selected)
    }

    private suspend fun check(body: JSONObject?, principal: AuthPrincipal?): Map<String, Any?> {
        requireClean(principal, "check")
        val selector = Json.str(body, "selector") ?: throw ApiError.badRequest("selector is required")
        engine.check(selector, Json.bool(body, "checked", true))
        activity.publish(ActivityKinds.INPUT, "GF toggled a control")
        return Responses.ok()
    }

    private suspend fun hover(body: JSONObject?, principal: AuthPrincipal?): Map<String, Any?> {
        requireClean(principal, "hover")
        val selector = Json.str(body, "selector") ?: throw ApiError.badRequest("selector is required")
        engine.hover(selector)
        return Responses.ok()
    }

    // ---------------- routes: perception ----------------

    private suspend fun screenshot(body: JSONObject?, principal: AuthPrincipal?, trace: RelayOperationTrace?, hooks: AgentExecutionHooks?): Map<String, Any?> {
        authorize(principal, "screenshot")
        val quality = Json.int(body, "quality", config.screenshotDefaultQuality).coerceIn(10, 100)
        val maxWidth = Json.int(body, "maxWidth", config.screenshotDefaultMaxWidth).coerceIn(160, 2048)
        val fullPage = Json.bool(body, "fullPage", false)
        val bytes = measuredOperation(trace) {
            engine.screenshotJpegWithBarrier(quality, maxWidth, fullPage, pixelsSecured = {
                trace?.recordPixelsSecured()
                hooks?.pixelsSecured?.invoke()
            }, encodingNanos = { duration ->
                trace?.recordJpegEncoding(duration)
                hooks?.jpegEncodingNanos?.invoke(duration)
            }, captureStarted = { hooks?.captureStarted?.invoke() },
                captureMutationStarted = { hooks?.captureMutationStarted?.invoke() },
                captureMutationRestored = { hooks?.captureMutationRestored?.invoke() })
        }
        activity.publish(ActivityKinds.PERCEPTION, "GF took a screenshot", "${bytes.size / 1024} KB, q$quality, ≤${maxWidth}px")
        return linkedMapOf(
            "mime" to "image/jpeg",
            "quality" to quality,
            "max_width" to maxWidth,
            "bytes" to bytes.size,
            "image_b64" to Base64.getEncoder().encodeToString(bytes),
        )
    }

    private suspend fun snapshot(principal: AuthPrincipal?, query: Map<String, String>): Map<String, Any?> {
        authorize(principal, "snapshot")
        val limit = (query["max_nodes"] ?: query["maxNodes"])?.toIntOrNull()?.coerceIn(1, 5000) ?: 2000
        val raw = engine.evaluate(SnapshotScripts.snapshot(limit)) ?: "{}"
        val parsed = runCatching { JSONObject(raw.toString()) }.getOrElse { JSONObject() }
        val result: MutableMap<String, Any?> = Responses.from(parsed).toMutableMap()
        val url = engine.currentUrl()
        val title = engine.currentTitle()
        val verdict = Intervention.detect(url, title, engine.pageText())
        val visibleGuard = targetIsActive() && state.intervention
        result["url"] = url
        result["title"] = title
        result["intervention"] = linkedMapOf(
            "required" to (verdict.required || visibleGuard),
            "markers" to (verdict.markers + if (visibleGuard) state.interventionMarkers else emptyList()).distinct(),
        )
        return result
    }

    private suspend fun evaluate(body: JSONObject?, principal: AuthPrincipal?, trace: RelayOperationTrace?): Map<String, Any?> {
        authorizeAndBudget(principal, "evaluate")
        val expression = Json.str(body, "js") ?: Json.str(body, "expression") ?: throw ApiError.badRequest("js is required")
        val result = measuredOperation(trace) { engine.evaluate(expression) }
        val encoded = Json.obj("result" to result).toString()
        if (encoded.toByteArray(Charsets.UTF_8).size > config.evalMaxResultBytes) {
            throw ApiError.payloadTooLarge("evaluate result exceeded ${config.evalMaxResultBytes} bytes.")
        }
        return mapOf("result" to result)
    }

    private fun network(principal: AuthPrincipal?): Map<String, Any?> {
        authorize(principal, "network")
        return mapOf("routes" to engine.networkRoutes(), "limit" to 100)
    }

    // ---------------- routes: media ----------------

    private suspend fun media(principal: AuthPrincipal?): Map<String, Any?> {
        authorize(principal, "media")
        val items = engine.mediaList()
        val audioFirst = items.sortedBy { if (isAudio(it)) 0 else 1 }
        activity.publish(ActivityKinds.MEDIA, "GF listed media (${audioFirst.size} sources)")
        return mapOf("media" to audioFirst)
    }

    private fun isAudio(item: Map<String, Any?>): Boolean {
        val type = (item["content_type"] ?: item["type"] ?: "").toString().lowercase()
        return type.startsWith("audio") || (item["kind"]?.toString() == "audio")
    }

    private suspend fun mediaDownload(body: JSONObject?, principal: AuthPrincipal?): Map<String, Any?> {
        authorizeAndBudget(principal, "media_download")
        val maxBytes = Json.long(body, "maxBytes", config.mediaDownloadMaxBytes)
        val filename = Json.str(body, "filename")
        val url = Json.str(body, "url")
            ?: body?.let { Json.int(it, "index", -1) }?.takeIf { it >= 0 }?.let { index ->
                val items = engine.mediaList().sortedBy { if (isAudio(it)) 0 else 1 }
                (items.getOrNull(index)?.get("url") as? String) ?: throw ApiError.badRequest("No media at index $index")
            }
            ?: throw ApiError.badRequest("url or index is required")
        val record = engine.downloadMedia(url, maxBytes, filename)
        if (state.downloads.none { it["file_ref"] == record["file_ref"] }) {
            state.downloads = (state.downloads + record).takeLast(200)
        }
        activity.publish(ActivityKinds.MEDIA, "GF grabbed media ${(record["file_ref"] as? String) ?: ""}", "${((record["bytes"] as? Number)?.toLong() ?: 0L) / 1024} KB")
        return record
    }

    // ---------------- routes: screencast ----------------

    private suspend fun screencast(body: JSONObject?, principal: AuthPrincipal?, hooks: AgentExecutionHooks?): Map<String, Any?> {
        authorize(principal, "screencast")
        val durationMs = Json.int(body, "durationMs", 3000).coerceIn(100, 30_000)
        val fps = Json.double(body, "fps", 1.0).coerceIn(0.1, 2.0)
        val quality = Json.int(body, "quality", 60).coerceIn(10, 100)
        val maxWidth = Json.int(body, "maxWidth", 720).coerceIn(160, 2048)
        val intervalMs = (1000.0 / fps).toLong()
        val frames = ArrayList<Map<String, Any?>>()
        var totalBytes = 0L
        val started = clock()
        while (frames.size < config.screencastMaxFrames) {
            checkMode()
            val frame = if (hooks?.scheduleFrame != null) {
                hooks.scheduleFrame.invoke { secured, started -> engine.screencastFrameWithBarrier(quality, maxWidth, secured, started) }
            } else engine.screencastFrame(quality, maxWidth)
            if (frame == null) break
            checkMode()
            frames += linkedMapOf(
                "at_ms" to (clock() - started),
                "bytes" to frame.size,
                "data_b64" to Base64.getEncoder().encodeToString(frame),
            )
            totalBytes += frame.size
            if (clock() - started >= durationMs) break
            sleeper(intervalMs.toDouble())
        }
        activity.publish(ActivityKinds.PERCEPTION, "GF streamed ${frames.size} screencast frames")
        return linkedMapOf("duration_ms" to durationMs, "fps" to fps, "frame_count" to frames.size, "total_bytes" to totalBytes, "frames" to frames)
    }

    // ---------------- routes: files ----------------

    private suspend fun filePush(body: JSONObject?, principal: AuthPrincipal?): Map<String, Any?> {
        authorizeAndBudget(principal, "file_push")
        val fileRef = Json.str(body, "fileRef") ?: throw ApiError.badRequest("fileRef is required")
        val chunk = Json.str(body, "chunk") ?: throw ApiError.badRequest("chunk is required")
        val maxEncodedLength = ((config.fileChunkMaxBytes.toLong() + 2L) / 3L) * 4L
        if (chunk.length.toLong() > maxEncodedLength) throw ApiError.payloadTooLarge("Chunk exceeds ${config.fileChunkMaxBytes} bytes.")
        val raw = runCatching { Base64.getDecoder().decode(chunk) }.getOrElse { throw ApiError.badRequest("chunk must be base64") }
        if (raw.size > config.fileChunkMaxBytes) throw ApiError.payloadTooLarge("Chunk exceeds ${config.fileChunkMaxBytes} bytes.")
        val offset = Json.long(body, "offset", 0L)
        if (offset < 0) throw ApiError.badRequest("offset must be non-negative")
        return engine.pushFile(fileRef, chunk, offset)
    }

    private suspend fun filePull(body: JSONObject?, principal: AuthPrincipal?): Map<String, Any?> {
        authorize(principal, "file_pull")
        val fileRef = Json.str(body, "fileRef") ?: throw ApiError.badRequest("fileRef is required")
        val offset = Json.long(body, "offset", 0L)
        if (offset < 0) throw ApiError.badRequest("offset must be non-negative")
        val length = Json.int(body, "length", config.fileChunkMaxBytes).coerceIn(1, config.fileChunkMaxBytes)
        return engine.pullFile(fileRef, offset, length)
    }

    // ---------------- routes: intervention + activity ----------------

    private suspend fun interventionGet(principal: AuthPrincipal?): Map<String, Any?> {
        authorize(principal, "intervention")
        val verdict = refreshInterventionFromPage()
        return linkedMapOf("required" to verdict.required, "markers" to verdict.markers)
    }

    private suspend fun clearIntervention(principal: AuthPrincipal?): Map<String, Any?> {
        authorizeAndBudget(principal, "clear_intervention")
        val verdict = refreshInterventionFromPage()
        if (verdict.required) {
            return linkedMapOf("cleared" to false, "markers" to verdict.markers)
        }
        if (targetIsActive()) state.passwordFieldFocused = false
        activity.publish(ActivityKinds.SYSTEM, "Intervention cleared — page is clean")
        return linkedMapOf("cleared" to true, "markers" to emptyList<String>())
    }

    private fun activityNote(body: JSONObject?, principal: AuthPrincipal?): Map<String, Any?> {
        authorize(principal, "activity_note")
        val text = Json.str(body, "text") ?: throw ApiError.badRequest("text is required")
        activity.publish(ActivityKinds.NOTE, text.take(300))
        return Responses.ok()
    }

    private fun issueAccess(body: JSONObject?): Map<String, Any?> {
        val label = Json.str(body, "label", "device") ?: "device"
        val scope = Json.str(body, "scope", "full") ?: "full"
        val ttlHours = Json.double(body, "ttlHours", 24.0)
        if (scope != "full" && scope != "read") throw ApiError.badRequest("scope must be 'full' or 'read'")
        if (ttlHours <= 0 || ttlHours > 720) throw ApiError.badRequest("ttlHours must be in (0, 720]")
        val issued = access.issue(label, scope, ttlHours, clock())
        accessChanged(access)
        return linkedMapOf(
            "token" to issued.token,
            "label" to issued.label,
            "scope" to issued.scope,
            "created_at" to issued.createdAt,
            "expires_at" to issued.expiresAt,
            "note" to "Store this token on the device now; only its SHA-256 fingerprint is kept.",
        )
    }

}
