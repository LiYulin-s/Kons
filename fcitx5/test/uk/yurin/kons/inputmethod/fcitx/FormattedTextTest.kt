/* SPDX-License-Identifier: GPL-3.0-or-later */
package uk.yurin.kons.inputmethod.fcitx

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.junit.jupiter.api.Test

class FormattedTextTest {
    private val strings = arrayOf("A", "中😀", "e\u0301", "👩‍💻", "Z")
    private val flags = intArrayOf(0, TextFormatFlag.Underline.flag, 0, 0, 0)

    @Test
    fun utf8CursorsConvertToUtf16WithoutRoundingScalarBoundaries() {
        val boundaries = listOf(
            0 to 0,
            1 to 1,
            4 to 2,
            8 to 4,
            9 to 5,
            11 to 6,
            15 to 8,
            18 to 9,
            22 to 11,
            23 to 12,
        )
        boundaries.forEachIndexed { codePoints, (bytes, utf16) ->
            val formatted = FormattedText.fromByteCursor(strings, flags, bytes)
            assertEquals(utf16, formatted.cursor, "byte cursor $bytes")
            assertEquals(codePoints, formatted.codePointCountUntil(utf16))
            assertEquals("A中😀e\u0301👩‍💻Z", formatted.toString())
        }
        assertEquals(12, FormattedText.fromByteCursor(strings, flags, 23).length)
        assertEquals(-1, FormattedText.fromByteCursor(strings, flags, -1).cursor)
    }

    @Test
    fun partialUtf8ScalarsAndOutOfRangeCursorsAreRejected() {
        for (bytes in listOf(-2, 2, 3, 5, 6, 7, 10, 12, 13, 14, 16, 17, 19, 20, 21, 24)) {
            assertFailsWith<IllegalArgumentException>("byte cursor $bytes") {
                FormattedText.fromByteCursor(strings, flags, bytes)
            }
        }
        assertFailsWith<IllegalArgumentException> {
            FormattedText.fromByteCursor(emptyArray(), intArrayOf(), 1)
        }
        assertFailsWith<IllegalArgumentException> {
            FormattedText.fromByteCursor(arrayOf("\uD83D"), intArrayOf(0), 1)
        }
    }

    @Test
    fun utf16OffsetsCannotSplitSurrogatesOrExceedTheFragments() {
        val formatted = FormattedText(strings, flags, -1)
        for (utf16 in listOf(-1, 3, 7, 10, 13)) {
            assertFailsWith<IllegalArgumentException>("UTF-16 offset $utf16") {
                formatted.codePointCountUntil(utf16)
            }
        }
        assertEquals(0, FormattedText.Empty.codePointCountUntil(0))
        assertEquals(2, FormattedText.fromByteCursor(arrayOf("", "😀", ""), intArrayOf(0, 0, 0), 4).cursor)
    }
}
