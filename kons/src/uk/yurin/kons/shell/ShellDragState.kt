package uk.yurin.kons.shell

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import uk.yurin.kons.window.WindowId

/**
 * Drag state for the dock-to-workspace gesture. Bounds are registered by the
 * workspace chips in root coordinates, so the dragged item only reports a
 * position and never knows which surfaces are drop targets.
 */
@Stable
internal class ShellDragState {
    var windowId by mutableStateOf<WindowId?>(null); private set
    var rootPosition by mutableStateOf(Offset.Zero); private set
    var target by mutableStateOf<WorkspaceId?>(null); private set
    val workspaceBounds = mutableStateMapOf<WorkspaceId, Rect>()

    fun start(id: WindowId, position: Offset) {
        windowId = id
        rootPosition = position
        target = null
    }

    fun update(position: Offset) {
        rootPosition = position
        target = workspaceBounds.entries.firstOrNull { (_, bounds) -> bounds.contains(position) }?.key
    }

    fun end(): WorkspaceId? {
        val dropped = target
        clear()
        return dropped
    }

    fun cancel() = clear()

    private fun clear() {
        windowId = null
        target = null
        rootPosition = Offset.Zero
    }
}
