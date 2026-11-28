package uk.yurin.kons.scope

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import uk.yurin.kons.window.WindowId

@Immutable
data class WindowSummary(
    val id: WindowId,
    val title: String,
    val appId: String?,
    val isFocused: Boolean,
    val workspaceId: Int?,
)

@Immutable
data class WorkspaceSummary(
    val id: Int,
    val name: String,
    val layoutId: String,
    val layoutLabel: String,
    val slotCount: Int,
    val active: Boolean,
)

@Stable
interface WindowManagement {
    val windows: List<WindowSummary>
    val minimizedWindows: Set<WindowId>
    val workspaces: List<WorkspaceSummary>
    val activeWorkspaceId: Int
    val activeSlotCount: Int
    val focusedSlotIndex: Int?
    val viewport: DpSize
    val windowGap: Dp
    fun setWindowGap(gap: Dp)
    /** Activates the workspace at the given zero-based index. */
    fun activateWorkspace(index: Int)
    fun cycleLayout(step: Int)
    fun focusWindow(id: WindowId): Boolean
    fun closeWindow(id: WindowId): Boolean
    /** Focuses the active workspace slot at zero-based [index]. */
    fun focusSlot(index: Int): Boolean = false
    /** Swaps two active workspace slots by their zero-based indices. */
    fun swapSlots(indexA: Int, indexB: Int): Boolean = false
    /** Moves the active workspace slot at [fromIndex] to [toIndex]. */
    fun moveSlot(fromIndex: Int, toIndex: Int): Boolean = false
}
