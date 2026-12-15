package com.gfbrowser

import com.gfbrowser.core.HmacEnvelope
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class HmacFastPathTest {
    private fun reference(key: String, id: String, timestamp: Long, op: String, args: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal("$id|$timestamp|$op|$args".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    @Test fun streamingUtf8MatchesIndependentReferenceAcrossBufferBoundaries() {
        val cases = listOf(
            listOf("fixture-key", "id", "health", "{}"),
            listOf("अनुमान-नहीं", "😀-id", "evaluate", "{\"text\":\"नमस्ते 😀 é\"}"),
            listOf("key-2", "x".repeat(8191) + "😀", "screenshot", "a".repeat(8190) + "😀" + "z".repeat(9000)),
            listOf("key-3", "\uD800", "op", "\uDC00"), // malformed UTF-16 replacement matches String.toByteArray
        )
        for ((key, id, op, args) in cases) {
            for (timestamp in listOf(0L, 1_700_000_000_000L, Long.MIN_VALUE)) {
                val expected = reference(key, id, timestamp, op, args)
                val actual = HmacEnvelope.sign(key, id, timestamp, op, args)
                assertEquals(expected, actual)
                assertTrue(HmacEnvelope.verify(key, id, timestamp, op, args, expected))
                assertFalse(HmacEnvelope.verify(key, id, timestamp, op, args + " ", expected))
                assertFalse(HmacEnvelope.verify(key, id, timestamp, op, args, expected.uppercase()))
                assertFalse(HmacEnvelope.verify(key, id, timestamp, op, args, "bad"))
            }
        }
    }

    @Test fun threadLocalMacIsReinitializedForAlternatingKeysAndConcurrentCallers() {
        val pool = Executors.newFixedThreadPool(6)
        try {
            val jobs = (0 until 12).map { worker ->
                pool.submit<Boolean> {
                    repeat(100) { n ->
                        val key = "synthetic-${(worker + n) % 3}"
                        val args = "{\"n\":$n,\"text\":\"हिन्दी😀\"}"
                        if (reference(key, "id-$worker", n.toLong(), "evaluate", args) !=
                            HmacEnvelope.sign(key, "id-$worker", n.toLong(), "evaluate", args)) return@submit false
                    }
                    true
                }
            }
            assertTrue(jobs.all { it.get(30, TimeUnit.SECONDS) })
        } finally {
            pool.shutdownNow()
        }
    }
}
