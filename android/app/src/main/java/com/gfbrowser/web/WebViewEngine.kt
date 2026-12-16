package com.gfbrowser.web

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.KeyEvent
import android.view.KeyCharacterMap
import android.view.PixelCopy
import android.view.Window
import android.view.View
import android.view.ViewGroup
import android.webkit.DownloadListener
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.gfbrowser.GfApp
import com.gfbrowser.core.AgentState
import com.gfbrowser.core.BrowserSessionCodec
import com.gfbrowser.core.BrowserSessionLoad
import com.gfbrowser.core.BrowserSessionRepository
import com.gfbrowser.core.RecoveryTab
import com.gfbrowser.core.SavedBrowserSession
import com.gfbrowser.core.SavedBrowserTab
import com.gfbrowser.core.BridgeMessagePolicy
import com.gfbrowser.core.OriginPolicy
import com.gfbrowser.core.RateLimiter
import com.gfbrowser.core.PrivateNetworkRoutes
import com.gfbrowser.core.TabBudget
import com.gfbrowser.core.ApiError
import com.gfbrowser.core.RelayTraceContext
import com.gfbrowser.core.EngineBridge
import com.gfbrowser.core.FileRefPolicy
import com.gfbrowser.core.GfConfig
import com.gfbrowser.core.Intervention
import com.gfbrowser.core.Verdict
import com.gfbrowser.core.SnapshotScripts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * WebViewEngine — MVP engine strategy (spec §7): android.webkit.WebView with
 * JS + DOM storage + media + a JS bridge, wrapped in the same EngineBridge that a
 * future lean-Chromium CDP engine will implement. Engine-agnostic on purpose.
 */
@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
class WebViewEngine(
    private val context: Context,
    private val state: AgentState,
) : EngineBridge {

    data class Tab(
        val id: String,
        val webView: WebView,
        var name: String? = null,
        var title: String = "",
        var url: String = "about:blank",
        var lastUsedMs: Long = System.currentTimeMillis(),
        var loading: Boolean = false,
        var progress: Int = 100,
        // Only restored sessions use this virtual history. Ordinary live tabs
        // continue to use the native WebView back/forward list.
        var restoredHistory: MutableList<String>? = null,
        var restoredIndex: Int = 0,
        var pendingRestoredVisit: Boolean = false,
        var lazyRestoredLoad: Boolean = false,
    )

    /** Small main-thread snapshot for the native browser chrome. */
    data class BrowserUiState(
        val url: String,
        val title: String,
        val tabCount: Int,
        val canGoBack: Boolean,
        val canGoForward: Boolean,
        val loading: Boolean,
        val progress: Int,
    )

    private var browserUiObserver: (() -> Unit)? = null

    fun setBrowserUiObserver(observer: (() -> Unit)?) {
        browserUiObserver = observer
        observer?.invoke()
    }

    fun clearBrowserUiObserver(observer: () -> Unit) {
        if (browserUiObserver === observer) browserUiObserver = null
    }

    fun browserUiState(): BrowserUiState {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Browser UI must be read on the main thread" }
        val tab = tabs[activeTabId]
        return BrowserUiState(
            url = tab?.url ?: "about:blank",
            title = tab?.title ?: "",
            tabCount = tabs.size.coerceAtLeast(1),
            canGoBack = tab?.let { canNavigate(it, -1) } ?: false,
            canGoForward = tab?.let { canNavigate(it, 1) } ?: false,
            loading = tab?.loading ?: false,
            progress = tab?.progress ?: 100,
        )
    }

    private fun notifyBrowserUiChanged() { browserUiObserver?.invoke() }

    private data class TouchGesture(
        val view: WebView,
        val downTime: Long,
        val scale: Double,
        var x: Float,
        var y: Float,
    )

    // Accessed only on the main thread. CommandLayer serializes gesture routes.
    private var touchGesture: TouchGesture? = null
    private val main = Handler(Looper.getMainLooper())
    private val tabs = LinkedHashMap<String, Tab>()
    private val tabCounter = AtomicInteger(0)
    // Main-thread capture epoch invalidates pixels if the visible tab/section
    // changes while PixelCopy is in flight.
    @Volatile private var captureEpoch = 0L
    // Excludes our own scroll events; changes on user touch/navigation/window changes.
    @Volatile private var captureContextEpoch = 0L
    // Main-thread writes, with a nonblocking relay admission snapshot.
    @Volatile private var activeTabId: String = "main"
        set(value) {
            if (field != value) { field = value; captureEpoch++; captureContextEpoch++ }
        }

    private class TargetTab(val id: String, val modeGeneration: Long) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<TargetTab>
    }

    override fun activeTabIdSnapshot(): String = activeTabId
    override fun captureRevisionSnapshot(): Long = captureEpoch

    override suspend fun <T> withTargetTab(tabId: String?, block: suspend () -> T): T =
        if (tabId == null) block() else withContext(TargetTab(tabId, state.modeGeneration.get())) { block() }
    private var container: FrameLayout? = null
    private var captureWindow: WeakReference<Window>? = null

    fun attachCaptureWindow(window: Window) { captureEpoch++; captureContextEpoch++; captureWindow = WeakReference(window) }
    fun detachCaptureWindow() { captureEpoch++; captureContextEpoch++; captureWindow = null }

    /** Called on the main thread when the native browser section changes. */
    fun invalidateVisibleCapture() { captureEpoch++; captureContextEpoch++ }
    private val consoleLog = ArrayDeque<Map<String, Any?>>()
    private val errorLog = ArrayDeque<Map<String, Any?>>()
    private val dialogLog = ArrayDeque<Map<String, Any?>>()
    private val downloads = ArrayDeque<Map<String, Any?>>()
    private val pendingPageLoads = ConcurrentHashMap<Pair<String, String>, CompletableDeferred<Boolean>>()
    private val privateRoutes = PrivateNetworkRoutes(100)
    private val cdpTransport = CdpInputTransport()
    private val cdpMutex = Mutex()
    private val http = SafeMediaTransfer.client()
    private val agentMediaLock = Any()
    private val agentMediaCalls = mutableSetOf<Call>()
    private val sessionRepository = BrowserSessionRepository(File(context.filesDir, "browser-session"), AndroidSessionKey())
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionWrites = Channel<SavedBrowserSession>(Channel.CONFLATED)
    private var tabsInitialized = false
    private var sessionWritesEnabled = true
    private var sessionKeyUnavailable = false
    private var recoveryOffer: List<RecoveryTab>? = null
    @Volatile private var sessionWriteFailed = false
    @Volatile private var webViewCookieFlushFailed = false
    private val cookieFlushMutex = Mutex()

    /**
     * Ask WebView to flush its own cookie store when the Activity backgrounds.
     * This does not read, copy, log, export, or put any cookie into our session
     * snapshots. flush() may block on disk I/O, so never call it on the UI thread.
     * A process killed before the background task finishes can still lose data.
     */
    fun flushWebViewCookiesAsync() {
        sessionScope.launch {
            cookieFlushMutex.withLock {
                webViewCookieFlushFailed = runCatching { CookieManager.getInstance().flush() }.isFailure
            }
        }
    }

    fun cookieFlushWarning(): Boolean = webViewCookieFlushFailed

    init {
        sessionScope.launch {
            for (snapshot in sessionWrites) {
                sessionWriteFailed = runCatching { sessionRepository.save(snapshot) }.isFailure
            }
        }
    }
    // Captured from the real WebView on the main thread for media requests.
    @Volatile private var webViewUserAgent: String? = null

    val config: GfConfig = GfConfig()

    // ---------------- tab management (main thread) ----------------

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    private suspend fun <T> onMainResult(block: () -> T): T {
        val hop = currentCoroutineContext()[RelayTraceContext]?.trace?.beginMainHop()
        return withContext(Dispatchers.Main) { hop?.entered(); block() }
    }

    fun attachContainer(frame: FrameLayout) {
        check(Looper.myLooper() == Looper.getMainLooper())
        container = frame
        initializeTabsIfNeeded()
        for ((id, tab) in tabs.toList()) {
            val parent = tab.webView.parent as? ViewGroup
            if (parent === frame && tab.webView.visibility != View.VISIBLE) {
                tab.webView.visibility = if (id == activeTabId) View.VISIBLE else View.GONE
            }
        }
        ensureActiveTabAttached()
    }

    fun detachContainer() {
        container = null
    }

    fun onActivityDestroyed() {
        container = null
        // WebViews must be destroyed on the main thread to release renderers.
        onMain {
            for (tab in tabs.values) runCatching { tab.webView.destroy() }
        }
    }

    private fun ensureActiveTabAttached() {
        val tab = tabs[activeTabId] ?: return
        state.url = tab.url
        state.title = tab.title
        state.tabCount = tabs.size
        val frame = container
        if (frame != null) {
            // A previously visible WebView must not cover the tab just selected.
            tabs.forEach { (id, item) ->
                if (item.webView.parent === frame) {
                    item.webView.visibility = if (id == activeTabId) View.VISIBLE else View.GONE
                }
            }
            if (tab.webView.parent !== frame) {
                (tab.webView.parent as? ViewGroup)?.removeView(tab.webView)
                frame.addView(
                    tab.webView,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                    ),
                )
            }
            tab.webView.visibility = View.VISIBLE
            tab.webView.bringToFront()
        }
        // Only the active restored tab is loaded. Other pages are not replayed.
        if (tab.lazyRestoredLoad) {
            tab.lazyRestoredLoad = false
            tab.pendingRestoredVisit = true
            tab.webView.loadUrl(tab.url)
        }
        // Refresh focus after tab switches; the insertion guard also checks synchronously.
        state.passwordFieldFocused = false
        notifyBrowserUiChanged()
    }

    private fun initializeTabsIfNeeded() {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (tabsInitialized) return
        tabsInitialized = true
        when (val loaded = sessionRepository.load()) {
            is BrowserSessionLoad.Restored -> {
                loaded.session.tabs.forEach { saved ->
                    val tab = createTabInternal(saved.id, saved.history[saved.index], null, loadImmediately = false)
                    tab.title = saved.title
                    tab.restoredHistory = saved.history.toMutableList()
                    tab.restoredIndex = saved.index
                    tab.lazyRestoredLoad = tab.url != "about:blank"
                    saved.id.removePrefix("tab-").toIntOrNull()?.let { tabCounter.set(maxOf(tabCounter.get(), it)) }
                }
                activeTabId = loaded.session.activeId
            }
            is BrowserSessionLoad.Recovery -> {
                // Do not overwrite the rescue list before the user chooses.
                sessionWritesEnabled = false
                recoveryOffer = loaded.tabs
                createTabInternal("main", "about:blank", "main", loadImmediately = true)
            }
            BrowserSessionLoad.Unavailable -> {
                // Preserve unreadable files/key state; never manufacture a replacement key.
                sessionWritesEnabled = false
                sessionKeyUnavailable = true
                recoveryOffer = emptyList()
                createTabInternal("main", "about:blank", "main", loadImmediately = true)
            }
            BrowserSessionLoad.Empty -> createTabInternal("main", "about:blank", "main", loadImmediately = true)
        }
        state.tabCount = tabs.size
    }

    /** null = no warning; empty = damaged or inaccessible with no recoverable list. */
    fun sessionRecoveryOffer(): List<RecoveryTab>? = recoveryOffer?.toList()

    /** Opens only addresses explicitly chosen by the user after corruption. */
    fun acceptSessionRecovery(selected: List<RecoveryTab>) {
        check(Looper.myLooper() == Looper.getMainLooper())
        val available = recoveryOffer ?: return
        val chosen = selected.filter { it in available }.take(tabLimit())
        recoveryOffer = null
        if (!sessionKeyUnavailable) sessionWritesEnabled = true
        if (chosen.isNotEmpty()) {
            tabs.values.forEach { (it.webView.parent as? ViewGroup)?.removeView(it.webView); it.webView.destroy() }
            tabs.clear()
            chosen.forEachIndexed { index, item ->
                val id = if (index == 0) "main" else newTabId()
                val tab = createTabInternal(id, item.url, null, loadImmediately = false)
                tab.title = item.title
                tab.restoredHistory = mutableListOf(item.url)
                tab.restoredIndex = 0
                tab.lazyRestoredLoad = item.url != "about:blank"
            }
            activeTabId = "main"
            ensureActiveTabAttached()
        }
        checkpointSession()
    }

    fun sessionStorageWarning(): Boolean = sessionKeyUnavailable || sessionWriteFailed

    /** Main-thread metadata capture; encrypted disk writes are ordered and asynchronous. */
    fun checkpointSession() {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { checkpointSession() }; return }
        if (!tabsInitialized || !sessionWritesEnabled || tabs.isEmpty()) return
        val saved = tabs.values.map { tab ->
            val virtual = tab.restoredHistory
            val history: List<String>
            val index: Int
            if (virtual != null && virtual.isNotEmpty()) {
                history = virtual.toList()
                index = tab.restoredIndex.coerceIn(history.indices)
            } else {
                val native = tab.webView.copyBackForwardList()
                if (native.size == 0 || native.currentIndex < 0) {
                    history = listOf(BrowserSessionCodec.safeUrl(tab.url) ?: "about:blank")
                    index = 0
                } else {
                    val start = (native.size - BrowserSessionCodec.MAX_HISTORY).coerceAtLeast(0)
                        .coerceAtMost(native.currentIndex)
                    val end = minOf(native.size, start + BrowserSessionCodec.MAX_HISTORY)
                    history = (start until end).map { position ->
                        BrowserSessionCodec.safeUrl(native.getItemAtIndex(position)?.url.orEmpty()) ?: "about:blank"
                    }
                    index = (native.currentIndex - start).coerceIn(history.indices)
                }
            }
            SavedBrowserTab(tab.id, tab.title, history, index)
        }
        sessionWrites.trySend(SavedBrowserSession(saved, activeTabId))
    }

    private fun canNavigate(tab: Tab, delta: Int): Boolean {
        val history = tab.restoredHistory
        return if (history == null) {
            if (delta < 0) tab.webView.canGoBack() else tab.webView.canGoForward()
        } else tab.restoredIndex + delta in history.indices
    }

    private fun navigateRestored(tab: Tab, delta: Int): Boolean {
        val history = tab.restoredHistory ?: return false
        val targetIndex = tab.restoredIndex + delta
        if (targetIndex !in history.indices) return false
        tab.restoredIndex = targetIndex
        tab.pendingRestoredVisit = true
        val desired = history[targetIndex]
        val native = tab.webView.copyBackForwardList()
        val nativeIndex = native.currentIndex + delta
        val nativeItem = if (nativeIndex in 0 until native.size) native.getItemAtIndex(nativeIndex) else null
        // Prefer the native item if it corresponds to our target, preserving
        // its in-process details; otherwise load only the selected saved URL.
        if (nativeItem != null && BrowserSessionCodec.safeUrl(nativeItem.url) == desired &&
            (if (delta < 0) tab.webView.canGoBack() else tab.webView.canGoForward())) {
            if (delta < 0) tab.webView.goBack() else tab.webView.goForward()
        } else tab.webView.loadUrl(desired)
        checkpointSession()
        notifyBrowserUiChanged()
        return true
    }

    private fun recordRestoredVisit(tab: Tab, rawUrl: String, isReload: Boolean) {
        val history = tab.restoredHistory ?: return
        val url = BrowserSessionCodec.safeUrl(rawUrl) ?: "about:blank"
        if (tab.pendingRestoredVisit || isReload) {
            history[tab.restoredIndex] = url
            tab.pendingRestoredVisit = false
        } else if (history[tab.restoredIndex] != url) {
            while (history.lastIndex > tab.restoredIndex) history.removeAt(history.lastIndex)
            history.add(url)
            if (history.size > BrowserSessionCodec.MAX_HISTORY) history.removeAt(0)
            tab.restoredIndex = history.lastIndex
        }
    }

    private fun createTabInternal(id: String, url: String, name: String?, loadImmediately: Boolean): Tab {
        val webView = buildWebView(id)
        val tab = Tab(id = id, webView = webView, name = name, url = url)
        tabs[id] = tab
        if (loadImmediately && url.isNotBlank() && url != "about:blank") {
            webView.loadUrl(url)
        } else if (url == "about:blank") {
            webView.loadUrl("about:blank")
        }
        return tab
    }

    private fun newTabId(): String = "tab-" + tabCounter.incrementAndGet()

    private fun buildWebView(tabId: String): WebView {
        val webView = WebView(context)
        webView.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        )
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadsImagesAutomatically = true
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            setSupportZoom(true)
            allowFileAccess = false
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
            // Leave the system WebView user agent untouched; no device impersonation.
            textZoom = 100
        }
        webViewUserAgent = webView.settings.userAgentString
        webView.setOnScrollChangeListener { _, _, _, _, _ -> if (tabId == activeTabId) captureEpoch++ }
        webView.setOnTouchListener { _, event ->
            if (tabId == activeTabId && event.actionMasked == MotionEvent.ACTION_DOWN) { captureEpoch++; captureContextEpoch++ }
            false
        }
        webView.setBackgroundColor(Color.WHITE)
        webView.setDownloadListener(DownloadListener { url, _, contentDisposition, mimetype, _ ->
            runCatching {
                val filename = guessFilename(url, contentDisposition)
                Thread {
                    runCatching { downloadMediaSync(url, 52_428_800L, filename) }
                }.start()
            }
        })
        configureBridge(webView)
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): android.webkit.WebResourceResponse? {
                privateRoutes.record(request.url.toString(), request.method, request.isForMainFrame)
                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                return uri.scheme != "http" && uri.scheme != "https" && uri.scheme != "about"
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                val tab = tabs[tabId] ?: return
                if (tabId == activeTabId && tab.url != url) { captureEpoch++; captureContextEpoch++ }
                tab.url = url
                if (tabId == activeTabId) state.url = url
                recordRestoredVisit(tab, url, isReload)
                checkpointSession()
                if (tabId == activeTabId) notifyBrowserUiChanged()
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                if (tabId == activeTabId) { captureEpoch++; captureContextEpoch++ }
                val tab = tabs[tabId] ?: return
                tab.url = url
                tab.loading = true
                tab.progress = 0
                if (tabId == activeTabId) {
                    state.url = url
                    state.passwordFieldFocused = false
                    notifyBrowserUiChanged()
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                val tab = tabs[tabId] ?: return
                tab.url = url
                tab.loading = false
                tab.progress = 100
                if (tab.pendingRestoredVisit) recordRestoredVisit(tab, url, isReload = true)
                checkpointSession()
                if (tabId == activeTabId) notifyBrowserUiChanged()
                view.evaluateJavascript("document.title") { title ->
                    if (tabs[tabId] !== tab || view.url != url) return@evaluateJavascript
                    val clean = title?.trim('"') ?: ""
                    tab.title = clean
                    checkpointSession()
                    if (tabId == activeTabId) {
                        state.url = url
                        state.title = clean
                        state.tabCount = tabs.size
                        notifyBrowserUiChanged()
                    }
                }
                pendingPageLoads.remove(tabId to url)?.complete(true)
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                if (request.isForMainFrame) {
                    errorLog.addLast(
                        mapOf(
                            "at_ms" to System.currentTimeMillis(),
                            "url" to request.url.toString(),
                            "error" to (error.description?.toString() ?: "load_error"),
                        )
                    )
                    trim(errorLog, 300)
                }
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                val tab = tabs[tabId] ?: return
                tab.progress = newProgress.coerceIn(0, 100)
                tab.loading = newProgress < 100
                if (tabId == activeTabId) notifyBrowserUiChanged()
            }

            override fun onReceivedTitle(view: WebView, title: String?) {
                val tab = tabs[tabId] ?: return
                tab.title = title.orEmpty()
                checkpointSession()
                if (tabId == activeTabId) {
                    state.title = tab.title
                    notifyBrowserUiChanged()
                }
            }

            override fun onConsoleMessage(message: android.webkit.ConsoleMessage): Boolean {
                consoleLog.addLast(
                    mapOf(
                        "at_ms" to System.currentTimeMillis(),
                        "level" to message.messageLevel().name.lowercase(),
                        "text" to (message.message() ?: "").take(600),
                        "line" to message.lineNumber(),
                        "source" to message.sourceId(),
                    )
                )
                trim(consoleLog, 500)
                return true
            }

            override fun onJsAlert(view: WebView, url: String?, message: String?, result: android.webkit.JsResult?): Boolean {
                dialogLog.addLast(mapOf("at_ms" to System.currentTimeMillis(), "type" to "alert", "message" to (message ?: ""), "url" to (url ?: "")))
                trim(dialogLog, 200)
                result?.confirm()
                return true
            }

            override fun onJsConfirm(view: WebView, url: String?, message: String?, result: android.webkit.JsResult?): Boolean {
                dialogLog.addLast(mapOf("at_ms" to System.currentTimeMillis(), "type" to "confirm", "message" to (message ?: ""), "url" to (url ?: "")))
                trim(dialogLog, 200)
                result?.confirm()
                return true
            }

            override fun onJsPrompt(view: WebView, url: String?, message: String?, defaultValue: String?, result: android.webkit.JsPromptResult?): Boolean {
                dialogLog.addLast(mapOf("at_ms" to System.currentTimeMillis(), "type" to "prompt", "message" to (message ?: ""), "url" to (url ?: "")))
                trim(dialogLog, 200)
                result?.confirm(defaultValue ?: "")
                return true
            }
        }
        return webView
    }

    private fun trim(deque: ArrayDeque<Map<String, Any?>>, limit: Int) {
        while (deque.size > limit) deque.removeFirst()
    }

    private fun activeTab(): Tab {
        if (Looper.myLooper() != Looper.getMainLooper()) return runBlocking { onMainResult { activeTab() } }
        initializeTabsIfNeeded()
        val current = tabs[activeTabId] ?: createTabInternal("main", "about:blank", "main", true)
        if (current.lazyRestoredLoad) ensureActiveTabAttached()
        return current
    }

    /** Resolve a bound tab on the WebView thread; never fall back to another tab. */
    private suspend fun selectedTab(): Tab {
        val target = currentCoroutineContext()[TargetTab]?.id
        return onMainResult {
            if (target == null || target == activeTabId) return@onMainResult activeTab()
            initializeTabsIfNeeded()
            val tab = tabs[target] ?: throw ApiError.notFound("Target tab not found.", "tab_not_found")
            if (tab.lazyRestoredLoad) throw ApiError(409, "conflict", "The background tab must be opened before use.", "tab_not_loaded")
            tab
        }
    }

    // Rechecked immediately before every agent insertion, not only at page load.
    // This is a typing guard, not a guarantee that screenshots or arbitrary scripts
    // cannot reveal information already displayed on a page.
    private val credentialDetectorJs = """
        function gfIsCredential(el) {
          if (!el || !el.tagName) return false;
          var tag = String(el.tagName).toLowerCase();
          // A cross-origin frame cannot be inspected safely from this document.
          if (tag === 'iframe' || tag === 'frame') return true;
          if (tag !== 'input' && tag !== 'textarea' && !el.isContentEditable) return false;
          var type = String(el.type || '').toLowerCase();
          var meta = [el.name, el.id, el.autocomplete, el.getAttribute('aria-label'),
                      el.getAttribute('placeholder')].join(' ').toLowerCase();
          return /^(password|email|tel)$/.test(type) ||
            /otp|one[-_ ]*time|verification[-_ ]*code|authentication[-_ ]*code|password|passcode|username|user[-_ ]*name|login|e[-_ ]?mail|phone/.test(meta);
        }
    """.trimIndent()

    override suspend fun credentialFieldFocused(): Boolean {
        val script = "(function(){ $credentialDetectorJs; return gfIsCredential(document.activeElement); })()"
        return try {
            evaluate(script) as? Boolean ?: true
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            true // Cannot verify: do not inject input.
        }
    }

    /** Re-register before next navigation; removed listeners fail closed immediately. */
    fun refreshBridgeConfiguration() {
        onMain { tabs.values.forEach { configureBridge(it.webView) } }
    }

    private fun configureBridge(view: WebView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        runCatching { WebViewCompat.removeWebMessageListener(view, "GFBridge") }
        val origins = (context.applicationContext as? GfApp)?.bridgeOrigins() ?: emptySet()
        if (origins.isEmpty()) return
        val limiter = RateLimiter(30, 10.0)
        val listener = WebViewCompat.WebMessageListener { sender, message, source, isMainFrame, _ ->
            val sourceOrigin = OriginPolicy.originOf(source.toString())
            val allowed = (context.applicationContext as? GfApp)?.bridgeOrigins() ?: emptySet()
            if (isMainFrame && sourceOrigin != null && sourceOrigin in allowed &&
                sourceOrigin == OriginPolicy.originOf(sender.url ?: "") && limiter.check(System.currentTimeMillis()).allowed) {
                val payload = message.data
                if (payload != null && BridgeMessagePolicy.accepts(payload)) {
                    val path = sender.url.orEmpty().lowercase()
                    val title = sender.title.orEmpty().lowercase()
                    val sensitiveName = Regex("login|log-in|sign[-_]?in|2fa|two[-_]?factor|checkpoint|challenge|captcha|verify")
                    if (!sensitiveName.containsMatchIn(path) && !sensitiveName.containsMatchIn(title)) {
                        // Reject pages containing a login, password, OTP, or CAPTCHA widget.
                        sender.evaluateJavascript("""
                            (function(){try {
                              var selectors = 'input[type=password],input[autocomplete=username],input[autocomplete=one-time-code],input[name*=otp i],input[id*=otp i],input[name*=login i],iframe[src*=captcha i],[class*=captcha i],[id*=captcha i]';
                              var text = (document.body && document.body.innerText || '').slice(0,10000).toLowerCase();
                              return !!document.querySelector(selectors) || /sign in|log in|two.factor|captcha|verify you are human/.test(text);
                            } catch(e) {return true;}})()
                        """.trimIndent()) { sensitive ->
                            // Navigation, policy, and DOM are checked again before accepting.
                            val stillAllowed = (context.applicationContext as? GfApp)?.bridgeOrigins()?.contains(sourceOrigin) == true
                            if (sensitive == "false" && stillAllowed && OriginPolicy.originOf(sender.url ?: "") == sourceOrigin) {
                                val json = JSONObject(payload)
                                if (json.optString("type") == "error") {
                                    // Treat page data as untrusted; never persist its message or URL.
                                    errorLog.addLast(mapOf("at_ms" to System.currentTimeMillis(), "error" to "page_reported_error"))
                                    trim(errorLog, 300)
                                }
                                // A page-supplied focus event never alters security state.
                            }
                        }
                    }
                }
            }
        }
        // Some WebViews don't support the feature or rule: leave no legacy fallback.
        runCatching { WebViewCompat.addWebMessageListener(view, "GFBridge", origins, listener) }
    }

    // ---------------- EngineBridge: evaluate ----------------

    override suspend fun evaluate(expression: String): Any? {
        val tab = selectedTab()
        return decodeJsResult(evalRaw(tab.webView, expression))
    }

    private suspend fun evalRaw(webView: WebView, expression: String): String? = awaitWebViewScript(webView, expression, false)

    /** Check pause/GF mode on the WebView thread immediately before each input script. */
    private suspend fun evalAgentInput(webView: WebView, expression: String): String? = awaitWebViewScript(webView, expression, true)

    /** Do not post a capture scroll after a mode or visible-view change. */
    private suspend fun evalCaptureMutation(webView: WebView, expression: String, contextEpoch: Long, restoration: Boolean = false): String? {
        // Restoration is allowed after PAUSE/OFF, but an additional scroll is not.
        val modeGuard = if (restoration) null else currentCoroutineContext()[TargetTab]?.modeGeneration
        return awaitWebViewScript(webView, expression, false, contextEpoch, modeGuard)
    }

    private suspend fun awaitWebViewScript(webView: WebView, expression: String, agentInput: Boolean,
        captureGuard: Long? = null, captureModeGuard: Long? = null): String? {
        currentCoroutineContext().ensureActive()
        val inputGeneration = if (agentInput) currentCoroutineContext()[TargetTab]?.modeGeneration else null
        try {
            return withTimeout(config.evalTimeoutMs) {
                val deferred = CompletableDeferred<String?>()
                val hop = currentCoroutineContext()[RelayTraceContext]?.trace?.beginMainHop()
                onMain {
                    hop?.entered()
                    if (!deferred.isActive) return@onMain
                    when {
                        captureGuard != null && (captureContextEpoch != captureGuard || tabs[activeTabId]?.webView !== webView ||
                            !webView.isShown || !webView.isAttachedToWindow ||
                            (captureModeGuard != null && state.modeGeneration.get() != captureModeGuard)) -> deferred.completeExceptionally(
                                ApiError(503, "unavailable", "The visible browser or agent mode changed during capture.", "screenshot_interrupted"))
                        agentInput && inputGeneration != null && state.modeGeneration.get() != inputGeneration -> deferred.completeExceptionally(
                            ApiError.unavailable("Agent mode changed; input stopped."))
                        agentInput && !state.gfMode -> deferred.completeExceptionally(ApiError.unavailable("GF Mode is OFF; input stopped."))
                        agentInput && state.paused -> deferred.completeExceptionally(ApiError.paused())
                        agentInput && tabs[activeTabId]?.webView !== webView -> deferred.completeExceptionally(ApiError.unavailable("Active tab changed; input stopped."))
                        else -> runCatching {
                            webView.evaluateJavascript(expression) { value -> deferred.complete(value) }
                        }.onFailure { deferred.completeExceptionally(it) }
                    }
                }
                try { deferred.await() } finally { if (!deferred.isCompleted) deferred.cancel() }
            }
        } catch (error: TimeoutCancellationException) {
            // Propagate a parent cancellation; only convert our own elapsed timeout.
            currentCoroutineContext().ensureActive()
            throw ApiError(503, "unavailable", "WebView script timed out and may have run; do not retry automatically.", "result_unknown")
        }
    }

    private fun decodeJsResult(raw: String?): Any? {
        if (raw == null || raw == "null" || raw.isEmpty()) return null
        val trimmed = raw.trim()
        if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return runCatching { JSONArray("[" + trimmed + "]").getString(0) }.getOrElse { trimmed.trim('"') }
        }
        return when (trimmed) {
            "true" -> true
            "false" -> false
            "undefined" -> null
            else -> trimmed.toLongOrNull() ?: trimmed.toDoubleOrNull() ?: raw
        }
    }

    // ---------------- EngineBridge: navigation ----------------

    override suspend fun goto(url: String, waitFor: String, timeoutMs: Int): Map<String, Any?> {
        val tab = selectedTab()
        val deferred = CompletableDeferred<Boolean>()
        val pendingKey = tab.id to url
        pendingPageLoads[pendingKey] = deferred
        onMain { if (deferred.isActive) tab.webView.loadUrl(url) }
        val loaded = try { withTimeout(timeoutMs.toLong()) { deferred.await() } }
        catch (timeout: TimeoutCancellationException) { currentCoroutineContext().ensureActive(); false }
        finally { pendingPageLoads.remove(pendingKey, deferred); if (!deferred.isCompleted) deferred.cancel() }
        if (waitFor == "networkidle") {
            // Best-effort settle: wait for document.readyState === 'complete' a couple times.
            repeat(4) {
                val ready = runCatching { evaluate("document.readyState") }.getOrNull()
                if (ready == "complete") return@repeat
                kotlinx.coroutines.delay(250)
            }
        }
        val title = runCatching { evaluate("document.title") }.getOrNull()?.toString() ?: ""
        val finalUrl = runCatching { evaluate("location.href") }.getOrNull()?.toString() ?: url
        currentCoroutineContext().ensureActive()
        onMainResult {
            tab.url = finalUrl
            tab.title = title
            if (tab.id == activeTabId) { state.url = finalUrl; state.title = title }
        }
        return linkedMapOf("url" to finalUrl, "status" to if (loaded) 200 else 0, "title" to title, "loaded" to loaded)
    }

    override suspend fun back(): Map<String, Any?> {
        val tab = selectedTab()
        val moved = onMainResult {
            if (tab.restoredHistory != null) navigateRestored(tab, -1)
            else if (tab.webView.canGoBack()) {
                tab.webView.goBack()
                true
            } else false
        }
        kotlinx.coroutines.delay(350)
        return currentPageInfo(moved)
    }

    override suspend fun forward(): Map<String, Any?> {
        val tab = selectedTab()
        val moved = onMainResult {
            if (tab.restoredHistory != null) navigateRestored(tab, 1)
            else if (tab.webView.canGoForward()) {
                tab.webView.goForward()
                true
            } else false
        }
        kotlinx.coroutines.delay(350)
        return currentPageInfo(moved)
    }

    override suspend fun reload(): Map<String, Any?> {
        val tab = selectedTab()
        onMain { tab.webView.reload() }
        kotlinx.coroutines.delay(350)
        return currentPageInfo(true)
    }

    override suspend fun stop(): Map<String, Any?> {
        val tab = selectedTab()
        onMain {
            tab.webView.stopLoading()
            tab.loading = false
            if (tab.id == activeTabId) notifyBrowserUiChanged()
        }
        return currentPageInfo(false)
    }

    private suspend fun currentPageInfo(moved: Boolean): Map<String, Any?> {
        val tab = selectedTab()
        val url = runCatching { evaluate("location.href") }.getOrNull()?.toString() ?: tab.url
        val title = runCatching { evaluate("document.title") }.getOrNull()?.toString() ?: tab.title
        currentCoroutineContext().ensureActive()
        onMainResult { if (tab.id == activeTabId) { state.url = url; state.title = title } }
        return linkedMapOf("url" to url, "status" to if (moved) 200 else 0, "title" to title)
    }

    // ---------------- EngineBridge: input ----------------

    override suspend fun click(selector: String?, x: Double?, y: Double?, frame: String?) {
        if (selector != null) {
            val raw = evalAgentInput(selectedTab().webView, SnapshotScripts.clickSelector(selector))
            val json = runCatching { JSONObject(decodeJsResult(raw)?.toString() ?: "{}") }.getOrDefault(JSONObject())
            if (!json.optBoolean("ok", false)) {
                // Fallback: scroll into view then tap the centre via real touch events.
                val box = elementBox(selector) ?: throw ApiError.notFound("Element not found: $selector")
                val page = viewport()
                val deviceBox = cssToDevicePoint(
                    (box["x"] ?: 0.0) + (box["width"] ?: 0.0) / 2.0,
                    (box["y"] ?: 0.0) + (box["height"] ?: 0.0) / 2.0,
                    page,
                )
                tap(deviceBox.first, deviceBox.second)
            }
        } else if (x != null && y != null) {
            val deviceBox = cssToDevicePoint(x, y, viewport())
            tap(deviceBox.first, deviceBox.second)
        }
    }

    private suspend fun tap(deviceX: Double, deviceY: Double) {
        val tab = selectedTab()
        val gesture = onMainResult {
            requireTouchAvailable(tab.webView)
            cancelTouchOnMain()
            TouchGesture(tab.webView, SystemClockCompat.now(), 1.0, deviceX.toFloat(), deviceY.toFloat()).also {
                touchGesture = it
                try { emitTouchOnMain(it, MotionEvent.ACTION_DOWN) } catch (error: Exception) {
                    touchGesture = null
                    throw error
                }
            }
        }
        var pointerDown = true
        try {
            kotlinx.coroutines.delay(60)
            onMainResult {
                requireTouchAvailable(gesture.view)
                if (touchGesture !== gesture) throw ApiError.unavailable("The touch gesture is no longer active.")
                emitTouchOnMain(gesture, MotionEvent.ACTION_UP)
                touchGesture = null
            }
            pointerDown = false
        } finally {
            if (pointerDown) withContext(NonCancellable) { onMainResult { if (touchGesture === gesture) cancelTouchOnMain() } }
        }
    }

    override suspend fun doubleClick(x: Double, y: Double) {
        tap(x, y)
        kotlinx.coroutines.delay(120)
        tap(x, y)
    }

    override suspend fun typeText(selector: String, text: String, perKeyDelayMs: Long, clear: Boolean) {
        val tab = selectedTab()
        val focusScript = """
            (function () {
              ${credentialDetectorJs}
              var el;
              try { el = document.querySelector(${SnapshotScripts.jsonString(selector)}); } catch (e) { return 'selector-invalid'; }
              if (!el) return 'missing';
              if (gfIsCredential(document.activeElement) || gfIsCredential(el)) return 'credential';
              if (el.disabled || el.readOnly || el.getAttribute('aria-disabled') === 'true') return 'disabled';
              if (!el.isContentEditable && (!('value' in el) || /^(button|submit|reset|checkbox|radio|file|image|range|color|hidden)$/i.test(el.type || ''))) return 'unsupported-target';
              el.scrollIntoView({ block: 'center' });
              var r = el.getBoundingClientRect(), style = getComputedStyle(el);
              if (!r.width || !r.height || style.visibility === 'hidden' || style.display === 'none') return 'not-visible';
              el.focus();
              if (document.activeElement !== el && !(el.isContentEditable && el.contains(document.activeElement))) return 'focus-failed';
              if (${clear}) {
                // Do not overwrite textContent: rich editors such as ProseMirror
                // own their DOM and must observe the browser's editing command.
                try {
                  if (el.isContentEditable) {
                    var selection = window.getSelection(), range = document.createRange();
                    range.selectNodeContents(el); selection.removeAllRanges(); selection.addRange(range);
                    if (el.textContent && !document.execCommand('delete', false)) return 'clear-failed';
                  } else if (typeof el.select === 'function' && 'value' in el) {
                    el.select();
                    if (el.value && !document.execCommand('delete', false)) return 'clear-failed';
                  } else { return 'unsupported-target'; }
                } catch (e) { return 'clear-failed'; }
              }
              return 'ok';
            })()
        """.trimIndent()
        when (decodeJsResult(evalAgentInput(tab.webView, focusScript))) {
            "missing" -> throw ApiError.notFound("The target element was not found.", "target_not_found")
            "selector-invalid" -> throw ApiError(400, "bad_request", "The selector is invalid.", "selector_invalid")
            "credential" -> throw ApiError.forbidden("Credential field focused or targeted.", "credential_field_focused")
            "disabled" -> throw ApiError(409, "conflict", "The target is disabled or read-only.", "target_disabled")
            "not-visible" -> throw ApiError(409, "conflict", "The target is not visible.", "target_not_interactable")
            "focus-failed" -> throw ApiError(409, "conflict", "The target could not be focused.", "target_focus_failed")
            "ok" -> Unit
            "unsupported-target" -> throw ApiError(400, "bad_request", "The target is not an editable field.", "target_not_editable")
            "clear-failed" -> throw ApiError(502, "upstream_error", "The target could not be cleared.", "input_clear_failed")
            else -> throw ApiError(502, "upstream_error", "Could not verify the target input field.", "target_inspection_failed")
        }
        if (clear) kotlinx.coroutines.delay(20) // allow editor mutation observers to reconcile
        if (perKeyDelayMs <= 0) {
            insertTextChecked(tab.webView, selector, text)
            return
        }
        for (codePoint in text.codePoints().toArray()) {
            insertTextChecked(tab.webView, selector, String(Character.toChars(codePoint)))
            kotlinx.coroutines.delay(perKeyDelayMs)
        }
    }

    private suspend fun insertTextChecked(webView: WebView, selector: String, value: String) {
        when (decodeJsResult(evalAgentInput(webView, insertScript(selector, value)))) {
            "credential" -> throw ApiError.forbidden("Credential field focused or targeted.", "credential_field_focused")
            "focus-lost" -> throw ApiError(409, "conflict", "The target lost focus; input stopped.", "target_focus_lost")
            "disabled" -> throw ApiError(409, "conflict", "The target became disabled; input stopped.", "target_disabled")
            "ok" -> Unit
            else -> throw ApiError(502, "upstream_error", "The target input was no longer available.", "input_insert_failed")
        }
    }

    private fun insertScript(selector: String, value: String): String = """
        (function (ch) {
          ${credentialDetectorJs}
          var el;
          try { el = document.querySelector(${SnapshotScripts.jsonString(selector)}); } catch (e) { return 'focus-lost'; }
          if (!el || (document.activeElement !== el && !(el.isContentEditable && el.contains(document.activeElement)))) return 'focus-lost';
          if (el.disabled || el.readOnly || el.getAttribute('aria-disabled') === 'true') return 'disabled';
          if (gfIsCredential(el) || gfIsCredential(document.activeElement)) return 'credential';
          var inserted = false;
          try {
            if (document.activeElement === el || (el.isContentEditable && el.contains(document.activeElement))) { inserted = document.execCommand('insertText', false, ch); }
          } catch (e) { inserted = false; }
          if (!inserted && el.isContentEditable) return 'insert-failed';
          if (!inserted) {
            if (!('value' in el)) return 'no-target';
            try {
              var before = String(el.value || ''), start = el.selectionStart, end = el.selectionEnd;
              var expected = typeof start === 'number' && typeof end === 'number'
                ? before.slice(0, start) + ch + before.slice(end) : before + ch;
              el.value = expected;
              if (el.value !== expected) return 'insert-failed';
              if (typeof start === 'number' && typeof el.setSelectionRange === 'function')
                el.setSelectionRange(start + ch.length, start + ch.length);
              el.dispatchEvent(new Event('input', { bubbles: true }));
            } catch (e) { return 'insert-failed'; }
          }
          return 'ok';
        })(${SnapshotScripts.jsonString(value)})
    """.trimIndent()

    override suspend fun select(selector: String, values: List<String>): List<String> {
        val raw = evalAgentInput(selectedTab().webView, """
            (function () {
              var el = document.querySelector(${SnapshotScripts.jsonString(selector)});
              if (!el) return JSON.stringify({ error: 'not_found' });
              var wanted = ${JSONArray(values).toString()};
              if (el.multiple) {
                for (var i = 0; i < el.options.length; i++) {
                  el.options[i].selected = wanted.indexOf(el.options[i].value) >= 0;
                }
              } else if (el.options.length > 0) {
                for (var j = 0; j < el.options.length; j++) {
                  if (el.options[j].value === wanted[0]) { el.selectedIndex = j; break; }
                }
              }
              el.dispatchEvent(new Event('change', { bubbles: true }));
              return JSON.stringify({ selected: wanted, value: el.value });
            })()
        """.trimIndent())
        val json = runCatching { JSONObject(decodeJsResult(raw)?.toString() ?: "{}") }.getOrDefault(JSONObject())
        if (json.has("error")) throw ApiError.notFound("Element not found: $selector")
        val selected = ArrayList<String>()
        val array = json.optJSONArray("selected")
        if (array != null) for (index in 0 until array.length()) selected += array.optString(index)
        return selected
    }

    override suspend fun check(selector: String, checked: Boolean) {
        val raw = evalAgentInput(selectedTab().webView, """
            (function () {
              var el = document.querySelector(${SnapshotScripts.jsonString(selector)});
              if (!el) return 'missing';
              el.checked = ${checked};
              el.dispatchEvent(new Event('input', { bubbles: true }));
              el.dispatchEvent(new Event('change', { bubbles: true }));
              return 'ok';
            })()
        """.trimIndent())
        if (raw?.contains("missing") == true) throw ApiError.notFound("Element not found: $selector")
    }

    override suspend fun hover(selector: String) {
        val raw = evalAgentInput(selectedTab().webView, """
            (function () {
              var el = document.querySelector(${SnapshotScripts.jsonString(selector)});
              if (!el) return 'missing';
              el.scrollIntoView({ block: 'center' });
              el.dispatchEvent(new MouseEvent('mouseover', { bubbles: true, cancelable: true }));
              el.dispatchEvent(new MouseEvent('mouseenter', { bubbles: true, cancelable: true }));
              return 'ok';
            })()
        """.trimIndent())
        if (raw?.contains("missing") == true) throw ApiError.notFound("Element not found: $selector")
    }

    override suspend fun scroll(dy: Double, dx: Double, smooth: Boolean): Map<String, Any?> {
        val body = SnapshotScripts.scrollBy()
        val raw = evalAgentInput(selectedTab().webView, "($body)($dy, $dx, ${if (smooth) "true" else "false"})")
        val json = runCatching { JSONObject(decodeJsResult(raw)?.toString() ?: "{}") }.getOrDefault(JSONObject())
        return linkedMapOf("x" to json.optDouble("x", 0.0), "y" to json.optDouble("y", 0.0))
    }

    override suspend fun pressKey(key: String): String {
        val tab = selectedTab()
        val app = context.applicationContext as? GfApp
        if (app?.cdpInputEnabled() == true) {
            pressKeyCdp(tab.webView, key)
            return "cdp"
        }
        // Safe default: native KeyEvents, without opening WebView debugging.
        val codes = mapOf(
            "Enter" to KeyEvent.KEYCODE_ENTER, "Tab" to KeyEvent.KEYCODE_TAB,
            "Escape" to KeyEvent.KEYCODE_ESCAPE, "Backspace" to KeyEvent.KEYCODE_DEL,
            "Delete" to KeyEvent.KEYCODE_FORWARD_DEL, "ArrowDown" to KeyEvent.KEYCODE_DPAD_DOWN,
            "ArrowUp" to KeyEvent.KEYCODE_DPAD_UP, "ArrowLeft" to KeyEvent.KEYCODE_DPAD_LEFT,
            "ArrowRight" to KeyEvent.KEYCODE_DPAD_RIGHT, " " to KeyEvent.KEYCODE_SPACE,
        )
        val now = android.os.SystemClock.uptimeMillis()
        val events = codes[key]?.let { code ->
            arrayOf(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0), KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
        } ?: if (key.length == 1) KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(key.toCharArray()) else null
        if (events == null) throw ApiError.badRequest("Unsupported key.")
        onMainResult {
            if (!state.gfMode || state.paused || !tab.webView.isShown || activeTab().webView !== tab.webView || !tab.webView.requestFocus()) {
                throw ApiError.unavailable("The active browser is not available for keyboard input.")
            }
            events.forEach { tab.webView.dispatchKeyEvent(it) }
        }
        return "android-keyevent"
    }

    /** Called when GF is disabled or the explicit CDP opt-in is revoked. */
    fun disableCdpInputNow() {
        cdpTransport.revoke()
        onMain { WebView.setWebContentsDebuggingEnabled(false) }
    }

    /** Best-effort cancellation of agent media I/O; normal human downloads are separate. */
    fun stopAgentWorkNow() {
        disableCdpInputNow()
        val calls = synchronized(agentMediaLock) { agentMediaCalls.toList().also { agentMediaCalls.clear() } }
        calls.forEach { call -> Thread({ call.cancel() }, "gf-media-cancel").apply { isDaemon = true }.start() }
    }

    private data class CdpKey(val code: String, val virtualKey: Int, val text: String? = null, val modifiers: Int = 0)

    private fun cdpKey(key: String): CdpKey {
        val known = mapOf(
            "Enter" to CdpKey("Enter", 13, "\r"), "Tab" to CdpKey("Tab", 9),
            "Escape" to CdpKey("Escape", 27), "Backspace" to CdpKey("Backspace", 8),
            "Delete" to CdpKey("Delete", 46), "ArrowDown" to CdpKey("ArrowDown", 40),
            "ArrowUp" to CdpKey("ArrowUp", 38), "ArrowLeft" to CdpKey("ArrowLeft", 37),
            "ArrowRight" to CdpKey("ArrowRight", 39), " " to CdpKey("Space", 32, " "),
        )
        known[key]?.let { return it }
        if (key.length == 1 && key[0] in 'a'..'z') return CdpKey("Key${key.uppercase()}", key[0].uppercaseChar().code, key)
        if (key.length == 1 && key[0] in 'A'..'Z') return CdpKey("Key$key", key[0].code, key, modifiers = 8)
        if (key.length == 1 && key[0] in '0'..'9') return CdpKey("Digit$key", key[0].code, key)
        throw ApiError.badRequest("Unsupported CDP key; use type for text.")
    }

    /**
     * A per-operation random marker identifies the actual active WebView even
     * when multiple tabs have the same URL. No URL or CDP data is logged.
     * The page-global debugging switch is always turned off in finally.
     */
    private suspend fun pressKeyCdp(webView: WebView, key: String) = cdpMutex.withLock {
        val spec = cdpKey(key)
        val app = context.applicationContext as? GfApp ?: throw ApiError.unavailable("CDP input is unavailable.")
        val lease = cdpTransport.lease()
        val marker = "__gf_cdp_" + UUID.randomUUID().toString().replace("-", "")
        val markerJson = SnapshotScripts.jsonString(marker)
        // Independently turn debugging off even if an I/O worker stalls. A stale
        // watchdog cannot revoke a later operation's lease.
        val watchdog = Runnable {
            if (cdpTransport.revoke(lease)) WebView.setWebContentsDebuggingEnabled(false)
        }
        var selected: CdpInputTransport.Session? = null
        var stage = "setup"
        fun allowedOnMain(): Boolean = state.gfMode && !state.paused && app.cdpInputEnabled() &&
            webView.isShown && activeTab().webView === webView
        try {
            onMainResult {
                cdpTransport.check(lease)
                if (!allowedOnMain() || !webView.requestFocus()) {
                    throw ApiError.unavailable("CDP input requires explicit opt-in and the visible active browser.")
                }
            }
            // Mark the target before opening process-wide debugging.
            val installed = withTimeout(3_000) {
                decodeJsResult(evalRaw(webView, "(function(){window[$markerJson]=true;return window[$markerJson]===true;})()"))
            }
            if (installed != true) throw ApiError.unavailable("Could not identify the visible browser target.")
            onMainResult {
                cdpTransport.check(lease)
                if (!allowedOnMain()) throw ApiError.unavailable("CDP input was revoked before it started.")
                if (!main.postDelayed(watchdog, 8_000)) throw ApiError.unavailable("Could not schedule the CDP safety watchdog.")
                WebView.setWebContentsDebuggingEnabled(true)
            }
            withTimeout(8_000) {
                stage = "discovery"
                var targets: List<String>? = null
                for (attempt in 0 until 12) {
                    cdpTransport.check(lease)
                    targets = try {
                        withContext(Dispatchers.IO) { cdpTransport.targets(lease) }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    if (!targets.isNullOrEmpty()) break
                    kotlinx.coroutines.delay(100) // discovery only; no input action has been sent
                }
                val candidates = targets ?: throw ApiError.unavailable("The local WebView DevTools target is unavailable.")
                stage = "target verification"
                withContext(Dispatchers.IO) {
                    for (target in candidates) {
                        cdpTransport.check(lease)
                        val candidate = cdpTransport.attach(lease, target)
                        try {
                            val result = candidate.call("Runtime.evaluate", JSONObject().put("expression", "window[$markerJson]===true").put("returnByValue", true))
                            val matches = result.optJSONObject("result")?.optBoolean("value", false) == true
                            if (matches) {
                                if (selected != null) throw java.io.IOException("Ambiguous target")
                                selected = candidate
                            } else candidate.close()
                        } catch (error: Exception) {
                            candidate.close()
                            throw error
                        }
                    }
                    val session = selected ?: throw java.io.IOException("Active target not found")
                    if (credentialFieldFocused()) throw ApiError.forbidden("Input was blocked because a sensitive field is focused.", "credential_field_focused")
                    val safe = onMainResult { allowedOnMain() }
                    if (!safe) throw ApiError.unavailable("CDP input was revoked before dispatch.")
                    cdpTransport.check(lease)
                    val params = JSONObject().put("type", "keyDown").put("key", key).put("code", spec.code)
                        .put("windowsVirtualKeyCode", spec.virtualKey).put("nativeVirtualKeyCode", spec.virtualKey).put("modifiers", spec.modifiers)
                    spec.text?.let { params.put("text", it).put("unmodifiedText", it) }
                    // A lost response after this point is ambiguous: never retry or fall back.
                    stage = "key down"
                    session.call("Input.dispatchKeyEvent", params)
                    stage = "key up"
                    session.call("Input.dispatchKeyEvent", JSONObject().put("type", "keyUp").put("key", key)
                        .put("code", spec.code).put("windowsVirtualKeyCode", spec.virtualKey).put("nativeVirtualKeyCode", spec.virtualKey).put("modifiers", spec.modifiers))
                }
            }
        } catch (_: TimeoutCancellationException) {
            throw ApiError(503, "unavailable", "CDP $stage timed out and may have partially completed; do not retry automatically.", "result_unknown")
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: ApiError) {
            throw error
        } catch (_: Exception) {
            throw ApiError(503, "unavailable", "CDP $stage failed or may have partially completed; do not retry automatically.", "result_unknown")
        } finally {
            withContext(NonCancellable) {
                main.removeCallbacks(watchdog)
                // Invalidate first; LocalSocket.close may block, so the gate
                // closes tracked sockets off the UI thread on a best-effort basis.
                cdpTransport.revoke(lease)
                onMainResult { WebView.setWebContentsDebuggingEnabled(false) }
                runCatching { withTimeout(1_000) { evalRaw(webView, "delete window[$markerJson]") } }
            }
        }
    }

    // ---------------- EngineBridge: touch + wheel for humanizer ----------------

    override suspend fun touchDown(x: Double, y: Double) {
        val tab = selectedTab()
        val page = viewport()
        onMainResult {
            requireTouchAvailable(tab.webView)
            // Recover from any unfinished gesture before beginning another.
            cancelTouchOnMain()
            val cssWidth = page["width"]?.takeIf { it > 0 } ?: 390.0
            val scale = if (tab.webView.width > 0) tab.webView.width / cssWidth else context.resources.displayMetrics.density.toDouble()
            val now = SystemClockCompat.now()
            val gesture = TouchGesture(tab.webView, now, scale, (x * scale).toFloat(), (y * scale).toFloat())
            touchGesture = gesture
            try {
                emitTouchOnMain(gesture, MotionEvent.ACTION_DOWN)
            } catch (error: Exception) {
                touchGesture = null
                throw error
            }
        }
    }

    override suspend fun touchMove(x: Double, y: Double) = continueTouch(MotionEvent.ACTION_MOVE, x, y)
    override suspend fun touchUp(x: Double, y: Double) = continueTouch(MotionEvent.ACTION_UP, x, y)
    override suspend fun touchCancel(x: Double, y: Double) = onMainResult { cancelTouchOnMain() }

    private suspend fun continueTouch(action: Int, x: Double, y: Double) = onMainResult {
        val gesture = touchGesture
        if (gesture == null) {
            // Mobile has no mouse cursor: a pre-down Bezier move is pacing only.
            if (action == MotionEvent.ACTION_MOVE && state.gfMode && !state.paused) return@onMainResult
            throw ApiError.unavailable("The touch gesture is no longer active.")
        }
        try {
            requireTouchAvailable(gesture.view)
            gesture.x = (x * gesture.scale).toFloat()
            gesture.y = (y * gesture.scale).toFloat()
            emitTouchOnMain(gesture, action)
            if (action == MotionEvent.ACTION_UP) touchGesture = null
        } catch (error: Exception) {
            cancelTouchOnMain()
            throw error
        }
    }

    private fun requireTouchAvailable(view: WebView) {
        if (!state.gfMode) throw ApiError.unavailable("GF Mode is OFF; touch stopped.")
        if (state.paused) throw ApiError.paused()
        if (!view.isShown || tabs[activeTabId]?.webView !== view) throw ApiError.unavailable("Active browser changed; touch stopped.")
    }

    private fun emitTouchOnMain(gesture: TouchGesture, action: Int) {
        val event = MotionEvent.obtain(gesture.downTime, SystemClockCompat.now(), action, gesture.x, gesture.y, 0)
        try { gesture.view.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    private fun cancelTouchOnMain() {
        val gesture = touchGesture ?: return
        touchGesture = null
        runCatching { emitTouchOnMain(gesture, MotionEvent.ACTION_CANCEL) }
    }

    override suspend fun wheelAt(x: Double, y: Double, dy: Double) {
        // Mobile WebViews have no wheel event; translate a wheel delta into a short drag.
        val startY = y + 4
        touchDown(x, startY)
        var pointerDown = true
        try {
            kotlinx.coroutines.delay(16)
            touchMove(x, startY - dy * 0.5)
            kotlinx.coroutines.delay(16)
            touchMove(x, startY - dy * 0.85)
            kotlinx.coroutines.delay(16)
            touchUp(x, startY - dy)
            pointerDown = false
        } finally {
            if (pointerDown) withContext(NonCancellable) { runCatching { touchCancel(x, startY - dy) } }
        }
    }

    /** CSS px → device px using the WebView's scale + density. */
    private suspend fun cssToDevicePoint(cssX: Double, cssY: Double, viewport: Map<String, Double>): Pair<Double, Double> {
        val tab = selectedTab()
        val density = context.resources.displayMetrics.density.toDouble()
        val cssWidth = viewport["width"]?.takeIf { it > 0 } ?: 390.0
        val factor = if (tab.webView.width > 0) tab.webView.width / cssWidth else density
        return (cssX * factor) to (cssY * factor)
    }

    override suspend fun elementBox(selector: String): Map<String, Double>? {
        val raw = evalAgentInput(selectedTab().webView, SnapshotScripts.locate(selector))
        if (raw == null || raw == "null") throw ApiError(502, "upstream_error", "Could not inspect the target element.", "target_inspection_failed")
        val json = runCatching { JSONObject(decodeJsResult(raw)?.toString() ?: "{}") }.getOrNull()
            ?: throw ApiError(502, "upstream_error", "Could not inspect the target element.", "target_inspection_failed")
        when (json.optString("error", "")) {
            "selector_invalid" -> throw ApiError(400, "bad_request", "The selector is invalid.", "selector_invalid")
            "target_not_found" -> return null
            "target_disabled" -> throw ApiError(409, "conflict", "The target is disabled.", "target_disabled")
            "target_not_interactable" -> throw ApiError(409, "conflict", "The target is not interactable.", "target_not_interactable")
        }
        return linkedMapOf(
            "x" to json.optDouble("x", Double.NaN), "y" to json.optDouble("y", Double.NaN),
            "width" to json.optDouble("width", Double.NaN), "height" to json.optDouble("height", Double.NaN),
        )
    }

    override suspend fun validateHumanClickTarget(selector: String, x: Double, y: Double) {
        val result = decodeJsResult(evalAgentInput(selectedTab().webView, SnapshotScripts.verifyClick(selector, x, y)))
        if (result == "ok") return
        val reason = when (result) {
            "selector_invalid", "target_not_found", "target_disabled", "target_not_interactable", "target_moved", "target_obscured" -> result.toString()
            else -> "target_inspection_failed"
        }
        val status = when (reason) { "selector_invalid" -> 400; "target_not_found" -> 404; "target_inspection_failed" -> 502; else -> 409 }
        val error = when (status) { 400 -> "bad_request"; 404 -> "not_found"; 502 -> "upstream_error"; else -> "conflict" }
        throw ApiError(status, error, "The click target could not be verified.", reason)
    }

    override suspend fun scrollObservation(): String? {
        val script = """
            (function () {
              var out = [[Math.round(window.scrollX), Math.round(window.scrollY)]], all = document.querySelectorAll('*');
              for (var i = 0; i < all.length && i < 1000 && out.length < 101; i++) {
                var e = all[i];
                if (e.scrollHeight > e.clientHeight + 1 || e.scrollWidth > e.clientWidth + 1)
                  out.push([i, Math.round(e.scrollLeft), Math.round(e.scrollTop)]);
              }
              return JSON.stringify(out);
            })()
        """.trimIndent()
        return decodeJsResult(evalRaw(selectedTab().webView, script))?.toString()
    }

    override suspend fun viewport(): Map<String, Double> {
        val raw = evalRaw(selectedTab().webView, "JSON.stringify({width: window.innerWidth, height: window.innerHeight, dpr: window.devicePixelRatio || 1})")
        val json = runCatching { JSONObject(decodeJsResult(raw)?.toString() ?: "{}") }.getOrDefault(JSONObject())
        val width = json.optDouble("width", 390.0).takeIf { it > 0 } ?: 390.0
        val height = json.optDouble("height", 780.0).takeIf { it > 0 } ?: 780.0
        return linkedMapOf("width" to width, "height" to height, "dpr" to json.optDouble("dpr", 2.0))
    }

    override suspend fun currentUrl(): String {
        val tab = selectedTab()
        return onMainResult {
            if (tabs[tab.id] !== tab) throw ApiError.notFound("Target tab not found.", "tab_not_found")
            tab.url
        }
    }

    override suspend fun currentTitle(): String {
        val tab = selectedTab()
        return onMainResult {
            if (tabs[tab.id] !== tab) throw ApiError.notFound("Target tab not found.", "tab_not_found")
            tab.title
        }
    }

    override suspend fun pageText(): String {
        val raw = evalRaw(selectedTab().webView, SnapshotScripts.bodyText())
        if (raw == null || raw == "null") {
            throw ApiError(503, "unavailable", "The page could not be checked for an intervention.", "page_safety_unavailable")
        }
        return unquote(raw)
    }

    override suspend fun interventionVerdict(): Verdict {
        // One WebView round trip reads a coherent document rather than separately
        // hopping for URL, title and text before every guarded input operation.
        val script = "(function(){return JSON.stringify({url:String(location.href),title:String(document.title),text:document.body ? document.body.innerText.slice(0,20000) : ''});})()"
        val raw = evalRaw(selectedTab().webView, script)
        val json = runCatching { JSONObject(decodeJsResult(raw) as? String ?: "") }.getOrNull()
        if (json == null || json.opt("url") !is String || json.opt("title") !is String || json.opt("text") !is String) {
            throw ApiError(503, "unavailable", "The page could not be checked for an intervention.", "page_safety_unavailable")
        }
        return Intervention.detect(json.getString("url"), json.getString("title"), json.getString("text"))
    }

    private fun unquote(value: String): String {
        val trimmed = value.trim()
        if (!trimmed.startsWith("\"")) return trimmed
        return runCatching { JSONArray("[" + trimmed + "]").getString(0) }.getOrElse { trimmed.trim('"') }
    }

    // ---------------- EngineBridge: screenshots ----------------

    override suspend fun screenshotJpeg(quality: Int, maxWidth: Int, fullPage: Boolean): ByteArray =
        screenshotJpegWithBarrier(quality, maxWidth, fullPage, {})

    override suspend fun screenshotJpegWithBarrier(
        quality: Int, maxWidth: Int, fullPage: Boolean, pixelsSecured: () -> Unit,
        encodingNanos: (Long) -> Unit, captureStarted: () -> Unit,
        captureMutationStarted: () -> Unit, captureMutationRestored: () -> Unit,
    ): ByteArray {
        val tab = selectedTab()
        val contextEpoch = captureContextEpoch
        val frames = ArrayList<CaptureBitmap>()
        // A navigation replaces window and drops this one-use marker; never
        // scroll or restore a different document after a capture was interrupted.
        val marker = if (fullPage) SnapshotScripts.jsonString("__gf_capture_" + UUID.randomUUID().toString().replace("-", "")) else null
        var scrolled = false
        var originalX = 0.0
        var originalY = 0.0
        try {
            try {
                // Leave time within the 2 s outer barrier deadline to restore
                // the original scroll on full-page success or failure.
                withTimeout(if (fullPage) 1_450 else 1_850) {
                    var pageHeight = 0.0
                    var viewportHeight = 0.0
                    if (fullPage) {
                        val raw = evalRaw(tab.webView, "(function(){window[$marker]=true;return JSON.stringify({h:document.documentElement.scrollHeight,innerH:window.innerHeight,x:window.scrollX,y:window.scrollY});})()")
                        val info = runCatching { JSONObject(decodeJsResult(raw)?.toString() ?: "") }.getOrNull()
                            ?: throw ApiError.upstream("Could not read page dimensions for screenshot.")
                        pageHeight = info.optDouble("h", 0.0)
                        viewportHeight = info.optDouble("innerH", 0.0)
                        originalX = info.optDouble("x", 0.0)
                        originalY = info.optDouble("y", 0.0)
                        if (pageHeight <= 0.0 || viewportHeight <= 0.0 || !originalX.isFinite() || !originalY.isFinite()) {
                            throw ApiError.upstream("Invalid page dimensions for screenshot.")
                        }
                    }
                    // Each PixelCopy destination holds a process-wide pixel reservation.
                    // Full-page frames and the stitched output share that same budget.
                    frames += captureStableFrame { captureView(tab.webView, maxWidth, captureStarted, contextEpoch) }
                    if (fullPage && pageHeight > viewportHeight * 1.05) {
                        val steps = ((pageHeight / viewportHeight).toInt() + 1).coerceAtMost(12)
                        val step = viewportHeight * 0.95
                        for (index in 1 until steps) {
                            // Atomically mark the tab dirty before a scroll can be posted.
                            val hadScrolled = scrolled
                            captureMutationStarted()
                            scrolled = true
                            val moved = try {
                                decodeJsResult(evalCaptureMutation(tab.webView,
                                    "(function(){if(window[$marker]!==true)return false;window.scrollTo($originalX, ${originalY + step * index});return true;})()", contextEpoch))
                            } catch (error: ApiError) {
                                // The native guard rejects before posting JS. With no prior
                                // capture scroll there is nothing to restore or quarantine.
                                if (!hadScrolled && error.reason == "screenshot_interrupted") {
                                    scrolled = false
                                    captureMutationRestored()
                                }
                                throw error
                            }
                            if (moved != true) throw ApiError(503, "unavailable", "The page changed during capture.", "screenshot_interrupted")
                            kotlinx.coroutines.delay(180)
                            frames += captureStableFrame { captureView(tab.webView, maxWidth, requiredContextEpoch = contextEpoch) }
                        }
                    }
                }
            } catch (timeout: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                throw ApiError(504, "timeout", "Screenshot capture timed out.", "screenshot_timeout")
            }
            if (scrolled) {
                val restored = restoreCaptureScroll(tab.webView, originalX, originalY, requireNotNull(marker), contextEpoch)
                scrolled = false // do not issue a late second restoration after the deadline
                if (!restored) throw ApiError(503, "unavailable", "Screenshot scroll restoration could not be confirmed.", "screenshot_restore_failed")
                captureMutationRestored()
            }
            // Page reads and writes may resume before CPU encoding and Base64.
            pixelsSecured()
            return withContext(Dispatchers.Default) {
                val started = System.nanoTime()
                val bytes = stitchAndEncode(frames, quality, maxWidth)
                encodingNanos(System.nanoTime() - started)
                bytes
            }
        } finally {
            if (scrolled && restoreCaptureScroll(tab.webView, originalX, originalY, requireNotNull(marker), contextEpoch)) captureMutationRestored()
            if (marker != null) clearCaptureMarker(tab.webView, marker)
            frames.forEach { it.close() }
        }
    }

    private suspend fun restoreCaptureScroll(webView: WebView, x: Double, y: Double, marker: String, contextEpoch: Long): Boolean = withContext(NonCancellable) {
        try {
            withTimeout(350) {
                // Invalidate the marker in the same JS turn as successful restoration.
                // Any older delayed scroll script then fails its marker check.
                val raw = evalCaptureMutation(webView, "(function(){if(window[$marker]!==true)return false;window.scrollTo($x,$y);var ok=Math.abs(window.scrollX-$x)<2 && Math.abs(window.scrollY-$y)<2;if(ok)window[$marker]=false;return ok;})()", contextEpoch, restoration = true)
                decodeJsResult(raw) == true
            }
        } catch (_: Exception) { false }
    }

    private suspend fun clearCaptureMarker(webView: WebView, marker: String) = withContext(NonCancellable) {
        runCatching { withTimeout(200) { evalRaw(webView, "delete window[$marker]") } }
        Unit
    }

    /** Window PixelCopy captures the visible GPU-backed view, not hidden/background content. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun captureView(view: WebView, maxWidth: Int? = null, onRequested: () -> Unit = {}, requiredContextEpoch: Long? = null): CaptureBitmap {
        require(maxWidth == null || maxWidth > 0)
        val targetContext = currentCoroutineContext()[TargetTab]
        val target = targetContext?.id
        val modeGeneration = targetContext?.modeGeneration ?: state.modeGeneration.get()
        val deferred = CompletableDeferred<CaptureBitmap>()
        // Called only on the main thread, including the PixelCopy callback.
        fun allowed(): Boolean = tabs[activeTabId]?.webView === view &&
            (requiredContextEpoch == null || captureContextEpoch == requiredContextEpoch) &&
            (target == null || (target == activeTabId && state.gfMode && !state.paused &&
                state.modeGeneration.get() == modeGeneration))
        onMain {
            if (deferred.isCancelled) return@onMain
            val window = captureWindow?.get()
            if (window == null || !allowed() || !view.isShown || !view.isAttachedToWindow || view.width <= 0 || view.height <= 0) {
                deferred.completeExceptionally(ApiError.unavailable("The browser must be visible for PixelCopy capture."))
                return@onMain
            }
            val epoch = captureEpoch
            val location = IntArray(2)
            view.getLocationInWindow(location)
            val rect = Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
            val (targetWidth, targetHeight) = maxWidth?.let { CaptureDimensions.fit(view.width, view.height, it) }
                ?: (view.width to view.height)
            val frame = try { CaptureBitmap.allocate(targetWidth, targetHeight) }
            catch (error: ApiError) {
                deferred.completeExceptionally(error)
                return@onMain
            }
            try {
                onRequested()
                PixelCopy.request(window, rect, frame.bitmap, { result ->
                    try {
                        val currentLocation = IntArray(2)
                        view.getLocationInWindow(currentLocation)
                        val sameGeometry = currentLocation[0] == rect.left && currentLocation[1] == rect.top &&
                            view.width == rect.width() && view.height == rect.height()
                        val sameEpoch = epoch == captureEpoch
                        val sameWindow = captureWindow?.get() === window
                        val targetAllowed = allowed()
                        val viewVisible = view.isShown && view.isAttachedToWindow
                        if (result == PixelCopy.SUCCESS && sameEpoch && sameWindow && sameGeometry && targetAllowed && viewVisible) {
                            // Cancellation can win between the callback and completion.
                            if (!deferred.complete(frame)) frame.close()
                        } else {
                            frame.close()
                            val error = when {
                                canRetryMovedCapture(result == PixelCopy.SUCCESS, requiredContextEpoch != null, sameWindow,
                                    targetAllowed, viewVisible, sameGeometry, sameEpoch) -> CaptureFrameMoved()
                                result == PixelCopy.SUCCESS -> ApiError(503, "unavailable", "The visible browser changed during capture.", "screenshot_interrupted")
                                else -> ApiError.upstream("PixelCopy could not capture the browser view (code $result).")
                            }
                            deferred.completeExceptionally(error)
                        }
                    } catch (_: Exception) {
                        frame.close()
                        deferred.completeExceptionally(ApiError.upstream("PixelCopy could not finish the browser capture."))
                    }
                }, main)
            } catch (_: Exception) {
                frame.close()
                deferred.completeExceptionally(ApiError.upstream("PixelCopy could not capture the browser view."))
            }
        }
        return try { withTimeout(5_000) { deferred.await() } }
        catch (error: Throwable) {
            // If completion beat cancellation but the awaiting caller never got
            // the frame, reclaim it here. Otherwise the callback retains its
            // reservation until PixelCopy completes and reclaims it there.
            deferred.cancel()
            if (deferred.isCompleted && !deferred.isCancelled) {
                runCatching { deferred.getCompleted() }.getOrNull()?.close()
            }
            throw error
        }
    }

    private fun stitchAndEncode(frames: List<CaptureBitmap>, quality: Int, maxWidth: Int): ByteArray {
        require(frames.isNotEmpty() && maxWidth > 0)
        // CaptureView already applies maxWidth; do not allocate an unbudgeted scale copy.
        if (frames.any { it.bitmap.width > maxWidth }) throw captureMemoryLimitError()
        var stitched: CaptureBitmap? = null
        try {
            val combined = if (frames.size == 1) frames[0] else {
                val width = frames.maxOf { it.bitmap.width }
                val height = frames.sumOf { it.bitmap.height.toLong() }
                if (height > Int.MAX_VALUE) throw captureMemoryLimitError()
                CaptureBitmap.allocate(width, height.toInt()).also { target ->
                    stitched = target
                    val canvas = Canvas(target.bitmap)
                    var y = 0f
                    for (frame in frames) {
                        canvas.drawBitmap(frame.bitmap, 0f, y, null)
                        y += frame.bitmap.height
                    }
                }
            }
            val out = BoundedCaptureOutput(CaptureMemoryLimits.MAX_JPEG_BYTES)
            val success = combined.bitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(10, 100), out)
            if (out.limitExceeded) throw captureOutputLimitError()
            if (!success) throw ApiError.upstream("The screenshot could not be JPEG encoded.")
            return out.toByteArray()
        } catch (_: CaptureOutputTooLarge) {
            throw captureOutputLimitError()
        } catch (_: OutOfMemoryError) {
            // The budget reduces risk but cannot reserve Android/system heap.
            throw captureAllocationError()
        } finally {
            stitched?.close()
        }
    }

    override suspend fun screencastFrame(quality: Int, maxWidth: Int): ByteArray? =
        screencastFrameWithBarrier(quality, maxWidth, {})

    override suspend fun screencastFrameWithBarrier(
        quality: Int, maxWidth: Int, pixelsSecured: () -> Unit, captureStarted: () -> Unit,
    ): ByteArray? {
        var bitmap: CaptureBitmap? = null
        return try {
            val tab = selectedTab()
            val frame = captureView(tab.webView, maxWidth, captureStarted)
            bitmap = frame
            pixelsSecured()
            withContext(Dispatchers.Default) { stitchAndEncode(listOf(frame), quality, maxWidth) }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null // Frames are best-effort; do not fabricate one on capture failure.
        } finally {
            bitmap?.close()
        }
    }

    // ---------------- EngineBridge: media ----------------

    override suspend fun mediaList(): List<Map<String, Any?>> {
        val raw = evalRaw(selectedTab().webView, SnapshotScripts.mediaList())
        val items = runCatching { JSONArray(unquote(raw ?: "[]")) }.getOrElse { JSONArray() }
        val out = ArrayList<Map<String, Any?>>()
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            val map = LinkedHashMap<String, Any?>()
            for (key in item.keys()) map[key] = if (item.isNull(key)) null else item.opt(key)
            out += map
        }
        // Blob URLs cannot be fetched by the agent; try to inline them as data URLs.
        return out.map { maybeResolveBlob(it) }
    }

    private suspend fun maybeResolveBlob(item: Map<String, Any?>): Map<String, Any?> {
        val url = item["url"]?.toString() ?: return item
        if (!url.startsWith("blob:")) return item
        return item + ("reachable" to false)
    }

    override suspend fun downloadMedia(url: String, maxBytes: Long, filename: String?): Map<String, Any?> {
        SafeMediaTransfer.validateLimit(maxBytes)
        if (url.startsWith("blob:")) throw ApiError.badRequest("Blob downloads are not supported in this build.")
        return kotlinx.coroutines.withContext(Dispatchers.IO) { downloadMediaSync(url, maxBytes, filename, agentRequest = true) }
    }

    private fun requireAgentMediaActive() {
        if (!state.gfMode) throw ApiError.unavailable("GF Mode is OFF; media download stopped.")
        if (state.paused) throw ApiError.paused()
    }

    private fun downloadMediaSync(url: String, maxBytes: Long, filename: String?, agentRequest: Boolean = false): Map<String, Any?> {
        SafeMediaTransfer.validateLimit(maxBytes)
        val target = url.toHttpUrlOrNull() ?: throw ApiError.badRequest("Media URL must be HTTP or HTTPS.")
        val registered = ArrayList<Call>()
        try {
            // Downloads do not extract or forward the WebView cookie store.
            SafeMediaTransfer.execute(http, target, webViewUserAgent, onCall = { call ->
                if (agentRequest) synchronized(agentMediaLock) {
                    requireAgentMediaActive()
                    agentMediaCalls.add(call)
                    registered.add(call)
                }
            }).use { response ->
                if (agentRequest) requireAgentMediaActive()
                if (!response.isSuccessful) throw ApiError.badRequest("Media download returned HTTP ${response.code}.")
                val declared = response.header("Content-Length")?.toLongOrNull() ?: 0L
                if (declared > maxBytes) throw ApiError.payloadTooLarge("Media exceeds maxBytes.")
                val contentType = response.header("Content-Type")?.substringBefore(';') ?: "application/octet-stream"
                val body = response.body ?: throw ApiError.badRequest("Empty media response.")
                val name = filename ?: guessFilename(url, null)
                return body.byteStream().use { input ->
                    saveDownload(name, contentType, input, maxBytes) { if (agentRequest) requireAgentMediaActive() }
                }
            }
        } finally {
            synchronized(agentMediaLock) { agentMediaCalls.removeAll(registered.toSet()) }
        }
    }

    private fun saveDownload(filename: String, contentType: String, input: java.io.InputStream, maxBytes: Long, ensureActive: () -> Unit): Map<String, Any?> {
        val dir = File(context.filesDir, "gf/downloads")
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw ApiError.unavailable("Download storage is unavailable.")
        val safeName = filename.replace(Regex("[^A-Za-z0-9._-]"), "-").take(160).ifBlank { "media.bin" }
        val ref = SafeMediaTransfer.newRef()
        val file = FileRefPolicy.resolve(dir, ref).first
        if (!file.createNewFile()) throw ApiError.unavailable("Could not reserve a download reference.")
        val copied = try {
            file.outputStream().buffered().use { output -> SafeMediaTransfer.copyBounded(input, output, maxBytes, ensureActive) }
        } catch (error: Exception) {
            file.delete()
            throw error
        }
        val record = linkedMapOf<String, Any?>(
            "file_ref" to ref,
            "display_name" to safeName,
            "path" to file.absolutePath,
            "bytes" to copied.bytes,
            "content_type" to contentType,
            "sha256" to copied.sha256,
            "completed_at_ms" to System.currentTimeMillis(),
        )
        synchronized(downloads) {
            downloads.addLast(record)
            trim(downloads, 200)
            state.downloads = downloads.toList()
        }
        return record
    }

    private fun guessFilename(url: String, contentDisposition: String?): String {
        val fromHeader = contentDisposition?.let { header ->
            Regex("filename=\"?([^\";]+)\"?").find(header)?.groupValues?.get(1)
        }
        val fromUrl = runCatching { java.net.URLDecoder.decode(url.substringBefore('?').substringAfterLast('/'), "UTF-8") }.getOrNull()
        val name = (fromHeader ?: fromUrl ?: "download").ifBlank { "download" }
        return if (name.contains('.') || name.contains('?')) name else "$name.bin"
    }

    // ---------------- EngineBridge: tabs ----------------

    override fun tabLimit(): Int {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        return TabBudget.limit(info.totalMem, info.lowMemory)
    }

    override fun networkRoutes(): List<Map<String, Any?>> = privateRoutes.snapshot()

    override suspend fun listTabs(): List<Map<String, Any?>> {
        return onMainResult {
            initializeTabsIfNeeded()
            tabs.values.map { tab ->
                linkedMapOf<String, Any?>(
                    "id" to tab.id,
                    "name" to tab.name,
                    "title" to tab.title.ifBlank { "New tab" },
                    "url" to tab.url,
                    "active" to (tab.id == activeTabId),
                )
            }
        }
    }

    override suspend fun openTab(url: String, name: String?): Map<String, Any?> {
        return onMainResult {
            initializeTabsIfNeeded()
            val limit = tabLimit()
            if (tabs.size >= limit) throw ApiError(429, "rate_limited", "Tab limit reached.", "tab_limit")
            val id = newTabId()
            val tab = createTabInternal(id, url, name, loadImmediately = false)
            tab.title = name ?: ""
            activeTabId = id
            state.tabCount = tabs.size
            ensureActiveTabAttached()
            if (url != "about:blank") tab.webView.loadUrl(url)
            checkpointSession()
            linkedMapOf("id" to id, "name" to name, "url" to url, "title" to tab.title, "active" to true)
        }
    }

    override suspend fun closeTab(tabId: String) {
        onMainResult {
            initializeTabsIfNeeded()
            val tab = tabs.remove(tabId) ?: return@onMainResult
            (tab.webView.parent as? ViewGroup)?.removeView(tab.webView)
            runCatching { tab.webView.destroy() }
            if (activeTabId == tabId) {
                activeTabId = tabs.keys.firstOrNull() ?: run {
                    val fresh = createTabInternal("main", "about:blank", "main", true)
                    fresh.id
                }
            }
            state.tabCount = tabs.size
            ensureActiveTabAttached()
            checkpointSession()
        }
    }

    override suspend fun focusTab(tabId: String): Map<String, Any?> {
        return onMainResult {
            initializeTabsIfNeeded()
            if (!tabs.containsKey(tabId)) throw ApiError.notFound("Tab not found: $tabId", "tab_not_found")
            activeTabId = tabId
            val tab = tabs[tabId]!!
            state.tabCount = tabs.size
            ensureActiveTabAttached()
            checkpointSession()
            linkedMapOf("id" to tab.id, "name" to tab.name, "title" to tab.title, "url" to tab.url, "active" to true)
        }
    }

    // ---------------- EngineBridge: events + files ----------------

    override suspend fun pollEvents(): Map<String, Any?> {
        val snapshot = linkedMapOf(
            "console" to consoleLog.toList(),
            "errors" to errorLog.toList(),
            "dialogs" to dialogLog.toList(),
            "downloads" to synchronized(downloads) { downloads.toList() },
        )
        state.consoleLog = consoleLog.toList()
        state.errors = errorLog.toList()
        state.dialogs = dialogLog.toList()
        state.downloads = synchronized(downloads) { downloads.toList() }
        return snapshot
    }

    override suspend fun pushFile(fileRef: String, base64Chunk: String, offset: Long): Map<String, Any?> {
        val dir = File(context.filesDir, "gf/files").apply { mkdirs() }
        val (file, safe) = FileRefPolicy.resolve(dir, fileRef)
        if (SafeMediaTransfer.isDownloadRef(safe)) throw ApiError.badRequest("This reference is reserved for downloads.")
        val bytes = Base64.getDecoder().decode(base64Chunk)
        java.io.RandomAccessFile(file, "rw").use { randomAccess ->
            randomAccess.seek(offset)
            randomAccess.write(bytes)
        }
        return linkedMapOf("file_ref" to safe, "written" to bytes.size, "offset" to offset, "total_bytes" to file.length())
    }

    override suspend fun pullFile(fileRef: String, offset: Long, length: Int): Map<String, Any?> {
        val dir = File(context.filesDir, "gf/files")
        val (uploaded, safe) = FileRefPolicy.resolve(dir, fileRef)
        val file = if (SafeMediaTransfer.isDownloadRef(safe)) {
            FileRefPolicy.resolve(File(context.filesDir, "gf/downloads"), safe).first
        } else uploaded
        if (!file.isFile) throw ApiError.notFound("File not found: $fileRef", "file_not_found")
        val total = file.length()
        if (offset > total) throw ApiError.badRequest("offset past end of file")
        val chunkSize = minOf(length.toLong(), total - offset).toInt()
        val bytes = ByteArray(chunkSize)
        java.io.RandomAccessFile(file, "r").use { randomAccess ->
            randomAccess.seek(offset)
            randomAccess.readFully(bytes)
        }
        return linkedMapOf(
            "file_ref" to safe,
            "offset" to offset,
            "bytes" to chunkSize,
            "total_bytes" to total,
            "eof" to (offset + chunkSize >= total),
            "chunk_b64" to Base64.getEncoder().encodeToString(bytes),
        )
    }

    // ---------------- misc helpers ----------------

    fun currentActiveUrl(): String = tabs[activeTabId]?.url ?: state.url

    fun destroyAll() {
        onMain {
            for (tab in tabs.values) runCatching { tab.webView.destroy() }
            tabs.clear()
        }
    }

}

object SystemClockCompat {
    fun now(): Long = android.os.SystemClock.uptimeMillis()
}
