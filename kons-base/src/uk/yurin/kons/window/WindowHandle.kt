package uk.yurin.kons.window

import androidx.compose.runtime.Stable
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import java.lang.foreign.MemorySegment
import uk.yurin.wlroots.DecorationMode
import uk.yurin.wlroots.SurfaceId

/**
 * Observable presentation data and the two allowed client requests of one
 * mapped window.
 *
 * Implementations publish metadata through Compose snapshot state, so reading
 * a member inside composition subscribes to it. Requests and native handles are
 * owner-thread only. Placement, stacking, decoration chrome and seat policy
 * stay with the WM.
 */
@Stable
public interface WindowHandle {
    public val id: WindowId
    public val title: String
    public val appId: String?
    public val decoration: DecorationMode
    public val isFocused: Boolean
    public val isMapped: Boolean
    public val isAlive: Boolean
    public val minSize: IntSize
    /** A zero component means the client left that dimension unconstrained. */
    public val maxSize: IntSize
    /** Committed client geometry in xdg window-geometry units. */
    public val contentGeometry: IntRect
    public val surfaces: List<WindowSurface>

    /** Asks the client to close (`xdg_toplevel.close`); the client may ignore it. Owner thread. */
    public fun requestClose(): Boolean

    /** Focuses this window for keyboard input without raising it. Owner thread. */
    public fun requestFocus(): Boolean
}

/**
 * One committed native surface of a window, including popups and subsurfaces.
 *
 * [id] is backend-assigned and stable for the surface's lifetime; native
 * pointers may be reused and are never used as identities here.
 */
@Stable
public interface WindowSurface {
    public val id: SurfaceId
    /** Borrowed renderer handle usable only on the owner thread while [isAlive]. */
    public val handle: MemorySegment
    public val x: Int
    public val y: Int
    public val size: IntSize
    public val inputRegions: List<IntRect>
    /** Native content revision, including committed state first observed after its commit event. */
    public val generation: Long
    public val isAlive: Boolean
    public val isMapped: Boolean
}
