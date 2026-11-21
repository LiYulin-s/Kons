// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@file:Suppress("DEPRECATION")

package uk.yurin.kons.inputmethod

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.EditCommand
import androidx.compose.ui.text.input.EditProcessor
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.ImeOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ComposeTextInputTargetTest {
    @Test
    fun legacyPreeditAndCommitApplyToTheActualEditingBuffer() {
        LegacyEditor("A中Z", TextRange(2)).use { editor ->
            val target = editor.target
            assertTrue(target.apply(edit(preedit = InputPreedit("ni😀", 2, 2))))
            assertEquals("A中ni😀Z", editor.value.text)
            assertEquals(TextRange(4), editor.value.selection)
            assertEquals(TextRange(2, 6), editor.value.composition)
            val surrounding = assertNotNull(target.surrounding)
            assertEquals("A中Z", surrounding.text)
            assertEquals(4, surrounding.cursorBytes)
            assertEquals(4, surrounding.anchorBytes)

            // A commit independent of surrounding must not be rejected for an old revision.
            assertTrue(target.apply(InputMethodEvent.Edit(-10, commit = InputCommit("你好", 1))))
            assertEquals("A中你ni😀好Z", editor.value.text)
            assertEquals(TextRange(5), editor.value.selection)
            assertEquals(TextRange(3, 7), editor.value.composition)
            assertTrue(target.apply(edit(preedit = InputPreedit("", 0, 0))))
            assertEquals("A中你好Z", editor.value.text)
            assertEquals(TextRange(3), editor.value.selection)
            assertNull(editor.value.composition)
        }
    }

    @Test
    fun deletionSkipsDisplayedPreeditAndNeverSplitsSupplementaryCharacters() {
        LegacyEditor("A😀B", TextRange(1)).use { editor ->
            val target = editor.target
            assertTrue(target.apply(edit(preedit = InputPreedit("中", 3, 3))))
            val surrounding = assertNotNull(target.surrounding)
            assertEquals("A😀B", surrounding.text)
            assertTrue(target.apply(InputMethodEvent.Edit(
                surrounding.revision, delete = InputDelete(-1, 2),
            )))
            assertEquals("中B", editor.value.text)
            assertEquals(TextRange(1), editor.value.selection)
            assertEquals(TextRange(0, 1), editor.value.composition)

            assertTrue(target.apply(edit(commit = InputCommit("好"))))
            assertEquals("好中B", editor.value.text)
            assertEquals(TextRange(1, 2), editor.value.composition)
            assertTrue(target.apply(edit(preedit = InputPreedit("", 0, 0))))
            assertEquals("好B", editor.value.text)
            assertEquals(TextRange(1), editor.value.selection)
            assertNull(editor.value.composition)
        }
    }

    @Test
    fun oneTransactionAppliesDeleteThenCommitThenNewPreedit() {
        LegacyEditor("A😀Z", TextRange(3)).use { editor ->
            val target = editor.target
            val surrounding = assertNotNull(target.surrounding)
            assertTrue(target.apply(InputMethodEvent.Edit(
                surrounding.revision,
                delete = InputDelete(-1, 1),
                commit = InputCommit("中"),
                preedit = InputPreedit("é👩‍💻", 3, 3),
            )))
            assertEquals("A中é👩‍💻Z", editor.value.text)
            assertEquals(TextRange(4), editor.value.selection)
            assertEquals(TextRange(2, 9), editor.value.composition)
            assertEquals("A中Z", assertNotNull(target.surrounding).text)
        }
    }

    @Test
    fun invalidOrStaleDestructiveTransactionsApplyNothing() {
        LegacyEditor("A😀Z", TextRange(3)).use { editor ->
            val target = editor.target
            val snapshot = assertNotNull(target.surrounding)
            assertFalse(target.apply(InputMethodEvent.Edit(
                snapshot.revision,
                delete = InputDelete(-1, 1),
                commit = InputCommit("must not be inserted"),
                preedit = InputPreedit("😀", 1, 4),
            )))
            assertEquals("A😀Z", editor.value.text)
            assertEquals(0, editor.editBatches)

            editor.replaceFromApplication(TextFieldValue("A😀Z", TextRange(1)))
            assertFalse(target.apply(InputMethodEvent.Edit(
                snapshot.revision, delete = InputDelete(-1, 1), commit = InputCommit("no"),
            )))
            assertEquals("A😀Z", editor.value.text)
            assertEquals(TextRange(1), editor.value.selection)
            assertEquals(0, editor.editBatches)
            assertFalse(target.apply(InputMethodEvent.Edit(
                assertNotNull(target.surrounding).revision, delete = InputDelete(-2, 1),
            )))
            assertEquals(0, editor.editBatches)
        }
    }

    @Test
    fun clearingDeletesPreeditButLiteralCompletesExactlyTheDisplayedTextOnce() {
        LegacyEditor("AZ", TextRange(1)).use { editor ->
            val target = editor.target
            assertTrue(target.apply(edit(preedit = InputPreedit("ni😀", 1, 1))))
            target.clearPreedit()
            assertEquals("AZ", editor.value.text)
            assertEquals(TextRange(1), editor.value.selection)
            assertNull(editor.value.composition)

            assertTrue(target.apply(edit(preedit = InputPreedit("ni😀", 1, 1))))
            target.commitLiteral("👩‍💻é")
            assertEquals("Ani😀👩‍💻éZ", editor.value.text)
            assertEquals(TextRange(12), editor.value.selection)
            assertNull(editor.value.composition)
            target.clearPreedit()
            assertEquals("Ani😀👩‍💻éZ", editor.value.text)
        }
    }

    @Test
    fun delayedLegacyPublicationStillUsesTheCurrentRealEditProcessorComposition() {
        LegacyEditor("AZ", TextRange(1), publishImmediately = false).use { editor ->
            val target = editor.target
            assertTrue(target.apply(edit(preedit = InputPreedit("n", 1, 1))))
            assertTrue(target.apply(edit(preedit = InputPreedit("ni😀", 6, 6))))
            target.commitLiteral("👩‍💻")
            assertEquals("Ani😀👩‍💻Z", editor.value.text)
            assertEquals(TextRange(10), editor.value.selection)
            assertNull(editor.value.composition)
            editor.publish()
            assertEquals("Ani😀👩‍💻Z", assertNotNull(target.surrounding).text)
        }
    }

    @Test
    fun anExplicitRejectedLegacyUpdateDoesNotBecomeAnOptimisticEdit() {
        LegacyEditor("AZ", TextRange(1), rejectEdits = true).use { editor ->
            editor.target.commitLiteral("😀")
            assertEquals("AZ", editor.value.text)
            assertEquals("AZ", assertNotNull(editor.target.surrounding).text)
            assertEquals(1, assertNotNull(editor.target.surrounding).cursorBytes)
        }
    }

    @Test
    fun surroundingWindowPreservesTheWholeSelectionOrBecomesUnavailable() {
        val text = "中".repeat(1500) + "A😀é👩‍💻Z" + "中".repeat(1500)
        val selection = TextRange(1501, 1510)
        LegacyEditor(text, selection).use { editor ->
            val surrounding = assertNotNull(editor.target.surrounding)
            assertTrue(surrounding.text.toByteArray(Charsets.UTF_8).size <= 4000)
            val begin = TextOffsets.bytesToUtf16(surrounding.text, surrounding.anchorBytes)
            val end = TextOffsets.bytesToUtf16(surrounding.text, surrounding.cursorBytes)
            assertEquals(text.substring(selection.min, selection.max), surrounding.text.substring(begin, end))
            editor.replaceFromApplication(TextFieldValue(text, TextRange(0, 1500)))
            assertNull(editor.target.surrounding)
            assertFalse(editor.target.apply(InputMethodEvent.Edit(0, delete = InputDelete(0, 1))))
        }
    }

    @Test
    fun everyPasswordVariantIsProtectedBeforeAnySurroundingCanBeRead() {
        val types = listOf(
            KeyboardType.Password, KeyboardType.NumberPassword, KeyboardType.PasswordVisible,
            KeyboardType.DecimalPassword, KeyboardType.NumberPasswordSigned, KeyboardType.DecimalPasswordSigned,
        )
        for (type in types) {
            LegacyEditor("private", options = ImeOptions(keyboardType = type)).use { editor ->
                assertTrue(editor.target.contentType.protected, type.toString())
                assertNull(editor.target.surrounding)
                assertEquals(0L, editor.target.capabilities)
                assertFalse(editor.target.apply(edit(commit = InputCommit("engine text"))))
                assertTrue(editor.target.fallbackKey(key(0x0101f600, unicode = 0x1f600)))
                assertEquals("private😀", editor.value.text)
            }
        }
    }

    @Test
    fun physicalFallbackOnlyCommitsAWholePrintableUnmodifiedScalar() {
        LegacyEditor().use { editor ->
            val target = editor.target
            assertTrue(target.fallbackKey(key(0x0101f600, unicode = 0x1f600, source = InputKeySource.Physical)))
            assertEquals("😀", editor.value.text)
            for (modifier in listOf(KeyState.Ctrl, KeyState.Alt, KeyState.Super, KeyState.Super2, KeyState.Meta)) {
                assertFalse(target.fallbackKey(key('x'.code, unicode = 'x'.code,
                    source = InputKeySource.Physical, states = modifier.state.toLong())))
            }
            assertFalse(target.fallbackKey(key(0, unicode = 0xd800, source = InputKeySource.Physical)))
            assertFalse(target.fallbackKey(key(0xff0d, unicode = '\n'.code, source = InputKeySource.Physical)))
            assertFalse(target.fallbackKey(key('a'.code, unicode = 'a'.code, pressed = false)))
            assertEquals("😀", editor.value.text)
        }
    }

    @Test
    fun virtualDeletionAndSelectionUseRealUtf16CommandsAtScalarBoundaries() {
        LegacyEditor("A😀éZ", TextRange(3)).use { editor ->
            val target = editor.target
            assertTrue(target.fallbackKey(key(0xff08)))
            assertEquals("AéZ", editor.value.text)
            assertEquals(TextRange(1), editor.value.selection)
            assertTrue(target.fallbackKey(key(0xffff)))
            assertEquals("ÁZ", editor.value.text)
            assertEquals(TextRange(1), editor.value.selection)
            assertTrue(target.fallbackKey(key(0xff53, states = KeyState.Shift.state.toLong())))
            assertEquals(TextRange(1, 2), editor.value.selection)
            assertTrue(target.fallbackKey(key(0xff08)))
            assertEquals("AZ", editor.value.text)
            assertTrue(target.fallbackKey(key('a'.code, states = KeyState.Ctrl.state.toLong())))
            assertEquals(TextRange(0, 2), editor.value.selection)
            assertTrue(target.fallbackKey(key(0xffff)))
            assertEquals("", editor.value.text)
        }
    }

    @Test
    fun protectedDecimalEditorsKeepTheirNumericKeyboardPurpose() {
        for (type in listOf(KeyboardType.DecimalPassword, KeyboardType.DecimalPasswordSigned)) {
            LegacyEditor(options = ImeOptions(keyboardType = type)).use { editor ->
                assertTrue(editor.target.contentType.protected)
                assertEquals(InputPurpose.Number, editor.target.contentType.purpose)
            }
        }
    }

    @Test
    fun protectedEditorsAcceptTheActualNumberKeyboardKeysyms() {
        LegacyEditor(options = ImeOptions(keyboardType = KeyboardType.NumberPassword)).use { editor ->
            for (symbol in listOf(0xffb7, 0xffab, 0xffb0, 0xffae, 0xffb5, 0xffbd)) {
                editor.target.fallbackKey(key(symbol))
            }
            assertEquals("7+0.5=", editor.value.text)
            assertEquals(TextRange(6), editor.value.selection)
        }
    }

    @Test
    fun virtualShiftNavigationKeepsItsAnchorWhenCrossingTheOriginalCaret() {
        LegacyEditor("A😀Z", TextRange(3)).use { editor ->
            val shift = KeyState.Shift.state.toLong()
            assertTrue(editor.target.fallbackKey(key(0xff51, states = shift)))
            assertEquals(TextRange(1, 3), editor.value.selection)
            assertTrue(editor.target.fallbackKey(key(0xff51, states = shift)))
            assertEquals(TextRange(0, 3), editor.value.selection)
            assertTrue(editor.target.fallbackKey(key(0xff53, states = shift)))
            assertEquals(TextRange(1, 3), editor.value.selection)
        }
    }

    @Test
    fun virtualReturnUsesTheRequestedActionExceptForDefaultAndMultilineEditors() {
        LegacyEditor(options = ImeOptions(singleLine = true, imeAction = ImeAction.Search)).use { editor ->
            assertTrue(editor.target.fallbackKey(key(0xff0d)))
            assertEquals(listOf(ImeAction.Search), editor.actions)
            assertEquals("", editor.value.text)
        }
        for (options in listOf(
            ImeOptions(singleLine = true, imeAction = ImeAction.Default),
            ImeOptions(singleLine = false, imeAction = ImeAction.Search),
        )) {
            LegacyEditor(options = options).use { editor ->
                assertTrue(editor.target.fallbackKey(key(0xff0d)))
                assertEquals("\n", editor.value.text)
                assertTrue(editor.actions.isEmpty())
            }
        }
    }

    @Test
    fun legacyCaretIsUnavailableUntilLayoutAndSoftwareKeyboardRequestsDoNotStopInput() {
        LegacyEditor().use { editor ->
            assertNull(editor.target.caret)
            editor.adapter.textInputService.notifyFocusedRect(Rect(11f, 22f, 13f, 40f))
            assertNull(editor.target.caret)
            editor.adapter.afterLayout()
            assertEquals(InputRect(11f, 22f, 2f, 18f), editor.target.caret)
            editor.adapter.textInputService.showSoftwareKeyboard()
            editor.adapter.textInputService.hideSoftwareKeyboard()
            assertEquals(listOf(true, false), editor.panelRequests)
            assertTrue(editor.target.isAlive)
        }
    }

    private class LegacyEditor(
        text: String = "",
        selection: TextRange = TextRange(text.length),
        options: ImeOptions = ImeOptions.Default,
        private val publishImmediately: Boolean = true,
        private val rejectEdits: Boolean = false,
    ) : AutoCloseable {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        private val processor = EditProcessor()
        var value = TextFieldValue(text, selection)
            private set
        var editBatches = 0
            private set
        val actions = ArrayList<ImeAction>()
        val panelRequests = ArrayList<Boolean>()
        lateinit var target: TextInputTarget
            private set
        val adapter = ComposeInputMethodAdapter(
            scope,
            activate = { active ->
                target = active
                AutoCloseable { active.clearPreedit() }
            },
            changed = {},
            requestPanelVisible = { panelRequests.add(it) },
        )

        init {
            processor.reset(value, null)
            adapter.textInputService.startInput(value, options, ::apply, { actions.add(it) })
        }

        private fun apply(commands: List<EditCommand>) {
            editBatches++
            if (rejectEdits) {
                adapter.textInputService.updateState(value, value)
                return
            }
            val previous = value
            value = processor.apply(commands)
            if (publishImmediately) adapter.textInputService.updateState(previous, value)
        }

        fun publish() {
            adapter.textInputService.updateState(null, value)
        }

        fun replaceFromApplication(next: TextFieldValue) {
            val previous = value
            value = next
            processor.reset(next, null)
            adapter.textInputService.updateState(previous, next)
        }

        override fun close() {
            adapter.close()
            scope.cancel()
        }
    }

    private companion object {
        fun edit(commit: InputCommit? = null, preedit: InputPreedit? = null) =
            InputMethodEvent.Edit(null, commit = commit, preedit = preedit)

        fun key(
            keysym: Int,
            unicode: Int = 0,
            source: InputKeySource = InputKeySource.Osk,
            states: Long = 0L,
            pressed: Boolean = true,
        ) = TargetInputMethodOperation.Key(source, 1, 1, 0, keysym.toLong(), unicode, states, pressed, false, 0)
    }
}
