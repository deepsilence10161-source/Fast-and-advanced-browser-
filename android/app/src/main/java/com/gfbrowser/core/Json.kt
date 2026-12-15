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

    // Android's JSONArray.put(Object) doesn't reliably wrap Map/List values.
    // Convert every level explicitly, so arrays of tab maps remain objects on
    // both Android org.json and the host-JVM org.json test implementation.
    private fun valueOf(value: Any?): Any = when (value) {
        null, JSONObject.NULL -> JSONObject.NULL
        is JSONObject, is JSONArray, is Boolean, is Int, is Long, is Double, is String -> value
        is Number -> value.toDouble()
        is Map<*, *> -> JSONObject().also { nested ->
            for ((nestedKey, nestedValue) in value) put(nested, nestedKey.toString(), nestedValue)
        }
        is Iterable<*> -> JSONArray().also { array ->
            for (item in value) array.put(valueOf(item))
        }
        is Array<*> -> JSONArray().also { array ->
            for (item in value) array.put(valueOf(item))
        }
        else -> value.toString()
    }

    fun put(out: JSONObject, key: String, value: Any?) {
        out.put(key, valueOf(value))
    }

    fun objOf(source: Map<String, Any?>): JSONObject {
        val out = JSONObject()
        for ((key, value) in source) put(out, key, value)
        return out
    }

    fun parse(raw: String): JSONObject = JSONObject(raw)

    fun str(source: JSONObject?, key: String, fallback: String? = null): String? {
        if (source == null || !source.has(key) || source.isNull(key)) return fallback
        val value = source.optString(key, "")
        return value.ifEmpty { fallback }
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
