package uk.yurin.kons.shell

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_add
import uk.yurin.kons.resources.ic_chevron_left
import uk.yurin.kons.resources.ic_chevron_right
import uk.yurin.kons.resources.ic_close
import uk.yurin.kons.resources.ic_restart_alt
import uk.yurin.kons.resources.ic_splitscreen_bottom
import uk.yurin.kons.resources.ic_splitscreen_right
import uk.yurin.kons.resources.ic_swap_horiz
import uk.yurin.kons.window.WindowSlot

/** Dragging a window into this band at the top edge opens the drawer as a drop target. */
private val TopDragEdge = 48.dp

private val WorkspaceCardWidth = 208.dp

/**
 * Top workspace & layout drawer.
 *
 * Closed: 12dp top-edge gesture strip and a 56×5dp centre pill handle.
 * Open: a floating Material 3 sheet with a workspace Carousel (each card a
 * live schematic of its layout) plus an inline add button, and a layout
 * Segmented button row with the active layout's parameter controls.
 * Dragging a window to the top edge opens it so the cards act as drop
 * targets; a drawer opened that way closes again when the drag ends.
 */
@Composable
internal fun TopDrawer(
    open: Boolean,
    wm: WindowManagerState,
    windows: List<WindowSlot>,
    drag: ShellDragState,
    settings: ShellSettings,
    onOpen: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var dragTotal by remember { mutableFloatStateOf(0f) }
    val scrimInteraction = remember { MutableInteractionSource() }
    val panelAlpha = if (settings.reduceTransparency) 1f else 0.94f

    val edge = with(LocalDensity.current) { TopDragEdge.toPx() }
    val dragging = drag.windowId != null
    val nearTop = dragging && drag.rootPosition.y < edge
    var openedByDrag by remember { mutableStateOf(false) }
    val latestOpen by rememberUpdatedState(open)
    LaunchedEffect(dragging, nearTop) {
        if (nearTop && !latestOpen) {
            openedByDrag = true
            onOpen()
        } else if (!dragging && openedByDrag) {
            openedByDrag = false
            if (latestOpen) onClose()
        }
    }

    Box(modifier.fillMaxSize()) {
        if (open) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.32f))
                    .clickable(interactionSource = scrimInteraction, indication = null, enabled = !dragging, onClick = onClose),
            )
        }
        Column(
            Modifier.align(Alignment.TopCenter).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (!open) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(12.dp)
                        .pointerInput(Unit) {
                            detectVerticalDragGestures(
                                onDragStart = { dragTotal = 0f },
                                onDragEnd = { dragTotal = 0f },
                                onDragCancel = { dragTotal = 0f },
                                onVerticalDrag = { change, amount ->
                                    change.consume()
                                    dragTotal += amount
                                    if (dragTotal > 32.dp.toPx()) {
                                        dragTotal = 0f
                                        onOpen()
                                    }
                                },
                            )
                        },
                )
                Surface(
                    shape = RoundedCornerShape(bottomStart = 4.dp, bottomEnd = 4.dp),
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.65f),
                    modifier = Modifier
                        .size(width = 56.dp, height = 5.dp)
                        .clip(RoundedCornerShape(bottomStart = 4.dp, bottomEnd = 4.dp))
                        .clickable(onClick = onOpen),
                ) {}
            }
            AnimatedVisibility(
                visible = open,
                enter = slideInVertically { -it } + fadeIn(),
                exit = slideOutVertically { -it } + fadeOut(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 12.dp),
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
        }
    }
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
    }
}
