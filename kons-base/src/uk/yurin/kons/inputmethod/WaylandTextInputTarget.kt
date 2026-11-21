// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod

import uk.yurin.wlroots.WlrootsTextInput
import uk.yurin.wlroots.WlrootsTextInputContentType
import uk.yurin.wlroots.WlrootsTextInputState
import uk.yurin.wlroots.WlrootsTextInputSurrounding

/** The narrow owner-thread protocol boundary, also usable by a protocol-state test client. */
internal interface WaylandTextInputEndpoint {
    val state: WlrootsTextInputState
    val isAlive: Boolean
    val isEntered: Boolean

    fun sendPreeditString(text: String, cursorBeginBytes: Int, cursorEndBytes: Int)
    fun sendCommitString(text: String)
    fun sendDeleteSurroundingText(beforeBytes: UInt, afterBytes: UInt)
    fun sendDone()
}

private class NativeWaylandTextInputEndpoint(
    private val textInput: WlrootsTextInput,
) : WaylandTextInputEndpoint {
    override val state get() = textInput.state
    override val isAlive get() = textInput.isAlive
    override val isEntered get() = textInput.isAlive && textInput.surface != null

    override fun sendPreeditString(text: String, cursorBeginBytes: Int, cursorEndBytes: Int) =
        textInput.sendPreeditString(text, cursorBeginBytes, cursorEndBytes)

    override fun sendCommitString(text: String) = textInput.sendCommitString(text)

    override fun sendDeleteSurroundingText(beforeBytes: UInt, afterBytes: UInt) =
        textInput.sendDeleteSurroundingText(beforeBytes, afterBytes)

    override fun sendDone() = textInput.sendDone()
}

/**
 * One accepted, committed text-input-v3 enable generation. Focus and conflicting
 * enable policy belong to the coordinator, which creates a fresh target even
 * for a repeated enable on the same native object.
 *
 * Native output is double-buffered: every done receives the complete final
 * preedit, while deletion and commit are sent only in their own transaction.
 */
internal class WaylandTextInputTarget internal constructor(
    private val endpoint: WaylandTextInputEndpoint,
    override val appId: String,
    private val caretProvider: () -> InputRect?,
    private val rawKey: (TargetInputMethodOperation.Key) -> Boolean,
) : TextInputTarget {
    constructor(
        textInput: WlrootsTextInput,
        appId: String,
        caretProvider: () -> InputRect?,
        rawKey: (TargetInputMethodOperation.Key) -> Boolean,
    ) : this(NativeWaylandTextInputEndpoint(textInput), appId, caretProvider, rawKey)

    private var committedState: WlrootsTextInputState? = null
    private var generationFeatures = 0u
    private var revision = 0L
    private var previouslyAlive = false
    private var localSnapshotChanged = false
    private var preedit = EmptyPreedit

    override var contentType: InputContentType = InputContentType()
        private set
    override var surrounding: InputSurrounding? = null
        private set
    override var caret: InputRect? = null
        private set

    override var ownsLocalKeyRepeat: Boolean = false
        private set

    override val capabilities: Long
        get() = CapabilityFlag.Preedit.flag.toLong() or
            if (surrounding != null) CapabilityFlag.SurroundingText.flag.toLong() else 0L

    override val isAlive: Boolean
        get() = endpoint.isAlive && endpoint.state.currentEnabled && endpoint.isEntered

    init {
        refresh()
    }

    override fun refresh(): Boolean {
        var changed = localSnapshotChanged
        localSnapshotChanged = false
        val state = endpoint.state
        val alive = endpoint.isAlive && state.currentEnabled && endpoint.isEntered
        if (state !== committedState || alive != previouslyAlive) {
            // active_features can retain support from a previous native enable.
            // Only features actually committed during this generation count.
            generationFeatures = generationFeatures or state.features
            committedState = state
            revision++
            val nextContentType = mapContentType(
                state.contentType.takeIf { generationFeatures and ContentTypeFeature != 0u },
            )
            if (contentType != nextContentType) changed = true
            contentType = nextContentType
            val nextSurrounding = if (alive && !contentType.protected &&
                generationFeatures and SurroundingFeature != 0u
            ) {
                state.surrounding?.let { readSurrounding(it) }
            } else null
            if (surrounding != nextSurrounding) changed = true
            surrounding = nextSurrounding
        }
        val nextCaret = if (alive && generationFeatures and CursorRectangleFeature != 0u) {
            caretProvider()
        } else null
        if (caret != nextCaret) changed = true
        caret = nextCaret
        if (previouslyAlive != alive) changed = true
        previouslyAlive = alive
        return changed
    }

    override fun apply(edit: InputMethodEvent.Edit): Boolean {
        refresh()
        if (!isAlive || contentType.protected) return false
        val snapshot = surrounding
        val deletion = edit.delete
        val nextPreedit = edit.preedit ?: preedit
        var beforeBytes = 0u
        var afterBytes = 0u
        try {
            if (deletion != null) {
                requireNotNull(snapshot) { "Surrounding text is unavailable" }
                val span = TextOffsets.deleteSpan(snapshot, edit.surroundingRevision, deletion)
                val startBytes = TextOffsets.utf16ToBytes(snapshot.text, span.start)
                val endBytes = TextOffsets.utf16ToBytes(snapshot.text, span.end)
                val selectionStart = minOf(snapshot.cursorBytes, snapshot.anchorBytes)
                val selectionEnd = maxOf(snapshot.cursorBytes, snapshot.anchorBytes)
                when {
                    selectionStart == selectionEnd -> {
                        require(startBytes <= selectionStart && endBytes >= selectionEnd) {
                            "Text-input-v3 cannot delete an arbitrary off-cursor range"
                        }
                        beforeBytes = (selectionStart - startBytes).toUInt()
                        afterBytes = (endBytes - selectionEnd).toUInt()
                    }
                    endBytes == selectionStart -> beforeBytes = (selectionStart - startBytes).toUInt()
                    startBytes == selectionEnd -> afterBytes = (endBytes - selectionEnd).toUInt()
                    else -> throw IllegalArgumentException("Text-input-v3 deletion excludes the selection")
                }
            }
            edit.commit?.let { commit ->
                validateText(commit.text)
                commit.cursorCodePoints?.let { cursor ->
                    require(TextOffsets.scalarsToUtf16(commit.text, cursor) == commit.text.length) {
                        "Text-input-v3 cannot relocate the committed cursor"
                    }
                }
            }
            edit.preedit?.let { validatePreedit(it) }
        } catch (_: IllegalArgumentException) {
            return false
        }

        // Nothing is sent until the entire transaction, including its final
        // preedit and any commit cursor, has passed validation.
        if (deletion != null) endpoint.sendDeleteSurroundingText(beforeBytes, afterBytes)
        edit.commit?.let { endpoint.sendCommitString(it.text) }
        sendPreeditAndDone(nextPreedit)
        if (deletion != null && deletion.lengthCodePoints != 0 ||
            edit.commit != null || snapshot != null && snapshot.cursorBytes != snapshot.anchorBytes
        ) invalidateSurrounding()
        return true
    }

    override fun clearPreedit() {
        preedit = EmptyPreedit
        if (endpoint.isAlive && endpoint.isEntered) sendPreeditAndDone(EmptyPreedit)
    }

    override fun commitLiteral(text: String) {
        // Validate the whole literal before completing any displayed preedit.
        validateText(text)
        refresh()
        if (!isAlive) return
        if (preedit.text.isNotEmpty()) {
            endpoint.sendCommitString(preedit.text)
            sendPreeditAndDone(EmptyPreedit)
        }
        endpoint.sendCommitString(text)
        sendPreeditAndDone(EmptyPreedit)
        invalidateSurrounding()
    }

    override fun fallbackKey(key: TargetInputMethodOperation.Key): Boolean {
        // Physical keys must continue through the real raw keyboard route.
        if (key.source == InputKeySource.Physical) return false
        refresh()
        if (!isAlive) return false
        ownsLocalKeyRepeat = key.keysym == 0xff08L
        if (ownsLocalKeyRepeat) {
            // Complete each OSK Backspace tap before returning. A held raw
            // tail must not reach a new editor on the same native surface.
            if (!key.pressed) return true
            if (!rawKey(key)) return false
            rawKey(key.copy(pressed = false, repeat = false))
            return true
        }
        if (isPrintableScalar(key.unicode) && key.states and ShortcutModifiers == 0L) {
            // A release belongs to this local text press, but inserts nothing.
            if (key.pressed) {
                endpoint.sendCommitString(Character.toString(key.unicode))
                sendPreeditAndDone(if (contentType.protected) EmptyPreedit else preedit)
                invalidateSurrounding()
            }
            return true
        }
        return rawKey(key)
    }

    private fun sendPreeditAndDone(value: InputPreedit) {
        endpoint.sendPreeditString(value.text, value.cursorBeginBytes, value.cursorEndBytes)
        endpoint.sendDone()
        preedit = value
    }

    private fun invalidateSurrounding() {
        // Until the next client commit there is no authoritative surrounding
        // snapshot for a second destructive edit. Ordinary commits remain valid.
        if (surrounding != null) {
            surrounding = null
            localSnapshotChanged = true
        }
    }

    private fun readSurrounding(value: WlrootsTextInputSurrounding): InputSurrounding? = try {
        validateText(value.text)
        require(value.cursorBytes <= Int.MAX_VALUE.toUInt() && value.anchorBytes <= Int.MAX_VALUE.toUInt())
        val cursor = TextOffsets.bytesToUtf16(value.text, value.cursorBytes.toInt())
        val anchor = TextOffsets.bytesToUtf16(value.text, value.anchorBytes.toInt())
        TextOffsets.surroundingWindow(value.text, cursor, anchor, revision)?.surrounding
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun validatePreedit(value: InputPreedit) {
        validateText(value.text)
        if (value.cursorBeginBytes == -1 && value.cursorEndBytes == -1) return
        TextOffsets.bytesToUtf16(value.text, value.cursorBeginBytes)
        TextOffsets.bytesToUtf16(value.text, value.cursorEndBytes)
    }

    private fun validateText(text: String) {
        require('\u0000' !in text) { "Text-input-v3 strings cannot contain NUL" }
        TextOffsets.utf16ToBytes(text, text.length)
    }

    private fun mapContentType(value: WlrootsTextInputContentType?): InputContentType {
        val purpose = when (value?.purpose) {
            1u -> InputPurpose.Alpha
            2u -> InputPurpose.Digits
            3u -> InputPurpose.Number
            4u -> InputPurpose.Phone
            5u -> InputPurpose.Url
            6u -> InputPurpose.Email
            7u -> InputPurpose.Name
            8u -> InputPurpose.Password
            9u -> InputPurpose.Pin
            10u -> InputPurpose.Date
            11u -> InputPurpose.Time
            12u -> InputPurpose.DateTime
            13u -> InputPurpose.Terminal
            else -> InputPurpose.Normal
        }
        val hints = value?.hints?.toLong() ?: 0L
        return InputContentType(
            purpose = purpose,
            hints = hints,
            protected = purpose == InputPurpose.Password || purpose == InputPurpose.Pin ||
                hints and (HiddenTextHint or SensitiveDataHint) != 0L,
            multiline = hints and MultilineHint != 0L,
        )
    }

    private fun isPrintableScalar(value: Int): Boolean = value in 0x20..0x10ffff &&
        value !in 0x7f..0x9f && value !in 0xd800..0xdfff

    private companion object {
        // wlr_text_input_v3_features and zwp_text_input_v3 content_hint v1.
        const val SurroundingFeature = 1u
        const val ContentTypeFeature = 2u
        const val CursorRectangleFeature = 4u
        const val HiddenTextHint = 0x40L
        const val SensitiveDataHint = 0x80L
        const val MultilineHint = 0x200L
        val EmptyPreedit = InputPreedit("", 0, 0)
        val ShortcutModifiers = (KeyState.Ctrl.state or KeyState.Alt.state or KeyState.Super.state or
            KeyState.Super2.state or KeyState.Hyper.state or KeyState.Hyper2.state or KeyState.Meta.state).toLong()
    }
}
