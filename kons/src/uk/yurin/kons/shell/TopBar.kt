package uk.yurin.kons.shell

import androidx.compose.animation.Crossfade
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.carousel.HorizontalUncontainedCarousel
import androidx.compose.material3.carousel.rememberCarouselState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_add
import uk.yurin.kons.resources.ic_apps
import uk.yurin.kons.resources.ic_chevron_left
import uk.yurin.kons.resources.ic_chevron_right
import uk.yurin.kons.resources.ic_close
import uk.yurin.kons.resources.ic_power_settings_new
import uk.yurin.kons.resources.ic_restart_alt
import uk.yurin.kons.resources.ic_space_bar
import uk.yurin.kons.resources.ic_splitscreen_bottom
import uk.yurin.kons.resources.ic_splitscreen_right
import uk.yurin.kons.resources.ic_swap_horiz
import uk.yurin.kons.window.WindowSlot

/** Resident height of the topbar; [WorkspaceArea] is padded by it so windows never sit under the bar. */
internal val TopBarHeight = 44.dp

/** Compact applets shown in the topbar, in display order. */
internal val TopBarKinds = listOf(AppletKind.Theme, AppletKind.Brightness)

/** Dragging a window into this band at the top edge expands the bar as a drop target. */
private val TopDragEdge = 48.dp

private val WorkspaceCardWidth = 208.dp

/**
 * Resident topbar plus the top drawer it reveals.
 *
 * Collapsed it is a 44dp row: pinned app icons, an all-apps button, then one compact chip per
 * [TopBarKinds] applet. Dragging the row down crossfades into the workspace sheet (workspace
 * carousel of layout schematics, layout segmented buttons, layout parameters and the window gap),
 * with a scrim that closes it. Dragging a window to the top edge expands it as a drop target and
 * collapses it again when that drag ends.
 */
@Composable
internal fun TopBar(
    expanded: Boolean,
    wm: WindowManagerState,
    windows: List<WindowSlot>,
    applets: AppletHost,
    catalog: AppCatalog,
    iconLoader: AppIconLoader?,
    drag: ShellDragState,
    reduceTransparency: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onOpenApplet: (AppletKind) -> Unit,
    onLaunchApp: (DesktopApp) -> Unit,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scrimInteraction = remember { MutableInteractionSource() }
    val panelAlpha = if (reduceTransparency) 1f else 0.94f

    val edge = with(LocalDensity.current) { TopDragEdge.toPx() }
    val dragging = drag.windowId != null
    val nearTop = dragging && drag.rootPosition.y < edge
    var openedByDrag by remember { mutableStateOf(false) }
    val latestExpanded by rememberUpdatedState(expanded)
    LaunchedEffect(dragging, nearTop) {
        if (nearTop && !latestExpanded) {
            openedByDrag = true
            onExpandedChange(true)
        } else if (!dragging && openedByDrag) {
            openedByDrag = false
            if (latestExpanded) onExpandedChange(false)
        }
    }

    Box(modifier.fillMaxSize()) {
        if (expanded) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.32f))
                    .clickable(
                        interactionSource = scrimInteraction,
                        indication = null,
                        enabled = !dragging,
                    ) { onExpandedChange(false) },
            )
        }
        Column(
            Modifier.align(Alignment.TopCenter).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Crossfade(targetState = expanded, label = "topBar") { open ->
                if (open) {
                    TopSheet(
                        wm = wm,
                        windows = windows,
                        drag = drag,
                        panelAlpha = panelAlpha,
                        onCollapse = { onExpandedChange(false) },
                        onExit = onExit,
                    )
                } else {
                    TopBarRow(
                        applets = applets,
                        catalog = catalog,
                        iconLoader = iconLoader,
                        panelAlpha = panelAlpha,
                        onOpenApplet = onOpenApplet,
                        onLaunchApp = onLaunchApp,
                        onExpand = { onExpandedChange(true) },
                    )
                }
            }
        }
    }
}

@Composable
private fun TopBarRow(
    applets: AppletHost,
    catalog: AppCatalog,
    iconLoader: AppIconLoader?,
    panelAlpha: Float,
    onOpenApplet: (AppletKind) -> Unit,
    onLaunchApp: (DesktopApp) -> Unit,
    onExpand: () -> Unit,
) {
    var dragTotal by remember { mutableFloatStateOf(0f) }
    Row(
        Modifier
            .fillMaxWidth()
            .height(TopBarHeight)
            .background(MaterialTheme.colorScheme.surfaceContainer.copy(alpha = panelAlpha))
            .pointerInput(Unit) {
                detectVerticalDragGestures(
                    onDragStart = { dragTotal = 0f },
                    onDragEnd = { dragTotal = 0f },
                    onDragCancel = { dragTotal = 0f },
                ) { change, amount ->
                    change.consume()
                    dragTotal += amount
                    if (dragTotal > 32.dp.toPx()) {
                        dragTotal = 0f
                        onExpand()
                    }
                }
            }
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        catalog.pinnedApps.take(6).forEach { app ->
            PinnedAppButton(app, iconLoader) { onLaunchApp(app) }
        }
        TooltipIconButton(Res.drawable.ic_apps, "All apps", onClick = { onOpenApplet(AppletKind.Apps) })
        Spacer(Modifier.weight(1f))
        TopBarKinds.forEach { kind ->
            val applet = applets[kind] ?: return@forEach
            AppletChip(applet) { onOpenApplet(kind) }
        }
    }
}

@Composable
private fun PinnedAppButton(app: DesktopApp, iconLoader: AppIconLoader?, onClick: () -> Unit) {
    Box(
        Modifier.size(32.dp).clip(CircleShape).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        AppIcon(app, iconLoader, 24.dp)
    }
}

@Composable
private fun AppletChip(applet: Applet, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.height(32.dp),
    ) {
        Row(
            Modifier.padding(horizontal = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            applet.CompactView(Modifier.size(18.dp))
            Text(applet.label, style = MaterialTheme.typography.labelSmall, maxLines = 1)
        }
    }
}

@Composable
private fun TopSheet(
    wm: WindowManagerState,
    windows: List<WindowSlot>,
    drag: ShellDragState,
    panelAlpha: Float,
    onCollapse: () -> Unit,
    onExit: () -> Unit,
) {
    Box(
        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = panelAlpha),
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = 6.dp,
            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
            modifier = Modifier.widthIn(max = 860.dp).fillMaxWidth(),
        ) {
            Column(
                Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TopBarDragHandle(onCollapse)
                    TooltipIconButton(Res.drawable.ic_power_settings_new, "Exit compositor", onExit)
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    WorkspaceCarousel(wm, windows, drag, Modifier.weight(1f))
                    FilledTonalIconButton(
                        onClick = { wm.addWorkspace() },
                        enabled = wm.workspaces.size < MaxWorkspaces,
                    ) {
                        ShellIcon(Res.drawable.ic_add, "New workspace")
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LayoutSelector(wm, Modifier.weight(1f))
                    LayoutParameterControls(wm)
                }
            }
        }
    }
}

/** Drag handle for the sheet: an upward 48dp drag collapses it. */
@Composable
private fun TopBarDragHandle(onCollapse: () -> Unit) {
    var dragTotal by remember { mutableFloatStateOf(0f) }
    Box(
        Modifier
            .semantics { contentDescription = "Drag handle" }
            .pointerInput(Unit) {
                detectVerticalDragGestures(
                    onDragStart = { dragTotal = 0f },
                    onDragEnd = { dragTotal = 0f },
                    onDragCancel = { dragTotal = 0f },
                ) { change, amount ->
                    change.consume()
                    dragTotal += amount
                    if (dragTotal < -32.dp.toPx()) {
                        dragTotal = 0f
                        onCollapse()
                    }
                }
            }
            .padding(vertical = 8.dp)
            .size(width = 32.dp, height = 4.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WorkspaceCarousel(
    wm: WindowManagerState,
    windows: List<WindowSlot>,
    drag: ShellDragState,
    modifier: Modifier = Modifier,
) {
    val workspaces = wm.workspaces
    val state = rememberCarouselState { wm.workspaces.size }
    HorizontalUncontainedCarousel(
        state = state,
        itemWidth = WorkspaceCardWidth,
        itemSpacing = 8.dp,
        modifier = modifier,
    ) { index ->
        val workspace = workspaces.getOrNull(index) ?: return@HorizontalUncontainedCarousel
        DisposableEffect(workspace.id) {
            onDispose { drag.workspaceBounds.remove(workspace.id) }
        }
        WorkspaceCard(
            workspace = workspace,
            wm = wm,
            windows = windows,
            active = wm.activeWorkspaceId == workspace.id,
            targeted = drag.target == workspace.id,
            canRemove = workspaces.size > 1,
            modifier = Modifier
                .maskClip(RoundedCornerShape(20.dp))
                .onGloballyPositioned { drag.workspaceBounds[workspace.id] = it.boundsInRoot() },
        )
    }
}

@Composable
private fun WorkspaceCard(
    workspace: Workspace,
    wm: WindowManagerState,
    windows: List<WindowSlot>,
    active: Boolean,
    targeted: Boolean,
    canRemove: Boolean,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = { wm.activate(workspace.id) },
        shape = RoundedCornerShape(20.dp),
        color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
        border = if (targeted) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
        modifier = modifier.width(WorkspaceCardWidth),
    ) {
        Column(Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    workspace.name,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TooltipIconButton(
                    icon = Res.drawable.ic_close,
                    label = "Remove ${workspace.name}",
                    onClick = { wm.removeWorkspace(workspace.id) },
                    enabled = canRemove,
                    iconSize = 18.dp,
                )
            }
            WorkspaceSchematic(workspace, wm, windows, Modifier.padding(end = 8.dp).fillMaxWidth())
        }
    }
}

@Composable
private fun LayoutSelector(wm: WindowManagerState, modifier: Modifier = Modifier) {
    val kinds = LayoutKind.entries
    SingleChoiceSegmentedButtonRow(modifier) {
        kinds.forEachIndexed { index, kind ->
            SegmentedButton(
                selected = wm.layout.kind == kind,
                onClick = { wm.selectLayout(kind) },
                shape = SegmentedButtonDefaults.itemShape(index, kinds.size),
                icon = { ShellIcon(kind.icon, null, Modifier.size(SegmentedButtonDefaults.IconSize)) },
            ) {
                Text(kind.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** Icon-only controls for the active layout's parameters; the schematic shows their effect. */
@Composable
private fun LayoutParameterControls(wm: WindowManagerState) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        when (val layout = wm.layout) {
            is Layout.MainSub -> {
                Slider(
                    value = layout.mainRatio,
                    onValueChange = wm::setMainRatio,
                    valueRange = 0.35f..0.75f,
                    modifier = Modifier.width(120.dp),
                )
                TooltipIconButton(
                    icon = if (layout.horizontal) Res.drawable.ic_splitscreen_bottom else Res.drawable.ic_splitscreen_right,
                    label = if (layout.horizontal) "Stack below" else "Stack beside",
                    onClick = wm::toggleMainOrientation,
                )
            }
            is Layout.Bsp -> TooltipIconButton(Res.drawable.ic_swap_horiz, "Flip split axis", wm::toggleBspAxis)
            is Layout.Niri -> {
                Slider(
                    value = layout.columnWidthFraction,
                    onValueChange = wm::setNiriColumnWidth,
                    valueRange = 0.3f..0.8f,
                    modifier = Modifier.width(120.dp),
                )
                TooltipIconButton(Res.drawable.ic_chevron_left, "Scroll left", { wm.scrollNiri(-1) })
                TooltipIconButton(Res.drawable.ic_chevron_right, "Scroll right", { wm.scrollNiri(1) })
            }
            Layout.Grid -> Unit
            Layout.Float -> TooltipIconButton(Res.drawable.ic_restart_alt, "Reset positions", wm::resetFloat)
        }
        ShellIcon(
            Res.drawable.ic_space_bar,
            contentDescription = "Window gap",
            modifier = Modifier.padding(horizontal = 6.dp).size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Slider(
            value = wm.windowGap.value,
            onValueChange = { wm.setWindowGap(it.dp) },
            valueRange = 0f..24f,
            modifier = Modifier.width(96.dp),
        )
    }
}
