// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import org.junit.jupiter.api.Test
import uk.yurin.wlroots.WlrootsTextInputContentType
import uk.yurin.wlroots.WlrootsTextInputState
import uk.yurin.wlroots.WlrootsTextInputSurrounding
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WaylandTextInputTargetTest {
    @Test
    fun omittedPreeditSurvivesDoneWithoutReplayingCommit() {
        val client = ProtocolClient("A")
        val target = target(client)
        val composition = InputPreedit("ni", 2, 2)
        assertTrue(target.apply(InputMethodEvent.Edit(null, preedit = composition)))
        assertEquals("Ani", client.displayedText)
        assertTrue(target.apply(InputMethodEvent.Edit(-1, commit = InputCommit("中"))))
        assertEquals("A中ni", client.displayedText)
        assertEquals(composition, client.preedit)
        assertTrue(target.apply(InputMethodEvent.Edit(null, preedit = InputPreedit("", 0, 0))))
        assertEquals("A中", client.displayedText)
        assertEquals(
            listOf(
                Preedit(composition), Done(1u),
                Commit("中"), Preedit(composition), Done(1u),
                Preedit(InputPreedit("", 0, 0)), Done(1u),
            ),
            client.events,
        )
    }

    @Test
    fun deletionCommitAndPreeditUseExactScalarByteBoundsInProtocolOrder() {
        val client = ProtocolClient("A中😀é👩‍💻Z", cursor = 4)
        val target = target(client)
        val snapshot = assertNotNull(target.surrounding)
        assertTrue(target.apply(InputMethodEvent.Edit(
            snapshot.revision,
            delete = InputDelete(-2, 3),
            commit = InputCommit("好"),
            preedit = InputPreedit("拼", 3, 3),
        )))
        // Only 中, 😀, and e are deleted; the combining mark and ZWJ stay exact.
        assertEquals("A好́👩‍💻Z", client.text)
        assertEquals("A好拼́👩‍💻Z", client.displayedText)
        assertEquals(
            listOf(Delete(7u, 1u), Commit("好"), Preedit(InputPreedit("拼", 3, 3)), Done(1u)),
            client.events,
        )
        assertNull(target.surrounding)
        assertTrue(target.refresh())
        assertNull(target.surrounding, "An output is not a new client surrounding snapshot")
        client.commitState()
        assertTrue(target.refresh())
        assertEquals("A好́👩‍💻Z", assertNotNull(target.surrounding).text)
    }

    @Test
    fun staleDeletionRejectsTheEntireTransactionBeforeSendingAnything() {
        val client = ProtocolClient("abcdef", cursor = 3)
        val target = target(client)
        val old = assertNotNull(target.surrounding)
        client.replaceExternally("abcdefg", 4)
        client.commitState()
        assertFalse(target.apply(InputMethodEvent.Edit(
            old.revision,
            delete = InputDelete(-1, 1),
            commit = InputCommit("X"),
            preedit = InputPreedit("bad", 3, 3),
        )))
        assertTrue(client.events.isEmpty())
        assertEquals("abcdefg", client.displayedText)
        assertTrue(assertNotNull(target.surrounding).revision > old.revision)
    }

    @Test
    fun ordinaryCommitsDoNotDependOnSurroundingRevision() {
        val client = ProtocolClient("A")
        val target = target(client)
        assertTrue(target.apply(InputMethodEvent.Edit(Long.MAX_VALUE, commit = InputCommit("你好"))))
        assertNull(target.surrounding)
        assertTrue(target.apply(InputMethodEvent.Edit(-100, commit = InputCommit("😀", 1))))
        assertEquals("A你好😀", client.displayedText)
        assertEquals(listOf(Commit("你好"), Commit("😀")), client.events.filterIsInstance<Commit>())
        assertEquals(2, client.events.filterIsInstance<Done>().size)
    }

    @Test
    fun aSecondDeletionRequiresAClientCommittedSnapshotAfterTheFirstOutput() {
        val client = ProtocolClient("ab😀")
        val target = target(client)
        val first = assertNotNull(target.surrounding)
        assertTrue(target.apply(InputMethodEvent.Edit(first.revision, delete = InputDelete(-1, 1))))
        assertEquals("ab", client.text)
        val sent = client.events.toList()
        assertFalse(target.apply(InputMethodEvent.Edit(
            first.revision,
            delete = InputDelete(-1, 1),
            commit = InputCommit("wrong"),
        )))
        assertEquals(sent, client.events)
        client.commitState()
        target.refresh()
        val second = assertNotNull(target.surrounding)
        assertTrue(second.revision > first.revision)
        assertTrue(target.apply(InputMethodEvent.Edit(second.revision, delete = InputDelete(-1, 1))))
        assertEquals("a", client.text)
        assertTrue(target.apply(InputMethodEvent.Edit(null)))
        assertEquals("a", client.text, "Deletion must not be replayed by a later done")
    }

    @Test
    fun offCursorAndSelectionOverlappingDeletionsAreNotGuessed() {
        val client = ProtocolClient("abcd", cursor = 2)
        val target = target(client)
        val revision = assertNotNull(target.surrounding).revision
        assertFalse(target.apply(InputMethodEvent.Edit(revision, delete = InputDelete(-2, 1))))
        assertFalse(target.apply(InputMethodEvent.Edit(revision, delete = InputDelete(1, 1))))
        assertFalse(target.apply(InputMethodEvent.Edit(revision, delete = InputDelete(0, -1))))
        assertFalse(target.apply(InputMethodEvent.Edit(revision, delete = InputDelete(Int.MIN_VALUE, Int.MAX_VALUE))))
        assertTrue(client.events.isEmpty())
        assertEquals("abcd", client.text)

        val selected = ProtocolClient("A中😀Z", cursor = 4, anchor = 1)
        val selectedTarget = target(selected)
        val selectedRevision = assertNotNull(selectedTarget.surrounding).revision
        assertFalse(selectedTarget.apply(InputMethodEvent.Edit(selectedRevision, delete = InputDelete(-1, 1))))
        assertFalse(selectedTarget.apply(InputMethodEvent.Edit(selectedRevision, delete = InputDelete(-3, 3))))
        assertTrue(selected.events.isEmpty())
        assertEquals("A中😀Z", selected.text)
    }

    @Test
    fun adjacentDeletionExcludesTheCompleteSelectionInBothDirections() {
        val before = ProtocolClient("A中😀éZ", cursor = 4, anchor = 1)
        val beforeTarget = target(before)
        assertTrue(beforeTarget.apply(InputMethodEvent.Edit(
            assertNotNull(beforeTarget.surrounding).revision,
            delete = InputDelete(-3, 1),
        )))
        assertEquals("中😀éZ", before.text)
        assertEquals(0, before.anchor)
        assertEquals(3, before.cursor)
        assertEquals(Delete(1u, 0u), before.events.first())

        val after = ProtocolClient("A中😀éZ", cursor = 1, anchor = 4)
        val afterTarget = target(after)
        assertTrue(afterTarget.apply(InputMethodEvent.Edit(
            assertNotNull(afterTarget.surrounding).revision,
            delete = InputDelete(2, 1),
        )))
        assertEquals("A中😀́Z", after.text)
        assertEquals(1, after.cursor)
        assertEquals(4, after.anchor)
        assertEquals(Delete(0u, 1u), after.events.first())
    }

    @Test
    fun invalidPreeditCannotPartiallyApplyAValidDeleteAndCommit() {
        val invalid = listOf(
            InputPreedit("😀", 1, 4),
            InputPreedit("😀", 0, 3),
            InputPreedit("x", -1, 0),
            InputPreedit("x", 0, -1),
            InputPreedit("x", 0, 2),
            InputPreedit("\ud800", 0, 0),
            InputPreedit("x\u0000y", 0, 0),
        )
        for (preedit in invalid) {
            val client = ProtocolClient("AB")
            val target = target(client)
            assertFalse(target.apply(InputMethodEvent.Edit(
                assertNotNull(target.surrounding).revision,
                delete = InputDelete(-1, 1),
                commit = InputCommit("ok"),
                preedit = preedit,
            )))
            assertTrue(client.events.isEmpty())
            assertEquals("AB", client.text)
        }
    }

    @Test
    fun invalidCommitOrUnsupportedCursorCannotPartiallyDeleteText() {
        val invalid = listOf(
            InputCommit("A\u0000B"),
            InputCommit("\udc00"),
            InputCommit("中😀", 1),
            InputCommit("x", -1),
            InputCommit("x", 2),
        )
        for (commit in invalid) {
            val client = ProtocolClient("AB")
            val target = target(client)
            assertFalse(target.apply(InputMethodEvent.Edit(
                assertNotNull(target.surrounding).revision,
                delete = InputDelete(-1, 1),
                commit = commit,
            )))
            assertTrue(client.events.isEmpty())
            assertEquals("AB", client.text)
            assertEquals(0L, target.capabilities and CapabilityFlag.CommitStringWithCursor.flag.toLong())
            assertEquals(0L, target.capabilities and CapabilityFlag.ClientUnfocusCommit.flag.toLong())
        }
    }

    @Test
    fun hiddenAndReversedPreeditCursorsStayExactAndInvalidUpdatesKeepTheOldCache() {
        val client = ProtocolClient("")
        val target = target(client)
        val hidden = InputPreedit("中😀", -1, -1)
        assertTrue(target.apply(InputMethodEvent.Edit(null, preedit = hidden)))
        assertTrue(target.apply(InputMethodEvent.Edit(null)))
        assertEquals(hidden, client.preedit)
        val backwards = InputPreedit("中😀", 7, 3)
        assertTrue(target.apply(InputMethodEvent.Edit(null, preedit = backwards)))
        val sent = client.events.toList()
        assertFalse(target.apply(InputMethodEvent.Edit(null, preedit = InputPreedit("bad", 4, 4))))
        assertEquals(sent, client.events)
        assertTrue(target.apply(InputMethodEvent.Edit(null, commit = InputCommit("A"))))
        assertEquals(backwards, client.preedit)
        assertEquals("A中😀", client.displayedText)
    }

    @Test
    fun literalCompletesExactlyTheDisplayedPreeditOnceThenCommitsTheWholeEmoji() {
        val client = ProtocolClient("A")
        val target = target(client)
        assertTrue(target.apply(InputMethodEvent.Edit(null, preedit = InputPreedit("nihao", 5, 5))))
        client.events.clear()
        target.commitLiteral("👩‍💻")
        assertEquals("Anihao👩‍💻", client.text)
        assertEquals("Anihao👩‍💻", client.displayedText)
        assertEquals(
            listOf(
                Commit("nihao"), Preedit(InputPreedit("", 0, 0)), Done(1u),
                Commit("👩‍💻"), Preedit(InputPreedit("", 0, 0)), Done(1u),
            ),
            client.events,
        )
        target.commitLiteral("!")
        assertEquals("Anihao👩‍💻!", client.text)
        assertEquals(1, client.events.filterIsInstance<Commit>().count { it.text == "nihao" })
    }

    @Test
    fun invalidLiteralIsRejectedBeforeCompletingDisplayedPreedit() {
        val client = ProtocolClient("A")
        val target = target(client)
        assertTrue(target.apply(InputMethodEvent.Edit(null, preedit = InputPreedit("ni", 2, 2))))
        client.events.clear()
        assertFailsWith<IllegalArgumentException> { target.commitLiteral("ok\u0000bad") }
        assertFailsWith<IllegalArgumentException> { target.commitLiteral("ok\ud800") }
        assertTrue(client.events.isEmpty())
        assertEquals("Ani", client.displayedText)
        target.commitLiteral("好")
        assertEquals("Ani好", client.text)
    }

    @Test
    fun clearPreeditRemovesVisibleCompositionWithoutCommittingIt() {
        val client = ProtocolClient("A")
        val target = target(client)
        assertTrue(target.apply(InputMethodEvent.Edit(null, preedit = InputPreedit("ni", 2, 2))))
        client.events.clear()
        target.clearPreedit()
        assertEquals("A", client.displayedText)
        assertEquals(listOf(Preedit(InputPreedit("", 0, 0)), Done(1u)), client.events)
        client.isEntered = false
        target.clearPreedit()
        assertEquals(2, client.events.size)
    }

    @Test
    fun protectedPurposesAndHintsRemoveSurroundingBeforeEngineUse() {
        for (type in listOf(
            WlrootsTextInputContentType(0u, 8u),
            WlrootsTextInputContentType(0u, 9u),
            WlrootsTextInputContentType(0x40u, 0u),
            WlrootsTextInputContentType(0x80u, 0u),
        )) {
            val client = ProtocolClient("secret", contentType = type)
            val target = target(client)
            assertTrue(target.contentType.protected)
            assertNull(target.surrounding)
            assertEquals(0L, target.capabilities and CapabilityFlag.SurroundingText.flag.toLong())
            assertFalse(target.apply(InputMethodEvent.Edit(null, commit = InputCommit("engine"))))
            assertTrue(client.events.isEmpty())
            assertTrue(target.fallbackKey(key(unicode = 'x'.code)))
            target.commitLiteral("👩‍💻")
            assertEquals("secretx👩‍💻", client.text)
            assertNull(target.surrounding)
        }
    }

    @Test
    fun unsupportedAndSupportedEmptySurroundingRemainDifferent() {
        val empty = target(ProtocolClient(""))
        assertEquals("", assertNotNull(empty.surrounding).text)
        assertEquals(0, assertNotNull(empty.surrounding).cursorBytes)
        assertTrue(empty.capabilities and CapabilityFlag.SurroundingText.flag.toLong() != 0L)

        val unsupported = target(ProtocolClient("", features = 2u, surroundingSupported = false))
        assertNull(unsupported.surrounding)
        assertEquals(0L, unsupported.capabilities and CapabilityFlag.SurroundingText.flag.toLong())

        val malformed = ProtocolClient("😀")
        malformed.state = malformed.state.copy(surrounding = WlrootsTextInputSurrounding("😀", 1u, 4u))
        val invalid = target(malformed)
        assertNull(invalid.surrounding)
        assertFalse(invalid.apply(InputMethodEvent.Edit(1, delete = InputDelete(-1, 1))))
        assertTrue(malformed.events.isEmpty())
    }

    @Test
    fun featureSupportIsScopedToTheAcceptedEnableGenerationAndCaretIsProjectedOnlyOnce() {
        val client = ProtocolClient("old", contentType = WlrootsTextInputContentType(0x40u, 8u))
        // Repeated enable leaves native active_features and old values behind,
        // but none of those features were supplied in this enable's commit.
        client.state = client.state.copy(features = 0u, activeFeatures = 7u)
        var caret = InputRect(100f, 200f, 1f, 20f)
        val target = target(client, caretProvider = { caret })
        assertFalse(target.contentType.protected)
        assertNull(target.surrounding)
        assertNull(target.caret)

        client.state = client.state.copy(
            features = 1u,
            currentSerial = 2u,
            surrounding = WlrootsTextInputSurrounding("", 0u, 0u),
        )
        target.refresh()
        assertEquals("", assertNotNull(target.surrounding).text)
        assertNull(target.caret)
        client.state = client.state.copy(features = 4u, currentSerial = 3u)
        target.refresh()
        assertEquals(caret, target.caret)
        assertNotNull(target.surrounding, "Later commits must not discard generation feature support")
        caret = InputRect(-50f, 300f, 2f, 24f)
        assertTrue(target.refresh())
        assertEquals(caret, target.caret, "The parent projection is already in root coordinates")
        client.state = client.state.copy(features = 2u, currentSerial = 4u)
        target.refresh()
        assertTrue(target.contentType.protected)
        assertNull(target.surrounding)
    }

    @Test
    fun virtualUnicodeCommitsOnceButPhysicalAndFunctionKeysUseTheirRealRawRoutes() {
        val client = ProtocolClient("A")
        val target = target(client)
        assertFalse(target.fallbackKey(key(source = InputKeySource.Physical, unicode = 'x'.code)))
        assertTrue(client.rawKeys.isEmpty())
        assertTrue(client.events.isEmpty())
        val emoji = key(unicode = 0x1f600)
        assertTrue(target.fallbackKey(emoji))
        assertTrue(target.fallbackKey(emoji.copy(pressed = false)))
        assertEquals("A😀", client.text)
        assertEquals(1, client.events.filterIsInstance<Commit>().size)
        assertTrue(client.rawKeys.isEmpty())

        assertTrue(target.fallbackKey(key(keysym = 0xff08, unicode = 8)))
        assertEquals("A", client.text, "Synthetic Backspace deletes the complete scalar")
        assertTrue(target.fallbackKey(key(keysym = 0xff0d, unicode = 13)))
        assertEquals("A\n", client.text)
        assertFalse(target.fallbackKey(key(unicode = 'c'.code, states = KeyState.Ctrl.state.toLong())))
        assertEquals("A\n", client.text)
        client.state = client.state.copy(currentEnabled = false)
        assertFalse(target.fallbackKey(key(unicode = 'x'.code)))
        assertFalse(target.apply(InputMethodEvent.Edit(null, commit = InputCommit("x"))))
        client.isAlive = false
        target.clearPreedit()
        assertEquals("A\n", client.text)
    }

    private fun target(client: ProtocolClient, caretProvider: () -> InputRect? = { null }) =
        WaylandTextInputTarget(client, "org.kons.ProtocolClient", caretProvider, client::handleRawKey)

    private fun key(
        source: InputKeySource = InputKeySource.Osk,
        keysym: Long = 'a'.code.toLong(),
        unicode: Int = 'a'.code,
        states: Long = 0,
    ) = TargetInputMethodOperation.Key(source, 1, 1, 30, keysym, unicode, states, true, false, 10)

    private sealed interface WireEvent
    private data class Preedit(val value: InputPreedit) : WireEvent
    private data class Commit(val text: String) : WireEvent
    private data class Delete(val beforeBytes: UInt, val afterBytes: UInt) : WireEvent
    private data class Done(val clientSerial: UInt) : WireEvent

    /**
     * A client-side v3 double buffer, not a target-shaped callback mock. It
     * evaluates byte deletion, selection replacement, commit and new preedit at
     * done, resetting every pending field exactly as the protocol requires.
     * Client state is not sent back until commitState(), so stale snapshots and
     * omitted-preedit regressions are observable in actual final editor values.
     */
    private class ProtocolClient(
        initial: String,
        cursor: Int = initial.length,
        anchor: Int = cursor,
        contentType: WlrootsTextInputContentType = WlrootsTextInputContentType(0u, 0u),
        features: UInt = 7u,
        surroundingSupported: Boolean = true,
    ) : WaylandTextInputEndpoint {
        var text = initial
            private set
        var cursor = cursor
            private set
        var anchor = anchor
            private set
        var preedit = InputPreedit("", 0, 0)
            private set
        val displayedText: String
            get() = text.substring(0, cursor) + preedit.text + text.substring(cursor)
        val events = ArrayList<WireEvent>()
        val rawKeys = ArrayList<TargetInputMethodOperation.Key>()
        private var pendingDelete: Delete? = null
        private var pendingCommit: String? = null
        private var pendingPreedit: InputPreedit? = null

        override var isAlive = true
        override var isEntered = true
        override var state = WlrootsTextInputState(
            currentEnabled = true,
            activeFeatures = features,
            features = features,
            currentSerial = 1u,
            surrounding = if (surroundingSupported) snapshot() else null,
            textChangeCause = 0u,
            contentType = contentType,
            cursorRectangle = null,
        )

        override fun sendPreeditString(text: String, cursorBeginBytes: Int, cursorEndBytes: Int) {
            val value = InputPreedit(text, cursorBeginBytes, cursorEndBytes)
            pendingPreedit = value
            events.add(Preedit(value))
        }

        override fun sendCommitString(text: String) {
            pendingCommit = text
            events.add(Commit(text))
        }

        override fun sendDeleteSurroundingText(beforeBytes: UInt, afterBytes: UInt) {
            val value = Delete(beforeBytes, afterBytes)
            pendingDelete = value
            events.add(value)
        }

        override fun sendDone() {
            check(isAlive && isEntered)
            events.add(Done(state.currentSerial))
            pendingDelete?.let { deletion ->
                val start = minOf(cursor, anchor)
                val end = maxOf(cursor, anchor)
                val before = indexAtByte(text, byteIndex(text, start) - deletion.beforeBytes.toInt())
                val after = indexAtByte(text, byteIndex(text, end) + deletion.afterBytes.toInt())
                text = text.substring(0, before) + text.substring(start, end) + text.substring(after)
                cursor = if (cursor == start) before else before + end - start
                anchor = if (anchor == start) before else before + end - start
            }
            pendingCommit?.let { commit ->
                val start = minOf(cursor, anchor)
                val end = maxOf(cursor, anchor)
                text = text.substring(0, start) + commit + text.substring(end)
                cursor = start + commit.length
                anchor = cursor
            }
            val nextPreedit = pendingPreedit ?: InputPreedit("", 0, 0)
            if (nextPreedit.text.isNotEmpty()) {
                val start = minOf(cursor, anchor)
                val end = maxOf(cursor, anchor)
                text = text.substring(0, start) + text.substring(end)
                cursor = start
                anchor = start
            }
            preedit = nextPreedit
            pendingDelete = null
            pendingCommit = null
            pendingPreedit = null
        }

        fun replaceExternally(value: String, position: Int) {
            text = value
            cursor = position
            anchor = position
        }

        fun commitState() {
            state = state.copy(
                currentSerial = state.currentSerial + 1u,
                features = 0u,
                surrounding = state.surrounding?.let { snapshot() },
            )
        }

        fun handleRawKey(key: TargetInputMethodOperation.Key): Boolean {
            rawKeys.add(key)
            if (!key.pressed) return true
            return when (key.keysym) {
                0xff08L -> {
                    val start = if (cursor == anchor && cursor > 0) text.offsetByCodePoints(cursor, -1)
                    else minOf(cursor, anchor)
                    val end = maxOf(cursor, anchor)
                    text = text.removeRange(start, end)
                    cursor = start
                    anchor = start
                    true
                }
                0xff0dL -> {
                    val start = minOf(cursor, anchor)
                    val end = maxOf(cursor, anchor)
                    text = text.substring(0, start) + "\n" + text.substring(end)
                    cursor = start + 1
                    anchor = cursor
                    true
                }
                else -> false
            }
        }

        private fun snapshot() = WlrootsTextInputSurrounding(
            text, byteIndex(text, cursor).toUInt(), byteIndex(text, anchor).toUInt(),
        )

        private fun byteIndex(value: String, utf16: Int) = value.substring(0, utf16).toByteArray(Charsets.UTF_8).size

        private fun indexAtByte(value: String, bytes: Int): Int = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(value.toByteArray(Charsets.UTF_8), 0, bytes)).length
    }
}
