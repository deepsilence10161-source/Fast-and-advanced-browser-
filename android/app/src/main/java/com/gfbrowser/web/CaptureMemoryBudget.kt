package com.gfbrowser.web

import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-wide admission for the pixel dimensions requested for capture bitmaps.
 * A reservation stays live until the bitmap is recycled, including after a
 * coroutine is cancelled while an asynchronous PixelCopy is still in flight.
 * This is a requested-pixel bound, not a bound on Android's allocator overhead,
 * WebView/GPU buffers, compressed responses, or total process memory.
 */
internal class CapturePixelBudget(private val limit: Long, private val maxSide: Int) {
    init { require(limit > 0 && maxSide > 0) }

    private var used = 0L

    @Synchronized fun tryReserve(width: Int, height: Int): Reservation? {
        require(width > 0 && height > 0)
        if (width > maxSide || height > maxSide) return null
        // Both operands are positive Ints; their product fits in a Long.
        val pixels = width.toLong() * height.toLong()
        if (pixels > limit - used) return null
        val reservation = Reservation(this, pixels)
        used += pixels
        return reservation
    }

    @Synchronized private fun release(pixels: Long) {
        check(pixels in 1..used)
        used -= pixels
    }

    @Synchronized fun reservedPixels(): Long = used

    class Reservation internal constructor(private val owner: CapturePixelBudget, private val pixels: Long) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        override fun close() {
            if (closed.compareAndSet(false, true)) owner.release(pixels)
        }
    }
}

internal object CaptureMemoryLimits {
    // Requested ARGB_8888 pixels across in-flight PixelCopy destinations,
    // retained viewport frames and stitched destinations: nominally 48 MiB.
    const val MAX_PIXELS = 12L * 1024 * 1024
    const val MAX_BITMAP_SIDE = 16_384
    const val MAX_JPEG_BYTES = 8 * 1024 * 1024
    val pixelBudget = CapturePixelBudget(MAX_PIXELS, MAX_BITMAP_SIDE)
}

/** Limit an individual JPEG before it can grow without a bound. */
internal class CaptureOutputTooLarge : RuntimeException()

internal class BoundedCaptureOutput(private val limit: Int) : ByteArrayOutputStream(minOf(limit, 8192)) {
    init { require(limit > 0) }

    var limitExceeded: Boolean = false
        private set

    @Synchronized override fun write(value: Int) {
        if (count >= limit) {
            limitExceeded = true
            throw CaptureOutputTooLarge()
        }
        super.write(value)
    }

    @Synchronized override fun write(buffer: ByteArray, offset: Int, length: Int) {
        if (offset < 0 || length < 0 || offset > buffer.size - length) throw IndexOutOfBoundsException()
        if (length > limit - count) {
            limitExceeded = true
            throw CaptureOutputTooLarge()
        }
        super.write(buffer, offset, length)
    }
}
