package uk.yurin.kons.window

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import java.lang.foreign.MemorySegment
import uk.yurin.kons.runtime.CompositorRuntime
import uk.yurin.skiko.wlroots.TextureSampling
import uk.yurin.wlroots.DecorationMode
import uk.yurin.wlroots.SurfaceId
import uk.yurin.wlroots.WlrootsToplevel

/**
 * WM-owned presentation adapter for one [WlrootsToplevel].
 *
 * Metadata is a Compose-snapshot projection of [WlrootsToplevel.state]; the
 * registry updates it synchronously from the wrapper's owner-thread observer.
 * [WindowHandle] exposes only observable render data and the two allowed
 * client requests to the base renderer; every xdg/seat decision remains in this
 * module.
 *
 * There is no placement or stacking policy here: position, z-order and
 * decoration chrome are decided by the caller's ordinary Compose layout.
 */
@Stable
internal class NativeWindow(
    override val id: WindowId,
    val runtime: CompositorRuntime,
    val toplevel: WlrootsToplevel,
) : WindowHandle, WindowPlacementSink {
    override var title: String by mutableStateOf("")
    override var appId: String? by mutableStateOf(null)
    override var isFocused: Boolean by mutableStateOf(false)
    override var decoration: DecorationMode by mutableStateOf(DecorationMode.ClientSide)
    override var minSize: IntSize by mutableStateOf(IntSize.Zero)
    override var maxSize: IntSize by mutableStateOf(IntSize.Zero)
    override var contentGeometry: IntRect by mutableStateOf(IntRect.Zero)
    override var isMapped: Boolean by mutableStateOf(false)
    override val surfaces = mutableStateListOf<NativeSurface>()
    override var isAlive: Boolean = true
    override var presentation: WindowPresentation? = null
    var desiredSize: IntSize? = null
    var desiredConfiguration = WindowConfiguration.Default

    override fun updatePresentation(
        presentation: WindowPresentation,
        size: IntSize,
        configuration: WindowConfiguration,
    ) {
        runtime.updatePresentation(this, presentation, size, configuration)
    }

    override fun unplacePresentation(presentation: WindowPresentation) {
        runtime.unplacePresentation(this, presentation)
    }

    /** Owner-checked root xdg_surface handle; fails once the role is destroyed. */
    val xdgSurface: MemorySegment get() = toplevel.xdgSurface

    /** Owner-checked root wl_surface handle; fails once the role is destroyed. */
    val surface: MemorySegment get() = toplevel.surface

    override fun requestClose(): Boolean {
        runtime.backend.assertThread()
        if (!isAlive) return false
        return toplevel.close()
    }

    override fun requestFocus(): Boolean {
        runtime.backend.assertThread()
        if (!isAlive || !isMapped) return false
        val focused = runtime.input.focusWindow(this)
        if (focused) presentation?.requestComposeFocus(false)
        return focused
    }

    fun request(request: WindowRequest): Boolean {
        runtime.backend.assertThread()
        return isAlive && isMapped && (presentation?.handler?.invoke(request) == true)
    }
}

/**
 * One committed native surface, including a popup/subsurface's position in the
 * client tree.
 */
@Stable
internal class NativeSurface(
    val window: NativeWindow,
    override val id: SurfaceId,
    override val handle: MemorySegment,
) : WindowSurface {
    override var x: Int by mutableStateOf(0)
    override var y: Int by mutableStateOf(0)
    override var size: IntSize by mutableStateOf(IntSize.Zero)
    override var inputRegions: List<IntRect> by mutableStateOf(emptyList())
    override var generation: Long by mutableStateOf(0L)
    override var isAlive: Boolean = true
    override var isMapped: Boolean = false
}

/**
 * Compose owns this presentation's coordinates, dimensions, z-order and
 * callbacks. Native focus and keyboard state are changed by the WM on the
 * compositor thread; this object only requests Compose focus and carries the
 * caller's window-request handler.
 */
internal class WindowPresentation(
    val requestComposeFocus: (suppressNativeFocusSync: Boolean) -> Boolean,
) {
    var coordinates: LayoutCoordinates? = null
    var size = IntSize.Zero
    var configuration = WindowConfiguration.Default
    var handler: WindowRequestHandler? = null
    var sampling = TextureSampling.Copy

    /**
     * Set only by the layout-aware placement node while its two axes are
     * positive. Global callbacks and focus changes never grant placement.
     */
    var isPlaced = false

    /** Clears this presentation's placement without touching the window binding. */
    fun clearPlacement() {
        coordinates = null
        size = IntSize.Zero
        isPlaced = false
    }

    fun toLocal(positionInScene: Offset): Offset? {
        val current = coordinates ?: return null
        if (!current.isAttached) return null
        return current.windowToLocal(positionInScene)
    }
}
