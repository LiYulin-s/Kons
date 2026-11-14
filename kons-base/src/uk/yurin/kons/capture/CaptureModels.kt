package uk.yurin.kons.capture

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import uk.yurin.kons.window.WindowId
import uk.yurin.wlroots.OutputId

/** Session-stable source identities. Native addresses are deliberately not part of this API. */
sealed interface CaptureSource {
    data class Monitor(val output: OutputId) : CaptureSource
    data class Window(val window: WindowId) : CaptureSource
}

/** Areas use global desktop logical coordinates, not output-buffer coordinates. */
sealed interface CaptureSelection {
    data class Source(val source: CaptureSource) : CaptureSelection
    data object Desktop : CaptureSelection
    data class Area(val bounds: IntRect) : CaptureSelection
}

enum class CaptureCursorMode { Hidden, Embedded }

/**
 * Immutable owner-published inventory entry. Monitor bounds are global desktop coordinates;
 * window bounds are the client surface-tree union in window-content coordinates, including popups.
 * Pixels are always upright, with one pixel per logical unit.
 * Inventory content generations are publication-time values; each CaptureFrame carries the current
 * generation. Content-only frames/motion do not rebuild or republish the structural inventory.
 */
data class CaptureSourceSnapshot(
    val source: CaptureSource?,
    val title: String,
    val appId: String?,
    val logicalBounds: IntRect,
    val sourceGeneration: Long,
    val sizeGeneration: Long,
    val contentGeneration: Long,
) {
    val size: IntSize get() = logicalBounds.size
}

data class CaptureInventory(
    val desktopBounds: IntRect = IntRect.Zero,
    val sources: List<CaptureSourceSnapshot> = emptyList(),
    val activeWindow: WindowId? = null,
)

/** A terminal source/shutdown failure closes the target; transient draw failures do not. */
data class CaptureTargetState(
    val source: CaptureSourceSnapshot?,
    val closed: Boolean = false,
    val failure: Throwable? = null,
)

class CaptureUnavailableException(message: String) : IllegalStateException(message)

val LocalCaptureService = staticCompositionLocalOf<CaptureService> {
    error("LocalCaptureService requires compositor-owned capture")
}
