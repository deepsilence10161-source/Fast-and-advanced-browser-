package com.gfbrowser.net

/**
 * Cheap preflight and allocation-free wire-size accounting for live frames.
 * The preflight can only reject when the Base64 bytes alone cannot fit. Actual
 * queue occupancy and the full UTF-8 envelope size must still be rechecked
 * atomically immediately before send; the queue may have changed meanwhile.
 */
internal object LiveFrameWire {
    fun minimumBase64Bytes(jpegBytes: Int): Long {
        require(jpegBytes >= 0)
        return ((jpegBytes.toLong() + 2L) / 3L) * 4L
    }

    fun mayFit(jpegBytes: Int, queuedBytes: Long, queueLimitBytes: Long): Boolean {
        require(queuedBytes >= 0L && queueLimitBytes >= 0L)
        val minimum = minimumBase64Bytes(jpegBytes)
        return minimum <= queueLimitBytes && queuedBytes <= queueLimitBytes - minimum
    }

    /** Match String.toByteArray(UTF_8).size, including malformed surrogates. */
    fun utf8Size(value: String): Long {
        var size = 0L
        var i = 0
        while (i < value.length) {
            val c = value[i].code
            when {
                c < 0x80 -> size++
                c < 0x800 -> size += 2
                c in 0xD800..0xDBFF && i + 1 < value.length && value[i + 1].code in 0xDC00..0xDFFF -> {
                    size += 4
                    i++
                }
                c in 0xD800..0xDFFF -> size++ // UTF-8 encoder replacement byte
                else -> size += 3
            }
            i++
        }
        return size
    }
}
