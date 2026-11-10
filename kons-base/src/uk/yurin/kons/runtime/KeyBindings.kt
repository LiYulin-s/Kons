package uk.yurin.kons.runtime

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.input.key.KeyEvent

/**
 * Compositor-level key bindings consulted for every physical key press before
 * Compose and native clients. A handler returning true owns that key: the press
 * and its matching release reach neither Compose nor the focused client.
 * Native keyboard grabs bypass bindings. Owner thread only.
 */
class KeyBindings {
    private val handlers = ArrayList<(KeyEvent) -> Boolean>(2)

    /** Registers [handler]; the newest registration is consulted first. Returns its unregister action. */
    fun register(handler: (KeyEvent) -> Boolean): () -> Unit {
        handlers += handler
        return { handlers.remove(handler) }
    }

    internal fun dispatch(event: KeyEvent): Boolean {
        for (index in handlers.indices.reversed()) {
            if (handlers[index](event)) return true
        }
        return false
    }
}

/** Bindings of the running compositor; a detached instance outside it, so previews and tests stay inert. */
val LocalKeyBindings = staticCompositionLocalOf { KeyBindings() }
