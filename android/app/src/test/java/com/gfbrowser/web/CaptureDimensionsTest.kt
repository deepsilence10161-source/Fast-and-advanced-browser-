package com.gfbrowser.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CaptureDimensionsTest {
    @Test fun visibleViewportFitsRequestedWidthWithoutUpscaling() {
        assertEquals(320 to 568, CaptureDimensions.fit(720, 1280, 320))
        assertEquals(720 to 1280, CaptureDimensions.fit(720, 1280, 2048))
        assertEquals(160 to 1, CaptureDimensions.fit(1080, 1, 160))
        assertEquals(1 to Int.MAX_VALUE, CaptureDimensions.fit(1, Int.MAX_VALUE, 1))
    }

    @Test fun invalidDimensionsAreRejected() {
        for ((w, h, max) in listOf(Triple(0, 1, 1), Triple(1, 0, 1), Triple(1, 1, 0))) {
            assertThrows(IllegalArgumentException::class.java) { CaptureDimensions.fit(w, h, max) }
        }
    }
}
