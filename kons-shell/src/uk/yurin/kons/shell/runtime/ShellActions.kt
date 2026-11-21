package uk.yurin.kons.shell.runtime

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusManager
import uk.yurin.kons.applet.AppletPlacementConfig
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.shell.chrome.ShellNavigationState
import uk.yurin.kons.shell.workspace.SlotId
import uk.yurin.kons.shell.workspace.WorkspaceContent
import uk.yurin.kons.shell.workspace.WorkspaceId

/** Cross-domain commands only; state stays in the session's hosts and navigation. */
internal class ShellActions(
    private val session: ShellSession,
    val navigation: ShellNavigationState,
    val focusManager: FocusManager,
) {
    val overlayOwnsFocus: Boolean get() = navigation.ownsKeyboardFocus || session.portal.ownsFocus

    fun launch(app: DesktopApp) {
        session.focus.launchApp(
            app = app,
            windows = session.windows,
            focusManager = focusManager,
            overlayOpen = overlayOwnsFocus,
            onCloseOverlays = navigation::closePanels,
        )
    }

    fun toggleLauncher() {
        session.focus.toggleLauncher(
            windows = session.windows,
            focusManager = focusManager,
            overlayOpen = overlayOwnsFocus,
            onCloseOverlays = navigation::closePanels,
        )
    }

    fun closeSlot(id: SlotId) {
        when (val content = session.wm.entry(id)?.content) {
            is WorkspaceContent.Window -> session.windows.firstOrNull { it.id == content.windowId }?.requestClose()
            is WorkspaceContent.Applet -> session.wm.removeSlot(id)
            WorkspaceContent.Launcher -> session.focus.dismissLauncher(
                id, session.windows, focusManager, overlayOwnsFocus,
            )
            null -> Unit
        }
    }

    fun moveSlotToWorkspace(id: SlotId, target: WorkspaceId): Boolean {
        val entry = session.wm.entry(id) ?: return false
        val destination = session.wm.workspaces.firstOrNull { it.id == target } ?: return false
        if (entry.content == WorkspaceContent.Launcher &&
            destination.slots.any { it.id != id && it.content == WorkspaceContent.Launcher }
        ) return false
        return session.wm.moveSlotToWorkspace(id, target)
    }

    fun addApplet(applet: AppletSpec<*>, workspace: WorkspaceId? = null) {
        if (!session.applets.placement(applet).enabled) return
        session.wm.addApplet(applet, workspace ?: session.wm.activeWorkspaceId)
    }

    fun changeAppletPlacement(applet: AppletSpec<*>, placement: AppletPlacementConfig) {
        session.applets.setPlacement(applet, placement)
        if (!placement.enabled) session.wm.removeApplets(applet)
        if ((!placement.enabled || !placement.inTopbar) && navigation.selectedTopbarApplet == applet) {
            navigation.selectedTopbarApplet = null
        }
    }
}

@Composable
internal fun rememberShellActions(
    session: ShellSession,
    navigation: ShellNavigationState,
    focusManager: FocusManager,
): ShellActions = remember(session, navigation, focusManager) { ShellActions(session, navigation, focusManager) }
