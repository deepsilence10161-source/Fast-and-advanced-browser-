package com.gfbrowser.web

import android.graphics.Bitmap
import com.gfbrowser.core.ApiError
import java.util.concurrent.atomic.AtomicBoolean

internal fun captureMemoryLimitError() = ApiError(503, "unavailable",
    "Screenshot exceeds the available capture pixel budget; try a smaller width or viewport capture.",
    "screenshot_memory_limit")

internal fun captureAllocationError() = ApiError(503, "unavailable",
    "The screenshot bitmap could not be allocated on this device.", "screenshot_allocation_failed")

internal fun captureOutputLimitError() = ApiError(503, "unavailable",
    "The encoded screenshot exceeds the JPEG output limit.", "screenshot_output_limit")

/** The pixel reservation follows the bitmap, rather than its originating coroutine. */
internal class CaptureBitmap private constructor(
    val bitmap: Bitmap,
    private val reservation: CapturePixelBudget.Reservation,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            // Never free budget for a bitmap that Android has not actually recycled.
            try { if (!bitmap.isRecycled) bitmap.recycle() }
            finally { if (bitmap.isRecycled) reservation.close() }
        }
    }

    companion object {
        fun allocate(width: Int, height: Int): CaptureBitmap {
            val reservation = CaptureMemoryLimits.pixelBudget.tryReserve(width, height) ?: throw captureMemoryLimitError()
            var bitmap: Bitmap? = null
            try {
                bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                return CaptureBitmap(bitmap, reservation)
            } catch (error: Throwable) {
                try { if (bitmap != null && !bitmap.isRecycled) bitmap.recycle() }
                finally { if (bitmap == null || bitmap.isRecycled) reservation.close() }
                if (error is Exception || error is OutOfMemoryError) throw captureAllocationError()
                throw error
            }
        }
    }
}
