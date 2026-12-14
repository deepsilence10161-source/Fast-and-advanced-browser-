package com.gfbrowser.ui

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.gfbrowser.GfApp
import com.gfbrowser.R
import com.gfbrowser.core.AbbBackup
import com.gfbrowser.core.ActivityEvent
import com.gfbrowser.core.ActivityKinds
import com.gfbrowser.core.UrlPolicy
import com.gfbrowser.service.GfModeService
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var app: GfApp

    private lateinit var webContainer: FrameLayout
    private lateinit var browserRoot: View
    private lateinit var activityRoot: ScrollView
    private lateinit var settingsRoot: ScrollView
    private lateinit var urlInput: EditText
    private lateinit var tabCountView: TextView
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
    private lateinit var backupInfo: TextView
    private lateinit var btnPauseGf: Button
    private lateinit var navBrowse: Button
    private lateinit var navActivity: Button
    private lateinit var navSettings: Button

    private var currentFilter: String? = null
    private var currentTab: Int = 0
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
        setContentView(R.layout.activity_main)
        bindViews()
        app.engine.attachContainer(webContainer)
        wireBrowser()
        wireActivityPanel()
        wireSettings()
        app.activityLog.addListener(activityListener)
        showTab(0)
        refreshStateCard()
        handler.post(uiTick)
        maybeAskNotificationPermission()
    }

    private fun bindViews() {
        webContainer = findViewById(R.id.webContainer)
        browserRoot = findViewById(R.id.browserRoot)
        activityRoot = findViewById(R.id.activityRoot)
        settingsRoot = findViewById(R.id.settingsRoot)
        urlInput = findViewById(R.id.urlInput)
        tabCountView = findViewById(R.id.tabCount)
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
        backupInfo = findViewById(R.id.backupInfo)
        btnPauseGf = findViewById(R.id.btnPauseGf)
        navBrowse = findViewById(R.id.navBrowse)
        navActivity = findViewById(R.id.navActivity)
        navSettings = findViewById(R.id.navSettings)
    }

    // ---------------- browser ----------------

    @SuppressLint("SetJavaScriptEnabled")
    private fun wireBrowser() {
        urlInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                navigateFromBar()
                true
            } else false
        }
        findViewById<ImageButton>(R.id.btnBack).setOnClickListener {
            scope.launch { runCatching { app.engine.back() } }
        }
        findViewById<ImageButton>(R.id.btnForward).setOnClickListener {
            scope.launch { runCatching { app.engine.forward() } }
        }
        findViewById<ImageButton>(R.id.btnRefresh).setOnClickListener {
            scope.launch { runCatching { app.engine.reload() } }
        }
        findViewById<ImageButton>(R.id.btnTabs).setOnClickListener { showTabSwitcher() }
        tabCountView.setOnClickListener { showTabSwitcher() }
    }

    private fun navigateFromBar() {
        val raw = urlInput.text.toString().trim()
        if (raw.isEmpty()) return
        val url = UrlPolicy.normalizeInput(raw) ?: return
        scope.launch {
            runCatching {
                app.engine.goto(url, "load", 30_000)
                syncTabUi()
            }.onFailure { toast("Load failed: ${it.message?.take(80)}") }
        }
        urlInput.clearFocus()
        hideKeyboard()
    }

    private fun syncTabUi() {
        scope.launch {
            val tabs = runCatching { app.engine.listTabs() }.getOrNull() ?: return@launch
            tabCountView.text = tabs.size.toString()
            if (app.state.url != "about:blank") urlInput.setText(app.state.url)
        }
    }

    private fun showTabSwitcher() {
        scope.launch {
            val tabs = runCatching { app.engine.listTabs() }.getOrNull() ?: return@launch
            val labels = tabs.map { "${if (it["active"] == true) "● " else ""}${it["title"] ?: "Tab"} — ${(it["url"] as? String ?: "").take(40)}" }
            val builder = AlertDialog.Builder(this@MainActivity)
                .setTitle("Tabs (${tabs.size})")
                .setItems(labels.toTypedArray()) { _, index ->
                    val id = tabs[index]["id"] as String
                    scope.launch { app.engine.focusTab(id); syncTabUi() }
                }
                .setPositiveButton("New tab") { _, _ ->
                    scope.launch { app.engine.openTab("about:blank", null); syncTabUi() }
                }
            val current = tabs.firstOrNull { it["active"] == true }
            if (current != null && tabs.size > 1) {
                builder.setNeutralButton("Close this tab") { _, _ ->
                    scope.launch { app.engine.closeTab(current["id"] as String); syncTabUi() }
                }
            }
            builder.setNegativeButton("Close", null).show()
        }
    }

    // ---------------- GF Activity panel ----------------

    private fun wireActivityPanel() {
        btnPauseGf.setOnClickListener {
            app.layer.setPaused(true)
            renderFeed()
            refreshStateCard()
            toast("GF paused by you — agent commands halted")
        }
        findViewById<Button>(R.id.btnGfOff).setOnClickListener {
            setGfMode(false)
        }
        findViewById<Button>(R.id.btnClearLog).setOnClickListener {
            app.activityLog.clear()
            renderFeed()
            toast("Today's log cleared")
        }
        val filterButtons = mapOf(
            R.id.filterAll to null,
            R.id.filterNav to ActivityKinds.NAVIGATION,
            R.id.filterMedia to ActivityKinds.MEDIA,
            R.id.filterErrors to ActivityKinds.ERROR,
        )
        for ((id, kind) in filterButtons) {
            findViewById<Button>(id).setOnClickListener {
                currentFilter = kind
                renderFeed()
            }
        }
        navBrowse.setOnClickListener { showTab(0) }
        navActivity.setOnClickListener { showTab(1) }
        navSettings.setOnClickListener { showTab(2) }
    }

    private fun showTab(index: Int) {
        currentTab = index
        browserRoot.visibility = if (index == 0) View.VISIBLE else View.GONE
        activityRoot.visibility = if (index == 1) View.VISIBLE else View.GONE
        settingsRoot.visibility = if (index == 2) View.VISIBLE else View.GONE
        navBrowse.setTextColor(getColor(if (index == 0) R.color.gf_pink else R.color.gf_text_muted))
        navActivity.setTextColor(getColor(if (index == 1) R.color.gf_pink else R.color.gf_text_muted))
        navSettings.setTextColor(getColor(if (index == 2) R.color.gf_pink else R.color.gf_text_muted))
        if (index == 1) {
            renderFeed()
            refreshStateCard()
        }
        if (index == 2) refreshSettings()
    }

    private fun renderFeed() {
        feedContainer.removeAllViews()
        val rows = app.activityLog.feedRows(200).filter { row ->
            if (currentFilter == null) true else row["kind"] == currentFilter
        }
        if (rows.isEmpty()) {
            feedContainer.addView(feedRow("😴", "Kuch nahi hua abhi", "GF ke actions yahan live dikhenge.", true))
            return
        }
        for (row in rows) {
            val icon = when (row["kind"]) {
                ActivityKinds.NAVIGATION -> "🧭"
                ActivityKinds.MEDIA -> "🎬"
                ActivityKinds.INPUT -> "✍️"
                ActivityKinds.PERCEPTION -> "📸"
                ActivityKinds.ERROR -> "⚠️"
                ActivityKinds.NOTE -> "💕"
                else -> "⚙️"
            }
            feedContainer.addView(feedRow(icon, "${row["time"]}  ${row["label"]}", row["detail"] as? String ?: "", row["ok"] == true))
        }
    }

    private fun feedRow(icon: String, label: String, detail: String, ok: Boolean): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(8, 10, 8, 10)
            setBackgroundResource(R.drawable.bg_card)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                setMargins(0, 3, 0, 3)
            }
        }
        val iconView = TextView(this).apply {
            text = icon
            textSize = 18f
            setPadding(0, 0, 10, 0)
        }
        row.addView(iconView)
        val textColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val labelView = TextView(this).apply {
            text = label
            textSize = 13f
            setTextColor(getColor(if (ok) R.color.gf_text else R.color.gf_red))
            maxLines = 4
        }
        textColumn.addView(labelView)
        if (detail.isNotBlank()) {
            val detailView = TextView(this).apply {
                text = detail
                textSize = 11f
                setTextColor(getColor(R.color.gf_text_muted))
                maxLines = 3
            }
            textColumn.addView(detailView)
        }
        row.addView(textColumn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        return row
    }

    private fun refreshStateCard() {
        app.state.tabCount = runCatching { app.engine.listTabs().size }.getOrDefault(app.state.tabCount)
        stateTitle.text = if (app.state.title.isNotBlank()) app.state.title else app.state.url
        val relay = app.relayStatus()
        val battery = batteryPercent()
        app.state.batteryPercent = battery
        val ram = (getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).let { manager ->
            val info = ActivityManager.MemoryInfo()
            manager.getMemoryInfo(info)
            ((info.totalMem - info.availMem) / (1024 * 1024)).toInt()
        }
        app.state.ramUsedMb = ram
        app.state.relayConnected = app.relay?.isConnected == true
        val pausedText = if (app.state.paused) " · ⏸ PAUSED BY YOU" else ""
        stateMeta.text = "GF Mode: ${if (app.state.gfMode) "ON" else "OFF"}$pausedText · Relay: $relay · " +
            "API: ${if (app.httpApi.isRunning) "127.0.0.1:${app.httpApi.port}" else "OFF"} · " +
            "🔋$battery% · RAM ${ram}MB · Tabs ${app.state.tabCount}"
        recapText.text = app.activityLog.todayRecap().let { recap ->
            val sites = (recap["sites"] as? List<*>)?.joinToString(", ")?.take(120)
            "Actions: ${recap["actions"]} · Navigation: ${recap["navigation"]} · Screenshots: ${recap["screenshots"]} · " +
                "Media: ${recap["media"]}" + (if (!sites.isNullOrBlank()) "\nSites: $sites" else "")
        }
        btnPauseGf.text = if (app.state.paused) "RESUME GF" else "PAUSE GF"
        btnPauseGf.setOnClickListener {
            if (app.state.paused) app.layer.setPaused(false) else app.layer.setPaused(true)
            refreshStateCard()
            toast(if (app.state.paused) "GF paused by you" else "GF resumed")
        }
    }

    private fun captureLiveThumbnail() {
        scope.launch {
            val frame = runCatching { app.engine.screencastFrame(45, 240) }.getOrNull() ?: return@launch
            val bitmap = BitmapFactory.decodeByteArray(frame, 0, frame.size) ?: return@launch
            livePlaceholder.visibility = View.GONE
            val image = ImageView(this@MainActivity).apply {
                setImageBitmap(bitmap)
                layoutParams = LinearLayout.LayoutParams(0, 130, 1f).apply { setMargins(0, 0, 8, 0) }
                scaleType = ImageView.ScaleType.CENTER_CROP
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
        }
        AlertDialog.Builder(this).setView(image).setPositiveButton("Close", null).show()
    }

    // ---------------- settings ----------------

    private fun wireSettings() {
        switchGfMode.setOnCheckedChangeListener { _, checked ->
            if (checked != app.state.gfMode) setGfMode(checked)
        }
        findViewById<Button>(R.id.btnCopyToken).setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("gf-master-token", app.masterToken()))
            tokenOutput.text = "Master token clipboard me copy ho gaya (kisi ko dikhana mat!).\n" + mask(app.masterToken())
            toast("Master token copied")
        }
        findViewById<Button>(R.id.btnIssueToken).setOnClickListener {
            val issued = app.layer.access.issue("device", "read", 24.0)
            app.persistSecrets()
            tokenOutput.text = "Scoped (read) token — sirf ek baar dikhega:\n${issued.token}\nExpires: ${java.util.Date(issued.expiresAt)}"
            toast("Scoped token issued (read-only, 24h)")
        }
        findViewById<Button>(R.id.btnViewTokens).setOnClickListener {
            val rows = app.layer.access.list()
            tokenOutput.text = if (rows.isEmpty()) "Koi issued token nahi hai."
            else rows.joinToString("\n") { "• ${it["label"]} · ${it["scope"]} · prefix ${it["prefix"]} · expired=${it["expired"]}" }
        }
        findViewById<Button>(R.id.btnSaveRelay).setOnClickListener {
            val url = relayUrlInput.text.toString().trim()
            val key = relayKeyInput.text.toString().trim()
            app.prefs.edit()
                .putString(GfApp.KEY_RELAY_URL, url.ifBlank { null })
                .putString(GfApp.KEY_RELAY_HMAC, key.ifBlank { null })
                .apply()
            app.relay?.stop()
            app.relay = null
            app.applyRuntimePreferences()
            toast("Relay settings saved")
            refreshSettings()
        }
        findViewById<Button>(R.id.btnBackupNow).setOnClickListener { runBackup() }
        findViewById<Button>(R.id.btnRestoreBackup).setOnClickListener { runRestore() }
        findViewById<Button>(R.id.btnNativeBrowserSettings).setOnClickListener {
            startActivity(Intent(this, SetupActivity::class.java))
        }
        findViewById<Button>(R.id.btnSetupChecklist).setOnClickListener {
            startActivity(Intent(this, SetupActivity::class.java))
        }
    }

    private fun setGfMode(enabled: Boolean) {
        app.setGfModeEnabled(enabled)
        if (enabled) {
            GfModeService.start(this)
            app.activityLog.publish(ActivityKinds.SYSTEM, "GF Mode ON — channels up on 127.0.0.1:8787")
        } else {
            GfModeService.stop(this)
            app.emergencyStopAgentChannels()
            app.activityLog.publish(ActivityKinds.SYSTEM, "GF Mode OFF — listener + relay closed")
        }
        refreshSettings()
        refreshStateCard()
        toast(if (enabled) "GF Mode ON — agent connect kar sakta hai" else "GF Mode OFF — channels dead")
    }

    private fun refreshSettings() {
        switchGfMode.isChecked = app.state.gfMode
        connectInfo.text = buildString {
            append("api: ")
            append(if (app.httpApi.isRunning) "http://127.0.0.1:${app.httpApi.port}" else "OFF")
            append("  ·  relay: ")
            append(app.relayStatus())
            append("  ·  master token: ")
            append(mask(app.masterToken()))
        }
        relayUrlInput.setText(app.prefs.getString(GfApp.KEY_RELAY_URL, "") ?: "")
        relayKeyInput.setText(app.prefs.getString(GfApp.KEY_RELAY_HMAC, "") ?: "")
        val backups = backupDir().listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()
        backupInfo.text = if (backups.isEmpty()) "Koi backup nahi hai abhi."
        else backups.take(3).joinToString("\n") { "${it.name} · ${it.length() / 1024} KB" }
    }

    private fun runBackup() {
        scope.launch(Dispatchers.IO) {
            val result = runCatching {
                val sources = buildList {
                    add(File(filesDir, "app_webview") to "app_webview")
                    add(File(filesDir, "gf") to "gf")
                }
                AbbBackup.create(sources, File(backupDir(), "gf-backup-${System.currentTimeMillis()}.abb"), AbbBackup.decodeKey(app.backupKeyHex()))
            }
            withContext(Dispatchers.Main) {
                result.onSuccess { created ->
                    toast("Backup ready: ${created.files} files, ${created.bytes / 1024} KB")
                    app.activityLog.publish(ActivityKinds.SYSTEM, "Backup exported: ${created.files} files")
                }.onFailure { toast("Backup failed: ${it.message?.take(80)}") }
            }
        }
    }

    private fun runRestore() {
        val latest = backupDir().listFiles()?.sortedByDescending { it.lastModified() }?.firstOrNull()
        if (latest == null) {
            toast("Pehle backup export karo.")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Restore ${latest.name}?")
            .setMessage("Ye current browser data replace karega (tabs/cookies/settings) — backup se restore hoga. Continue?")
            .setPositiveButton("Restore") { _, _ ->
                scope.launch(Dispatchers.IO) {
                    val result = runCatching {
                        AbbBackup.restore(latest, AbbBackup.decodeKey(app.backupKeyHex()), File(filesDir, "restored-profile"))
                    }
                    withContext(Dispatchers.Main) {
                        result.onSuccess { verify ->
                            toast("Restored ${verify.files} files (verified sha256)")
                            backupInfo.text = "Restored ${verify.files} files from ${latest.name} (sha256 verified).\nApp restart karke effect dekho."
                        }.onFailure { toast("Restore failed: ${it.message?.take(80)}") }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun backupDir(): File = File(getExternalFilesDir(null) ?: filesDir, "GF_SHARE/backups").apply { mkdirs() }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun mask(token: String): String = if (token.length <= 8) "—" else token.take(4) + "…" + token.takeLast(4)

    private fun batteryPercent(): Int = runCatching {
        val manager = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }.getOrDefault(-1)

    private fun hideKeyboard() {
        val inputMethodManager = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        inputMethodManager.hideSoftInputFromWindow(urlInput.windowToken, 0)
    }

    private fun maybeAskNotificationPermission() {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            runCatching {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        app.engine.attachContainer(webContainer)
        if (::switchGfMode.isInitialized) refreshStateCard()
    }

    override fun onPause() {
        super.onPause()
        // WebView stays alive (tabs persist); the Activity detaches the container view only.
        app.engine.detachContainer()
    }

    override fun onDestroy() {
        app.activityLog.removeListener(activityListener)
        handler.removeCallbacks(uiTick)
        scope.cancel()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (currentTab != 0) {
            showTab(0)
            return
        }
        scope.launch {
            val canGoBack = runCatching { app.engine.evaluate("history.length") }.getOrNull()
            val historyLength = (canGoBack as? Number)?.toInt() ?: 1
            if (historyLength > 1) {
                runCatching { app.engine.back() }
            } else {
                @Suppress("DEPRECATION")
                super.onBackPressed()
            }
        }
    }
}
