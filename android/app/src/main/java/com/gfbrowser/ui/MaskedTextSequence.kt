package com.gfbrowser.ui

/** Live, length-preserving display of an editable value without exposing characters. */
internal class MaskedTextSequence(private val source: CharSequence) : CharSequence {
    override val length: Int get() = source.length

    override fun get(index: Int): Char {
        if (index < 0 || index >= length) throw IndexOutOfBoundsException()
        return MASK
    }

    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
        if (startIndex < 0 || endIndex > length || startIndex > endIndex) throw IndexOutOfBoundsException()
        return MASK.toString().repeat(endIndex - startIndex)
    }

    override fun toString(): String = MASK.toString().repeat(length)

    private companion object { const val MASK = '\u2022' }
}
