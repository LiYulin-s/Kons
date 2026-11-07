package uk.yurin.kons.window

import androidx.compose.runtime.Immutable
import uk.yurin.skiko.wlroots.TextureSampling

/**
 * Desired xdg state forwarded to the client by the WM. It declares protocol
 * state only; it never changes the layout by itself.
 */
@Immutable
public data class WindowConfiguration(
    public val maximized: Boolean = false,
    public val fullscreen: Boolean = false,
    public val resizing: Boolean = false,
    /**
     * Declares this surface as tiled so clients may adapt their own content
     * (for example by filling the offered box instead of shrinking an
     * aspect-locked surface). It is a protocol declaration only: it neither
     * sizes the window nor makes a floating window tiled.
     */
    public val tiled: Boolean = false,
) {
    public companion object {
        public val Default: WindowConfiguration = WindowConfiguration()
    }
}

/** Measurement policy selected by the compositor, independently of protocol flags. */
public enum class WindowSizing {
    /** Intersect parent constraints with the client's size hints. */
    RespectHints,
    /** Use the layout's bounds; xdg size hints may be overridden by tiling/fullscreen. */
    LayoutBounds,
}

/**
 * Presentation inputs owned by the WM, not a copy of the client's native state.
 *
 * Pass a hoisted instance to [WindowSlot.invoke] when the layout needs a
 * non-default sampling policy or xdg configuration. Change notifications for
 * the layout arrive through the `Modifier` the slot is given, not here.
 */
@Immutable
public data class WindowState(
    /** Copy or borrow the client texture; [TextureSampling.Borrow] falls back safely. */
    public val sampling: TextureSampling = TextureSampling.Copy,
    public val configuration: WindowConfiguration = WindowConfiguration.Default,
    public val sizing: WindowSizing = WindowSizing.RespectHints,
) {
    public companion object {
        public val Default: WindowState = WindowState()
    }
}
