// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TextOffsetsTest {
    private val text = "A中😀é👩‍💻Z"

    @Test
    fun utf8Utf16AndScalarOffsetsAgreeWithoutRoundingCombiningOrZwjBoundaries() {
        val utf16 = listOf(0, 1, 2, 4, 5, 6, 8, 9, 11, 12)
        val utf8 = listOf(0, 1, 4, 8, 9, 11, 15, 18, 22, 23)
        for (scalar in utf16.indices) {
            assertEquals(utf16[scalar], TextOffsets.scalarsToUtf16(text, scalar))
            assertEquals(scalar, TextOffsets.utf16ToScalars(text, utf16[scalar]))
            assertEquals(utf8[scalar], TextOffsets.utf16ToBytes(text, utf16[scalar]))
            assertEquals(utf16[scalar], TextOffsets.bytesToUtf16(text, utf8[scalar]))
        }
        assertFailsWith<IllegalArgumentException> { TextOffsets.utf16ToBytes(text, 3) }
        assertFailsWith<IllegalArgumentException> { TextOffsets.bytesToUtf16(text, 5) }
        assertFailsWith<IllegalArgumentException> { TextOffsets.utf16ToScalars("\uD800", 1) }
    }

    @Test
    fun deletionIsRevisionBoundAndUsesScalarsNotUtf8OrGraphemes() {
        val snapshot = InputSurrounding(text, 18, 18, 42)
        val range = TextOffsets.deleteSpan(snapshot, 42, InputDelete(-1, 1))
        assertEquals("‍", text.substring(range.start, range.end))
        assertFailsWith<IllegalArgumentException> { TextOffsets.deleteSpan(snapshot, 41, InputDelete(-1, 1)) }
        assertFailsWith<IllegalArgumentException> { TextOffsets.deleteSpan(snapshot, 42, InputDelete(-100, 1)) }
        assertFailsWith<IllegalArgumentException> { TextOffsets.deleteSpan(snapshot, 42, InputDelete(0, 100)) }
    }

    @Test
    fun surroundingWindowKeepsTheWholeSelectionAndNeverSplitsUtf8() {
        val longText = "😀".repeat(1400) + text + "中".repeat(2000)
        val selectedStart = 2800
        val selectedEnd = selectedStart + text.length
        val window = assertNotNull(TextOffsets.surroundingWindow(longText, selectedEnd, selectedStart, 9))
        val surrounding = window.surrounding
        assertTrue(surrounding.text.toByteArray(Charsets.UTF_8).size <= 4000)
        val anchor = TextOffsets.bytesToUtf16(surrounding.text, surrounding.anchorBytes)
        val cursor = TextOffsets.bytesToUtf16(surrounding.text, surrounding.cursorBytes)
        assertEquals(text, surrounding.text.substring(anchor, cursor))
        assertEquals(selectedStart, window.startUtf16 + anchor)
        assertEquals(9, surrounding.revision)
        assertNull(TextOffsets.surroundingWindow(longText, 2800, 0, 10))
        assertEquals("", assertNotNull(TextOffsets.surroundingWindow("", 0, 0, 11)).surrounding.text)
    }

    @Test
    fun compositionRemovalCollapsesOnlyItsOwnRange() {
        val composition = TextOffsets.Span(2, 6)
        assertEquals(1, TextOffsets.withoutPreeditOffset(1, composition))
        assertEquals(2, TextOffsets.withoutPreeditOffset(4, composition))
        assertEquals(5, TextOffsets.withoutPreeditOffset(9, composition))
    }
}
