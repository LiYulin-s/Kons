/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 *
 * Kons modification (2026-11-14): ported core/FormattedText.kt without Android
 * spans. Retained the upstream byte-cursor/Java-string conversion API, rejecting
 * split Unicode scalars and out-of-range cursors instead of decoding partial
 * UTF-8, and avoiding intermediate byte arrays and strings.
 */
package uk.yurin.kons.inputmethod.fcitx

/**
 * translated from
 * [fcitx-utils/textformatflags.h](https://github.com/fcitx/fcitx5/blob/5.0.21/src/lib/fcitx-utils/textformatflags.h)
 */
enum class TextFormatFlag(val flag: Int) {
    NoFlag(0),
    Underline(1 shl 3),
    HighLight(1 shl 4),
    DontCommit(1 shl 5),
    Bold(1 shl 6),
    Strike(1 shl 7),
    Italic(1 shl 8)
}

fun Int.hasFlag(flag: TextFormatFlag) = this and flag.flag == flag.flag

data class FormattedText(
    val strings: Array<String>,
    val flags: IntArray,
    /** Cursor offset in UTF-16 code units across [strings], or -1 for no cursor. */
    val cursor: Int
) {
    constructor() : this(arrayOf(), intArrayOf(), -1)

    companion object {
        @JvmStatic
        val Empty = FormattedText()

        /**
         * Converts the Fcitx preedit cursor from UTF-8 bytes to UTF-16 code units.
         * [byteCursor] counts across all fragments and may be -1 for no cursor.
         * Only Unicode scalar boundaries are accepted; combining marks and ZWJ
         * are individual scalars, not an instruction to round to a grapheme.
         *
         * This is the desktop adaptation of upstream `fromByteCursor`; it does
         * not use the code-point units of Fcitx surrounding-text operations.
         */
        @JvmStatic
        fun fromByteCursor(
            strings: Array<String>,
            flags: IntArray,
            byteCursor: Int
        ): FormattedText {
            require(byteCursor >= -1) { "Invalid UTF-8 cursor: $byteCursor" }
            if (byteCursor <= 0) return FormattedText(strings, flags, byteCursor)
            var byteSize = 0
            var cursor = 0
            for (str in strings) {
                var index = 0
                while (index < str.length) {
                    val codePoint = str.scalarAt(index)
                    val nextByteSize = byteSize + when {
                        codePoint <= 0x7f -> 1
                        codePoint <= 0x7ff -> 2
                        codePoint <= 0xffff -> 3
                        else -> 4
                    }
                    require(nextByteSize <= byteCursor) { "Cursor splits a UTF-8 scalar: $byteCursor" }
                    val charCount = Character.charCount(codePoint)
                    index += charCount
                    cursor += charCount
                    byteSize = nextByteSize
                    if (byteSize == byteCursor) return FormattedText(strings, flags, cursor)
                }
            }
            throw IllegalArgumentException("UTF-8 cursor exceeds text length: $byteCursor")
        }
    }

    /** Text length in UTF-16 code units, not UTF-8 bytes or Unicode scalars. */
    val length: Int
        get() = strings.sumOf { it.length }

    override fun toString() = buildString { strings.forEach { append(it) } }

    fun isEmpty() = strings.all { it.isEmpty() }

    fun isNotEmpty() = strings.any { it.isNotEmpty() }

    /**
     * Counts Unicode scalars before [endIndex], an offset in UTF-16 code units.
     * The offset must be in range and cannot split a surrogate pair. This is
     * not a grapheme count and is not a UTF-8 byte-cursor conversion.
     */
    fun codePointCountUntil(endIndex: Int): Int {
        require(endIndex >= 0) { "Negative UTF-16 offset: $endIndex" }
        var count = 0
        var length = 0
        for (str in strings) {
            var index = 0
            while (index < str.length && length < endIndex) {
                val charCount = Character.charCount(str.scalarAt(index))
                require(length + charCount <= endIndex) { "Offset splits a UTF-16 scalar: $endIndex" }
                index += charCount
                length += charCount
                count++
            }
            if (length == endIndex) return count
        }
        require(length == endIndex) { "UTF-16 offset exceeds text length: $endIndex" }
        return count
    }

    /** Whether the formatted fragments and flags are equal, regardless of [cursor]. */
    fun spanEquals(other: FormattedText): Boolean {
        if (this === other) return true
        if (!flags.contentEquals(other.flags)) return false
        if (!strings.contentEquals(other.strings)) return false
        return true
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as FormattedText

        if (cursor != other.cursor) return false
        if (!flags.contentEquals(other.flags)) return false
        if (!strings.contentEquals(other.strings)) return false

        return true
    }

    override fun hashCode(): Int {
        var result = strings.contentHashCode()
        result = 31 * result + flags.contentHashCode()
        result = 31 * result + cursor
        return result
    }
}

private fun String.scalarAt(index: Int): Int {
    val codePoint = codePointAt(index)
    require(codePoint !in 0xd800..0xdfff) { "Unpaired UTF-16 surrogate at offset $index" }
    return codePoint
}
