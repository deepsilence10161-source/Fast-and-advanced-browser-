package com.gfbrowser.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.provider.Settings
import android.text.TextUtils
import android.text.method.PasswordTransformationMethod
import android.view.WindowManager
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.gfbrowser.GfApp
import com.gfbrowser.R
import com.gfbrowser.core.ActivityEvent
import com.gfbrowser.core.ActivityKinds
import com.gfbrowser.core.UrlPolicy
import com.gfbrowser.core.OriginPolicy
import com.gfbrowser.core.RelayUrlPolicy
import com.gfbrowser.core.RelayBootstrap
import com.gfbrowser.service.GfModeService
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var app: GfApp

    private lateinit var webContainer: FrameLayout
    private lateinit var browserRoot: View
    private lateinit var homePage: ScrollView
    private lateinit var activityRoot: ScrollView
    private lateinit var settingsRoot: ScrollView
    private lateinit var navBar: View
    private lateinit var urlInput: EditText
    private lateinit var tabCountView: TextView
    private lateinit var pageProgress: ProgressBar
    private lateinit var btnBack: ImageButton
    private lateinit var btnForward: ImageButton
    private lateinit var btnRefresh: ImageButton
    private lateinit var btnTabs: ImageButton
    private lateinit var stateTitle: TextView
    private lateinit var stateMeta: TextView
    private lateinit var recapText: TextView
    private lateinit var feedContainer: LinearLayout
    private lateinit var liveStrip: LinearLayout
    private lateinit var livePlaceholder: TextView
    private lateinit var switchGfMode: SwitchMaterial
    private lateinit var connectInfo: TextView
    private lateinit var tokenOutput: TextView
    private lateinit var relayUrlInput: EditText
    private lateinit var relayKeyInput: EditText
    private lateinit var sessionInfo: TextView
    private lateinit var btnPauseGf: Button
    private lateinit var navBrowse: TextView
    private lateinit var navActivity: TextView
    private lateinit var navSettings: TextView

    private var currentFilter: String? = null
    private var currentTab: Int = 0
    private var thumbnailJob: Job? = null
    private val browserUiObserver: () -> Unit = { syncBrowserChrome() }
    private val activityListener: (ActivityEvent) -> Unit = {
        handler.post {
            if (currentTab == 1) renderFeed()
            refreshStateCard()
        }
    }
    private val uiTick = object : Runnable {
        override fun run() {
            refreshStateCard()
            if (currentTab == 1 && app.state.gfMode && !app.state.paused) captureLiveThumbnail()
            handler.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as GfApp
        app.engine.attachCaptureWindow(window)
        setContentView(R.layout.activity_main)
        bindViews()
        relayUrlInput.transformationMethod = HiddenTextTransformation
        relayKeyInput.transformationMethod = HiddenTextTransformation
        findViewById<EditText>(R.id.bootstrapUrlInput).transformationMethod = HiddenTextTransformation
        findViewById<EditText>(R.id.bootstrapKeyInput).transformationMethod = HiddenTextTransformation
        applyGfWindowInsets(findViewById(R.id.mainRoot)) { keyboardVisible ->
            navBar.visibility = if (keyboardVisible) View.GONE else View.VISIBLE
        }
        wireBrowser()
        wireActivityPanel()
        wireSettings()
        app.engine.attachContainer(webContainer)
        app.engine.setBrowserUiObserver(browserUiObserver)
        app.activityLog.addListener(activityListener)
        currentFilter = savedInstanceState?.getString("filter")
        showTab(savedInstanceState?.getInt("section", 0) ?: 0)
        refreshStateCard()
        showSessionRecoveryIfNeeded()
        handler.post(uiTick)
    }

    private fun showSessionRecoveryIfNeeded() {
        val offer = app.engine.sessionRecoveryOffer() ?: return
        if (offer.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("पिछला सत्र उपलब्ध नहीं है")
                .setMessage("सत्र की सुरक्षित फ़ाइल या कुंजी उपलब्ध नहीं है। नया खाली सत्र खुलेगा; पुरानी फ़ाइलें नहीं मिटाई जाएँगी। लॉगिन या कुकी नहीं पढ़ी जातीं।")
                .setPositiveButton("ठीक है") { _, _ -> app.engine.acceptSessionRecovery(emptyList()) }
                .setCancelable(false)
                .show()
            return
        }
        val choices = BooleanArray(offer.size)
        val labels = offer.map { item ->
            val title = item.title.ifBlank { "पुराना टैब" }
            "$title · ${item.url}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("सत्र क्षतिग्रस्त है: पते चुनें")
            .setMultiChoiceItems(labels, choices) { _, which, checked -> choices[which] = checked }
            .setPositiveButton("चुने हुए पते खोलें") { _, _ ->
                app.engine.acceptSessionRecovery(offer.filterIndexed { index, _ -> choices[index] })
            }
            .setNegativeButton("नया खाली सत्र") { _, _ -> app.engine.acceptSessionRecovery(emptyList()) }
            .setCancelable(false)
            .show()
    }

    private fun bindViews() {
        webContainer = findViewById(R.id.webContainer)
        browserRoot = findViewById(R.id.browserRoot)
        homePage = findViewById(R.id.homePage)
        activityRoot = findViewById(R.id.activityRoot)
        settingsRoot = findViewById(R.id.settingsRoot)
        navBar = findViewById(R.id.navBar)
        urlInput = findViewById(R.id.urlInput)
        tabCountView = findViewById(R.id.tabCount)
        pageProgress = findViewById(R.id.pageProgress)
        btnBack = findViewById(R.id.btnBack)
        btnForward = findViewById(R.id.btnForward)
        btnRefresh = findViewById(R.id.btnRefresh)
        btnTabs = findViewById(R.id.btnTabs)
        stateTitle = findViewById(R.id.stateTitle)
        stateMeta = findViewById(R.id.stateMeta)
        recapText = findViewById(R.id.recapText)
        feedContainer = findViewById(R.id.feedContainer)
        liveStrip = findViewById(R.id.liveStrip)
        livePlaceholder = findViewById(R.id.livePlaceholder)
        switchGfMode = findViewById(R.id.switchGfMode)
        connectInfo = findViewById(R.id.connectInfo)
        tokenOutput = findViewById(R.id.tokenOutput)
        relayUrlInput = findViewById(R.id.relayUrlInput)
        relayKeyInput = findViewById(R.id.relayKeyInput)
        sessionInfo = findViewById(R.id.sessionInfo)
        btnPauseGf = findViewById(R.id.btnPauseGf)
        navBrowse = findViewById(R.id.navBrowse)
        navActivity = findViewById(R.id.navActivity)
        navSettings = findViewById(R.id.navSettings)
    }

    // ---------------- Browser ----------------

    @SuppressLint("SetJavaScriptEnabled")
    private fun wireBrowser() {
        urlInput.setOnEditorActionListener { _, actionId, event ->
            // Hardware Enter can arrive as IME_NULL on some Android/IME versions;
            // a soft keyboard usually sends GO with no KeyEvent. Consume key-up
            // and repeats so a single submission does not navigate twice.
            val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER || event?.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
            val submit = actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE ||
                (actionId == EditorInfo.IME_NULL && enter)
            if (submit) {
                if (event == null || (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)) navigateFromBar()
                true
            } else false
        }
        urlInput.setOnFocusChangeListener { _, focused -> if (!focused) syncBrowserChrome() }
        findViewById<View>(R.id.homeSearch).setOnClickListener {
            urlInput.requestFocus()
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .showSoftInput(urlInput, InputMethodManager.SHOW_IMPLICIT)
        }
        val shortcuts = mapOf(
            R.id.shortcutInstagram to "https://m.instagram.com/",
            R.id.shortcutYoutube to "https://m.youtube.com/",
            R.id.shortcutGoogle to "https://www.google.com/",
            R.id.shortcutMail to "https://mail.google.com/",
        )
        shortcuts.forEach { (id, url) -> findViewById<View>(id).setOnClickListener { loadUrl(url) } }
        findViewById<View>(R.id.homeActivity).setOnClickListener { showTab(1) }
        btnBack.setOnClickListener { scope.launch { runCatching { app.engine.back() } } }
        btnForward.setOnClickListener { scope.launch { runCatching { app.engine.forward() } } }
        btnRefresh.setOnClickListener {
            scope.launch {
                runCatching {
                    if (app.engine.browserUiState().loading) app.engine.stop() else app.engine.reload()
                }.onFailure { toast("पृष्ठ फिर से नहीं खुल सका।") }
            }
        }
        btnTabs.setOnClickListener { showTabSwitcher() }
    }

    private fun navigateFromBar() {
        val raw = urlInput.text.toString().trim()
        if (raw.isEmpty()) return
        val url = UrlPolicy.normalizeInput(raw)
        if (url == null || !UrlPolicy.isWebUrl(url)) {
            urlInput.error = "मान्य वेब पता या खोज लिखें"
            return
        }
        loadUrl(url)
    }

    private fun loadUrl(url: String) {
        hideKeyboard()
        urlInput.clearFocus()
        showTab(0)
        scope.launch {
            runCatching { app.engine.goto(url, "load", 30_000) }
                .onFailure { toast("पृष्ठ नहीं खुल सका। पता और नेटवर्क जाँचें।") }
        }
    }

    private fun syncBrowserChrome() {
        if (!::app.isInitialized || !::urlInput.isInitialized) return
        val state = app.engine.browserUiState()
        val isHome = state.url.isBlank() || state.url == "about:blank"
        homePage.visibility = if (isHome) View.VISIBLE else View.GONE
        // The home page covers the blank WebView. A covered WebView must not
        // steal keyboard or accessibility focus from an address being edited.
        // Restore normal focus for real pages so typing and navigation still work.
        webContainer.descendantFocusability = if (isHome) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_AFTER_DESCENDANTS
        webContainer.importantForAccessibility = if (isHome) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        if (isHome && webContainer.hasFocus()) webContainer.clearFocus()
        if (!urlInput.hasFocus()) {
            val text = if (isHome) "" else state.url
            if (urlInput.text.toString() != text) urlInput.setText(text)
        }
        tabCountView.text = if (state.tabCount > 99) "99+" else state.tabCount.toString()
        btnTabs.contentDescription = "${state.tabCount} खुले टैब देखें"
        btnBack.isEnabled = currentTab == 0 && state.canGoBack
        btnForward.isEnabled = currentTab == 0 && state.canGoForward
        btnBack.alpha = if (btnBack.isEnabled) 1f else 0.38f
        btnForward.alpha = if (btnForward.isEnabled) 1f else 0.38f
        pageProgress.visibility = if (state.loading && !isHome) View.VISIBLE else View.INVISIBLE
        pageProgress.progress = state.progress
        btnRefresh.setImageResource(if (state.loading && !isHome) R.drawable.ic_close else R.drawable.ic_refresh)
        btnRefresh.contentDescription = getString(if (state.loading && !isHome) R.string.stop_description else R.string.refresh_description)
    }

    private fun showTabSwitcher() {
        scope.launch {
            val tabs = runCatching { app.engine.listTabs() }.getOrElse {
                toast("टैब नहीं खुल सके।")
                return@launch
            }
            val sheet = layoutInflater.inflate(R.layout.sheet_tabs, null)
            val dialog = BottomSheetDialog(this@MainActivity)
            dialog.setContentView(sheet)
            ViewCompat.setOnApplyWindowInsetsListener(sheet) { view, insets ->
                val bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
                view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, dp(24) + bottom)
                insets
            }
            sheet.findViewById<TextView>(R.id.tabsSheetTitle).text = "आपके टैब · ${tabs.size}/${app.engine.tabLimit()}"
            val list = sheet.findViewById<LinearLayout>(R.id.tabList)
            for (tab in tabs) {
                val id = tab["id"] as? String ?: continue
                val active = tab["active"] == true
                val title = (tab["title"] as? String).orEmpty().let { if (it.isBlank() || it == "New tab") "नया टैब" else it }
                val url = (tab["url"] as? String).orEmpty().let { if (it == "about:blank") "मुखपृष्ठ" else it }
                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(76)
                    setPadding(dp(15), dp(8), dp(4), dp(8))
                    setBackgroundResource(R.drawable.bg_url_bar)
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(8)
                    }
                }
                val labels = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    isClickable = true
                    isFocusable = true
                    contentDescription = "$title, $url${if (active) ", वर्तमान टैब" else ""}"
                    minimumHeight = dp(56)
                    gravity = Gravity.CENTER_VERTICAL
                    setOnClickListener {
                        dialog.dismiss()
                        scope.launch { runCatching { app.engine.focusTab(id) }.onFailure { toast("टैब नहीं खुल सका।") } }
                    }
                }
                labels.addView(TextView(this@MainActivity).apply {
                    text = if (active) "●  $title" else title
                    textSize = 15f
                    setTextColor(getColor(if (active) R.color.gf_pink else R.color.gf_text))
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                })
                labels.addView(TextView(this@MainActivity).apply {
                    text = url
                    textSize = 12f
                    setTextColor(getColor(R.color.gf_text_muted))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                })
                row.addView(labels, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(ImageButton(this@MainActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
                    setImageResource(R.drawable.ic_close)
                    setColorFilter(getColor(R.color.gf_text_muted))
                    setPadding(dp(14), dp(14), dp(14), dp(14))
                    background = ContextCompat.getDrawable(this@MainActivity, android.R.drawable.list_selector_background)
                    contentDescription = "$title बंद करें"
                    setOnClickListener {
                        dialog.dismiss()
                        scope.launch {
                            runCatching { app.engine.closeTab(id) }.onFailure { toast("टैब बंद नहीं हो सका।") }
                            showTabSwitcher()
                        }
                    }
                })
                list.addView(row)
            }
            sheet.findViewById<ScrollView>(R.id.tabListScroll).apply {
                layoutParams = layoutParams.apply {
                    height = minOf(dp((tabs.size * 84).coerceAtLeast(84)), (resources.displayMetrics.heightPixels * 0.45f).toInt())
                }
            }
            sheet.findViewById<Button>(R.id.btnNewTab).setOnClickListener {
                dialog.dismiss()
                scope.launch {
                    runCatching { app.engine.openTab("about:blank", null) }
                        .onFailure { toast("नया टैब नहीं खुल सका।") }
                }
            }
            dialog.setOnShowListener {
                dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.let { bottom ->
                    bottom.setBackgroundResource(R.drawable.bg_sheet)
                    BottomSheetBehavior.from(bottom).state = BottomSheetBehavior.STATE_EXPANDED
                }
            }
            dialog.show()
        }
    }

    // ---------------- Activity panel ----------------

    private fun wireActivityPanel() {
        btnPauseGf.setOnClickListener {
            if (!app.state.gfMode) return@setOnClickListener
            app.layer.setPaused(!app.state.paused)
            if (app.state.paused) app.engine.stopAgentWorkNow()
            refreshStateCard()
            renderFeed()
            toast(if (app.state.paused) "GF को रोक दिया गया है।" else "GF फिर चालू है।")
        }
        findViewById<Button>(R.id.btnGfOff).setOnClickListener { setGfMode(false) }
        findViewById<Button>(R.id.btnClearLog).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("गतिविधि सूची साफ़ करें?")
                .setMessage(if (app.activityLog.hasLegacyFile())
                    "मौजूदा सूची साफ़ होगी। सुरक्षा के लिए पुराने संस्करण की फ़ाइल अपने आप नहीं मिटाई जाएगी।"
                else "सहेजी गई गतिविधि सूची हट जाएगी।")
                .setPositiveButton("साफ़ करें") { _, _ ->
                    app.activityLog.clear()
                    renderFeed()
                    refreshStateCard()
                    toast("गतिविधि सूची साफ़ हो गई।")
                }
                .setNegativeButton("रहने दें", null)
                .show()
        }
        val filters = mapOf(
            R.id.filterAll to null,
            R.id.filterNav to ActivityKinds.NAVIGATION,
            R.id.filterMedia to ActivityKinds.MEDIA,
            R.id.filterErrors to ActivityKinds.ERROR,
        )
        filters.forEach { (id, kind) ->
            findViewById<Button>(id).setOnClickListener {
                currentFilter = kind
                renderFeed()
            }
        }
        navBrowse.setOnClickListener {
            if (currentTab != 0) showTab(0)
            else if (app.engine.browserUiState().url != "about:blank") loadUrl("about:blank")
            else homePage.smoothScrollTo(0, 0)
        }
        navActivity.setOnClickListener { showTab(1) }
        navSettings.setOnClickListener { showTab(2) }
    }

    private fun showTab(index: Int) {
        // A preview requested for the old section must not run or appear later.
        thumbnailJob?.cancel()
        app.engine.invalidateVisibleCapture()
        currentTab = index.coerceIn(0, 2)
        if (currentTab == 2) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        browserRoot.visibility = if (currentTab == 0) View.VISIBLE else View.GONE
        activityRoot.visibility = if (currentTab == 1) View.VISIBLE else View.GONE
        settingsRoot.visibility = if (currentTab == 2) View.VISIBLE else View.GONE
        listOf(navBrowse, navActivity, navSettings).forEachIndexed { position, view ->
            val selected = position == currentTab
            view.isSelected = selected
            val color = getColor(if (selected) R.color.gf_pink else R.color.gf_text_muted)
            view.setTextColor(color)
            view.compoundDrawableTintList = ColorStateList.valueOf(color)
        }
        if (currentTab != 2) tokenOutput.text = ""
        when (currentTab) {
            1 -> { renderFeed(); refreshStateCard() }
            2 -> refreshSettings()
        }
        syncBrowserChrome()
    }

    private fun renderFeed() {
        val filters = listOf(
            R.id.filterAll to null,
            R.id.filterNav to ActivityKinds.NAVIGATION,
            R.id.filterMedia to ActivityKinds.MEDIA,
            R.id.filterErrors to ActivityKinds.ERROR,
        )
        filters.forEach { (id, kind) ->
            val selected = kind == currentFilter
            findViewById<MaterialButton>(id).apply {
                isSelected = selected
                backgroundTintList = ColorStateList.valueOf(getColor(if (selected) R.color.gf_pink else R.color.gf_surface_alt))
                setTextColor(getColor(if (selected) R.color.gf_ink else R.color.gf_text))
            }
        }
        feedContainer.removeAllViews()
        val rows = app.activityLog.feedRows(200).filter { currentFilter == null || it["kind"] == currentFilter }
        if (rows.isEmpty()) {
            feedContainer.addView(feedRow("✦", "अभी कोई गतिविधि नहीं", "नए कार्य यहाँ दिखाई देंगे।", true))
            return
        }
        for (row in rows) {
            val icon = when (row["kind"]) {
                ActivityKinds.NAVIGATION -> "↗"
                ActivityKinds.MEDIA -> "▶"
                ActivityKinds.INPUT -> "✎"
                ActivityKinds.PERCEPTION -> "◉"
                ActivityKinds.ERROR -> "!"
                ActivityKinds.NOTE -> "✦"
                else -> "•"
            }
            val label = when (val original = row["label"] as? String ?: "") {
                "GF Mode ON" -> "GF मोड चालू"
                "GF Mode OFF" -> "GF मोड बंद"
                "GF paused by you" -> "GF को आपने रोका"
                "GF resumed" -> "GF फिर चालू"
                else -> original
            }
            feedContainer.addView(feedRow(icon, "${row["time"]}  ·  $label", row["detail"] as? String ?: "", row["ok"] == true))
        }
    }

    private fun feedRow(icon: String, label: String, detail: String, ok: Boolean): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(dp(14), dp(14), dp(14), dp(14))
            setBackgroundResource(R.drawable.bg_card)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
        row.addView(TextView(this).apply {
            text = icon
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(getColor(if (ok) R.color.gf_pink else R.color.gf_red))
            setBackgroundResource(R.drawable.bg_pill)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(12) }
        })
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(TextView(this).apply {
            text = label
            textSize = 13f
            setTextColor(getColor(if (ok) R.color.gf_text else R.color.gf_red))
            maxLines = 4
        })
        if (detail.isNotBlank()) column.addView(TextView(this).apply {
            text = detail
            textSize = 12f
            setTextColor(getColor(R.color.gf_text_muted))
            maxLines = 3
            setPadding(0, dp(3), 0, 0)
        })
        row.addView(column, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        return row
    }

    private fun refreshStateCard() {
        if (!::app.isInitialized || !::stateTitle.isInitialized) return
        val state = app.engine.browserUiState()
        val title = state.title.takeUnless { it.isBlank() || it == "New tab" }
        stateTitle.text = title ?: state.url.takeUnless { it.isBlank() || it == "about:blank" } ?: "अभी कोई पृष्ठ नहीं खुला है"
        val battery = batteryPercent()
        val processRamMb = (Debug.getPss() / 1024L).toInt()
        app.state.batteryPercent = battery
        app.state.ramUsedMb = processRamMb
        app.state.relayConnected = app.relayStatus() == "connected"
        val mode = when {
            !app.state.gfMode -> "बंद"
            app.state.paused -> "रुका हुआ"
            else -> "चालू"
        }
        val relay = when (app.relayStatus()) {
            "OFF" -> "बंद"
            "not configured" -> "तय नहीं"
            "connected" -> "जुड़ा हुआ"
            else -> "जुड़ने का प्रयास"
        }
        val api = if (app.httpApi.isRunning) "127.0.0.1:${app.httpApi.port}" else "बंद"
        val batteryLabel = if (battery in 0..100) "$battery%" else "उपलब्ध नहीं"
        stateMeta.text = "GF मोड: $mode  ·  रिले: $relay\nलोकल कनेक्शन: $api\nबैटरी: $batteryLabel  ·  ऐप स्मृति: ${processRamMb} MB  ·  टैब: ${state.tabCount}"
        val badge = findViewById<TextView>(R.id.activityModeBadge)
        badge.text = mode
        badge.setTextColor(getColor(if (app.state.gfMode && !app.state.paused) R.color.gf_green else R.color.gf_text_muted))
        val homeBadge = findViewById<TextView>(R.id.homeModeStatus)
        homeBadge.text = "GF $mode"
        homeBadge.setTextColor(getColor(if (app.state.gfMode && !app.state.paused) R.color.gf_green else R.color.gf_text_muted))
        recapText.text = app.activityLog.todayRecap().let { recap ->
            val sites = (recap["sites"] as? List<*>)?.joinToString(", ")?.take(120)
            "कार्य: ${recap["actions"]}  ·  पृष्ठ: ${recap["navigation"]}\nझलकियाँ: ${recap["screenshots"]}  ·  मीडिया: ${recap["media"]}" +
                if (sites.isNullOrBlank()) "" else "\nसाइट: $sites"
        }
        val metrics = app.layer.metrics.snapshot()
        findViewById<TextView>(R.id.metricPanel).text = "कार्य: ${metrics["action_count"]}  ·  भेजा गया: ${metrics["total_egress_megabytes"]} MB\nयह गणना ऐप चालू रहने तक है।"
        val downloads = app.state.downloads.takeLast(5).reversed()
        findViewById<TextView>(R.id.downloadPanel).text = if (downloads.isEmpty()) "अभी कोई डाउनलोड नहीं है।" else downloads.joinToString("\n") { item ->
            "• ${(item["file_ref"] ?: "मीडिया").toString().take(32)} · ${((item["bytes"] as? Number)?.toLong() ?: 0L) / 1024} KB"
        }
        btnPauseGf.isEnabled = app.state.gfMode
        btnPauseGf.text = if (app.state.paused) "GF फिर चलाएँ" else "GF रोकें"
        findViewById<Button>(R.id.btnGfOff).isEnabled = app.state.gfMode
    }

    private fun captureLiveThumbnail() {
        if (thumbnailJob?.isActive == true) return
        val tabId = app.engine.activeTabIdSnapshot()
        val modeGeneration = app.state.modeGeneration.get()
        thumbnailJob = scope.launch {
            // The native preview must obey the same tab barrier and two-pipeline
            // memory bound as relay/HTTP frames, including stop cancellation.
            val frame = try {
                app.layer.coordinator.scheduleFrame(tabId) { secured, started ->
                    if (!app.state.gfMode || app.state.paused || app.state.modeGeneration.get() != modeGeneration) null
                    else app.engine.screencastFrameWithBarrier(45, 240, secured, started)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            } ?: return@launch
            if (currentTab != 1 || !app.state.gfMode || app.state.paused ||
                app.state.modeGeneration.get() != modeGeneration || app.engine.activeTabIdSnapshot() != tabId) return@launch
            val bitmap = BitmapFactory.decodeByteArray(frame, 0, frame.size) ?: return@launch
            livePlaceholder.visibility = View.GONE
            val image = ImageView(this@MainActivity).apply {
                setImageBitmap(bitmap)
                layoutParams = LinearLayout.LayoutParams(0, dp(100), 1f).apply { marginEnd = dp(8) }
                scaleType = ImageView.ScaleType.CENTER_CROP
                contentDescription = "हाल की झलक बड़ी करके देखें"
                isFocusable = true
                setOnClickListener { showFullScreen(bitmap) }
            }
            liveStrip.addView(image, 0)
            while (liveStrip.childCount > 3) liveStrip.removeViewAt(liveStrip.childCount - 1)
        }
    }

    private fun showFullScreen(bitmap: Bitmap) {
        val image = ImageView(this).apply {
            setImageBitmap(bitmap)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            contentDescription = "GF की हाल की झलक"
        }
        AlertDialog.Builder(this).setView(image).setPositiveButton("बंद करें", null).show()
    }

    // ---------------- Settings ----------------

    private fun wireSettings() {
        switchGfMode.setOnCheckedChangeListener { _, checked ->
            if (checked != app.state.gfMode) setGfMode(checked)
        }
        findViewById<Button>(R.id.btnCopyToken).setOnClickListener {
            fun copyMaster() {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = ClipData.newPlainText("gf-master-token", app.masterToken())
                if (Build.VERSION.SDK_INT >= 33) {
                    clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
                }
                clipboard.setPrimaryClip(clip)
                tokenOutput.text = "मुख्य टोकन कॉपी हुआ। इसे किसी अनजान व्यक्ति से साझा न करें।"
                toast("मुख्य टोकन कॉपी हुआ।")
            }
            if (app.prefs.getBoolean("master_token_revealed_v12", false)) {
                copyMaster()
            } else {
                val secretView = TextView(this).apply {
                    text = app.masterToken()
                    setTextIsSelectable(true)
                    setPadding(dp(24), dp(16), dp(24), dp(16))
                }
                val dialog = AlertDialog.Builder(this)
                    .setTitle("मुख्य टोकन — एक बार दिखेगा")
                    .setMessage("इसे सुरक्षित रखें। बाद में यह बटन केवल कॉपी करेगा।")
                    .setView(secretView)
                    .setPositiveButton("कॉपी करें") { _, _ -> copyMaster() }
                    .setNegativeButton("बंद करें", null)
                    .create()
                dialog.setOnDismissListener {
                    secretView.text = ""
                    app.prefs.edit().putBoolean("master_token_revealed_v12", true).apply()
                }
                dialog.setOnShowListener { dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE) }
                dialog.show()
            }
        }
        findViewById<Button>(R.id.btnIssueToken).setOnClickListener {
            val issued = app.layer.access.issue("device", "read", 24.0)
            app.persistSecrets()
            tokenOutput.text = "केवल-पढ़ने वाला टोकन — इसे अभी सुरक्षित रखें:\n${issued.token}\nसमाप्ति: ${java.util.Date(issued.expiresAt)}"
            toast("24 घंटे के लिए टोकन बना।")
        }
        findViewById<Button>(R.id.btnViewTokens).setOnClickListener {
            val rows = app.layer.access.list()
            tokenOutput.text = if (rows.isEmpty()) "अभी कोई टोकन नहीं बना है।"
            else rows.joinToString("\n") { "• ${it["label"]} · ${it["scope"]} · समाप्त=${it["expired"]}" }
        }
        findViewById<Button>(R.id.btnSaveRelay).setOnClickListener {
            val url = relayUrlInput.text.toString().trim()
            val key = relayKeyInput.text.toString().trim()
            if (url.isNotEmpty() && !RelayUrlPolicy.isAllowed(url)) {
                relayUrlInput.error = "मान्य wss:// पता लिखें"
                return@setOnClickListener
            }
            if (url.isNotEmpty() != key.isNotEmpty()) {
                toast("रिले पता और गुप्त कुंजी दोनों लिखें, या दोनों खाली रखें।")
                return@setOnClickListener
            }
            if (runCatching { app.saveRelayCredentials(url.ifBlank { null }, key.ifBlank { null }) }.isFailure) {
                toast("रिले सेटिंग्स सुरक्षित रूप से सहेजी नहीं जा सकीं।")
                return@setOnClickListener
            }
            app.stopRelay()
            app.applyRuntimePreferences()
            hideKeyboard()
            toast("रिले सेटिंग्स सहेजी गईं।")
            refreshSettings()
        }
        findViewById<Button>(R.id.btnSaveBootstrap).setOnClickListener {
            val configUrl = findViewById<EditText>(R.id.bootstrapUrlInput).text.toString().trim()
            val key = findViewById<EditText>(R.id.bootstrapKeyInput).text.toString().trim()
            if (!RelayBootstrap.isConfigUrl(configUrl) || key.isBlank()) {
                toast("मान्य HTTPS कॉन्फ़िगरेशन पता और कुंजी दें।")
                return@setOnClickListener
            }
            if (runCatching { app.saveRelayBootstrap(configUrl, key) }.isFailure) {
                toast("स्वचालित रिले सेटिंग सुरक्षित रूप से नहीं सहेजी जा सकी।")
                return@setOnClickListener
            }
            app.stopRelay()
            app.applyRuntimePreferences()
            hideKeyboard()
            toast("स्वचालित रिले पता सक्रिय हुआ।")
            refreshSettings()
        }
        val cdpSwitch = findViewById<SwitchMaterial>(R.id.switchCdpInput)
        cdpSwitch.isChecked = app.cdpInputEnabled()
        cdpSwitch.setOnCheckedChangeListener { toggle, checked ->
            if (checked && !app.cdpInputEnabled()) {
                toggle.isEnabled = false
                AlertDialog.Builder(this)
                    .setTitle("CDP डिबगिंग का जोखिम")
                    .setMessage("यह प्रयोगात्मक विकल्प प्रत्येक कुंजी के दौरान ऐप के सभी WebView की डेवलपर डिबगिंग खोलता है। अधिकृत डिबगर पृष्ठ और लॉगिन पढ़ या बदल सकता है; कुछ Android संस्करणों पर अन्य स्थानीय पहुँच का जोखिम भी हो सकता है। इसे केवल नियंत्रित परीक्षण में चालू करें। GF बंद या ऐप प्रक्रिया पुनः शुरू होने पर सहमति मिट जाएगी।")
                    .setPositiveButton("जोखिम समझकर चालू करें") { _, _ ->
                        if (runCatching { app.setCdpInputEnabled(true) }.isFailure) {
                            toggle.isChecked = false
                            toast("CDP के लिए GF चालू और सुरक्षित user-build पर non-debug ऐप चाहिए।")
                        }
                        toggle.isEnabled = true
                    }
                    .setNegativeButton("रद्द करें") { _, _ -> toggle.isChecked = false; toggle.isEnabled = true }
                    .setOnCancelListener { toggle.isChecked = false; toggle.isEnabled = true }
                    .show()
            } else if (!checked) {
                runCatching { app.setCdpInputEnabled(false) }
                    .onFailure { toast("CDP सेटिंग सहेजी नहीं जा सकी।") }
            }
        }
        findViewById<Button>(R.id.btnSaveSitePolicy).setOnClickListener {
            val site = OriginPolicy.parseLines(findViewById<EditText>(R.id.siteOriginsInput).text.toString())
            val bridge = OriginPolicy.parseLines(findViewById<EditText>(R.id.bridgeOriginsInput).text.toString())
            if (site == null || bridge == null) {
                toast("साइट origin अमान्य है; केवल http/https origin लिखें।")
                return@setOnClickListener
            }
            val mode = if (findViewById<SwitchMaterial>(R.id.switchSitePolicy).isChecked) "allowlist" else "off"
            if (runCatching { app.saveSecurityPolicies(mode, site, bridge) }.isFailure) {
                toast("सुरक्षा सेटिंग्स नहीं सहेजी जा सकीं।")
                return@setOnClickListener
            }
            hideKeyboard()
            toast("साइट सुरक्षा सहेजी गई; GFBridge के लिए पृष्ठ फिर खोलें।")
        }
        findViewById<Button>(R.id.btnNativeBrowserSettings).setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
                .onFailure { toast("ऐप की जानकारी नहीं खुल सकी।") }
        }
        findViewById<Button>(R.id.btnSetupChecklist).setOnClickListener {
            startActivity(Intent(this, SetupActivity::class.java))
        }
    }

    private fun setGfMode(enabled: Boolean) {
        if (enabled && Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
        }
        app.setGfModeEnabled(enabled)
        if (enabled) {
            runCatching { GfModeService.start(this) }.onFailure {
                app.setGfModeEnabled(false)
                toast("पृष्ठभूमि सेवा शुरू नहीं हो सकी।")
            }
        } else {
            GfModeService.stop(this)
            app.emergencyStopAgentChannels()
        }
        refreshSettings()
        refreshStateCard()
        toast(if (app.state.gfMode) "GF मोड चालू है।" else "GF मोड बंद है।")
    }

    private fun refreshSettings() {
        if (switchGfMode.isChecked != app.state.gfMode) switchGfMode.isChecked = app.state.gfMode
        val relay = when (app.relayStatus()) {
            "OFF" -> "बंद"
            "not configured" -> "तय नहीं"
            "connected" -> "जुड़ा हुआ"
            else -> "जुड़ने का प्रयास"
        }
        connectInfo.text = "लोकल: ${if (app.httpApi.isRunning) "127.0.0.1:${app.httpApi.port}" else "बंद"}\nरिले: $relay · ${if (app.relayMode() == "auto") "स्वचालित" else "मैनुअल"}\nमुख्य टोकन: डिवाइस पर उपलब्ध"
        // Never render or repopulate saved relay credentials. Blank/blank removes them.
        relayUrlInput.setText("")
        relayKeyInput.setText("")
        relayUrlInput.hint = if (app.relayUrl() == null) "सुरक्षित पता यहाँ लिखें" else "•••••••• (सहेजा गया)"
        findViewById<EditText>(R.id.bootstrapUrlInput).apply {
            setText("")
            hint = if (app.relayBootstrapUrl() == null) "HTTPS कॉन्फ़िगरेशन पता" else "•••••••• (सहेजा गया)"
        }
        findViewById<EditText>(R.id.bootstrapKeyInput).setText("")
        findViewById<SwitchMaterial>(R.id.switchSitePolicy).isChecked = app.agentSitePolicy().mode == "allowlist"
        findViewById<SwitchMaterial>(R.id.switchCdpInput).isChecked = app.cdpInputEnabled()
        findViewById<EditText>(R.id.siteOriginsInput).setText(app.agentSitePolicy().allowedOrigins.sorted().joinToString("\n"))
        findViewById<EditText>(R.id.bridgeOriginsInput).setText(app.bridgeOrigins().sorted().joinToString("\n"))
        val sessionMessage = if (app.engine.sessionStorageWarning())
            "सत्र का सुरक्षित भंडारण उपलब्ध नहीं है; पुरानी फ़ाइलें नहीं हटाई गईं।"
        else "टैब सूची, शीर्षक और नेविगेशन इसी इंस्टॉल में सुरक्षित किए जाते हैं। इस सत्र फ़ाइल में कुकी या फ़ॉर्म नहीं लिखे जाते; WebView अपना वेबसाइट भंडार अलग रखता है।"
        val cookieMessage = if (app.engine.cookieFlushWarning())
            "\nWebView का कुकी भंडार सुरक्षित करने का पिछला प्रयास विफल रहा; दोबारा लॉगिन की ज़रूरत हो सकती है।" else ""
        val activityMessage = when {
            app.activityLog.storageWarning() -> "\nगतिविधि का सुरक्षित भंडारण उपलब्ध नहीं; पुरानी फ़ाइलें सुरक्षित रखी गई हैं।"
            app.activityLog.hasLegacyFile() -> "\nपुरानी गतिविधि फ़ाइल अपने आप नहीं मिटाई गई; उसमें पुराना साधारण पाठ हो सकता है।"
            else -> ""
        }
        sessionInfo.text = sessionMessage + cookieMessage + activityMessage
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    private fun batteryPercent(): Int = runCatching {
        (getSystemService(Context.BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }.getOrDefault(-1)
    private fun hideKeyboard() {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(urlInput.windowToken, 0)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("section", currentTab)
        outState.putString("filter", currentFilter)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        if (::app.isInitialized && ::webContainer.isInitialized) {
            app.engine.attachCaptureWindow(window)
            app.engine.attachContainer(webContainer)
            refreshStateCard()
        }
    }

    override fun onPause() {
        if (::app.isInitialized) {
            app.engine.checkpointSession()
            app.engine.flushWebViewCookiesAsync()
            app.engine.detachCaptureWindow()
            app.engine.detachContainer()
        }
        super.onPause()
    }

    override fun onDestroy() {
        app.engine.clearBrowserUiObserver(browserUiObserver)
        app.activityLog.removeListener(activityListener)
        handler.removeCallbacks(uiTick)
        scope.cancel()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (currentTab != 0) {
            showTab(0)
        } else if (app.engine.browserUiState().canGoBack) {
            scope.launch { runCatching { app.engine.back() } }
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }
}

/**
 * TextView requires a live transformation for Editable sources. Returning a
 * one-time String snapshot makes the displayed length stale as the user types.
 * Subclass the platform password method so Android recognizes these as password
 * fields, but never expose a transient last character or source subsequence.
 */
private object HiddenTextTransformation : PasswordTransformationMethod() {
    override fun getTransformation(source: CharSequence?, view: View?): CharSequence = MaskedTextSequence(source ?: "")
    override fun onFocusChanged(view: View?, sourceText: CharSequence?, focused: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) = Unit
    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
}
