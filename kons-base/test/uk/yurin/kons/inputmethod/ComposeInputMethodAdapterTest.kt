// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@file:Suppress("DEPRECATION", "INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package uk.yurin.kons.inputmethod

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.CommitTextCommand
import androidx.compose.ui.text.input.DeleteSurroundingTextInCodePointsCommand
import androidx.compose.ui.text.input.EditCommand
import androidx.compose.ui.text.input.EditProcessor
import androidx.compose.ui.text.input.FinishComposingTextCommand
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.ImeOptions
import androidx.compose.ui.text.input.SetComposingRegionCommand
import androidx.compose.ui.text.input.SetComposingTextCommand
import androidx.compose.ui.text.input.SetSelectionCommand
import androidx.compose.ui.text.input.TextEditingScope
import androidx.compose.ui.text.input.TextEditorState
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ComposeInputMethodAdapterTest {
    @Test
    fun stateBasedRequestReceivesActualTextSelectionCompositionAndExternalSnapshotChanges() = runBlocking {
        val request = StateRequest("A中Z", TextRange(2))
        val registration = Registration(this)
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            registration.adapter.startInputMethod(request)
        }
        try {
            val target = assertNotNull(registration.active)
            assertTrue(target.apply(InputMethodEvent.Edit(null, preedit = InputPreedit("ni😀", 2, 2))))
            assertEquals("A中ni😀Z", request.field.text.toString())
            assertEquals(TextRange(4), request.field.selection)
            assertEquals(TextRange(2, 6), request.field.composition)
            assertEquals("A中Z", assertNotNull(target.surrounding).text)
            assertTrue(target.apply(InputMethodEvent.Edit(null, commit = InputCommit("你好"))))
            assertEquals("A中你好ni😀Z", request.field.text.toString())
            assertEquals(TextRange(4, 8), request.field.composition)
            assertTrue(target.apply(InputMethodEvent.Edit(null, preedit = InputPreedit("", 0, 0))))
            assertEquals("A中你好Z", request.field.text.toString())
            assertNull(request.field.composition)
            assertTrue(target.apply(InputMethodEvent.Edit(null, preedit = InputPreedit("ni😀", 2, 2))))
            target.commitLiteral("👩‍💻")
            assertEquals("A中你好ni😀👩‍💻Z", request.field.text.toString())
            assertEquals(TextRange(13), request.field.selection)
            assertNull(request.field.composition)

            val oldRevision = assertNotNull(target.surrounding).revision
            request.field.edit {
                replace(0, length, "外😀")
                selection = TextRange(1)
            }
            Snapshot.sendApplyNotifications()
            yield()
            assertEquals("外😀", assertNotNull(target.surrounding).text)
            assertTrue(registration.changed.any { it == "外😀" })
            assertFalse(target.apply(InputMethodEvent.Edit(
                oldRevision, delete = InputDelete(-1, 1), commit = InputCommit("must not be inserted"),
            )))
            assertEquals("外😀", request.field.text.toString())
            assertEquals(TextRange(1), request.field.selection)
        } finally {
            job.cancelAndJoin()
            registration.adapter.close()
        }
    }

    @Test
    fun modernCaretIsReadAfterLayoutAndNullPlacementDoesNotLeaveAStaleAnchor() = runBlocking {
        val request = StateRequest()
        val registration = Registration(this)
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            registration.adapter.startInputMethod(request)
        }
        try {
            val target = assertNotNull(registration.active)
            assertNull(target.caret)
            request.focusedRect = Rect(20f, 30f, 22f, 48f)
            assertNull(target.caret)
            registration.adapter.afterLayout()
            assertEquals(InputRect(20f, 30f, 2f, 18f), target.caret)
            request.focusedRect = null
            registration.adapter.afterLayout()
            assertNull(target.caret)
        } finally {
            job.cancelAndJoin()
            registration.adapter.close()
        }
    }

    @Test
    fun oldModernFinallyAndLifecycleStopCannotUnregisterTheNewModernOwner() = runBlocking {
        val registration = Registration(this)
        val service = registration.adapter.textInputService
        service.startInput()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            registration.adapter.startInputMethod(StateRequest("A"))
        }
        val firstTarget = assertNotNull(registration.active)
        service.startInput()
        val second = launch(start = CoroutineStart.UNDISPATCHED) {
            registration.adapter.startInputMethod(StateRequest("B"))
        }
        try {
            val secondTarget = assertNotNull(registration.active)
            first.join()
            assertFalse(firstTarget.isAlive)
            assertSame(secondTarget, registration.active)
            service.stopInput()
            assertTrue(secondTarget.isAlive)
            assertSame(secondTarget, registration.active)
            service.hideSoftwareKeyboard()
            assertTrue(secondTarget.isAlive)
        } finally {
            first.cancelAndJoin()
            second.cancelAndJoin()
            service.stopInput()
            registration.adapter.close()
        }
    }

    @Test
    fun delayedModernLifecycleStopCannotStopTheNewDirectLegacyOwner() = runBlocking {
        val registration = Registration(this)
        val service = registration.adapter.textInputService
        service.startInput()
        val modern = launch(start = CoroutineStart.UNDISPATCHED) {
            registration.adapter.startInputMethod(StateRequest("old"))
        }
        val processor = EditProcessor()
        var value = TextFieldValue("new", TextRange(3))
        processor.reset(value, null)
        service.startInput(value, ImeOptions.Default, { commands ->
            val previous = value
            value = processor.apply(commands)
            service.updateState(previous, value)
        }, {})
        val target = assertNotNull(registration.active)
        modern.join()
        service.stopInput()
        assertTrue(target.isAlive)
        target.commitLiteral("😀")
        assertEquals("new😀", value.text)
        service.stopInput()
        assertFalse(target.isAlive)
        assertNull(registration.active)
        registration.adapter.close()
    }

    @Test
    fun noArgumentLifecycleDoesNotAllocateAContextAndPanelRequestsDoNotAllocateOneEither() = runBlocking {
        val registration = Registration(this)
        val service = registration.adapter.textInputService
        service.startInput()
        service.showSoftwareKeyboard()
        service.hideSoftwareKeyboard()
        service.stopInput()
        assertEquals(0, registration.activations)
        assertNull(registration.active)
        assertEquals(listOf(true, false), registration.panelRequests)
        registration.adapter.close()
    }

    @Test
    fun closeClearsActualVisiblePreeditBeforeDisposingItsCallbackEndpoint() = runBlocking {
        val request = StateRequest("AZ", TextRange(1))
        val registration = Registration(this)
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            registration.adapter.startInputMethod(request)
        }
        val target = assertNotNull(registration.active)
        assertTrue(target.apply(InputMethodEvent.Edit(null, preedit = InputPreedit("ni😀", 6, 6))))
        assertEquals("Ani😀Z", request.field.text.toString())
        registration.adapter.close()
        job.join()
        assertEquals("AZ", request.field.text.toString())
        assertEquals(TextRange(1), request.field.selection)
        assertNull(request.field.composition)
        assertFalse(target.isAlive)
        assertNull(registration.active)
    }

    private class Registration(scope: CoroutineScope) {
        var active: TextInputTarget? = null
        var activations = 0
        val changed = ArrayList<String?>()
        val panelRequests = ArrayList<Boolean>()
        val adapter = ComposeInputMethodAdapter(
            scope,
            activate = { target ->
                activations++
                active = target
                AutoCloseable {
                    target.clearPreedit()
                    if (active === target) active = null
                }
            },
            changed = { changed.add(it.surrounding?.text) },
            requestPanelVisible = { panelRequests.add(it) },
        )
    }

    /** Uses Compose's real state/edit buffer and the same command bridge as its Skiko session. */
    private class StateRequest(
        text: String = "",
        selection: TextRange = TextRange(text.length),
    ) : PlatformTextInputMethodRequest {
        val field = TextFieldState(text, selection)
        var focusedRect: Rect? by mutableStateOf(null)
        private val processor = EditProcessor()

        override val value: () -> TextFieldValue = {
            TextFieldValue(field.text.toString(), field.selection, field.composition)
        }
        override val state: TextEditorState = object : TextEditorState {
            override val selection: TextRange get() = this@StateRequest.field.selection
            override val composition: TextRange? get() = this@StateRequest.field.composition
            override val text: String get() = this@StateRequest.field.text.toString()
            override val length: Int get() = this@StateRequest.field.text.length
            override fun get(index: Int): Char = field.text[index]
            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
                field.text.subSequence(startIndex, endIndex)
        }
        override val imeOptions = ImeOptions.Default
        override val onEditCommand: (List<EditCommand>) -> Unit = { commands ->
            processor.reset(value(), null)
            val next = processor.apply(commands)
            field.editAsUser(inputTransformation = null, restartImeIfContentChanges = false) {
                replace(0, length, next.text)
                this.selection = next.selection
                val composition = next.composition
                if (composition == null) commitComposition() else setComposition(composition.min, composition.max)
            }
        }
        override val onImeAction: ((ImeAction) -> Unit)? = null
        override val textLayoutResult: () -> TextLayoutResult? = { null }
        override val focusedRectInRoot: () -> Rect? = { focusedRect }
        override val textFieldRectInRoot: () -> Rect? = { focusedRect }
        override val textClippingRectInRoot: () -> Rect? = { focusedRect }
        override val unclippedTextOffsetInRoot: () -> Offset? = { focusedRect?.topLeft }
        override val editText: (TextEditingScope.() -> Unit) -> Unit = { block ->
            val commands = ArrayList<EditCommand>()
            val editing = object : TextEditingScope {
                override fun deleteSurroundingTextInCodePoints(lengthBeforeCursor: Int, lengthAfterCursor: Int) {
                    commands.add(DeleteSurroundingTextInCodePointsCommand(lengthBeforeCursor, lengthAfterCursor))
                }
                override fun setSelection(start: Int, end: Int) {
                    commands.add(SetSelectionCommand(start, end))
                }
                override fun commitText(text: CharSequence, newCursorPosition: Int) {
                    commands.add(CommitTextCommand(text.toString(), newCursorPosition))
                }
                override fun setComposingRegion(start: Int, end: Int) {
                    commands.add(SetComposingRegionCommand(start, end))
                }
                override fun setComposingText(text: CharSequence, newCursorPosition: Int) {
                    commands.add(SetComposingTextCommand(text.toString(), newCursorPosition))
                }
                override fun finishComposingText() {
                    commands.add(FinishComposingTextCommand())
                }
            }
            editing.block()
            onEditCommand(commands)
        }
    }
}
