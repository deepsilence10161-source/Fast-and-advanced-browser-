package com.gfbrowser.web

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CaptureMemoryBudgetTest {
    @Test fun framesAndStitchedBitmapShareOnePixelBudget() {
        val budget = CapturePixelBudget(limit = 100, maxSide = 100)
        val first = requireNotNull(budget.tryReserve(5, 10))
        val second = requireNotNull(budget.tryReserve(5, 5))
        // Two retained frames plus the stitched output would require 150 pixels.
        assertNull(budget.tryReserve(5, 15))
        assertEquals(75L, budget.reservedPixels())
        second.close()
        assertNull(budget.tryReserve(5, 15)) // still 50 + 75 > 100
        first.close()
        val stitched = requireNotNull(budget.tryReserve(5, 15))
        assertEquals(75L, budget.reservedPixels())
        stitched.close()
        assertEquals(0L, budget.reservedPixels())
    }

    @Test fun reservationOutlivesCallerUntilLatePixelCopyCallbackReclaimsIt() {
        val budget = CapturePixelBudget(limit = 100, maxSide = 100)
        val callbackOwned = requireNotNull(budget.tryReserve(10, 10))
        // A cancelled caller must not release this while PixelCopy can still write.
        assertNull(budget.tryReserve(1, 1))
        assertEquals(100L, budget.reservedPixels())
        callbackOwned.close()
        assertNotNull(budget.tryReserve(10, 10)?.also { it.close() })
        callbackOwned.close() // callback/cancellation cleanup may race
        assertEquals(0L, budget.reservedPixels())
    }

    @Test fun dimensionsAreCheckedWithoutIntegerOverflow() {
        val budget = CapturePixelBudget(limit = 1_000_000, maxSide = Int.MAX_VALUE)
        assertNull(budget.tryReserve(Int.MAX_VALUE, Int.MAX_VALUE))
        assertNull(budget.tryReserve(Int.MAX_VALUE, 1))
        assertNotNull(budget.tryReserve(1000, 1000)?.also { it.close() })
        assertThrows(IllegalArgumentException::class.java) { budget.tryReserve(0, 1) }
        val sideBounded = CapturePixelBudget(limit = Long.MAX_VALUE, maxSide = 100)
        assertNull(sideBounded.tryReserve(101, 1))
        assertNull(sideBounded.tryReserve(1, 101))
        assertEquals(0L, budget.reservedPixels())
    }

    @Test fun concurrentReservationsCannotOvercommitAndCloseIsIdempotent() {
        val budget = CapturePixelBudget(limit = 100, maxSide = 100)
        val ready = CountDownLatch(20)
        val start = CountDownLatch(1)
        val attempted = CountDownLatch(20)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(20)
        try {
            val results = (1..20).map {
                pool.submit<Boolean> {
                    ready.countDown()
                    check(start.await(5, TimeUnit.SECONDS))
                    val lease = budget.tryReserve(5, 5)
                    attempted.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    lease?.close()
                    lease?.close()
                    lease != null
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            // Wait for every reservation attempt before allowing any close.
            assertTrue(attempted.await(5, TimeUnit.SECONDS))
            assertEquals(100L, budget.reservedPixels())
            release.countDown()
            assertEquals(4, results.count { it.get(5, TimeUnit.SECONDS) })
            assertEquals(0L, budget.reservedPixels())
        } finally {
            start.countDown()
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun jpegOutputRejectsOverflowBeforeWritingAndMarksTheFailure() {
        val output = BoundedCaptureOutput(5)
        output.write(byteArrayOf(9, 1, 2, 3), 1, 3)
        output.write(4)
        output.write(5)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), output.toByteArray())
        assertThrows(CaptureOutputTooLarge::class.java) { output.write(6) }
        assertTrue(output.limitExceeded)
        assertEquals(5, output.size())
        val other = BoundedCaptureOutput(4)
        assertThrows(CaptureOutputTooLarge::class.java) { other.write(byteArrayOf(1, 2, 3, 4, 5), 0, 5) }
        assertEquals(0, other.size())
        assertThrows(IndexOutOfBoundsException::class.java) { other.write(byteArrayOf(1), 1, 1) }
    }
}
