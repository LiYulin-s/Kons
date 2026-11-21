// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod

import androidx.compose.ui.unit.IntRect
import uk.yurin.kons.runtime.CompositorRuntime
import uk.yurin.kons.window.NativeSurface
import uk.yurin.kons.window.frameBounds
import uk.yurin.wlroots.SeatState
import uk.yurin.wlroots.WlrootsTextInput
import uk.yurin.wlroots.WlrootsTextInputEvent
import uk.yurin.wlroots.ffm.generated.WlrootsNative as C
import uk.yurin.wlroots.ffm.generated.wlr_surface

/** Synchronous protocol/focus events are never collapsed into a StateFlow. */
internal class NativeTextInputBridge(
    private val runtime: CompositorRuntime,
    private val coordinator: InputMethodCoordinator,
    private val rawKey: (TargetInputMethodOperation.Key) -> Boolean,
) : AutoCloseable {
    private val backend = runtime.backend
    private val objects = LinkedHashSet<WlrootsTextInput>()
    private val entered = LinkedHashSet<WlrootsTextInput>()
    private var focused: NativeSurface? = null
    private var active: WlrootsTextInput? = null
    private var target: WaylandTextInputTarget? = null
    private var lease: AutoCloseable? = null
    private var grabbed = false
    private var closed = false
    private val seatObservation = backend.seat.observeState(::seatChanged)
    private val protocolObservation = backend.textInputManager.observe(::event)

    private fun seatChanged(state: SeatState) {
        if (closed) return
        val leaf = state.keyboardFocusedSurfaceId?.let(runtime.registry::surface)
        if (focused !== leaf || !state.isAlive) {
            deactivate()
            for (input in entered) if (input.isAlive) input.sendLeave()
            entered.clear()
            focused = leaf?.takeIf { it.isAlive && it.isMapped }
            coordinator.nativeWindowId = focused?.window?.id
            activateRaw()
            for (input in objects) enterIfMatching(input)
        }
        if (grabbed != state.keyboardGrabbed) {
            grabbed = state.keyboardGrabbed
            coordinator.invalidateRoutes()
        }
    }

    private fun enterIfMatching(input: WlrootsTextInput) {
        val leaf = focused ?: return
        if (!leaf.isAlive || !leaf.isMapped || !input.isAlive || input in entered) return
        if (input.seat?.address() != backend.seat.handle.address()) return
        val client = C.wl_resource_get_client(wlr_surface.resource(leaf.handle))
        if (client.address() != input.client.address()) return
        input.sendEnter(leaf.handle)
        entered.add(input)
    }

    private fun event(event: WlrootsTextInputEvent) {
        if (closed) return
        val input = event.textInput
        when (event) {
            is WlrootsTextInputEvent.Created -> {
                objects.add(input)
                enterIfMatching(input)
            }
            is WlrootsTextInputEvent.Enabled -> {
                if (input !in entered || !input.isAlive || !input.state.currentEnabled) return
                // A competing enable is ignored, not queued for automatic activation.
                if (active != null && active !== input) return
                deactivate()
                val leaf = focused ?: return
                val editing = WaylandTextInputTarget(input, leaf.window.appId.orEmpty(), { caret(input, leaf) }, rawKey)
                active = input
                target = editing
                coordinator.nativeWindowId = leaf.window.id
                lease = coordinator.activate(editing)
            }
            is WlrootsTextInputEvent.Committed -> {
                if (active === input) target?.let {
                    it.refresh()
                    coordinator.targetChanged(it)
                }
            }
            is WlrootsTextInputEvent.Disabled -> if (active === input) deactivate(restoreRaw = true)
            is WlrootsTextInputEvent.Destroyed -> {
                if (active === input) deactivate(restoreRaw = true)
                entered.remove(input)
                objects.remove(input)
            }
        }
    }

    private fun caret(input: WlrootsTextInput, leaf: NativeSurface): InputRect? {
        if (!input.isAlive || !leaf.isAlive || !leaf.isMapped) return null
        val window = leaf.window
        if (!window.isAlive || !window.isMapped) return null
        val presentation = window.presentation ?: return null
        if (!presentation.isPlaced) return null
        val coordinates = presentation.coordinates?.takeIf { it.isAttached } ?: return null
        val rect = input.state.cursorRectangle ?: return null
        val native = IntRect(rect.left + leaf.x, rect.top + leaf.y, rect.right + leaf.x, rect.bottom + leaf.y)
        val desktop = backend.desktopBounds
        val global = frameBounds(coordinates, native, desktop)
        // Compose requests and all platform rectangles share the root coordinate space.
        return InputRect((global.left - desktop.left).toFloat(), (global.top - desktop.top).toFloat(),
            global.width.toFloat(), global.height.toFloat())
    }

    fun afterLayout() {
        if (closed) return
        val leaf = focused
        if (leaf != null && (!leaf.isAlive || !leaf.isMapped || leaf.window.presentation?.isPlaced != true)) {
            deactivate()
            return
        }
    }

    private fun deactivate(restoreRaw: Boolean = false) {
        lease?.close()
        lease = null
        target = null
        active = null
        if (restoreRaw) activateRaw()
    }

    private fun activateRaw() {
        val leaf = focused?.takeIf { it.isAlive && it.isMapped } ?: return
        lease = coordinator.activate(RawNativeTarget(leaf, rawKey))
    }

    override fun close() {
        if (closed) return
        closed = true
        deactivate()
        protocolObservation.close()
        seatObservation.close()
        for (input in entered) if (input.isAlive) input.sendLeave()
        entered.clear()
        objects.clear()
        focused = null
    }
}

/** A genuine keyboard route, never a fabricated helper input context. */
private class RawNativeTarget(
    private val leaf: NativeSurface,
    private val rawKey: (TargetInputMethodOperation.Key) -> Boolean,
) : TextInputTarget {
    override val acceptsEngine = false
    override val appId get() = leaf.window.appId.orEmpty()
    override val contentType = InputContentType(editable = false)
    override val capabilities = 0L
    override val surrounding: InputSurrounding? = null
    override val caret: InputRect? = null
    override val isAlive get() = leaf.isAlive && leaf.isMapped && leaf.window.isAlive &&
        leaf.window.isMapped && leaf.window.presentation?.isPlaced == true
    override fun refresh() = false
    override fun apply(edit: InputMethodEvent.Edit) = false
    // The raw keyboard protocol has no composing-text state to clear.
    override fun clearPreedit() = Unit
    override fun commitLiteral(text: String): Unit =
        throw IllegalArgumentException("Unicode literal input requires text-input-v3")
    override fun fallbackKey(key: TargetInputMethodOperation.Key): Boolean =
        key.source == InputKeySource.Osk && isAlive && rawKey(key)
}
