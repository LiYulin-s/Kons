package uk.yurin.kons.shell.portal.dialog

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import uk.yurin.kons.portal.dialog.PortalPrompt

/** A presentation lease, not a mirror of transient Compose/native focus notifications. */
@Stable
internal class PortalDialogState {
    var modalVisible: Boolean by mutableStateOf(false)
        private set

    var ownsKeyboardFocus: Boolean by mutableStateOf(false)
        private set

    var keyboardFocusReady: Boolean by mutableStateOf(false)
        private set

    private var handle: String? = null
    private var presentation: PortalPrompt? = null
    private var boundsHandle: String? = null
    private var bounds: Rect? = null

    fun isKeyboardReadyFor(prompt: PortalPrompt?): Boolean =
        prompt != null && presentation === prompt && keyboardFocusReady

    /** The shell calls this only for an explicit press on known background content. */
    fun backgroundPressed() {
        if (!modalVisible) ownsKeyboardFocus = false
    }

    /** Observes root pointer downs without consuming the input intended for the background. */
    fun pointerPressed(positionInRoot: Offset) {
        if (handle != null && boundsHandle == handle && bounds?.contains(positionInRoot) == false) {
            backgroundPressed()
        }
    }

    internal fun present(prompt: PortalPrompt?) {
        val nextHandle = prompt?.identity?.handle
        if (prompt !== presentation) {
            presentation = prompt
            handle = nextHandle
            ownsKeyboardFocus = prompt != null
            keyboardFocusReady = false
            if (boundsHandle != nextHandle) {
                boundsHandle = null
                bounds = null
            }
        }
        modalVisible = prompt?.modal == true
        if (modalVisible) ownsKeyboardFocus = true
        if (prompt == null) ownsKeyboardFocus = false
    }

    internal fun positioned(handle: String, bounds: Rect) {
        boundsHandle = handle
        this.bounds = bounds
    }

    internal fun focusAcquired(handle: String) {
        if (this.handle == handle) ownsKeyboardFocus = true
    }

    internal fun focusChanged(handle: String, focused: Boolean) {
        if (this.handle != handle) return
        keyboardFocusReady = focused
        if (focused) ownsKeyboardFocus = true
    }

    internal fun clear() {
        handle = null
        presentation = null
        boundsHandle = null
        bounds = null
        modalVisible = false
        ownsKeyboardFocus = false
        keyboardFocusReady = false
    }
}
