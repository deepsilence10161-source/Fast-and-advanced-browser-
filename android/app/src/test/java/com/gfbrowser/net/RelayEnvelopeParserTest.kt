package com.gfbrowser.net

import com.gfbrowser.core.HmacEnvelope
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RelayEnvelopeParserTest {
    @Test fun signedStringIsPreservedExactlyAndTreeConversionDoesNotReserializeIt() {
        val args = "{ \"js\" : \"1 + 1\", \"x\": [true, null, 7, 2.5, {\"unicode\":\"नमस्ते 😀\"}] }"
        val signature = HmacEnvelope.sign("nonsecret-test-key", "id", 123L, "evaluate", args)
        val wire = JSONObject().put("id", "id").put("ts", 123L).put("op", "evaluate")
            .put("args", args).put("sig", signature).toString()
        val parsed = RelayEnvelopeParser.parseEnvelope(wire)!!
        assertEquals(args, parsed.argsJson)
        assertTrue(HmacEnvelope.verify("nonsecret-test-key", parsed.id, parsed.timestamp, parsed.operation, parsed.argsJson!!, parsed.signature))
        assertFalse(HmacEnvelope.verify("nonsecret-test-key", parsed.id, parsed.timestamp, parsed.operation, args.replace(" : ", ":"), parsed.signature))
        val converted = RelayEnvelopeParser.parseVerifiedArgs(parsed.argsJson!!)!!
        assertEquals("1 + 1", converted.getString("js"))
        val array = converted.getJSONArray("x")
        assertTrue(array.getBoolean(0))
        assertTrue(array.isNull(1))
        assertEquals(7, array.getInt(2))
        assertEquals(2.5, array.getDouble(3), 0.0001)
        assertEquals("नमस्ते 😀", array.getJSONObject(4).getString("unicode"))
        assertEquals(args, parsed.argsJson) // no mutation or re-serialization
    }

    @Test fun legacyObjectAndAbsentArgumentsRetainPreviousWireContract() {
        val raw = """{"id":"fixture","ts":123,"op":"health","args":{"value":"a/b","n":7},"sig":"x"}"""
        val parsed = RelayEnvelopeParser.parseEnvelope(raw)!!
        assertEquals(JSONObject(raw).getJSONObject("args").toString(), parsed.argsJson)
        assertEquals("{}", RelayEnvelopeParser.parseEnvelope("""{"id":"i","ts":123,"op":"health"}""")!!.argsJson)
        assertEquals("{}", RelayEnvelopeParser.parseEnvelope("""{"args":null}""")!!.argsJson)
        assertNull(RelayEnvelopeParser.parseEnvelope("""{"args":42}""")!!.argsJson)
        assertNull(RelayEnvelopeParser.parseEnvelope("""{"args":[]}""")!!.argsJson)
    }

    @Test fun legacyLenientSyntaxAndOptCoercionsUseOldParserWithoutChangingSignedArgs() {
        val args = "{ 'js' : '1 + 1' }"
        val raw = """{'id':7,'ts':'123','op':'evaluate','args':""" + JSONObject.quote(args) + """,'sig':'legacy'}"""
        val before = JSONObject(raw)
        val parsed = RelayEnvelopeParser.parseEnvelope(raw)!!
        assertEquals(before.optString("id"), parsed.id)
        assertEquals(before.optLong("ts"), parsed.timestamp)
        assertEquals(args, parsed.argsJson)
        assertEquals("1 + 1", RelayEnvelopeParser.parseVerifiedArgs(parsed.argsJson!!)!!.getString("js"))
        assertEquals(args, parsed.argsJson)
    }

    @Test fun malformedWrongShapeAndExcessiveNestingFailClosed() {
        assertNull(RelayEnvelopeParser.parseEnvelope("not JSON"))
        assertNull(RelayEnvelopeParser.parseEnvelope("[]"))
        assertNull(RelayEnvelopeParser.parseVerifiedArgs("[]"))
        assertNull(RelayEnvelopeParser.parseVerifiedArgs("{broken"))
        val tooDeep = "{\"a\":" + "[".repeat(129) + "0" + "]".repeat(129) + "}"
        assertNull(RelayEnvelopeParser.parseVerifiedArgs(tooDeep))
        val escapedBraces = """{"s":"[[[{\\\"x\\\":\\\"}\\\"}]]]"}"""
        assertNotNull(RelayEnvelopeParser.parseVerifiedArgs(escapedBraces))
    }
}
