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

    fun parseEnvelope(raw: String): Envelope? = runCatching {
        require(withinDepth(raw))
        val outer = json.parseToJsonElement(raw) as? JsonObject ?: return null
        val value = outer["args"]
        val args = when (value) {
            null, JsonNull -> "{}"
            is JsonPrimitive -> if (value.isString) value.content else null
            // The legacy mode signed Android org.json's normalized object, not
            // the original JSON bytes. Keep that historical representation.
            is JsonObject -> (JSONObject(raw).opt("args") as? JSONObject)?.toString()
            else -> null
        }
        val timestampText = primitive(outer["ts"])
        val timestamp = timestampText.toLongOrNull()
            ?: timestampText.toDoubleOrNull()?.takeIf { it.isFinite() }?.toLong()
            ?: 0L
        Envelope(primitive(outer["id"]), timestamp, primitive(outer["op"]), args, primitive(outer["sig"]))
    }.getOrNull()

    fun parseVerifiedArgs(argsJson: String): JSONObject? = runCatching {
        require(withinDepth(argsJson))
        val parsed = json.parseToJsonElement(argsJson) as? JsonObject ?: return null
        toOrg(parsed) as JSONObject
    }.getOrNull()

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
