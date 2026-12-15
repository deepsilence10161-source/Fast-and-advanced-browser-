package com.gfbrowser

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.gfbrowser.core.AccessStore
import com.gfbrowser.core.ActivityLog
import com.gfbrowser.core.AgentState
import com.gfbrowser.core.AgentSitePolicy
import com.gfbrowser.core.OriginPolicy
import com.gfbrowser.core.RelayUrlPolicy
import com.gfbrowser.core.RelayBootstrap
import com.gfbrowser.core.CommandLayer
import com.gfbrowser.core.EngineBridge
import com.gfbrowser.core.GfConfig
import com.gfbrowser.core.KeyValueStore
import com.gfbrowser.core.MetricsTracker
import com.gfbrowser.core.RateLimiter
import com.gfbrowser.core.SecretMigration
import com.gfbrowser.core.SecretStore
import com.gfbrowser.net.HttpApi
import com.gfbrowser.net.BootstrapFetcher
import com.gfbrowser.net.RelayClient
import com.gfbrowser.web.WebViewEngine
import java.security.SecureRandom
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray

/** Process-wide singleton. Keeps the agent engine alive while any activity or service runs. */
@Suppress("DEPRECATION")
class GfApp : Application() {
    lateinit var prefs: SharedPreferences
    private lateinit var secrets: SharedPreferences
    lateinit var activityLog: ActivityLog
    lateinit var state: AgentState
    lateinit var engine: WebViewEngine
    lateinit var layer: CommandLayer
    lateinit var httpApi: HttpApi
    @Volatile var relay: RelayClient? = null
        private set
    private val bootstrapScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bootstrapFetcher = BootstrapFetcher()
    private var bootstrapJob: Job? = null
    private var relayGeneration = 0L
    private var activeRelayUrl: String? = null // never displayed or logged
    // Deliberately process-local: a persistence failure can never resurrect opt-in.
    @Volatile private var cdpInputOptIn = false

    val config: GfConfig get() = GfConfig(
        relayUrl = relayUrl(),
        relayHmacKey = relayHmacKey(),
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
        // Ignore and remove the short-lived prototype's persisted switch on upgrade.
        if (prefs.contains(KEY_CDP_INPUT)) prefs.edit().remove(KEY_CDP_INPUT).apply()
        val masterKey = MasterKey.Builder(this).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        secrets = EncryptedSharedPreferences.create(
            this,
            "gf_secure_secrets",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
        SecretMigration.migrate(
            PreferencesSecretStore(prefs),
            PreferencesSecretStore(secrets),
            setOf(KEY_MASTER_TOKEN, KEY_BACKUP_KEY, KEY_RELAY_URL, KEY_RELAY_HMAC),
        )
        ensureSecrets()
        activityLog = ActivityLog(this, PreferencesSecretStore(secrets))
        state = AgentState(
            gfMode = prefs.getBoolean(KEY_GF_MODE, false),
            appVersion = BuildConfigVersion.NAME,
            engine = "webview",
        )
        // Also override WebView's automatic debugging in debuggable builds.
        android.webkit.WebView.setWebContentsDebuggingEnabled(false)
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
            sitePolicy = { agentSitePolicy() },
            accessChanged = { updated ->
                if (!prefs.edit().putString(KEY_ACCESS_TOKENS, updated.serialize()).commit()) {
                    throw com.gfbrowser.core.ApiError.unavailable("Could not persist access-token fingerprints.")
                }
            },
        )
        httpApi = HttpApi(layer) { masterToken() }
        initialised = true
        applyRuntimePreferences()
        // Startup resolution is allowed with GF OFF, but never opens a WebSocket.
        if (relayMode() == "auto") ensureBootstrapResolution()
    }

    private fun ensureSecrets() {
        if (secrets.getString(KEY_MASTER_TOKEN, null).isNullOrBlank()) {
            val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val token = "gf_" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            bytes.fill(0)
            if (!secrets.edit().putString(KEY_MASTER_TOKEN, token).commit()) {
                throw IllegalStateException("Secure secret storage is unavailable.")
            }
        }
        if (secrets.getString(KEY_BACKUP_KEY, null).isNullOrBlank()) {
            val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val encoded = bytes.joinToString("") { b -> "%02x".format(b) }
            bytes.fill(0)
            if (!secrets.edit().putString(KEY_BACKUP_KEY, encoded).commit()) {
                throw IllegalStateException("Secure secret storage is unavailable.")
            }
        }
    }

    private class PreferencesSecretStore(private val prefs: SharedPreferences) : SecretStore {
        override fun read(key: String): String? = prefs.getString(key, null)
        override fun write(key: String, value: String): Boolean = prefs.edit().putString(key, value).commit()
        override fun removeAll(keys: Set<String>): Boolean {
            val editor = prefs.edit()
            keys.forEach { editor.remove(it) }
            return editor.commit()
        }
    }

    /** Persists access-token fingerprints and applies GF Mode side effects. */
    fun persistSecrets() {
        prefs.edit().putString(KEY_ACCESS_TOKENS, layer.access.serialize()).apply()
    }

    fun masterToken(): String = secrets.getString(KEY_MASTER_TOKEN, "") ?: ""

    fun backupKeyHex(): String = secrets.getString(KEY_BACKUP_KEY, "") ?: ""

    fun relayUrl(): String? = secrets.getString(KEY_RELAY_URL, null)?.takeIf { it.isNotBlank() }

    fun relayHmacKey(): String? = secrets.getString(KEY_RELAY_HMAC, null)?.takeIf { it.isNotBlank() }

    fun relayMode(): String = secrets.getString(KEY_RELAY_MODE, "manual") ?: "manual"

    fun relayBootstrapUrl(): String? = secrets.getString(KEY_RELAY_BOOTSTRAP_URL, null)?.takeIf { it.isNotBlank() }

    @Synchronized fun saveRelayCredentials(url: String?, key: String?) {
        require((url == null && key == null) || (RelayUrlPolicy.isAllowed(url) && !key.isNullOrBlank())) {
            "Relay configuration requires WSS without URL credentials."
        }
        if (!secrets.edit().putString(KEY_RELAY_URL, url).putString(KEY_RELAY_HMAC, key)
                .putString(KEY_RELAY_MODE, "manual").commit()) {
            throw IllegalStateException("Secure relay settings could not be saved.")
        }
        relayGeneration++
        bootstrapJob?.cancel()
        bootstrapJob = null
    }

    @Synchronized fun saveRelayBootstrap(configUrl: String, key: String) {
        require(RelayBootstrap.isConfigUrl(configUrl) && key.isNotBlank()) { "Bootstrap requires an HTTPS URL and a key." }
        val changed = relayBootstrapUrl() != configUrl || relayHmacKey() != key
        val editor = secrets.edit().putString(KEY_RELAY_BOOTSTRAP_URL, configUrl)
            .putString(KEY_RELAY_HMAC, key).putString(KEY_RELAY_MODE, "auto")
        if (changed) editor.putLong(KEY_RELAY_BOOTSTRAP_TIMESTAMP, 0L)
        if (!editor.commit()) throw IllegalStateException("Secure bootstrap settings could not be saved.")
        relayGeneration++
        bootstrapJob?.cancel()
        bootstrapJob = null
    }

    private fun readOrigins(key: String): Set<String> = runCatching {
        val array = JSONArray(prefs.getString(key, "[]"))
        (0 until array.length()).mapNotNull { OriginPolicy.configuredOrigin(array.optString(it)) }.toSet()
    }.getOrDefault(emptySet())

    fun agentSitePolicy(): AgentSitePolicy = AgentSitePolicy(
        mode = prefs.getString(KEY_SITE_POLICY, "off") ?: "off",
        allowedOrigins = readOrigins(KEY_SITE_ORIGINS),
    )

    fun bridgeOrigins(): Set<String> = readOrigins(KEY_BRIDGE_ORIGINS)

    fun cdpInputEnabled(): Boolean = cdpInputOptIn

    @Synchronized fun setCdpInputEnabled(enabled: Boolean) {
        if (enabled && !state.gfMode) throw IllegalStateException("GF Mode must be on before opting in.")
        // Chromium may force debugging on and ignore disable() on debug Android
        // images or debuggable apps, so this lifecycle cannot be promised there.
        if (enabled && (android.os.Build.TYPE != "user" ||
                (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0)) {
            throw IllegalStateException("CDP input requires a non-debuggable app on a user Android build.")
        }
        cdpInputOptIn = enabled
        if (!enabled) engine.disableCdpInputNow()
    }

    fun saveSecurityPolicies(mode: String, siteOrigins: Set<String>, bridgeOrigins: Set<String>) {
        require(mode == "off" || mode == "allowlist")
        require((siteOrigins + bridgeOrigins).all { OriginPolicy.configuredOrigin(it) == it })
        if (!prefs.edit().putString(KEY_SITE_POLICY, mode)
                .putString(KEY_SITE_ORIGINS, JSONArray(siteOrigins.sorted()).toString())
                .putString(KEY_BRIDGE_ORIGINS, JSONArray(bridgeOrigins.sorted()).toString()).commit()) {
            throw IllegalStateException("Security settings could not be saved.")
        }
        engine.refreshBridgeConfiguration()
    }

    @Synchronized fun setGfModeEnabled(enabled: Boolean) {
        // Publish OFF before cleanup so dispatchers see it even if I/O stalls.
        layer.setGfMode(enabled)
        if (!enabled) {
            cdpInputOptIn = false
            engine.stopAgentWorkNow()
        }
        prefs.edit().putBoolean(KEY_GF_MODE, enabled).apply()
        applyRuntimePreferences()
        persistSecrets()
    }

    @Synchronized fun applyRuntimePreferences() {
        if (state.gfMode) {
            if (!httpApi.isRunning) runCatching { httpApi.start("127.0.0.1", 8787) }
            if (relayMode() == "auto") {
                ensureBootstrapResolution()
            } else {
                val url = relayUrl()
                val key = relayHmacKey()
                if (RelayUrlPolicy.isAllowed(url) && !key.isNullOrBlank()) connectRelay(requireNotNull(url), key)
            }
        } else {
            cdpInputOptIn = false
            engine.stopAgentWorkNow()
            httpApi.stop()
            stopRelay()
            bootstrapJob?.cancel()
            bootstrapJob = null
            relayGeneration++
        }
    }

    @Synchronized private fun connectRelay(url: String, key: String) {
        if (!state.gfMode || !RelayUrlPolicy.isAllowed(url)) return
        if (relay != null && activeRelayUrl == url) return
        stopRelay()
        relay = RelayClient(layer, url, key).also { it.start() }
        activeRelayUrl = url
    }

    @Synchronized private fun ensureBootstrapResolution() {
        if (relayMode() != "auto" || bootstrapJob?.isActive == true) return
        val configUrl = relayBootstrapUrl() ?: return
        val key = relayHmacKey() ?: return
        val generation = relayGeneration
        bootstrapJob = bootstrapScope.launch {
            do {
                val latest = secrets.getLong(KEY_RELAY_BOOTSTRAP_TIMESTAMP, 0L)
                val found = bootstrapFetcher.fetch(configUrl, key, latest)
                synchronized(this@GfApp) {
                    if (generation != relayGeneration || relayMode() != "auto") return@launch
                    if (found != null && found.timestamp >= secrets.getLong(KEY_RELAY_BOOTSTRAP_TIMESTAMP, 0L)) {
                        if (secrets.edit().putLong(KEY_RELAY_BOOTSTRAP_TIMESTAMP, found.timestamp).commit() && state.gfMode) {
                            connectRelay(found.url, key)
                        }
                    }
                }
                if (!synchronized(this@GfApp) { state.gfMode }) break
                delay(60_000)
            } while (isActive)
        }
    }

    /** Stops and clears the relay client (used from Settings when relay config changes). */
    @Synchronized fun stopRelay() {
        relay?.stop()
        relay = null
        activeRelayUrl = null
    }

    /** Hard kill for panic handling: closes listener and relay instantly. */
    @Synchronized fun emergencyStopAgentChannels() {
        cdpInputOptIn = false
        engine.stopAgentWorkNow()
        httpApi.stop()
        stopRelay()
        bootstrapJob?.cancel()
        bootstrapJob = null
        relayGeneration++
    }

    fun relayStatus(): String = when {
        !state.gfMode -> "OFF"
        relay == null && relayMode() == "auto" -> "bootstrap pending"
        relay == null && relayUrl() != null && !RelayUrlPolicy.isAllowed(relayUrl()) -> "invalid secure URL"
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
        const val KEY_RELAY_MODE = "relay_mode"
        const val KEY_RELAY_BOOTSTRAP_URL = "relay_bootstrap_url"
        const val KEY_RELAY_BOOTSTRAP_TIMESTAMP = "relay_bootstrap_timestamp"
        const val KEY_SITE_POLICY = "site_policy"
        const val KEY_SITE_ORIGINS = "site_origins"
        const val KEY_BRIDGE_ORIGINS = "bridge_origins"
        const val KEY_CDP_INPUT = "cdp_input_explicit_opt_in"
    }
}

object BuildConfigVersion {
    const val NAME = "1.2.1"
    const val VERSION_CODE = 4
}
