package com.gfbrowser

import com.gfbrowser.ui.MaskedTextSequence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MaskedTextSequenceTest {
    @Test fun dynamicallyMirrorsEditableLengthWithoutRevealingAnyCharacters() {
        val editable = StringBuilder()
        val masked = MaskedTextSequence(editable)
        assertEquals(0, masked.length)
        assertEquals("", masked.toString())
        editable.append("dummy-secret")
        assertEquals(editable.length, masked.length)
        assertEquals("•".repeat(editable.length), masked.toString())
        assertEquals('•', masked[0])
        assertEquals("•••", masked.subSequence(2, 5).toString())
        editable.delete(0, 6)
        assertEquals(editable.length, masked.length)
        assertEquals("•".repeat(editable.length), masked.toString())
        editable.clear()
        assertEquals(0, masked.length)
        assertEquals("", masked.subSequence(0, 0).toString())
    }

    @Test fun invalidRangesFailWithoutIncludingTheUnderlyingValue() {
        val masked = MaskedTextSequence(StringBuilder("dummy-secret"))
        for (index in listOf(-1, masked.length)) {
            val error = assertThrows(IndexOutOfBoundsException::class.java) { masked[index] }
            assertEquals(null, error.message)
        }
        for ((start, end) in listOf(-1 to 1, 0 to masked.length + 1, 3 to 2)) {
            val error = assertThrows(IndexOutOfBoundsException::class.java) { masked.subSequence(start, end) }
            assertEquals(null, error.message)
        }
    }
}
