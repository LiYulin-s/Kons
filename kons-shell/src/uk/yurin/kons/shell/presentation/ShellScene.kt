package uk.yurin.kons.shell.presentation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import uk.yurin.kons.display.DisplayEffectsLayer
import uk.yurin.kons.portal.settings.PortalAppearance
import uk.yurin.kons.runtime.LocalCompositorController
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.scope.ShellScope
import uk.yurin.kons.shell.applets.audio.LocalAudioAllowOverdrive
import uk.yurin.kons.shell.applets.clipboard.ClipboardApplet
import uk.yurin.kons.shell.applets.clock.ClockCalendarApplet
import uk.yurin.kons.shell.applets.media.LocalLyricsHost
import uk.yurin.kons.shell.applets.media.LocalMediaArtworkLoader
import uk.yurin.kons.shell.applets.media.MediaApplet
import uk.yurin.kons.shell.applets.power.LocalShellExit
import uk.yurin.kons.shell.lock.LocalLockSession
import uk.yurin.kons.shell.lock.LockScreenOverlay
import uk.yurin.kons.shell.appearance.KonsTheme
import uk.yurin.kons.shell.appearance.LocalMonetSeed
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
import uk.yurin.kons.shell.portal.dialog.PortalDialogs
import uk.yurin.kons.shell.portal.screencast.PortalSharingIndicator
import uk.yurin.kons.shell.runtime.ShellActions
import uk.yurin.kons.shell.runtime.ShellSession
import uk.yurin.kons.shell.workspace.WorkspaceArea
import uk.yurin.kons.shell.inputmethod.InputMethodLayer
import uk.yurin.kons.shell.inputmethod.LocalShellInputMethod
import uk.yurin.kons.shell.inputmethod.LocalInputMethodPreferences
import uk.yurin.kons.shell.inputmethod.ShellInputMethodHost

@Composable
internal fun ShellScene(
    preview: ShellPreview,
    session: ShellSession,
    navigation: ShellNavigationState,
    actions: ShellActions,
    keybinds: ShellKeybinds,
    inputMethod: ShellInputMethodHost,
    scope: ShellScope,
) {
    val settings = session.settings.state
    val portalPrompt by session.portal.dialogs.prompt.collectAsState()
    val sharing by session.portal.sharing.collectAsState()
    val compositorController = LocalCompositorController.current
    val externalLockActive = compositorController?.externalLockActive?.collectAsState()?.value ?: false
    val isLocked = session.lockScreen.locked || externalLockActive
    val overlayOwnsFocus = isLocked || navigation.ownsKeyboardFocus || portalPrompt?.modal == true || session.portal.dialogState.ownsKeyboardFocus
    val oskMode = session.inputMethodPreferences.value.oskMode
    val mediaPrefs = session.applets.preferences(MediaApplet).value
    val clockPrefs = session.applets.preferences(ClockCalendarApplet).value
    val clipboardPrefs = session.applets.preferences(ClipboardApplet).value
    LaunchedEffect(inputMethod, oskMode) { inputMethod.setMode(oskMode) }
    LaunchedEffect(session.lyrics, mediaPrefs) { session.lyrics.updateConfig(mediaPrefs.toHostConfig()) }
    LaunchedEffect(session.clipboard, clipboardPrefs) { session.clipboard.updateConfig(clipboardPrefs.toHostConfig()) }
    CompositionLocalProvider(
        LocalShellScope provides scope,
        LocalShellInputMethod provides inputMethod,
        LocalInputMethodPreferences provides session.inputMethodPreferences,
        LocalLyricsHost provides session.lyrics,
        LocalMediaArtworkLoader provides session.mediaArtwork,
        LocalAudioAllowOverdrive provides settings.audio.allowOverdrive,
        LocalShellExit provides session.requestExit,
        LocalLockSession provides {
            navigation.closePanels()
            session.lockScreen.lock()
        },
    ) {
        KonsTheme(session.wallpaperHost, settings) { onThemeColor ->
            val seed = LocalMonetSeed.current.convert(ColorSpaces.Srgb)
            val appearance = remember(settings.darkTheme, seed) {
                PortalAppearance(settings.darkTheme, seed.red.toDouble(), seed.green.toDouble(), seed.blue.toDouble())
            }
            SideEffect { session.portal.appearance.value = appearance }
            BindNotificationShadeMotion(navigation)
            Box(Modifier.fillMaxSize().pointerInput(session.portal.dialogState, inputMethod, navigation) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        for (change in event.changes) {
                            if (change.changedToDownIgnoreConsumed() && !inputMethod.hitTest(change.position)) {
                                inputMethod.outsidePointerPressed()
                                val selected = navigation.selectedTopbarApplet
                                if (selected?.preservesEditorFocus == true) {
                                    navigation.selectedTopbarApplet = null
                                }
                                session.portal.dialogState.pointerPressed(change.position)
                            }
                        }
                    }
                }
            }) {
                ShellWorkspace(preview, session, navigation, actions, keybinds, onThemeColor, overlayOwnsFocus, isLocked)
                if (!isLocked) {
                    ShellChromeLayer(session, navigation, actions, keybinds)
                }
                ShellFeedbackLayer(session, navigation, keybinds, isLocked)
                if (!isLocked && sharing.isNotEmpty()) {
                    Box(Modifier.align(Alignment.TopCenter).padding(top = 8.dp).zIndex(90f)) {
                        PortalSharingIndicator(sharing, session.portal.backend::stopSharing)
                    }
                }
                val applications = session.applications.snapshot
                if (!isLocked) {
                    PortalDialogs(
                        host = session.portal.dialogs,
                        state = session.portal.dialogState,
                        outputBounds = portalPrompt?.let { session.portal.outputBounds(it.identity.handle) },
                        appName = { id -> (applications.byId[id] ?: applications.byId["$id.desktop"])?.name },
                        appIcon = { id -> (applications.byId[id] ?: applications.byId["$id.desktop"])?.icon },
                        iconLoader = applications.iconLoader,
                        createActivationToken = session.portal.platform::createActivationToken,
                        modifier = Modifier.zIndex(100f),
                    )
                }
                if (session.lockScreen.locked && !externalLockActive) {
                    LockScreenOverlay(
                        controller = session.lockScreen,
                        use24Hour = clockPrefs.use24Hour,
                        system = session.system,
                        reduceTransparency = settings.reduceTransparency,
                        modifier = Modifier.zIndex(200f),
                    )
                }
                InputMethodLayer(inputMethod, session, Modifier.zIndex(210f))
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
    overlayOwnsFocus: Boolean,
    isLocked: Boolean,
) {
    val settings = session.settings.state
    val fullscreen = session.workspaceRender.fullscreenSlot != null
    WallpaperContent(session.wallpaperHost, settings.darkTheme, onThemeColor)
    if (!isLocked) {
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
                session.focus.dismissLauncher(instance, session.windows, actions.focusManager, overlayOwnsFocus)
            },
            onMoveSlotToWorkspace = actions::moveSlotToWorkspace,
            overlayOpen = overlayOwnsFocus,
            onPlacedWindows = { placed ->
                if (preview.openFirstWindowMenu) {
                    navigation.previewMenuWindow = navigation.previewMenuWindow?.takeIf { it in placed } ?: placed.firstOrNull()
                }
            },
            launcherHost = session.launcherHost,
        )
    }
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
            keybinds = keybinds.host,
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
        plugins = session.plugins,
        launcherHost = session.launcherHost,
        wallpaperHost = session.wallpaperHost,
        modifier = Modifier.fillMaxSize(),
    )
}

@Composable
private fun BoxScope.ShellFeedbackLayer(
    session: ShellSession,
    navigation: ShellNavigationState,
    keybinds: ShellKeybinds,
    isLocked: Boolean,
) {
    val fullscreen = session.workspaceRender.fullscreenSlot != null
    DisplayEffectsLayer(session.displayEffects, Modifier.zIndex(1f))
    if (!navigation.notificationShade.isVisible && (!isLocked || !session.settings.state.lock.hideNotificationsWhenLocked)) {
        NotificationToastOverlay(
            host = session.notificationHost,
            iconLoader = session.applications.snapshot.iconLoader,
            modifier = Modifier.align(Alignment.TopEnd)
                .padding(top = if (fullscreen) 12.dp else TopBarHeight + 8.dp, end = 16.dp)
                .zIndex(9f),
        )
    }
    if (!isLocked) {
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
}
