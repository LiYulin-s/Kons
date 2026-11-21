// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@file:Suppress("DEPRECATION")

package uk.yurin.kons.inputmethod

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.CommitTextCommand
import androidx.compose.ui.text.input.DeleteSurroundingTextCommand
import androidx.compose.ui.text.input.EditCommand
import androidx.compose.ui.text.input.EditProcessor
import androidx.compose.ui.text.input.FinishComposingTextCommand
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.ImeOptions
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.SetComposingRegionCommand
import androidx.compose.ui.text.input.SetComposingTextCommand
import androidx.compose.ui.text.input.SetSelectionCommand
import androidx.compose.ui.text.input.TextFieldValue

/** The same UTF-16 command endpoint serves both generations of Compose text fields. */
internal class ComposeTextInputTarget(
    private val imeOptions: ImeOptions,
    private val readValue: () -> TextFieldValue,
    private val onEditCommand: (List<EditCommand>) -> Unit,
    private val onImeAction: ((ImeAction) -> Unit)?,
    private val focusedRectInRoot: () -> Rect?,
    private val textLayoutResult: () -> TextLayoutResult?,
) : TextInputTarget {
    constructor(request: PlatformTextInputMethodRequest) : this(
        request.imeOptions,
        request.value,
        request.onEditCommand,
        request.onImeAction,
        request.focusedRectInRoot,
        request.textLayoutResult,
    )

    override val appId = "uk.yurin.kons"
    override val ownsLocalKeyRepeat = true
    override val contentType = contentType(imeOptions)
    override val capabilities: Long = capabilities(imeOptions, contentType)
    override var caret: InputRect? = null
        private set
    override var isAlive = true
        private set
    override val surrounding: InputSurrounding?
        get() = window?.surrounding

    private var observedValue = readValue()
    private var observation = 0L
    private var value = observedValue
    private var validValue = false
    private var committedText: String? = null
    private var committedCursor = -1
    private var committedAnchor = -1
    private var revision = 0L
    private var window: TextOffsets.Window? = null
    private var projector: EditProcessor? = null

    // Legacy callbacks can update their EditProcessor before publishing a new TextFieldValue.
    // Keep only that in-flight projection; explicit state notifications/layout always reconcile
    // with the real editor, including a rejected edit that leaves the old value unchanged.
    private var projectedValue: TextFieldValue? = null
    private var navigationAnchor: Int? = null
    private var navigationCursor = 0
    private var navigationSelection: TextRange? = null

    init {
        updateSnapshot(observedValue)
    }

    internal fun snapshotValue(): TextFieldValue = readValue()

    override fun refresh(): Boolean {
        if (!isAlive) return false
        val actual = readValue()
        if (actual != observedValue) return observeValue(actual)
        return updateSnapshot(projectedValue ?: actual)
    }

    internal fun observeValue(actual: TextFieldValue): Boolean {
        if (!isAlive) return false
        observation++
        if (actual != value) resetNavigation()
        observedValue = actual
        projectedValue = null
        return updateSnapshot(actual)
    }

    internal fun afterLayout(): Boolean {
        if (!isAlive) return false
        val textChanged = observeValue(readValue())
        val rect = focusedRectInRoot()?.takeIf {
            it.left.isFinite() && it.top.isFinite() && it.right.isFinite() &&
                it.bottom.isFinite() && it.width >= 0f && it.height >= 0f
        }?.let { InputRect(it.left, it.top, it.width, it.height) }
        val caretChanged = caret != rect
        caret = rect
        return textChanged || caretChanged
    }

    internal fun dispose() {
        isAlive = false
        projectedValue = null
        window = null
        caret = null
    }

    private fun updateSnapshot(next: TextFieldValue): Boolean {
        val changed = next != value || !validValue
        value = next
        if (!changed) return false
        validValue = try {
            TextOffsets.utf16ToBytes(next.text, next.text.length)
            TextOffsets.requireBoundary(next.text, next.selection.start)
            TextOffsets.requireBoundary(next.text, next.selection.end)
            next.composition?.let {
                TextOffsets.requireBoundary(next.text, it.min)
                TextOffsets.requireBoundary(next.text, it.max)
            }
            true
        } catch (_: IllegalArgumentException) {
            false
        }
        if (contentType.protected || !validValue) {
            if (window != null) revision++
            window = null
            committedText = null
            return true
        }
        val composition = next.composition?.let { TextOffsets.Span(it.min, it.max) }
        val text = if (composition == null) next.text else next.text.removeRange(composition.start, composition.end)
        val cursor = TextOffsets.withoutPreeditOffset(next.selection.end, composition)
        val anchor = TextOffsets.withoutPreeditOffset(next.selection.start, composition)
        if (text != committedText || cursor != committedCursor || anchor != committedAnchor) {
            revision++
            committedText = text
            committedCursor = cursor
            committedAnchor = anchor
            window = TextOffsets.surroundingWindow(text, cursor, anchor, revision)
        }
        return true
    }

    override fun apply(edit: InputMethodEvent.Edit): Boolean {
        if (!isAlive || contentType.protected) return false
        refresh()
        if (!validValue) return false
        val transaction = Transaction(value)
        // Validate the complete transaction before invoking the real editor callback.
        try {
            edit.commit?.let {
                TextOffsets.utf16ToBytes(it.text, it.text.length)
                it.cursorCodePoints?.let { cursor -> TextOffsets.scalarsToUtf16(it.text, cursor) }
            }
            edit.preedit?.let {
                TextOffsets.utf16ToBytes(it.text, it.text.length)
                TextOffsets.bytesToUtf16(it.text, it.cursorBeginBytes)
                TextOffsets.bytesToUtf16(it.text, it.cursorEndBytes)
            }
            edit.delete?.let {
                val snapshot = window ?: return false
                val span = TextOffsets.deleteSpan(snapshot.surrounding, edit.surroundingRevision, it)
                transaction.deleteCommitted(
                    TextOffsets.Span(span.start + snapshot.startUtf16, span.end + snapshot.startUtf16)
                )
            }
            edit.commit?.let {
                transaction.commit(it.text, it.cursorCodePoints?.let { cursor ->
                    TextOffsets.scalarsToUtf16(it.text, cursor)
                } ?: it.text.length)
            }
            edit.preedit?.let {
                transaction.preedit(
                    it.text,
                    TextOffsets.bytesToUtf16(it.text, it.cursorBeginBytes),
                    TextOffsets.bytesToUtf16(it.text, it.cursorEndBytes),
                )
            }
            if (edit.commit != null && edit.preedit == null) {
                // A commit and a preedit update are independent protocol fields. CommitText
                // consumes Compose's composing span, so restore the displayed span until the
                // engine explicitly replaces/clears it in this or a subsequent transaction.
                value.composition?.let { composition ->
                    val selectionInside = value.selection.min >= composition.min &&
                        value.selection.max <= composition.max
                    transaction.preedit(
                        value.text.substring(composition.min, composition.max),
                        if (selectionInside) value.selection.start - composition.min else composition.length,
                        if (selectionInside) value.selection.end - composition.min else composition.length,
                    )
                }
            }
        } catch (_: IllegalArgumentException) {
            return false
        }
        resetNavigation()
        dispatch(transaction.commands)
        return true
    }

    override fun clearPreedit() {
        if (!isAlive) return
        refresh()
        if (!validValue || value.composition == null) return
        resetNavigation()
        dispatch(listOf(SetComposingTextCommand("", 1), FinishComposingTextCommand()))
    }

    override fun commitLiteral(text: String) {
        if (!isAlive) return
        TextOffsets.utf16ToBytes(text, text.length)
        refresh()
        if (!validValue) return
        resetNavigation()
        val commands = ArrayList<EditCommand>(3)
        value.composition?.let {
            commands.add(FinishComposingTextCommand())
            commands.add(SetSelectionCommand(it.max, it.max))
        }
        commands.add(CommitTextCommand(text, 1))
        dispatch(commands)
    }

    override fun fallbackKey(key: TargetInputMethodOperation.Key): Boolean {
        if (!isAlive || !key.pressed) return false
        val shortcut = key.states and ShortcutMask != 0L
        if (key.source == InputKeySource.Physical) {
            if (shortcut || !printable(key.unicode)) return false
            refresh()
            if (!validValue) return false
            commitLiteral(String(Character.toChars(key.unicode)))
            return true
        }
        refresh()
        if (!validValue) return false
        val shift = key.states and KeyState.Shift.state.toLong() != 0L
        val control = key.states and KeyState.Ctrl.state.toLong() != 0L
        val otherShortcut = key.states and (ShortcutMask and KeyState.Ctrl.state.toLong().inv()) != 0L
        if (otherShortcut) return false
        val keysym = key.keysym
        if (control && (keysym == 'a'.code.toLong() || keysym == 'A'.code.toLong())) {
            resetNavigation()
            dispatch(selectionCommands(0, value.text.length))
            return true
        }
        if (keysym in NavigationKeys) return navigate(keysym, shift, control)
        if (shortcut) return false
        when (keysym) {
            Backspace, Delete, KeypadDelete -> {
                resetNavigation()
                val commands = ArrayList<EditCommand>(2)
                if (value.composition != null) commands.add(FinishComposingTextCommand())
                if (!value.selection.collapsed) {
                    commands.add(CommitTextCommand("", 1))
                } else {
                    val cursor = value.selection.end
                    if (keysym == Backspace && cursor > 0) {
                        val previous = TextOffsets.offsetByScalars(value.text, cursor, -1)
                        commands.add(DeleteSurroundingTextCommand(cursor - previous, 0))
                    } else if (keysym != Backspace && cursor < value.text.length) {
                        val next = TextOffsets.offsetByScalars(value.text, cursor, 1)
                        commands.add(DeleteSurroundingTextCommand(0, next - cursor))
                    }
                }
                dispatch(commands)
                return true
            }
            Return, KeypadEnter -> {
                resetNavigation()
                if (!imeOptions.singleLine || imeOptions.imeAction == ImeAction.Default) {
                    commitLiteral("\n")
                    return true
                }
                val action = onImeAction ?: return false
                value.composition?.let {
                    dispatch(listOf(FinishComposingTextCommand(), SetSelectionCommand(it.max, it.max)))
                }
                if (!isAlive) return true
                action(imeOptions.imeAction)
                return true
            }
        }
        val scalar = if (key.unicode != 0) key.unicode else textScalarForKeysym(keysym)
        if (!printable(scalar)) return false
        commitLiteral(String(Character.toChars(scalar)))
        return true
    }

    private fun selectionCommands(anchor: Int, cursor: Int): List<EditCommand> = buildList {
        if (value.composition != null) add(FinishComposingTextCommand())
        add(SetSelectionCommand(anchor, cursor))
    }

    private fun navigate(keysym: Long, shift: Boolean, control: Boolean): Boolean {
        if (control && keysym != Home && keysym != End) return false
        val selection = value.selection
        val continuing = shift && navigationAnchor != null && navigationSelection == selection
        val cursor = if (continuing) navigationCursor else selection.end
        val destination = when (keysym) {
            Left -> if (!shift && !selection.collapsed) selection.min
                else if (cursor == 0) 0 else TextOffsets.offsetByScalars(value.text, cursor, -1)
            Right -> if (!shift && !selection.collapsed) selection.max
                else if (cursor == value.text.length) cursor else TextOffsets.offsetByScalars(value.text, cursor, 1)
            Home -> if (control) 0 else lineStart(value.text, cursor)
            End -> if (control) value.text.length else lineEnd(value.text, cursor)
            Up -> verticalDestination(cursor, -1)
            Down -> verticalDestination(cursor, 1)
            else -> return false
        }
        TextOffsets.requireBoundary(value.text, destination)
        val anchor = if (shift) {
            if (continuing) navigationAnchor!! else selection.start
        } else destination
        dispatch(selectionCommands(anchor, destination))
        if (shift) {
            navigationAnchor = anchor
            navigationCursor = destination
            navigationSelection = value.selection
        } else resetNavigation()
        return true
    }

    private fun verticalDestination(cursor: Int, direction: Int): Int {
        val layout = textLayoutResult()?.takeIf { it.layoutInput.text.text == value.text }
        if (layout != null) {
            val line = layout.getLineForOffset(cursor)
            val destination = line + direction
            if (destination < 0) return 0
            if (destination >= layout.lineCount) return value.text.length
            val x = layout.getCursorRect(cursor).left
            val y = (layout.getLineTop(destination) + layout.getLineBottom(destination)) / 2f
            return layout.getOffsetForPosition(Offset(x, y))
        }
        val text = value.text
        val start = lineStart(text, cursor)
        val column = TextOffsets.utf16ToScalars(text, cursor) - TextOffsets.utf16ToScalars(text, start)
        val targetStart = if (direction < 0) {
            if (start == 0) return 0
            lineStart(text, start - 1)
        } else {
            val end = lineEnd(text, cursor)
            if (end == text.length) return text.length
            end + 1
        }
        val targetEnd = lineEnd(text, targetStart)
        val width = TextOffsets.utf16ToScalars(text, targetEnd) - TextOffsets.utf16ToScalars(text, targetStart)
        return TextOffsets.offsetByScalars(text, targetStart, minOf(column, width))
    }

    private fun resetNavigation() {
        navigationAnchor = null
        navigationSelection = null
    }

    private fun dispatch(commands: List<EditCommand>) {
        if (commands.isEmpty()) return
        val before = value
        val source = observedValue
        val observedBefore = observation
        onEditCommand(commands)
        if (!isAlive) return
        val actual = readValue()
        if (actual != source) {
            observeValue(actual)
        } else if (observation == observedBefore) {
            val processor = projector ?: EditProcessor().also { projector = it }
            processor.reset(before, null)
            // EditProcessor.reset deliberately drops composition on a replacement snapshot.
            // Restore it only in the private in-flight projection, never in the real editor.
            before.composition?.let {
                processor.apply(listOf(SetComposingRegionCommand(it.min, it.max)))
            }
            val projected = processor.apply(commands)
            projectedValue = projected
            updateSnapshot(projected)
        }
    }

    private class Transaction(initial: TextFieldValue) {
        val commands = ArrayList<EditCommand>(8)
        private var selection = initial.selection
        private var composition = initial.composition?.let { TextOffsets.Span(it.min, it.max) }

        fun deleteCommitted(span: TextOffsets.Span) {
            if (span.start == span.end) return
            val preedit = composition
            if (preedit == null || span.end <= preedit.start) {
                delete(span)
            } else if (span.start >= preedit.start) {
                val length = preedit.end - preedit.start
                delete(TextOffsets.Span(span.start + length, span.end + length))
            } else {
                // The surrounding snapshot omits preedit. A spanning deletion must skip it.
                delete(TextOffsets.Span(preedit.end, span.end + preedit.end - preedit.start))
                delete(TextOffsets.Span(span.start, preedit.start))
            }
            commands.add(SetSelectionCommand(selection.start, selection.end))
        }

        private fun delete(span: TextOffsets.Span) {
            commands.add(SetSelectionCommand(span.end, span.end))
            commands.add(DeleteSurroundingTextCommand(span.end - span.start, 0))
            selection = TextRange(afterDelete(selection.start, span), afterDelete(selection.end, span))
            composition = composition?.let {
                TextOffsets.Span(afterDelete(it.start, span), afterDelete(it.end, span))
            }
        }

        fun commit(text: String, cursor: Int) {
            val start = composition?.start ?: selection.min
            commands.add(CommitTextCommand(text, 1))
            selection = TextRange(start + cursor)
            composition = null
            if (cursor != text.length) commands.add(SetSelectionCommand(selection.start, selection.end))
        }

        fun preedit(text: String, cursorBegin: Int, cursorEnd: Int) {
            if (text.isEmpty()) {
                if (composition != null) {
                    commands.add(SetComposingTextCommand("", 1))
                    commands.add(FinishComposingTextCommand())
                }
                return
            }
            val start = composition?.start ?: selection.min
            commands.add(SetComposingTextCommand(text, 1))
            if (cursorBegin != text.length || cursorEnd != text.length) {
                commands.add(SetSelectionCommand(start + cursorBegin, start + cursorEnd))
            }
        }

        private fun afterDelete(index: Int, span: TextOffsets.Span): Int = when {
            index <= span.start -> index
            index < span.end -> span.start
            else -> index - (span.end - span.start)
        }
    }

    private companion object {
        const val Backspace = 0xff08L
        const val Return = 0xff0dL
        const val Home = 0xff50L
        const val Left = 0xff51L
        const val Up = 0xff52L
        const val Right = 0xff53L
        const val Down = 0xff54L
        const val End = 0xff57L
        const val KeypadEnter = 0xff8dL
        const val KeypadDelete = 0xff9fL
        const val Delete = 0xffffL
        val NavigationKeys = setOf(Home, Left, Up, Right, Down, End)
        val ShortcutMask = (KeyState.Ctrl.state or KeyState.Alt.state or KeyState.Super.state or
            KeyState.Super2.state or KeyState.Meta.state or KeyState.Hyper.state or KeyState.Hyper2.state).toLong()

        fun printable(scalar: Int): Boolean = scalar > 0 && Character.isValidCodePoint(scalar) &&
            scalar !in 0xd800..0xdfff && !Character.isISOControl(scalar)

        fun lineStart(text: String, cursor: Int): Int = text.lastIndexOf('\n', cursor - 1) + 1
        fun lineEnd(text: String, cursor: Int): Int = text.indexOf('\n', cursor).let {
            if (it == -1) text.length else it
        }

        fun contentType(options: ImeOptions): InputContentType {
            val keyboard = options.keyboardType
            val protected = keyboard == KeyboardType.Password || keyboard == KeyboardType.NumberPassword ||
                keyboard == KeyboardType.PasswordVisible || keyboard == KeyboardType.DecimalPassword ||
                keyboard == KeyboardType.NumberPasswordSigned || keyboard == KeyboardType.DecimalPasswordSigned
            val purpose = when (keyboard) {
                KeyboardType.NumberPassword, KeyboardType.NumberPasswordSigned -> InputPurpose.Pin
                KeyboardType.Password, KeyboardType.PasswordVisible -> InputPurpose.Password
                KeyboardType.Number, KeyboardType.NumberSigned -> InputPurpose.Digits
                KeyboardType.Decimal, KeyboardType.DecimalSigned,
                KeyboardType.DecimalPassword, KeyboardType.DecimalPasswordSigned -> InputPurpose.Number
                KeyboardType.Phone -> InputPurpose.Phone
                KeyboardType.Uri -> InputPurpose.Url
                KeyboardType.Email, KeyboardType.EmailSubject -> InputPurpose.Email
                KeyboardType.PersonName -> InputPurpose.Name
                KeyboardType.Date -> InputPurpose.Date
                KeyboardType.Time -> InputPurpose.Time
                KeyboardType.DateTime -> InputPurpose.DateTime
                KeyboardType.Ascii -> InputPurpose.Alpha
                else -> InputPurpose.Normal
            }
            var hints = if (options.autoCorrect) 3L else 0L
            hints = hints or when (options.capitalization) {
                KeyboardCapitalization.Characters -> 16L
                KeyboardCapitalization.Words -> 32L
                KeyboardCapitalization.Sentences -> 4L
                else -> 0L
            }
            if (protected) hints = hints or 64L or 128L
            if (!options.singleLine) hints = hints or 512L
            val action = if (!options.singleLine) "Return" else when (options.imeAction) {
                ImeAction.Done -> "Done"
                ImeAction.Go -> "Go"
                ImeAction.Next -> "Next"
                ImeAction.Previous -> "Previous"
                ImeAction.Search -> "Search"
                ImeAction.Send -> "Send"
                else -> "Return"
            }
            return InputContentType(purpose, hints, protected, !options.singleLine, action)
        }

        fun capabilities(options: ImeOptions, content: InputContentType): Long {
            if (content.protected) return 0L
            var flags = CapabilityFlags(
                CapabilityFlag.Preedit, CapabilityFlag.SurroundingText,
                CapabilityFlag.CommitStringWithCursor, CapabilityFlag.ClientSideInputPanel,
                CapabilityFlag.ReportKeyRepeat,
            ).flags
            flags = flags or when (content.purpose) {
                InputPurpose.Alpha -> CapabilityFlag.Alpha.flag
                InputPurpose.Digits -> CapabilityFlag.Digit.flag
                InputPurpose.Number -> CapabilityFlag.Number.flag
                InputPurpose.Phone -> CapabilityFlag.Dialable.flag
                InputPurpose.Url -> CapabilityFlag.Url.flag
                InputPurpose.Email -> CapabilityFlag.Email.flag
                InputPurpose.Name -> CapabilityFlag.Name.flag
                InputPurpose.Date -> CapabilityFlag.Date.flag
                InputPurpose.Time -> CapabilityFlag.Time.flag
                InputPurpose.DateTime -> CapabilityFlag.Date.flag or CapabilityFlag.Time.flag
                else -> 0UL
            }
            flags = flags or when (options.capitalization) {
                KeyboardCapitalization.Characters -> CapabilityFlag.Uppercase.flag
                KeyboardCapitalization.Words -> CapabilityFlag.UppercaseWords.flag
                KeyboardCapitalization.Sentences -> CapabilityFlag.UppercaseSentences.flag
                else -> CapabilityFlag.NoAutoUpperCase.flag
            }
            flags = flags or if (options.autoCorrect) CapabilityFlag.SpellCheck.flag else CapabilityFlag.NoSpellCheck.flag
            if (content.multiline) flags = flags or CapabilityFlag.Multiline.flag
            return flags.toLong()
        }
    }
}
