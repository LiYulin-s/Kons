// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@file:Suppress("DEPRECATION")

package uk.yurin.kons.inputmethod

import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.EditCommand
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.ImeOptions
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.PlatformTextInputService
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

/** One owner-thread session across every Compose root and layer hosted by the scene. */
internal class ComposeInputMethodAdapter(
    private val scope: CoroutineScope,
    private val activate: (TextInputTarget) -> AutoCloseable,
    private val changed: (TextInputTarget) -> Unit,
    private val requestPanelVisible: (Boolean) -> Unit,
) : AutoCloseable {
    private var closed = false
    private var active: Session? = null
    private var legacy: LegacySession? = null
    private var modernLifecycleNotifications = 0

    val textInputService: PlatformTextInputService = object : PlatformTextInputService {
        override fun startInput(
            value: TextFieldValue,
            imeOptions: ImeOptions,
            onEditCommand: (List<EditCommand>) -> Unit,
            onImeActionPerformed: (ImeAction) -> Unit,
        ) {
            check(!closed) { "Compose input method adapter is closed" }
            val state = LegacyState(value)
            val session = LegacySession(
                state,
                ComposeTextInputTarget(
                    imeOptions, { state.value }, onEditCommand, onImeActionPerformed,
                    { state.focusedRect }, { state.layoutResult },
                ),
            )
            install(session)
            legacy = session
        }

        override fun startInput() {
            // RootNodeOwner also sends this for modern sessions solely to enable keyboard
            // show/hide forwarding. The real request, not this notification, owns the context.
            check(!closed) { "Compose input method adapter is closed" }
            modernLifecycleNotifications++
        }

        override fun stopInput() {
            if (modernLifecycleNotifications > 0) {
                modernLifecycleNotifications--
                return
            }
            val session = legacy ?: return
            legacy = null
            if (active === session) release(session)
        }

        override fun showSoftwareKeyboard() {
            if (!closed) requestPanelVisible(true)
        }

        override fun hideSoftwareKeyboard() {
            if (!closed) requestPanelVisible(false)
        }

        override fun updateState(oldValue: TextFieldValue?, newValue: TextFieldValue) {
            val session = legacy ?: return
            if (active !== session) return
            session.state.value = newValue
            if (session.target.observeValue(newValue)) changed(session.target)
        }

        override fun notifyFocusedRect(rect: Rect) {
            val session = legacy ?: return
            if (active !== session) return
            session.state.focusedRect = rect
        }

        override fun updateTextLayoutResult(
            textFieldValue: TextFieldValue,
            offsetMapping: OffsetMapping,
            textLayoutResult: TextLayoutResult,
            textFieldToRootTransform: (Matrix) -> Unit,
            innerTextFieldBounds: Rect,
            decorationBoxBounds: Rect,
        ) {
            val session = legacy ?: return
            if (active !== session) return
            session.state.value = textFieldValue
            session.state.layoutResult = textLayoutResult
            val matrix = Matrix().also(textFieldToRootTransform)
            val cursor = offsetMapping.originalToTransformed(textFieldValue.selection.end)
            session.state.focusedRect = matrix.map(textLayoutResult.getCursorRect(cursor))
            if (session.target.observeValue(textFieldValue)) changed(session.target)
        }
    }

    suspend fun startInputMethod(request: PlatformTextInputMethodRequest): Nothing {
        check(!closed) { "Compose input method adapter is closed" }
        val session = Session(ComposeTextInputTarget(request))
        try {
            return suspendCancellableCoroutine { continuation ->
                session.continuation = continuation
                install(session)
                session.observer = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        snapshotFlow { session.target.snapshotValue() }.collect { value ->
                            if (active === session && session.target.observeValue(value)) {
                                changed(session.target)
                            }
                        }
                    } finally {
                        continuation.cancel(CancellationException("Compose input observer stopped"))
                    }
                }
            }
        } finally {
            // A previous root's cancellation must never unregister its replacement.
            release(session)
        }
    }

    fun afterLayout() {
        val session = active ?: return
        // Node detachment cancels the request synchronously, but its finally
        // may still be queued behind this render. Never query detached coordinates.
        if (session.continuation?.isActive == false) {
            release(session)
            return
        }
        if (session.target.afterLayout()) changed(session.target)
    }

    override fun close() {
        if (closed) return
        closed = true
        active?.let(::release)
        legacy = null
        modernLifecycleNotifications = 0
    }

    private fun install(session: Session) {
        active?.let(::release)
        active = session
        legacy = null
        try {
            val registration = activate(session.target)
            if (session.closed) registration.close() else session.registration = registration
        } catch (failure: Throwable) {
            release(session)
            throw failure
        }
    }

    private fun release(session: Session) {
        if (session.closed) return
        session.closed = true
        if (active === session) active = null
        if (legacy === session) legacy = null
        try {
            // Coordinator clears visible preedit before the callback endpoint becomes dead.
            session.registration?.close()
        } finally {
            session.registration = null
            session.target.dispose()
            session.observer?.cancel()
            session.continuation?.cancel(CancellationException("Compose input session ended"))
        }
    }

    private open class Session(val target: ComposeTextInputTarget) {
        var registration: AutoCloseable? = null
        var observer: Job? = null
        var continuation: CancellableContinuation<Nothing>? = null
        var closed = false
    }

    private class LegacyState(var value: TextFieldValue) {
        var focusedRect: Rect? = null
        var layoutResult: TextLayoutResult? = null
    }

    private class LegacySession(val state: LegacyState, target: ComposeTextInputTarget) : Session(target)
}
