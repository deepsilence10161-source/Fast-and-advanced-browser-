package com.gfbrowser.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject

/**
 * Reflection-free tree parsing. For the normal string-args protocol, argsJson is
 * the exact decoded signed string: it is verified before it is parsed and is
 * never serialized again. Legacy object args retain the old org.json
 * pre-verification canonicalization for compatibility, which is not portable.
 * Rare legacy org.json extensions and primitive coercions use the previous
 * non-reflective org.json parser; they never alter the signed args string.
 */
internal object RelayEnvelopeParser {
    private const val MAX_DEPTH = 128
    private val json = Json { isLenient = false }

    internal data class Envelope(
        val id: String,
        val timestamp: Long,
        val operation: String,
        val argsJson: String?,
        val signature: String,
    )

    fun parseEnvelope(raw: String): Envelope? {
        if (!withinDepth(raw)) return null
        // Kotlinx is the ordinary strict-JSON path. The previous Android parser
        // accepted additional legacy JSON syntax; preserve it with a fallback.
        return runCatching { parseStandardEnvelope(raw) }.getOrNull() ?: legacyEnvelope(raw)
    }

    private fun parseStandardEnvelope(raw: String): Envelope? {
        val outer = json.parseToJsonElement(raw) as? JsonObject ?: return null
        // Historical optString/optLong also coerced unusual non-string id/op/sig
        // and non-integer timestamp values. Delegate those cases to the former
        // parser rather than silently changing what is authenticated.
        for (name in listOf("id", "op", "sig")) {
            val value = outer[name]
            if (value != null && value !is JsonNull && (value !is JsonPrimitive || !value.isString)) {
                return legacyEnvelope(raw)
            }
        }
        val timestamp = outer["ts"]
        if (timestamp != null && timestamp !is JsonNull &&
            (timestamp !is JsonPrimitive || timestamp.isString || timestamp.content.toLongOrNull() == null)) {
            return legacyEnvelope(raw)
        }
        val value = outer["args"]
        val args = when (value) {
            null, JsonNull -> "{}"
            is JsonPrimitive -> if (value.isString) value.content else null
            // Legacy mode signed Android org.json's normalized object, not the
            // original JSON bytes. Keep that historical representation.
            is JsonObject -> (JSONObject(raw).opt("args") as? JSONObject)?.toString()
            else -> null
        }
        return Envelope(primitive(outer["id"]), primitive(timestamp).toLongOrNull() ?: 0L,
            primitive(outer["op"]), args, primitive(outer["sig"]))
    }

    private fun legacyEnvelope(raw: String): Envelope? = runCatching {
        val outer = JSONObject(raw)
        val value = outer.opt("args")
        val args = when (value) {
            is String -> value
            is JSONObject -> value.toString() // legacy object representation before HMAC
            null, JSONObject.NULL -> "{}"
            else -> null
        }
        Envelope(outer.optString("id"), outer.optLong("ts"), outer.optString("op"), args, outer.optString("sig"))
    }.getOrNull()

    fun parseVerifiedArgs(argsJson: String): JSONObject? {
        if (!withinDepth(argsJson)) return null
        val standard = runCatching {
            val parsed = json.parseToJsonElement(argsJson) as? JsonObject ?: return@runCatching null
            toOrg(parsed) as JSONObject
        }.getOrNull()
        // Fallback retains legacy Android org.json grammar after HMAC succeeds;
        // the exact signed argsJson is never serialized or modified.
        return standard ?: runCatching { JSONObject(argsJson) }.getOrNull()
    }

    private fun primitive(value: JsonElement?): String =
        if (value is JsonPrimitive && value !is JsonNull) value.content else ""

    // This conversion operates directly on the parsed tree. It never converts
    // the verified arguments back to JSON text.
    private fun toOrg(value: JsonElement): Any = when (value) {
        JsonNull -> JSONObject.NULL
        is JsonObject -> JSONObject().also { result ->
            for ((key, item) in value) result.put(key, toOrg(item))
        }
        is JsonArray -> JSONArray().also { result ->
            for (item in value) result.put(toOrg(item))
        }
        is JsonPrimitive -> if (value.isString) value.content else when (value.content) {
            "true" -> true
            "false" -> false
            else -> value.content.toLongOrNull()?.let { number ->
                if (number in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) number.toInt() else number
            } ?: (value.content.toDoubleOrNull()?.takeIf { it.isFinite() }
                ?: throw IllegalArgumentException("Unsupported JSON number"))
        }
    }

    /** Bound nesting *before* parsing to prevent recursive parser exhaustion. */
    private fun withinDepth(raw: String): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (char in raw) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    char == '\\' -> escaped = true
                    char == '"' -> inString = false
                }
            } else {
                when (char) {
                    '"' -> inString = true
                    '{', '[' -> if (++depth > MAX_DEPTH) return false
                    '}', ']' -> depth--
                }
            }
        }
        return true // Kotlinx still validates the complete JSON grammar.
    }
}
