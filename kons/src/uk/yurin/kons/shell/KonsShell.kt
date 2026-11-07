package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import kotlinx.coroutines.launch
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.apps.AppLauncher
import uk.yurin.kons.runtime.LocalKeyBindings
import uk.yurin.kons.runtime.LocalWlroots
import uk.yurin.kons.window.LocalWindows
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.WindowSlot

/**
 * Immersive Material You (Monet) drawer shell:
 * - Zero resident chrome (`WorkspaceArea` occupies 100% of the screen).
 * - Left edge drawer: global window list with live thumbnails.
 * - Top edge drawer: workspace carousel (layout schematics) and layout controls.
 * - Right edge drawer: Monet palette, pluggable wallpaper presets & system applets.
 * - Bottom edge: two-stage app launcher (pinned dock, then all apps).
 */
@Composable
internal fun KonsShell(preview: ShellPreview) {
    val wlroots = LocalWlroots.current
    val windows by LocalWindows.current.collectAsState()
    val wm = remember { WindowManagerState() }
    val settings = remember { ShellSettings() }
    val drag = remember { ShellDragState() }
    val launcher = remember { AppLauncher({ wlroots.socketName }) }
    val catalog = remember { AppCatalog() }
    val iconLoader = remember { AppIconLoader() }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    var activeDrawer by remember { mutableStateOf(preview.activeDrawer) }
    var launcherStage by remember { mutableStateOf(preview.launcherStage) }
    var rightDrawerTab by remember { mutableIntStateOf(preview.rightDrawerTab) }
    var previewMenuWindow by remember { mutableStateOf<WindowId?>(null) }

    // Only one edge surface is open at a time; the launcher's stage only counts while it owns the edge.
    val stage = if (activeDrawer == ActiveDrawer.Bottom) launcherStage else LauncherStage.Hidden
    fun setStage(next: LauncherStage) {
        launcherStage = next
        activeDrawer = if (next == LauncherStage.Hidden) ActiveDrawer.None else ActiveDrawer.Bottom
    }
    fun toggleDrawer(drawer: ActiveDrawer) {
        when {
            drawer == ActiveDrawer.Bottom -> setStage(if (stage == LauncherStage.All) LauncherStage.Hidden else LauncherStage.All)
            activeDrawer == drawer -> activeDrawer = ActiveDrawer.None
            else -> activeDrawer = drawer
        }
    }

    // Opening the launcher takes keyboard focus for its search field; closing
    // it hands focus back to the window that had it.
    val focusBeforeLauncher = remember { arrayOfNulls<WindowSlot>(1) }
    LaunchedEffect(stage == LauncherStage.Hidden) {
        if (stage != LauncherStage.Hidden) {
            focusBeforeLauncher[0] = windows.firstOrNull { it.isFocused }
        } else {
            focusBeforeLauncher[0]?.takeIf { it.isAlive && it.isMapped }?.requestFocus()
            focusBeforeLauncher[0] = null
        }
    }

    LaunchedEffect(windows) {
        wm.sync(windows.map { it.id })
    }

    val keyBindings = LocalKeyBindings.current
    val latestWindows by rememberUpdatedState(windows)
    DisposableEffect(keyBindings, wm) {
        val binds = ShellKeybinds(
            wm = wm,
            windows = { latestWindows },
            toggleDrawer = ::toggleDrawer,
            closeDrawers = { setStage(LauncherStage.Hidden) },
        )
        val unregister = keyBindings.register(binds::handle)
        onDispose { unregister() }
    }

    val wallpaper = settings.wallpaper

    KonsTheme(wallpaper, settings) {
        Box(Modifier.fillMaxSize()) {
            WallpaperContent(wallpaper, settings)
            val fullscreen = wm.fullscreenWindow?.takeIf { id ->
                id in wm.presentWindows && wm.workspaceOf(id) == wm.activeWorkspaceId &&
                    windows.firstOrNull { it.id == id }?.hasValidHints() == true
            }
            WorkspaceArea(
                wm = wm,
                previewMenuWindow = previewMenuWindow,
                modifier = Modifier.fillMaxSize(),
                drag = drag,
                onPlacedWindows = { placed ->
                    if (preview.openFirstWindowMenu) {
                        previewMenuWindow = previewMenuWindow?.takeIf { it in placed } ?: placed.firstOrNull()
                    }
                },
            )
            if (fullscreen == null) {
                LeftDrawer(
                    open = activeDrawer == ActiveDrawer.Left,
                    wm = wm,
                    windows = windows,
                    drag = drag,
                    settings = settings,
                    onOpen = { activeDrawer = ActiveDrawer.Left },
                    onClose = { if (activeDrawer == ActiveDrawer.Left) activeDrawer = ActiveDrawer.None },
                    modifier = Modifier.align(Alignment.CenterStart),
                )
                TopDrawer(
                    open = activeDrawer == ActiveDrawer.Top,
                    wm = wm,
                    windows = windows,
                    drag = drag,
                    settings = settings,
                    onOpen = { activeDrawer = ActiveDrawer.Top },
                    onClose = { if (activeDrawer == ActiveDrawer.Top) activeDrawer = ActiveDrawer.None },
                    modifier = Modifier.align(Alignment.TopCenter),
                )
                RightDrawer(
                    open = activeDrawer == ActiveDrawer.Right,
                    tab = rightDrawerTab,
                    settings = settings,
                    windowGap = wm.windowGap,
                    onWindowGapChange = wm::setWindowGap,
                    onTab = { rightDrawerTab = it },
                    onClose = { if (activeDrawer == ActiveDrawer.Right) activeDrawer = ActiveDrawer.None },
                    onOpen = { activeDrawer = ActiveDrawer.Right },
                    onExit = { wlroots.requestStop() },
                    modifier = Modifier.align(Alignment.CenterEnd),
                )
                BottomLauncher(
                    stage = stage,
                    catalog = catalog,
                    iconLoader = iconLoader,
                    settings = settings,
                    onStageChange = ::setStage,
                    onLaunch = { app ->
                        scope.launch {
                            launcher.launch(app).exceptionOrNull()?.let { error ->
                                snackbar.showSnackbar("Couldn't start ${app.name}: ${error.message}")
                            }
                        }
                    },
                )
            }
            BrightnessOverlay(settings)
            NightLightOverlay(settings)
            DragGhost(drag, windows)
            SnackbarHost(
                snackbar,
                Modifier.align(Alignment.BottomCenter).padding(bottom = 24.dp),
            )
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
