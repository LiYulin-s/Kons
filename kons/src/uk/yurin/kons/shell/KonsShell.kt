package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.apps.AppLauncher
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.runtime.LocalKeyBindings
import uk.yurin.kons.runtime.LocalWlroots
import uk.yurin.kons.window.LocalWindows
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.WindowSlot

/**
 * Immersive Material You (Monet) shell:
 * - Resident topbar: pinned apps, the app browser button and compact applet chips; dragging it
 *   down crossfades into the workspace carousel (layout schematics) and layout controls.
 * - Zero other resident chrome (`WorkspaceArea` fills everything below the bar).
 * - Left edge drawer: the global window list with live thumbnails.
 * - Right edge drawer: one applet's full view in a Box.
 * - Applets can also take a layout slot next to windows; launching an app inserts a launcher
 *   applet there, replaced in place by the window once it maps.
 */
@Composable
internal fun KonsShell(preview: ShellPreview) {
    val wlroots = LocalWlroots.current
    val windows by LocalWindows.current.collectAsState()
    val wm = remember { WindowManagerState() }
    val drag = remember { ShellDragState() }
    val launcher = remember { AppLauncher({ wlroots.socketName }) }
    val catalog = remember { AppCatalog() }
    val iconLoader = remember { AppIconLoader() }
    val scope = rememberCoroutineScope()

    val store = remember { ShellStateStore() }
    val settingsHost = remember { SettingsHost(store) }
    val appletHost = remember { AppletHost(store) }
    val launcherHost = remember(wm, scope) { LauncherHost(wm, scope, start = { app -> launcher.launch(app) }) }
    LaunchedEffect(store) {
        runCatching { settingsHost.hydrate() }
        runCatching { appletHost.hydrate() }
    }

    val settings = settingsHost.state
    val brightness = appletHost.brightness

    var activeDrawer by remember { mutableStateOf(preview.activeDrawer) }
    var rightTab by remember { mutableStateOf(preview.rightTab) }
    var previewMenuWindow by remember { mutableStateOf<WindowId?>(null) }

    fun openApplets() {
        if (activeDrawer == ActiveDrawer.Right && rightTab == 1) {
            activeDrawer = ActiveDrawer.None
        } else {
            rightTab = 1
            activeDrawer = ActiveDrawer.Right
        }
    }

    fun toggleDrawer(drawer: ActiveDrawer) {
        when (drawer) {
            ActiveDrawer.Right -> openApplets()
            else -> activeDrawer = if (activeDrawer == drawer) ActiveDrawer.None else drawer
        }
    }

    fun placeOrRemove(kind: AppletKind) {
        val slot = WorkspaceSlot.Applet(kind)
        if (wm.workspaceOf(slot) != null) wm.removeSlot(slot) else wm.placeApplet(kind)
    }

    fun applyAppletConfig(kind: AppletKind, config: AppletConfig) {
        appletHost.setConfig(kind, config)
        if (!config.enabled) wm.removeSlot(WorkspaceSlot.Applet(kind))
    }

    // Desktop entries are read from disk; refresh at startup and whenever the applet list opens.
    LaunchedEffect(catalog) { runCatching { catalog.refresh() } }
    LaunchedEffect(activeDrawer) {
        if (activeDrawer == ActiveDrawer.Right) runCatching { catalog.refresh() }
    }

    // An overlay with a text field takes keyboard focus; closing hands it back to the focused window.
    val focusBeforeOverlay = remember { arrayOfNulls<WindowSlot>(1) }
    val overlayOpen = activeDrawer != ActiveDrawer.None
    LaunchedEffect(overlayOpen) {
        if (overlayOpen) {
            focusBeforeOverlay[0] = windows.firstOrNull { it.isFocused }
        } else {
            focusBeforeOverlay[0]?.takeIf { it.isAlive && it.isMapped }?.requestFocus()
            focusBeforeOverlay[0] = null
        }
    }

    // The launcher replaces its placeholder before sync assigns the window, so the client appears
    // where the launcher slot was instead of at the end of the workspace.
    LaunchedEffect(windows) {
        val ids = windows.map { it.id }
        val taken = launcherHost.onWindows(ids)
        wm.sync(ids)
        taken.forEach { wm.requestActivateWindow(it) }
    }

    val keyBindings = LocalKeyBindings.current
    val latestWindows by rememberUpdatedState(windows)
    DisposableEffect(keyBindings, wm) {
        val binds = ShellKeybinds(
            wm = wm,
            windows = { latestWindows },
            toggleDrawer = ::toggleDrawer,
            launcher = launcherHost::toggle,
            closeDrawers = { activeDrawer = ActiveDrawer.None },
        )
        val unregister = keyBindings.register(binds::handle)
        onDispose { unregister() }
    }

    val wallpaper = settings.wallpaperKind.create()
    KonsTheme(wallpaper, settings) {
        Box(Modifier.fillMaxSize()) {
            WallpaperContent(wallpaper, settings.darkTheme)
            val fullscreen = wm.fullscreenWindow?.takeIf { id ->
                id in wm.presentWindows && wm.workspaceOf(id) == wm.activeWorkspaceId &&
                    windows.firstOrNull { it.id == id }?.hasValidHints() == true
            }
            WorkspaceArea(
                wm = wm,
                previewMenuWindow = previewMenuWindow,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = if (fullscreen == null) TopBarHeight else 0.dp),
                drag = drag,
                applets = appletHost,
                launches = launcherHost.states,
                catalog = catalog,
                iconLoader = iconLoader,
                onPickApp = { app -> launcherHost.pick(app) },
                onOpenApplets = ::openApplets,
                onDismissLaunch = launcherHost::dismiss,
                onPlacedWindows = { placed ->
                    if (preview.openFirstWindowMenu) {
                        previewMenuWindow = previewMenuWindow?.takeIf { it in placed } ?: placed.firstOrNull()
                    }
                },
            )
            if (fullscreen == null) {
                TopBar(
                    expanded = activeDrawer == ActiveDrawer.Top,
                    wm = wm,
                    windows = windows,
                    applets = appletHost,
                    drag = drag,
                    reduceTransparency = settings.reduceTransparency,
                    onExpandedChange = { expanded ->
                        activeDrawer = when {
                            expanded -> ActiveDrawer.Top
                            activeDrawer == ActiveDrawer.Top -> ActiveDrawer.None
                            else -> activeDrawer
                        }
                    },
                    onLauncher = launcherHost::toggle,
                    onOpenApplets = ::openApplets,
                    onExit = { wlroots.requestStop() },
                    modifier = Modifier.fillMaxSize(),
                )
                LeftDrawer(
                    open = activeDrawer == ActiveDrawer.Left,
                    wm = wm,
                    windows = windows,
                    drag = drag,
                    reduceTransparency = settings.reduceTransparency,
                    onOpen = { activeDrawer = ActiveDrawer.Left },
                    onClose = { if (activeDrawer == ActiveDrawer.Left) activeDrawer = ActiveDrawer.None },
                    modifier = Modifier.align(Alignment.CenterStart),
                )
                RightDrawer(
                    open = activeDrawer == ActiveDrawer.Right,
                    tab = rightTab,
                    onTab = { rightTab = it },
                    settings = settings,
                    onSettingsChange = settingsHost::update,
                    applets = appletHost,
                    onAppletChange = appletHost::update,
                    onAppletConfig = ::applyAppletConfig,
                    isPlacedInLayout = { kind -> wm.workspaceOf(WorkspaceSlot.Applet(kind)) != null },
                    onTogglePlacement = ::placeOrRemove,
                    windowGap = wm.windowGap,
                    onWindowGapChange = wm::setWindowGap,
                    onExit = { wlroots.requestStop() },
                    reduceTransparency = settings.reduceTransparency,
                    onClose = { if (activeDrawer == ActiveDrawer.Right) activeDrawer = ActiveDrawer.None },
                    onOpen = ::openApplets,
                    modifier = Modifier.align(Alignment.CenterEnd),
                )
            }
            BrightnessOverlay(brightness.level)
            NightLightOverlay(brightness.nightLight)
            DragGhost(drag, windows)
        }
    }
}

@Composable
private fun DragGhost(drag: ShellDragState, windows: List<WindowSlot>) {
    val id = drag.windowId ?: return
    val window = windows.firstOrNull { it.id == id } ?: return
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        shape = RoundedCornerShape(12.dp),
        shadowElevation = 8.dp,
        modifier = Modifier
            .offset {
                IntOffset(
                    drag.rootPosition.x.roundToInt() + 12,
                    drag.rootPosition.y.roundToInt() + 12,
                )
            }
            .zIndex(20f),
    ) {
        Text(
            window.title.ifEmpty { window.appId ?: "Window" },
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}
