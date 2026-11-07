package uk.yurin.kons.window

import androidx.compose.ui.geometry.Offset
import uk.yurin.wlroots.ToplevelResizeEdge
import uk.yurin.wlroots.WlrootsOutput

/** Phase of a chrome-initiated move or resize drag. */
public enum class DragPhase { Start, Update, End, Cancel }

/**
 * UI/decoration-initiated intent delivered to the WM through
 * [WindowSlot.invoke]'s `onRequest` sink.
 *
 * This is deliberately distinct from [uk.yurin.wlroots.ToplevelRequest], which
 * is the client's synchronous protocol request and carries borrowed native
 * handles.
 */
public sealed interface WindowRequest {
    /**
     * [delta] is in desktop logical coordinates, independent of this window's
     * visual transform. Start, End and Cancel carry [Offset.Zero].
     */
    public data class Move(public val phase: DragPhase, public val delta: Offset) : WindowRequest

    /** [edge] and [delta] follow the same coordinate and phase rules as [Move]. */
    public data class Resize(
        public val phase: DragPhase,
        public val edge: ToplevelResizeEdge,
        public val delta: Offset,
    ) : WindowRequest

    public data class Maximize(public val enabled: Boolean) : WindowRequest

    public data class Fullscreen(
        public val enabled: Boolean,
        public val output: WlrootsOutput? = null,
    ) : WindowRequest

    public data object Minimize : WindowRequest
}

/**
 * Handles a [WindowRequest] synchronously on the compositor thread.
 *
 * Returns true when the caller answered the request itself; false lets the
 * library keep its default behaviour (no placement change).
 */
public typealias WindowRequestHandler = (WindowRequest) -> Boolean
