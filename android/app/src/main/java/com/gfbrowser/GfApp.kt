package com.gfbrowser

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.gfbrowser.core.AccessStore
import com.gfbrowser.core.ActivityLog
import com.gfbrowser.core.AgentState
import com.gfbrowser.core.CommandLayer
import com.gfbrowser.core.EngineBridge
import com.gfbrowser.core.GfConfig
import com.gfbrowser.core.KeyValueStore
import com.gfbrowser.core.MetricsTracker
import com.gfbrowser.core.RateLimiter
import com.gfbrowser.net.HttpApi
import com.gfbrowser.net.RelayClient
import com.gfbrowser.web.WebViewEngine
import java.security.SecureRandom

/** Process-wide singleton. Keeps the agent engine alive while any activity or service runs. */
class GfApp : Application() {
    lateinit var prefs: SharedPreferences
    lateinit var activityLog: ActivityLog
    lateinit var state: AgentState
    lateinit var engine: WebViewEngine
    lateinit var layer: CommandLayer
    lateinit var httpApi: HttpApi
    var relay: RelayClient? = null
        private set

    val config: GfConfig get() = GfConfig(
        relayUrl = prefs.getString(KEY_RELAY_URL, null)?.takeIf { it.isNotBlank() },
        relayHmacKey = prefs.getString(KEY_RELAY_HMAC, null)?.takeIf { it.isNotBlank() },
    )

    private val store = object : KeyValueStore {
        override fun getString(key: String): String? = prefs.getString(key, null)
        override fun putString(key: String, value: String) {
            prefs.edit().putString(key, value).apply()
        }

        override fun remove(key: String) {
            prefs.edit().remove(key).apply()
        }
    }

    @Volatile private var initialised = false

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences("gf_browser", Context.MODE_PRIVATE)
        ensureSecrets()
        activityLog = ActivityLog(this)
        state = AgentState(
            gfMode = prefs.getBoolean(KEY_GF_MODE, false),
            appVersion = BuildConfigVersion.NAME,
            engine = "webview-cdp",
        )
        engine = WebViewEngine(this, state)
        val cfg = config
        val access = AccessStore(prefs.getString(KEY_ACCESS_TOKENS, "[]"))
        layer = CommandLayer(
            config = cfg,
            engine = engine,
            state = state,
            rate = RateLimiter(cfg.actionRateLimit, cfg.actionRateWindowSeconds),
            metrics = MetricsTracker(),
            access = access,
            activity = activityLog,
        )
        httpApi = HttpApi(layer) { prefs.getString(KEY_MASTER_TOKEN, "") ?: "" }
        initialised = true
        applyRuntimePreferences()
    }

    private fun ensureSecrets() {
        if (prefs.getString(KEY_MASTER_TOKEN, null).isNullOrBlank()) {
            val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val token = "gf_" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            prefs.edit().putString(KEY_MASTER_TOKEN, token).apply()
        }
        if (prefs.getString(KEY_BACKUP_KEY, null).isNullOrBlank()) {
            val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
            prefs.edit().putString(KEY_BACKUP_KEY, bytes.joinToString("") { b -> "%02x".format(b) }).apply()
        }
    }

    /** Persists access-token fingerprints and applies GF Mode side effects. */
    fun persistSecrets() {
        prefs.edit().putString(KEY_ACCESS_TOKENS, layer.access.serialize()).apply()
    }

    fun masterToken(): String = prefs.getString(KEY_MASTER_TOKEN, "") ?: ""

    fun backupKeyHex(): String = prefs.getString(KEY_BACKUP_KEY, "") ?: ""

    fun setGfModeEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_GF_MODE, enabled).apply()
        layer.setGfMode(enabled)
        applyRuntimePreferences()
        persistSecrets()
    }

    fun applyRuntimePreferences() {
        if (state.gfMode) {
            if (!httpApi.isRunning) {
                runCatching { httpApi.start("127.0.0.1", 8787) }
            }
            val relayUrl = prefs.getString(KEY_RELAY_URL, null)
            val relayKey = prefs.getString(KEY_RELAY_HMAC, null)
            if (!relayUrl.isNullOrBlank() && !relayKey.isNullOrBlank() && relay == null) {
                relay = RelayClient(layer, relayUrl, relayKey).also { it.start() }
            }
        } else {
            httpApi.stop()
            relay?.stop()
            relay = null
        }
    }

    /** Stops and clears the relay client (used from Settings when relay config changes). */
    fun stopRelay() {
        relay?.stop()
        relay = null
    }

    /** Hard kill for panic handling: closes listener and relay instantly. */
    fun emergencyStopAgentChannels() {
        httpApi.stop()
        relay?.stop()
        relay = null
    }

    fun relayStatus(): String = when {
        !state.gfMode -> "OFF"
        relay == null -> "not configured"
        relay?.isConnected == true -> "connected"
        else -> "reconnecting"
    }

    companion object {
        const val KEY_MASTER_TOKEN = "master_token"
        const val KEY_BACKUP_KEY = "backup_key"
        const val KEY_ACCESS_TOKENS = "access_tokens"
        const val KEY_GF_MODE = "gf_mode"
        const val KEY_RELAY_URL = "relay_url"
        const val KEY_RELAY_HMAC = "relay_hmac"
    }
}

object BuildConfigVersion {
    const val NAME = "1.0-mvp"
    const val VERSION_CODE = 1
}
