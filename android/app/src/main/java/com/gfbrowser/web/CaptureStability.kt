package com.gfbrowser.web

import com.gfbrowser.core.ApiError
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** Only a successful copy invalidated by movement in the same guarded view is retryable. */
internal class CaptureFrameMoved : Exception()

internal fun canRetryMovedCapture(
    copySucceeded: Boolean,
    guardedContext: Boolean,
    sameWindow: Boolean,
    targetAllowed: Boolean,
    viewVisible: Boolean,
    sameGeometry: Boolean,
    sameEpoch: Boolean,
): Boolean = copySucceeded && guardedContext && sameWindow && targetAllowed && viewVisible &&
    (!sameGeometry || !sameEpoch)

/**
 * A viewport can still be settling after a preceding page operation. Retry only
 * the no-side-effect copy, never a page action or a changed user context. The
 * caller's snapshot barrier and overall capture deadline stay held throughout.
 */
internal suspend fun <T> captureStableFrame(
    wait: suspend (Long) -> Unit = { delay(it) },
    capture: suspend () -> T,
): T {
    var retries = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        try {
            return capture()
        } catch (_: CaptureFrameMoved) {
            currentCoroutineContext().ensureActive()
            if (retries == 3) {
                throw ApiError(503, "unavailable", "The visible browser changed during capture.", "screenshot_interrupted")
            }
            retries++
            wait(40L * retries)
        }
    }
}
