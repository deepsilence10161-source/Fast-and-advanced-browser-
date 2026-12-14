package com.gfbrowser.core

import org.json.JSONArray
import org.json.JSONObject

/** Tiny JSON helpers over org.json (no reflection, deterministic, JVM-testable). */
object Json {
    fun obj(vararg pairs: Pair<String, Any?>): JSONObject {
        val out = JSONObject()
        for ((key, value) in pairs) put(out, key, value)
        return out
    }

    fun put(out: JSONObject, key: String, value: Any?) {
        when (value) {
            null -> out.put(key, JSONObject.NULL)
            is JSONObject, is JSONArray, is Boolean, is Int, is Long, is Double, is String -> out.put(key, value)
            is Number -> out.put(key, value.toDouble())
            is Map<*, *> -> {
                val nested = JSONObject()
                for ((nestedKey, nestedValue) in value) put(nested, nestedKey.toString(), nestedValue)
                out.put(key, nested)
            }
            is Iterable<*> -> {
                val array = JSONArray()
                for (item in value) array.put(item ?: JSONObject.NULL)
                out.put(key, array)
            }
            else -> out.put(key, value.toString())
        }
    }

    fun objOf(source: Map<String, Any?>): JSONObject {
        val out = JSONObject()
        for ((key, value) in source) put(out, key, value)
        return out
    }

    fun parse(raw: String): JSONObject = JSONObject(raw)

    fun str(source: JSONObject?, key: String, fallback: String? = null): String? {
        if (source == null || !source.has(key) || source.isNull(key)) return fallback
        return source.optString(key, fallback ?: return null).takeIf { it.isNotEmpty() } ?: fallback
    }

    fun int(source: JSONObject?, key: String, fallback: Int): Int =
        if (source == null || !source.has(key) || source.isNull(key)) fallback else source.optInt(key, fallback)

    fun long(source: JSONObject?, key: String, fallback: Long): Long =
        if (source == null || !source.has(key) || source.isNull(key)) fallback else source.optLong(key, fallback)

    fun double(source: JSONObject?, key: String, fallback: Double): Double =
        if (source == null || !source.has(key) || source.isNull(key)) fallback else source.optDouble(key, fallback)

    fun bool(source: JSONObject?, key: String, fallback: Boolean): Boolean =
        if (source == null || !source.has(key) || source.isNull(key)) fallback else source.optBoolean(key, fallback)

    fun exists(source: JSONObject?, key: String): Boolean =
        source != null && source.has(key) && !source.isNull(key)
}
