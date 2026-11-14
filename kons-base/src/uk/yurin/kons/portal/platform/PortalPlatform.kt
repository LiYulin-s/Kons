package uk.yurin.kons.portal.platform

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.IntRect
import kotlinx.coroutines.flow.StateFlow
import uk.yurin.kons.runtime.CompositorRuntime
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.frameBounds
import uk.yurin.wlroots.NativeRect
import uk.yurin.wlroots.ToplevelId
import uk.yurin.wlroots.ffm.generated.wlr_cursor

/** Owner-thread native capabilities; shell code sees identities and geometry, never pointers. */
interface PortalPlatform {
    val canPresentPortalModal: StateFlow<Boolean>
    fun resolveParent(parentWindow: String): WindowId?
    fun outputBounds(parent: WindowId?): IntRect?
    fun observeParentDestroyed(parent: WindowId, onDestroyed: () -> Unit): AutoCloseable
    fun createActivationToken(appId: String): String?
    fun subscribeActivationRequests(listener: (WindowId) -> Unit): AutoCloseable
    fun onShutdown(action: suspend () -> Unit): AutoCloseable
}

val LocalPortalPlatform = staticCompositionLocalOf<PortalPlatform> {
    error("LocalPortalPlatform requires a compositor-provided portal platform")
}

internal class CompositorPortalPlatform(private val runtime: CompositorRuntime) : PortalPlatform {
    private var activationListeners = emptyList<(WindowId) -> Unit>()
    override val canPresentPortalModal: StateFlow<Boolean> get() = runtime.canPresentPortalModal

    override fun resolveParent(parentWindow: String): WindowId? {
        runtime.backend.assertThread()
        if (!parentWindow.startsWith("wayland:")) return null
        val handle = parentWindow.removePrefix("wayland:")
        if (handle.isEmpty()) return null
        return runtime.backend.resolveForeignToplevel(handle)?.let { WindowId(it.value) }
    }

    override fun outputBounds(parent: WindowId?): IntRect? {
        runtime.backend.assertThread()
        val desktop = runtime.backend.desktopBounds
        val window = parent?.let(runtime.registry::window)
        val presentation = window?.presentation
        val coordinates = presentation?.coordinates
        val parentBounds = if (coordinates?.isAttached == true && presentation.isPlaced) {
            frameBounds(coordinates, IntRect(0, 0, presentation.size.width, presentation.size.height), desktop)
        } else null
        var selected: NativeRect? = null
        var largestOverlap = 0L
        val cursorX = wlr_cursor.x(runtime.backend.cursor)
        val cursorY = wlr_cursor.y(runtime.backend.cursor)
        var pointerOutput: NativeRect? = null
        for (output in runtime.backend.outputs.value) {
            val state = output.state.value
            if (!state.isAlive || !state.enabled || state.bounds.width <= 0 || state.bounds.height <= 0) continue
            val bounds = state.bounds
            if (selected == null) selected = bounds
            if (cursorX >= bounds.left && cursorX < bounds.right && cursorY >= bounds.top && cursorY < bounds.bottom) {
                pointerOutput = bounds
            }
            if (parentBounds != null) {
                val width = (minOf(bounds.right, parentBounds.right) - maxOf(bounds.left, parentBounds.left)).coerceAtLeast(0)
                val height = (minOf(bounds.bottom, parentBounds.bottom) - maxOf(bounds.top, parentBounds.top)).coerceAtLeast(0)
                val overlap = width.toLong() * height
                if (overlap > largestOverlap) {
                    largestOverlap = overlap
                    selected = bounds
                }
            }
        }
        val bounds = (if (largestOverlap > 0) selected else pointerOutput ?: selected) ?: return null
        return IntRect(bounds.left - desktop.left, bounds.top - desktop.top, bounds.right - desktop.left, bounds.bottom - desktop.top)
    }

    override fun observeParentDestroyed(parent: WindowId, onDestroyed: () -> Unit): AutoCloseable {
        runtime.backend.assertThread()
        val toplevel = runtime.backend.toplevels.value.firstOrNull { it.id.value == parent.value }
        if (toplevel == null || !toplevel.state.value.isAlive) {
            onDestroyed()
            return AutoCloseable { }
        }
        var notified = false
        return toplevel.observeState { state ->
            if (!state.isAlive && !notified) {
                notified = true
                onDestroyed()
            }
        }
    }

    override fun createActivationToken(appId: String): String? = runtime.backend.createActivationToken(appId)

    override fun subscribeActivationRequests(listener: (WindowId) -> Unit): AutoCloseable {
        runtime.backend.assertThread()
        activationListeners = activationListeners + listener
        return AutoCloseable {
            runtime.backend.assertThread()
            activationListeners = activationListeners.filterNot { it === listener }
        }
    }

    fun activationRequested(id: ToplevelId) {
        val window = runtime.registry.window(WindowId(id.value)) ?: return
        if (!window.isAlive) return
        val snapshot = activationListeners
        for (listener in snapshot) listener(window.id)
    }

    override fun onShutdown(action: suspend () -> Unit): AutoCloseable = runtime.lifecycle.register(action)
}
