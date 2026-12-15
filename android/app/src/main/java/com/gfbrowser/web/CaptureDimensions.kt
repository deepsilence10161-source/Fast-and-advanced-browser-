package com.gfbrowser.web

/** Aspect-preserving PixelCopy destination; never enlarge a captured viewport. */
internal object CaptureDimensions {
    fun fit(width: Int, height: Int, maxWidth: Int): Pair<Int, Int> {
        require(width > 0 && height > 0 && maxWidth > 0)
        val targetWidth = minOf(width, maxWidth)
        val targetHeight = (height.toLong() * targetWidth / width).coerceAtLeast(1).toInt()
        return targetWidth to targetHeight
    }
}
