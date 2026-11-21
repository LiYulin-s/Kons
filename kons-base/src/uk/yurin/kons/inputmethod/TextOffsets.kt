// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod

/** Unicode scalar boundaries, not grapheme boundaries. Never round a caller's range. */
internal object TextOffsets {
    data class Span(val start: Int, val end: Int)
    data class Window(val surrounding: InputSurrounding, val startUtf16: Int)

    fun requireBoundary(text: String, index: Int) {
        require(index in 0..text.length) { "Text offset outside snapshot" }
        require(index == 0 || index == text.length ||
            !(text[index].isLowSurrogate() && text[index - 1].isHighSurrogate())) { "Offset splits a Unicode scalar" }
    }

    private fun scalar(text: String, index: Int): Int {
        val value = text.codePointAt(index)
        require(value !in 0xd800..0xdfff) { "Unpaired surrogate in text" }
        return value
    }

    private fun byteWidth(value: Int): Int = when {
        value <= 0x7f -> 1
        value <= 0x7ff -> 2
        value <= 0xffff -> 3
        else -> 4
    }

    fun utf16ToBytes(text: String, index: Int): Int {
        requireBoundary(text, index)
        var offset = 0
        var bytes = 0
        while (offset < index) {
            val scalar = scalar(text, offset)
            bytes += byteWidth(scalar)
            offset += Character.charCount(scalar)
        }
        return bytes
    }

    fun bytesToUtf16(text: String, bytes: Int): Int {
        require(bytes >= 0) { "Negative UTF-8 offset" }
        var index = 0
        var consumed = 0
        while (consumed < bytes && index < text.length) {
            val scalar = scalar(text, index)
            consumed += byteWidth(scalar)
            index += Character.charCount(scalar)
        }
        require(consumed == bytes) { "UTF-8 offset outside snapshot or splitting a scalar" }
        return index
    }

    fun utf16ToScalars(text: String, index: Int): Int {
        requireBoundary(text, index)
        var offset = 0
        var count = 0
        while (offset < index) {
            offset += Character.charCount(scalar(text, offset))
            count++
        }
        return count
    }

    fun scalarsToUtf16(text: String, count: Int): Int {
        require(count >= 0) { "Negative scalar offset" }
        var offset = 0
        repeat(count) {
            require(offset < text.length) { "Scalar offset outside snapshot" }
            offset += Character.charCount(scalar(text, offset))
        }
        return offset
    }

    fun offsetByScalars(text: String, index: Int, delta: Int): Int {
        val origin = utf16ToScalars(text, index)
        val destination = origin.toLong() + delta
        require(destination in 0..Int.MAX_VALUE.toLong()) { "Scalar range outside snapshot" }
        return scalarsToUtf16(text, destination.toInt())
    }

    fun deleteSpan(snapshot: InputSurrounding, revision: Long?, deletion: InputDelete): Span {
        require(revision == snapshot.revision) { "Stale surrounding snapshot" }
        require(deletion.lengthCodePoints >= 0) { "Negative deletion length" }
        val cursor = bytesToUtf16(snapshot.text, snapshot.cursorBytes)
        val start = offsetByScalars(snapshot.text, cursor, deletion.offsetCodePoints)
        val end = offsetByScalars(snapshot.text, start, deletion.lengthCodePoints)
        return Span(start, end)
    }

    /** The selection is indivisible; unavailable is different from supported empty text. */
    fun surroundingWindow(
        text: String,
        cursorUtf16: Int,
        anchorUtf16: Int,
        revision: Long,
        maximumBytes: Int = 4000,
    ): Window? {
        requireBoundary(text, cursorUtf16)
        requireBoundary(text, anchorUtf16)
        require(maximumBytes >= 0)
        var start = minOf(cursorUtf16, anchorUtf16)
        var end = maxOf(cursorUtf16, anchorUtf16)
        var used = 0
        var selected = start
        while (selected < end) {
            val point = scalar(text, selected)
            used += byteWidth(point)
            if (used > maximumBytes) return null
            selected += Character.charCount(point)
        }
        var leftAvailable = start > 0
        var rightAvailable = end < text.length
        while (leftAvailable || rightAvailable) {
            if (leftAvailable) {
                val previous = text.offsetByCodePoints(start, -1)
                val width = byteWidth(scalar(text, previous))
                if (used + width <= maximumBytes) {
                    start = previous
                    used += width
                    leftAvailable = start > 0
                } else leftAvailable = false
            }
            if (rightAvailable) {
                val point = scalar(text, end)
                val width = byteWidth(point)
                if (used + width <= maximumBytes) {
                    end += Character.charCount(point)
                    used += width
                    rightAvailable = end < text.length
                } else rightAvailable = false
            }
        }
        val window = if (start == 0 && end == text.length) text else text.substring(start, end)
        return Window(
            InputSurrounding(window, utf16ToBytes(window, cursorUtf16 - start),
                utf16ToBytes(window, anchorUtf16 - start), revision),
            start,
        )
    }

    /** Map a UTF-16 position into committed text after removing the composition. */
    fun withoutPreeditOffset(index: Int, composition: Span?): Int = when {
        composition == null || index <= composition.start -> index
        index < composition.end -> composition.start
        else -> index - (composition.end - composition.start)
    }
}
