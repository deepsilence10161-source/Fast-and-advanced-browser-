package com.gfbrowser.web

import com.gfbrowser.core.ApiError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CaptureStabilityTest {
    @Test fun onlyMovementWithinTheSameGuardedVisibleContextIsRetryable() {
        fun retry(copy: Boolean = true, guard: Boolean = true, window: Boolean = true,
                  target: Boolean = true, visible: Boolean = true,
                  geometry: Boolean = true, epoch: Boolean = true) =
            canRetryMovedCapture(copy, guard, window, target, visible, geometry, epoch)

        assertTrue(retry(geometry = false))
        assertTrue(retry(epoch = false))
        assertFalse(retry())
        assertFalse(retry(copy = false, epoch = false))
        assertFalse(retry(guard = false, epoch = false))
        assertFalse(retry(window = false, epoch = false))
        assertFalse(retry(target = false, epoch = false))
        assertFalse(retry(visible = false, epoch = false))
    }

    @Test fun transientCopiesRetryWithinABoundedBudgetAndPreserveOtherErrors() = runBlocking {
        val waits = mutableListOf<Long>()
        var attempts = 0
        val result = captureStableFrame(wait = { waits += it }) {
            if (++attempts < 3) throw CaptureFrameMoved()
            "secured"
        }
        assertEquals("secured", result)
        assertEquals(3, attempts)
        assertEquals(listOf(40L, 80L), waits)

        attempts = 0
        waits.clear()
        val exhausted = try {
            captureStableFrame<String>(wait = { waits += it }) { attempts++; throw CaptureFrameMoved() }
            null
        } catch (error: ApiError) { error }
        assertEquals(4, attempts)
        assertEquals(listOf(40L, 80L, 120L), waits)
        assertEquals("screenshot_interrupted", exhausted?.reason)

        attempts = 0
        val interrupted = ApiError(503, "unavailable", "context changed", "screenshot_interrupted")
        val received = try {
            captureStableFrame<String>(wait = { fail("must not retry a changed context") }) {
                attempts++; throw interrupted
            }
            null
        } catch (error: ApiError) { error }
        assertSame(interrupted, received)
        assertEquals(1, attempts)

        attempts = 0
        try {
            captureStableFrame<String>(wait = { fail("must not retry cancellation") }) {
                attempts++; throw CancellationException("cancel")
            }
            fail("cancellation must propagate")
        } catch (_: CancellationException) {
            assertEquals(1, attempts)
        }
        Unit
    }
}
