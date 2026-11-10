package uk.yurin.kons.shell.interaction

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.shell.workspace.SlotId
import uk.yurin.kons.shell.workspace.WorkspaceId

/** What the pointer is currently carrying towards a workspace drop target. */
internal sealed interface ShellDragPayload {
    data class Slot(val id: SlotId) : ShellDragPayload
    data class NewApplet(val kind: AppletSpec<*>) : ShellDragPayload
}

/**
 * Drag state for the dock-to-workspace gesture. Bounds are registered by the
 * workspace chips in root coordinates, so the dragged item only reports a
 * position and never knows which surfaces are drop targets. Existing slots
 * and new applets share the same payload channel.
 *
 * The bounds and the drop target change together: every mutator recomputes the
 * hit test, so a removed target can never be returned by a later [end].
 */
@Stable
internal class ShellDragState {
    var payload by mutableStateOf<ShellDragPayload?>(null); private set
    var rootPosition by mutableStateOf(Offset.Zero); private set
    var target by mutableStateOf<WorkspaceId?>(null); private set

    private val bounds = mutableStateMapOf<WorkspaceId, Rect>()

    /** True while a slot or a new applet is being dragged. */
    val isActive: Boolean get() = payload != null

    /** Current drop targets in root coordinates. */
    val workspaceBounds: Map<WorkspaceId, Rect> get() = bounds

    fun startSlot(id: SlotId, position: Offset) {
        payload = ShellDragPayload.Slot(id)
        rootPosition = position
        target = hitTest(position)
    }

    fun startApplet(kind: AppletSpec<*>, position: Offset) {
        payload = ShellDragPayload.NewApplet(kind)
        rootPosition = position
        target = hitTest(position)
    }

    fun update(position: Offset) {
        rootPosition = position
        target = if (payload == null) null else hitTest(position)
    }

    fun setWorkspaceBounds(next: Map<WorkspaceId, Rect>) {
        bounds.clear()
        bounds.putAll(next)
        retarget()
    }

    fun clearWorkspaceBounds() {
        bounds.clear()
        target = null
    }

    fun removeWorkspaceBounds(id: WorkspaceId) {
        bounds.remove(id)
        retarget()
    }

    fun end(): WorkspaceId? {
        val dropped = target
        clear()
        return dropped
    }

    fun cancel() = clear()

    private fun retarget() {
        target = if (payload == null) null else hitTest(rootPosition)
    }

    private fun hitTest(position: Offset): WorkspaceId? =
        bounds.entries.firstOrNull { (_, rect) -> rect.contains(position) }?.key

    private fun clear() {
        payload = null
        target = null
        rootPosition = Offset.Zero
    }
}
