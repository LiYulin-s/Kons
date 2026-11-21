// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import uk.yurin.kons.inputmethod.candidate.BulkCandidateAccumulator
import uk.yurin.kons.inputmethod.keyboard.PickerData
import uk.yurin.kons.inputmethod.keyboard.RecentPickerState
import uk.yurin.kons.inputmethod.ui.formatPreeditSegments
import uk.yurin.kons.inputmethod.ui.unicodeTextKeysym

class InputMethodCandidateModelTest {
    @Test
    fun bulkPagesKeepAbsoluteSelectionIndicesAndStopAtAnUnknownShortPage() {
        val candidates = BulkCandidateAccumulator()
        assertTrue(candidates.merge(page(7, 0..15), 7))
        assertEquals(16, candidates.nextOffset)
        assertFalse(candidates.exhausted)
        assertTrue(candidates.merge(page(7, 16..20), 7))
        assertEquals((0..20).toList(), candidates.items.map { it.index })
        assertEquals("word-20", candidates.items.last().text)
        assertTrue(candidates.exhausted)
        assertEquals(21, candidates.nextOffset)
    }

    @Test
    fun anEndOnlyReplyUpdatesPagingEvenWithoutNewRows() {
        val candidates = BulkCandidateAccumulator()
        candidates.merge(page(4, 0..15), 4)
        assertTrue(candidates.merge(page(4, IntRange.EMPTY, total = 16, hasNext = false), 4))
        assertTrue(candidates.exhausted)
        assertEquals(16, candidates.knownTotal)
        assertEquals("word-0", candidates.items.first().text)
        assertEquals("word-15", candidates.items.last().text)
    }

    @Test
    fun anotherRevisionOrPagedIndicesCannotReplaceTheDisplayedBulkList() {
        val candidates = BulkCandidateAccumulator()
        candidates.merge(page(8, 0..15), 8)
        assertFalse(candidates.merge(page(9, 0..3), 8))
        assertFalse(candidates.merge(page(9, 0..3), 9))
        assertFalse(candidates.merge(page(8, 0..3).copy(mode = CandidateMode.Paged), 8))
        assertEquals(8, candidates.revision)
        assertEquals((0..15).toList(), candidates.items.map { it.index })
        assertFalse(candidates.exhausted)
    }

    @Test
    fun wholeScalarsBecomeKeysymsAndMultiScalarPickerEntriesRemainLiterals() {
        assertEquals(0x41, unicodeTextKeysym("A"))
        assertEquals(0x01004e2d, unicodeTextKeysym("中"))
        assertEquals(0x0101f600, unicodeTextKeysym("😀"))
        assertNull(unicodeTextKeysym("👩‍💻"))
        assertNull(unicodeTextKeysym("é"))
        assertFailsWith<IllegalArgumentException> { unicodeTextKeysym("\uD800") }
    }

    @Test
    fun preeditSegmentsSplitSafelyOnUtf8ScalarBoundaries() {
        val ascii = formatPreeditSegments(InputPreedit("ni hao", cursorBeginBytes = 3, cursorEndBytes = 3))
        assertEquals("ni ", ascii.before)
        assertEquals("", ascii.selected)
        assertEquals("hao", ascii.after)
        assertTrue(ascii.showCaret)

        val cjk = formatPreeditSegments(InputPreedit("你好世界", cursorBeginBytes = 3, cursorEndBytes = 6))
        assertEquals("你", cjk.before)
        assertEquals("好", cjk.selected)
        assertEquals("世界", cjk.after)
        assertFalse(cjk.showCaret)

        // Mid-codepoint byte offset inside a 4-byte emoji must never split a surrogate pair.
        val emoji = formatPreeditSegments(InputPreedit("😀a", cursorBeginBytes = 2, cursorEndBytes = 2))
        assertEquals("", emoji.before)
        assertEquals("😀a", emoji.after)
        assertTrue(emoji.showCaret)

        val emojiEnd = formatPreeditSegments(InputPreedit("😀a", cursorBeginBytes = 4, cursorEndBytes = 4))
        assertEquals("😀", emojiEnd.before)
        assertEquals("a", emojiEnd.after)

        val noCaret = formatPreeditSegments(InputPreedit("abc", cursorBeginBytes = -1, cursorEndBytes = -1))
        assertEquals("abc", noCaret.before)
        assertFalse(noCaret.showCaret)
    }

    @Test
    fun recentPickerTracksBoundedPerKindLruHistory() {
        val recents = RecentPickerState(limit = 3)
        recents.record(PickerData.Kind.Emoji, "😀")
        recents.record(PickerData.Kind.Emoji, "🎉")
        recents.record(PickerData.Kind.Emoji, "🚀")
        recents.record(PickerData.Kind.Emoji, "😀")
        assertEquals(listOf("😀", "🚀", "🎉"), recents.items(PickerData.Kind.Emoji))

        recents.record(PickerData.Kind.Emoji, "❤️")
        assertEquals(listOf("❤️", "😀", "🚀"), recents.items(PickerData.Kind.Emoji))
        assertTrue(recents.items(PickerData.Kind.Symbol).isEmpty())

        recents.record(PickerData.Kind.Symbol, "→")
        assertEquals(listOf("→"), recents.items(PickerData.Kind.Symbol))
        assertEquals(listOf("❤️", "😀", "🚀"), recents.items(PickerData.Kind.Emoji))
    }

    private fun page(revision: Long, indices: IntRange, total: Int = -1, hasNext: Boolean = true) = InputCandidates(
        candidateRevision = revision,
        mode = CandidateMode.Bulk,
        items = indices.map { InputCandidate("", "word-$it", "", true, it) },
        cursorIndex = -1,
        hasPrev = indices.first > 0,
        hasNext = hasNext,
        total = total,
        layoutHint = "not-set",
        auxiliary = "",
        tabs = emptyList(),
    )
}
