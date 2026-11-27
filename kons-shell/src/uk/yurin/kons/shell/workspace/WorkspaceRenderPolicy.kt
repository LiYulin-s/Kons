package uk.yurin.kons.shell.workspace

import androidx.compose.ui.unit.Dp
import uk.yurin.kons.layout.ActiveLayout
import uk.yurin.kons.layout.createDefaultActiveLayout
import uk.yurin.kons.shell.layout.Layout
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.WindowSlot

/** Resolved presentation policy. Layout and animation never interpret content types. */
internal data class WorkspaceRenderRecord(
    val activeWorkspaceId: WorkspaceId,
    val slots: List<SlotId>,
    val activeLayout: ActiveLayout<*>,
    val maximizedSlot: SlotId?,
    val fullscreenSlot: SlotId?,
    val windowGap: Dp,
    val fullscreen: Boolean,
) {
    val layout: Layout
        get() = activeLayout.state as? Layout ?: Layout.MainSub()
}

internal fun workspaceRenderRecord(
    wm: WindowManagerState,
    invalidHints: Set<WindowId> = emptySet(),
    workspaceId: WorkspaceId = wm.activeWorkspaceId,
): WorkspaceRenderRecord {
    val workspace = wm.workspaces.firstOrNull { it.id == workspaceId }
    val available = workspace?.slots.orEmpty().filter { entry ->
        when (val content = entry.content) {
            is WorkspaceContent.Window -> content.windowId in wm.presentWindows &&
                content.windowId !in wm.minimized && content.windowId !in invalidHints
            is WorkspaceContent.Applet, WorkspaceContent.Launcher -> true
        }
    }.map { it.id }
    val fullscreen = wm.fullscreenSlot?.takeIf { it in available }
    val maximized = wm.maximizedSlot?.takeIf { it in available }
    val special = fullscreen ?: maximized
    return WorkspaceRenderRecord(
        workspaceId,
        if (special == null) available else listOf(special),
        workspace?.activeLayout ?: wm.layoutRegistry.defaultLayoutSpec.createDefaultActiveLayout(),
        maximized,
        fullscreen,
        wm.windowGap,
        fullscreen != null,
    )
}

internal fun WindowSlot.hasValidHints(): Boolean =
    minSize.width >= 0 && minSize.height >= 0 && maxSize.width >= 0 && maxSize.height >= 0 &&
        (maxSize.width == 0 || minSize.width <= maxSize.width) &&
        (maxSize.height == 0 || minSize.height <= maxSize.height)
