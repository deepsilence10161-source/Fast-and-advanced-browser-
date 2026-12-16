package com.gfbrowser.core

import org.json.JSONObject

/**
 * Engine-agnostic bridge. MVP implements this with a WebView + in-page JS bridge;
 * Phase 2 (custom lean Chromium) can implement the same interface over CDP without
 * touching the command layer or the HTTP API.
 */
interface EngineBridge {
    /** A cheap, nonblocking snapshot used to bind a relay command to a tab. */
    fun activeTabIdSnapshot(): String = "main"

    /** Best-effort visible-page revision used only to avoid stale capture sharing. */
    fun captureRevisionSnapshot(): Long = 0L

    /**
     * Bind the following suspend calls to one tab without globally focusing it.
     * Engines without explicit tab support fail closed instead of acting on the
     * wrong page. Existing calls that omit a target retain active-tab behavior.
     */
    suspend fun <T> withTargetTab(tabId: String?, block: suspend () -> T): T {
        if (tabId != null && tabId != activeTabIdSnapshot()) {
            throw ApiError(409, "conflict", "This engine cannot target that tab.", "tab_target_unsupported")
        }
        return block()
    }

    /** Evaluate `expression` in the active or explicitly bound page. */
    suspend fun evaluate(expression: String): Any?

    /** Load a URL in the active tab. `waitFor`: "commit" | "load" | "networkidle". */
    suspend fun goto(url: String, waitFor: String, timeoutMs: Int): Map<String, Any?>

    suspend fun back(): Map<String, Any?>
    suspend fun forward(): Map<String, Any?>
    suspend fun reload(): Map<String, Any?>
    suspend fun stop(): Map<String, Any?>

    suspend fun click(selector: String?, x: Double?, y: Double?, frame: String? = null)
    suspend fun doubleClick(x: Double, y: Double)
    suspend fun typeText(selector: String, text: String, perKeyDelayMs: Long, clear: Boolean)
    suspend fun select(selector: String, values: List<String>): List<String>
    suspend fun check(selector: String, checked: Boolean)
    suspend fun hover(selector: String)
    suspend fun scroll(dy: Double, dx: Double, smooth: Boolean): Map<String, Any?>
    /** Returns the actual input backend used; must not silently fall back after an ambiguous attempt. */
    suspend fun pressKey(key: String): String

    /** Raw touch/pointer injection used by the humanizer (device pixels). */
    suspend fun touchDown(x: Double, y: Double)
    suspend fun touchMove(x: Double, y: Double)
    suspend fun touchUp(x: Double, y: Double)
    /** Cancel an in-progress gesture when GF mode or pause interrupts a multi-step action. */
    suspend fun touchCancel(x: Double, y: Double) {}
    suspend fun wheelAt(x: Double, y: Double, dy: Double)

    /** Element box in CSS pixels: x, y, width, height, or null. */
    suspend fun elementBox(selector: String): Map<String, Double>?

    /** Re-check the selected point immediately before human touch; fail closed if unsupported. */
    suspend fun validateHumanClickTarget(selector: String, x: Double, y: Double) {
        throw ApiError(501, "not_implemented", "This engine cannot verify a click target.", "target_validation_unsupported")
    }

    /** A comparable, bounded description of scroll offsets; null means unavailable. */
    suspend fun scrollObservation(): String? = null

    suspend fun viewport(): Map<String, Double>
    suspend fun currentUrl(): String
    suspend fun currentTitle(): String
    suspend fun pageText(): String

    /** A bound-page challenge check; implementations must not turn read errors into a clean result. */
    suspend fun interventionVerdict(): Verdict = Intervention.detect(currentUrl(), currentTitle(), pageText())

    /** Synchronous focus check before agent input; implementations should fail closed. */
    suspend fun credentialFieldFocused(): Boolean = false

    suspend fun screenshotJpeg(quality: Int, maxWidth: Int, fullPage: Boolean): ByteArray

    /**
     * Signal only after pixels are secured and any full-page scroll is restored.
     * The conservative default cannot split capture and encoding, so it releases
     * after the whole call. A full-page implementation must bracket any scroll
     * mutation with the last two hooks and confirm restoration before release.
     */
    suspend fun screenshotJpegWithBarrier(
        quality: Int, maxWidth: Int, fullPage: Boolean, pixelsSecured: () -> Unit,
        encodingNanos: (Long) -> Unit = {}, captureStarted: () -> Unit = {},
        captureMutationStarted: () -> Unit = {}, captureMutationRestored: () -> Unit = {},
    ): ByteArray = try {
        captureStarted()
        if (fullPage) captureMutationStarted()
        val bytes = screenshotJpeg(quality, maxWidth, fullPage)
        if (fullPage) captureMutationRestored()
        bytes
    } finally { pixelsSecured() }

    suspend fun screencastFrame(quality: Int, maxWidth: Int): ByteArray?
    suspend fun screencastFrameWithBarrier(quality: Int, maxWidth: Int, pixelsSecured: () -> Unit, captureStarted: () -> Unit = {}): ByteArray? =
        try { captureStarted(); screencastFrame(quality, maxWidth) } finally { pixelsSecured() }

    suspend fun mediaList(): List<Map<String, Any?>>
    suspend fun downloadMedia(url: String, maxBytes: Long, filename: String?): Map<String, Any?>

    fun tabLimit(): Int = 8
    fun networkRoutes(): List<Map<String, Any?>> = emptyList()
    suspend fun listTabs(): List<Map<String, Any?>>
    suspend fun openTab(url: String, name: String?): Map<String, Any?>
    suspend fun closeTab(tabId: String)
    suspend fun focusTab(tabId: String): Map<String, Any?>

    suspend fun pollEvents(): Map<String, Any?>

    suspend fun pushFile(fileRef: String, base64Chunk: String, offset: Long): Map<String, Any?>
    suspend fun pullFile(fileRef: String, offset: Long, length: Int): Map<String, Any?>
}

/** Thin adapter that turns the active tabId into the engine's implicit active tab. */
class TabAwareBridge(
    private val inner: EngineBridge,
    private val tabs: () -> String,
) {
    suspend fun route(tabId: String): EngineBridge {
        if (tabId != "main") inner.focusTab(tabId)
        return inner
    }

    fun describe(): String = tabs()
}

/** Removes a synchronous JSON value in one place so handlers can stay tiny. */
object Responses {
    fun ok(extra: Map<String, Any?> = emptyMap()): Map<String, Any?> =
        linkedMapOf<String, Any?>("ok" to true).also { it.putAll(extra) }

    fun from(json: JSONObject): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for (key in json.keys()) out[key] = json.opt(key)
        return out
    }
}
