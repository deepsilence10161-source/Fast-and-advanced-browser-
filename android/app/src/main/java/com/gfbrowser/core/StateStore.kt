package com.gfbrowser.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/** Shared state snapshot persisted by the app and evaluated by the pure command layer. */
data class AgentState(
    @Volatile var gfMode: Boolean = false,
    @Volatile var paused: Boolean = false,
    @Volatile var intervention: Boolean = false,
    @Volatile var interventionMarkers: List<String> = emptyList(),
    @Volatile var url: String = "about:blank",
    @Volatile var title: String = "",
    @Volatile var tabCount: Int = 1,
    @Volatile var batteryPercent: Int = -1,
    @Volatile var ramUsedMb: Int = -1,
    var appVersion: String = "1.2.1",
    var engine: String = "webview",
    @Volatile var consoleLog: List<Map<String, Any?>> = emptyList(),
    @Volatile var errors: List<Map<String, Any?>> = emptyList(),
    @Volatile var dialogs: List<Map<String, Any?>> = emptyList(),
    @Volatile var passwordFieldFocused: Boolean = false,
    @Volatile var downloads: List<Map<String, Any?>> = emptyList(),
    @Volatile var relayConnected: Boolean = false,
    @Volatile var lastHeartbeatMs: Long = 0L,
) {
    // Invalidates in-flight agent captures across OFF/pause even after a quick resume.
    internal val modeGeneration = AtomicLong()
}

/** Persisted little key-value settings (SharedPreferences-backed on device). */
interface KeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)
}

class InMemoryStore : KeyValueStore {
    private val map = LinkedHashMap<String, String>()
    override fun getString(key: String): String? = map[key]
    override fun putString(key: String, value: String) {
        map[key] = value
    }

    override fun remove(key: String) {
        map.remove(key)
    }
}

object StateCodec {
    fun stateToJson(state: AgentState): String = Json.obj(
        "gf_mode" to state.gfMode,
        "paused" to state.paused,
        "intervention" to state.intervention,
        "intervention_markers" to state.interventionMarkers,
        "url" to state.url,
        "title" to state.title,
        "tab_count" to state.tabCount,
        "battery_percent" to state.batteryPercent,
        "ram_used_mb" to state.ramUsedMb,
        "app_version" to state.appVersion,
        "engine" to state.engine,
        "console" to state.consoleLog,
        "errors" to state.errors,
        "dialogs" to state.dialogs,
        "password_field_focused" to state.passwordFieldFocused,
        "downloads" to state.downloads,
        "relay_connected" to state.relayConnected,
        "last_heartbeat_ms" to state.lastHeartbeatMs,
    ).toString()

    fun stateFromJson(raw: String?): AgentState {
        if (raw.isNullOrBlank()) return AgentState()
        return runCatching {
            val json = JSONObject(raw)
            AgentState(
                gfMode = json.optBoolean("gf_mode", false),
                paused = json.optBoolean("paused", false),
                intervention = json.optBoolean("intervention", false),
                interventionMarkers = json.optJSONArray("intervention_markers")?.let { array ->
                    (0 until array.length()).map { array.optString(it) }
                } ?: emptyList(),
                url = json.optString("url", "about:blank"),
                title = json.optString("title", ""),
                tabCount = json.optInt("tab_count", 1),
                batteryPercent = json.optInt("battery_percent", -1),
                ramUsedMb = json.optInt("ram_used_mb", -1),
                appVersion = json.optString("app_version", "1.2.1"),
                engine = json.optString("engine", "webview"),
                consoleLog = json.optJSONArray("console")?.let { toList(it) } ?: emptyList(),
                errors = json.optJSONArray("errors")?.let { toList(it) } ?: emptyList(),
                dialogs = json.optJSONArray("dialogs")?.let { toList(it) } ?: emptyList(),
                passwordFieldFocused = json.optBoolean("password_field_focused", false),
                downloads = json.optJSONArray("downloads")?.let { toList(it) } ?: emptyList(),
                relayConnected = json.optBoolean("relay_connected", false),
                lastHeartbeatMs = json.optLong("last_heartbeat_ms", 0L),
            )
        }.getOrElse { AgentState() }
    }

    private fun toList(array: JSONArray): List<Map<String, Any?>> {
        val out = ArrayList<Map<String, Any?>>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val map = LinkedHashMap<String, Any?>()
            for (key in item.keys()) map[key] = item.opt(key)
            out += map
        }
        return out
    }
}

/** Activity-feed event, the "Kartoot Panel" data unit. */
data class ActivityEvent(
    val id: Long,
    val timestampMs: Long,
    val kind: String,
    val label: String,
    val detail: String = "",
    val ok: Boolean = true,
)

/** Never put arbitrary agent-written note text on a lock-screen notification. */
object ActivityNotificationPolicy {
    fun label(event: ActivityEvent): String =
        if (event.kind == ActivityKinds.NOTE) "GF ने एक गतिविधि दर्ज की" else event.label
}

object ActivityKinds {
    const val NAVIGATION = "navigation"
    const val MEDIA = "media"
    const val INPUT = "input"
    const val PERCEPTION = "perception"
    const val ERROR = "error"
    const val SYSTEM = "system"
    const val NOTE = "note"
}
