package uk.yurin.kons.shell.runtime.capabilities

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import uk.yurin.kons.scope.WindowManagement
import uk.yurin.kons.scope.WindowSummary
import uk.yurin.kons.scope.WorkspaceSummary
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.WindowSlot

internal class WindowManagementImpl(
    private val state: WindowManagerState,
    private val windowsProvider: () -> List<WindowSlot>,
    private val closePanels: () -> Unit,
) : WindowManagement {
    override val windows: List<WindowSummary> by derivedStateOf {
        windowsProvider().mapNotNull { window ->
            if (!window.isAlive || !window.isMapped) return@mapNotNull null
            WindowSummary(
                id = window.id,
                title = window.title,
                appId = window.appId,
                isFocused = window.isFocused,
                workspaceId = state.slotId(window.id)?.let(state::workspaceOf)?.value,
            )
        }
    }
    override val workspaces: List<WorkspaceSummary> by derivedStateOf {
        state.workspaces.map { workspace ->
            WorkspaceSummary(
                id = workspace.id.value,
                name = workspace.name,
                layoutId = workspace.activeLayout.id,
                layoutLabel = workspace.activeLayout.label,
                slotCount = workspace.slots.size,
                active = workspace.id == state.activeWorkspaceId,
            )
        }
    }
    private val activeSlots by derivedStateOf { state.activeSlots() }
    override val minimizedWindows: Set<WindowId> get() = state.minimized
    override val activeWorkspaceId: Int get() = state.activeWorkspaceId.value
    override val activeSlotCount: Int get() = activeSlots.size
    override val focusedSlotIndex: Int?
        get() = state.focusedSlot?.let { activeSlots.indexOf(it).takeIf { index -> index >= 0 } }
    override val viewport: DpSize get() = state.viewport
    override val windowGap: Dp get() = state.windowGap

    override fun setWindowGap(gap: Dp) = state.setWindowGap(gap)
    override fun activateWorkspace(index: Int) = state.activateWorkspaceIndex(index)
    override fun cycleLayout(step: Int) {
        state.cycleLayout(step)
    }

    override fun focusWindow(id: WindowId): Boolean {
        if (liveWindow(id) == null) return false
        val slot = state.slotId(id) ?: return false
        closePanels()
        // Native focus is delivered only after the requested placement is acknowledged.
        return state.requestActivateSlot(slot)
    }

    override fun closeWindow(id: WindowId): Boolean = liveWindow(id)?.requestClose() ?: false

    override fun focusSlot(index: Int): Boolean = state.focusSlotAtIndex(index)

    override fun swapSlots(indexA: Int, indexB: Int): Boolean = state.swapSlotsAtIndices(indexA, indexB)

    override fun moveSlot(fromIndex: Int, toIndex: Int): Boolean = state.moveSlotAtIndices(fromIndex, toIndex)

    private fun liveWindow(id: WindowId): WindowSlot? =
        windowsProvider().firstOrNull { it.id == id && it.isAlive && it.isMapped }
}
