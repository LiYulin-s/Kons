package uk.yurin.kons.shell.runtime

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import uk.yurin.kons.runtime.LocalKeyBindings
import uk.yurin.kons.scope.ShellScope
import uk.yurin.kons.shell.chrome.ActiveDrawer
import uk.yurin.kons.shell.chrome.ShellNavigationState
import uk.yurin.kons.shell.keybind.ShellKeybinds

@Composable
internal fun rememberShellKeybinds(session: ShellSession, actions: ShellActions): ShellKeybinds =
    remember(session, actions) {
        val navigation = actions.navigation
        ShellKeybinds(
            wm = session.wm,
            windows = { session.windows },
            toggleDrawer = navigation::toggleDrawer,
            launcher = actions::toggleLauncher,
            closeDrawers = navigation::closePanels,
            onCloseSlot = actions::closeSlot,
            onMoveSlotToWorkspace = actions::moveSlotToWorkspace,
            toggleShortcutSheet = navigation::toggleShortcuts,
            applets = session.applets,
            settings = session.settings,
            store = session.store.preferences,
        )
    }

@Composable
internal fun ShellBindings(
    session: ShellSession,
    navigation: ShellNavigationState,
    actions: ShellActions,
    keybinds: ShellKeybinds,
    scope: ShellScope,
) {
    val fullscreen = session.workspaceRender.fullscreenSlot
    LaunchedEffect(fullscreen) {
        if (fullscreen != null && navigation.panelOpen) navigation.closePanels()
    }
    LaunchedEffect(session.drag.isActive) {
        if (session.drag.isActive && navigation.selectedTopbarApplet != null) {
            navigation.selectedTopbarApplet = null
        }
        if (!session.drag.isActive && fullscreen != null && navigation.activeDrawer == ActiveDrawer.Top) {
            navigation.activeDrawer = ActiveDrawer.None
            session.drag.clearWorkspaceBounds()
        }
    }
    SideEffect { session.launches.reconcileSlots() }
    LaunchedEffect(navigation.panelOpen) {
        session.focus.onOverlayStateChanged(navigation.panelOpen, session.windows, actions.focusManager)
    }
    LaunchedEffect(session.wm.activeWorkspaceId) {
        session.focus.onWorkspaceChanged(session.wm.activeWorkspaceId, session.windows, actions.focusManager)
    }
    LaunchedEffect(session.windows) {
        session.focus.onWindowsChanged(session.windows, actions.focusManager)
    }
    LaunchedEffect(keybinds.host) { keybinds.host.hydrate() }
    val bindings = LocalKeyBindings.current
    DisposableEffect(bindings, keybinds, scope) {
        val unregister = bindings.register { event -> keybinds.handle(event, scope) }
        onDispose { unregister() }
    }
}
