package com.gfbrowser.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/** Bounded activity feed. New persisted rows use Keystore-backed encrypted preferences. */
class ActivityLog(context: Context, encrypted: SecretStore) : ActivitySink {
    private val journal = ActivityJournalStore(File(context.filesDir, "gf/activity.json"), encrypted)
    private val events = CopyOnWriteArrayList<ActivityEvent>()
    private val listeners = CopyOnWriteArrayList<(ActivityEvent) -> Unit>()
    private val idGen = AtomicLong(0)
    private val maxEntries = 800
    private val stamp = SimpleDateFormat("HH:mm:ss", Locale.US)

    init {
        load()
    }

    fun storageWarning(): Boolean = journal.storageWarning
    fun hasLegacyFile(): Boolean = journal.hasLegacyFile()

    fun addListener(listener: (ActivityEvent) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (ActivityEvent) -> Unit) {
        listeners.remove(listener)
    }

    override fun publish(kind: String, label: String, detail: String, ok: Boolean) {
        val event = ActivityEvent(
            id = idGen.incrementAndGet(),
            timestampMs = System.currentTimeMillis(),
            kind = kind,
            label = label.take(300),
            detail = detail.take(400),
            ok = ok,
        )
        events.add(event)
        while (events.size > maxEntries) events.removeAt(0)
        for (listener in listeners) runCatching { listener(event) }
        schedulePersist()
    }

    fun snapshot(filter: String? = null): List<ActivityEvent> {
        val all = events.toList()
        if (filter.isNullOrBlank() || filter == "all") return all
        return all.filter { it.kind == filter }
    }

    fun clear() {
        events.clear()
        schedulePersist()
    }

    fun todayRecap(): Map<String, Any?> {
        val dayStart = startOfToday()
        val today = events.filter { it.timestampMs >= dayStart }
        val sites = today.mapNotNull { event ->
            Regex("https?://([^/\\s]+)").find(event.detail + " " + event.label)?.groupValues?.get(1)?.removePrefix("www.")
        }.toSet()
        return linkedMapOf(
            "actions" to today.size,
            "screenshots" to today.count { it.kind == ActivityKinds.PERCEPTION },
            "media" to today.count { it.kind == ActivityKinds.MEDIA },
            "navigation" to today.count { it.kind == ActivityKinds.NAVIGATION },
            "sites" to sites.take(12),
            "paused" to today.count { it.label.contains("paused", ignoreCase = true) },
        )
    }

    fun feedRows(limit: Int = 300): List<Map<String, Any?>> =
        snapshot().takeLast(limit).reversed().map { event ->
            linkedMapOf(
                "id" to event.id,
                "time" to stamp.format(Date(event.timestampMs)),
                "kind" to event.kind,
                "label" to event.label,
                "detail" to event.detail,
                "ok" to event.ok,
            )
        }

    private fun startOfToday(): Long {
        val calendar = java.util.Calendar.getInstance()
        calendar.set(java.util.Calendar.HOUR_OF_DAY, 0)
        calendar.set(java.util.Calendar.MINUTE, 0)
        calendar.set(java.util.Calendar.SECOND, 0)
        calendar.set(java.util.Calendar.MILLISECOND, 0)
        return calendar.timeInMillis
    }

    @Volatile private var persistPending = false

    private fun schedulePersist() {
        if (persistPending) return
        persistPending = true
        Thread {
            runCatching {
                Thread.sleep(400)
                persistPending = false
                persist()
            }
        }.apply { isDaemon = true }.start()
    }

    @Synchronized
    private fun persist() {
        runCatching {
            val array = JSONArray()
            for (event in events.takeLast(400)) {
                array.put(
                    JSONObject().apply {
                        put("id", event.id)
                        put("ts", event.timestampMs)
                        put("kind", event.kind)
                        put("label", event.label)
                        put("detail", event.detail)
                        put("ok", event.ok)
                    }
                )
            }
            journal.save(array.toString())
        }.onFailure { journal.preserveUnreadableData() }
    }

    private fun load() {
        val raw = journal.load() ?: return
        runCatching {
            val array = JSONArray(raw)
            for (index in 0 until array.length()) {
                val item = array.getJSONObject(index)
                events.add(
                    ActivityEvent(
                        id = item.optLong("id", index.toLong()),
                        timestampMs = item.optLong("ts"),
                        kind = item.optString("kind"),
                        label = item.optString("label"),
                        detail = item.optString("detail", ""),
                        ok = item.optBoolean("ok", true),
                    )
                )
            }
            idGen.set((events.maxOfOrNull { it.id } ?: 0L) + 1)
        }.onFailure {
            // Preserve an unreadable old/protected journal rather than replacing
            // it with a new empty feed on the next event.
            events.clear()
            journal.preserveUnreadableData()
        }
    }
}
