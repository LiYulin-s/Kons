package uk.yurin.kons.shell.presentation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import uk.yurin.kons.display.DisplayEffectsLayer
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.scope.ShellScope
import uk.yurin.kons.shell.appearance.KonsTheme
import uk.yurin.kons.shell.appearance.Wallpaper
import uk.yurin.kons.shell.appearance.WallpaperContent
import uk.yurin.kons.shell.chrome.ActiveDrawer
import uk.yurin.kons.shell.chrome.BindNotificationShadeMotion
import uk.yurin.kons.shell.chrome.LeftDrawer
import uk.yurin.kons.shell.chrome.NotificationShade
import uk.yurin.kons.shell.chrome.notificationShadeDragModifier
import uk.yurin.kons.shell.chrome.ShellNavigationState
import uk.yurin.kons.shell.chrome.TopBar
import uk.yurin.kons.shell.chrome.TopBarHeight
import uk.yurin.kons.shell.interaction.DragGhost
import uk.yurin.kons.shell.keybind.ShellKeybinds
import uk.yurin.kons.shell.keybind.ShortcutCheatSheetModal
import uk.yurin.kons.shell.launcher.Launcher
import uk.yurin.kons.shell.notification.NotificationToastOverlay
import uk.yurin.kons.shell.preview.ShellPreview
import uk.yurin.kons.shell.runtime.ShellActions
import uk.yurin.kons.shell.runtime.ShellSession
import uk.yurin.kons.shell.workspace.WorkspaceArea

@Composable
internal fun ShellScene(
    preview: ShellPreview,
    session: ShellSession,
    navigation: ShellNavigationState,
    actions: ShellActions,
    keybinds: ShellKeybinds,
    scope: ShellScope,
) {
    val settings = session.settings.state
    CompositionLocalProvider(LocalShellScope provides scope) {
        KonsTheme(Wallpaper, settings.wallpaperKind, settings) { onThemeColor ->
            BindNotificationShadeMotion(navigation)
            Box(Modifier.fillMaxSize()) {
                ShellWorkspace(preview, session, navigation, actions, keybinds, onThemeColor)
                ShellChromeLayer(session, navigation, actions, keybinds)
                ShellFeedbackLayer(session, navigation, keybinds)
            }
        }
    }
}

@Composable
private fun ShellWorkspace(
    preview: ShellPreview,
    session: ShellSession,
    navigation: ShellNavigationState,
    actions: ShellActions,
    keybinds: ShellKeybinds,
    onThemeColor: (Color) -> Unit,
) {
    val settings = session.settings.state
    val fullscreen = session.workspaceRender.fullscreenSlot != null
    WallpaperContent(Wallpaper, settings.wallpaperKind, settings.darkTheme, onThemeColor)
    WorkspaceArea(
        wm = session.wm,
        previewMenuWindow = navigation.previewMenuWindow,
        launcher = Launcher,
        launcherState = settings.launcher,
        modifier = Modifier.fillMaxSize().padding(top = if (fullscreen) 0.dp else TopBarHeight),
        drag = session.drag,
        applets = session.applets,
        keybinds = keybinds.host,
        launches = session.launches.states,
        onPickApp = { instance, app -> session.launches.start(instance, app) },
        onOpenApplets = navigation::openAppletSettings,
        onDismissLaunch = { instance ->
            session.focus.dismissLauncher(instance, session.windows, actions.focusManager, navigation.panelOpen)
        },
        onMoveSlotToWorkspace = actions::moveSlotToWorkspace,
        overlayOpen = navigation.panelOpen,
        onPlacedWindows = { placed ->
            if (preview.openFirstWindowMenu) {
                navigation.previewMenuWindow = navigation.previewMenuWindow?.takeIf { it in placed } ?: placed.firstOrNull()
            }
        },
    )
}

@Composable
private fun BoxScope.ShellChromeLayer(
    session: ShellSession,
    navigation: ShellNavigationState,
    actions: ShellActions,
    keybinds: ShellKeybinds,
) {
    val fullscreen = session.workspaceRender.fullscreenSlot != null
    if (!fullscreen || session.drag.isActive) {
        TopBar(
            expanded = navigation.activeDrawer == ActiveDrawer.Top,
            wm = session.wm,
            windows = session.windows,
            applets = session.applets,
            drag = session.drag,
            reduceTransparency = session.settings.state.reduceTransparency,
            onExpandedChange = { expanded ->
                if (expanded) navigation.openDrawer(ActiveDrawer.Top) else navigation.closeDrawer(ActiveDrawer.Top)
            },
            onLauncher = actions::toggleLauncher,
            selectedApplet = navigation.selectedTopbarApplet,
            onSelectApplet = navigation::selectTopbarApplet,
            notifications = session.notificationHost,
            onOpenNotifications = navigation::openNotifications,
            notificationDragModifier = notificationShadeDragModifier(
                navigation.notificationShade,
                enabled = !session.drag.isActive,
            ),
            onOpenShortcuts = navigation::openShortcuts,
            keybinds = keybinds.host,
            onExit = session.requestExit,
            modifier = Modifier.fillMaxSize(),
        )
    }
    if (!fullscreen) {
        LeftDrawer(
            open = navigation.activeDrawer == ActiveDrawer.Left,
            wm = session.wm,
            windows = session.windows,
            drag = session.drag,
            reduceTransparency = session.settings.state.reduceTransparency,
            onOpen = { navigation.openDrawer(ActiveDrawer.Left) },
            onClose = { navigation.closeDrawer(ActiveDrawer.Left) },
            onMoveSlotToWorkspace = actions::moveSlotToWorkspace,
            applets = session.applets,
            onPlaceApplet = actions::addApplet,
            modifier = Modifier.align(Alignment.CenterStart),
        )
        ShellControlCenter(session, navigation, actions, keybinds)
    }
}

@Composable
private fun BoxScope.ShellControlCenter(
    session: ShellSession,
    navigation: ShellNavigationState,
    actions: ShellActions,
    keybinds: ShellKeybinds,
) {
    val wm = session.wm
    val settings = session.settings.state
    NotificationShade(
        state = navigation.notificationShade,
        settings = settings,
        onSettingsChange = session.settings::update,
        applets = session.applets,
        onAppletPlacement = actions::changeAppletPlacement,
        keybinds = keybinds.host,
        notifications = session.notificationHost,
        iconLoader = session.applications.snapshot.iconLoader,
        currentWorkspaceName = wm.workspaces.firstOrNull { it.id == wm.activeWorkspaceId }?.name ?: "current workspace",
        appletPlacements = wm::appletPlacements,
        onAddApplet = { actions.addApplet(it) },
        onRemoveApplet = { wm.removeSlot(it) },
        onMoveAppletSlot = { slot, delta -> wm.moveSlotInOrder(slot, delta) },
        windowGap = wm.windowGap,
        onWindowGapChange = wm::setWindowGap,
        onExit = session.requestExit,
        reduceTransparency = settings.reduceTransparency,
        onClose = { navigation.closeDrawer(ActiveDrawer.Right) },
        onExpandControls = navigation::expandNotificationControls,
        onCollapseControls = navigation::collapseNotificationControls,
        launcherConfigurator = {
            Launcher.Configurator(
                state = settings.launcher,
                onSet = { next -> session.settings.launcherPreferences.update { next } },
            )
        },
        onMoveAppletOrder = { applet, delta -> session.applets.moveOrder(applet, delta) },
        onOpenShortcuts = navigation::openShortcuts,
        settingsBackStack = navigation.settingsBackStack,
        modifier = Modifier.fillMaxSize(),
    )
}

@Composable
private fun BoxScope.ShellFeedbackLayer(
    session: ShellSession,
    navigation: ShellNavigationState,
    keybinds: ShellKeybinds,
) {
    val fullscreen = session.workspaceRender.fullscreenSlot != null
    DisplayEffectsLayer(session.displayEffects, Modifier.zIndex(1f))
    if (!navigation.notificationShade.isVisible) {
        NotificationToastOverlay(
            host = session.notificationHost,
            iconLoader = session.applications.snapshot.iconLoader,
            modifier = Modifier.align(Alignment.TopEnd)
                .padding(top = if (fullscreen) 12.dp else TopBarHeight + 8.dp, end = 16.dp)
                .zIndex(9f),
        )
    }
    ShortcutCheatSheetModal(
        open = navigation.shortcutSheetOpen,
        keybinds = keybinds.host,
        reduceTransparency = session.settings.state.reduceTransparency,
        onOpenSettings = navigation::openShortcutSettings,
        onClose = { navigation.shortcutSheetOpen = false },
        modifier = Modifier.zIndex(12f),
    )
    DragGhost(session.drag, session.wm, session.windows, session.applets)
}
