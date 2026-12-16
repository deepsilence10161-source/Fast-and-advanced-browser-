package com.gfbrowser.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class LiveFrameWireTest {
    @Test fun base64PreflightNeverRejectsAnEncodedFrameThatCanFit() {
        val limit = 2L * 1024L * 1024L
        for (bytes in listOf(0, 1, 2, 3, 4, 127, 128, 999_999, 1_000_000)) {
            val actual = java.util.Base64.getEncoder().encodeToString(ByteArray(bytes)).length.toLong()
            assertEquals(actual, LiveFrameWire.minimumBase64Bytes(bytes))
            assertTrue(LiveFrameWire.mayFit(bytes, limit - actual, limit))
            assertFalse(LiveFrameWire.mayFit(bytes, limit - actual + 1, limit))
        }
        // The envelope has extra bytes; passing preflight never means send is safe.
        assertTrue(LiveFrameWire.mayFit(1, limit - 4, limit))
    }

    @Test fun utf8AccountingMatchesJavaIncludingSupplementaryAndMalformedCharacters() {
        val examples = listOf("", "plain ASCII", "नमस्ते", "é雪😀", "\uD800", "\uDC00", "a\uD800b", "\uD800\uDC00")
        for (value in examples) {
            assertEquals(value.toByteArray(Charsets.UTF_8).size.toLong(), LiveFrameWire.utf8Size(value))
        }
        val random = Random(3769)
        repeat(500) {
            val value = CharArray(random.nextInt(0, 100)) { random.nextInt(0, 0x10000).toChar() }.concatToString()
            assertEquals(value.toByteArray(Charsets.UTF_8).size.toLong(), LiveFrameWire.utf8Size(value))
        }
    }
}
