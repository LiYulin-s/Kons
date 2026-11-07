package uk.yurin.kons.shell

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_close
import uk.yurin.kons.resources.ic_minimize
import uk.yurin.kons.window.WindowSlot

private val LeftDrawerWidth = 336.dp

/**
 * Left window list.
 *
 * Closed: 0dp resident footprint with a 12dp left-edge gesture strip and a 5dp
 * pill handle. Open: a floating Material 3 card listing every window with a
 * live thumbnail and its workspace number. Dragging a row up to the top edge
 * opens the top drawer, whose workspace cards are the drop targets.
 */
@Composable
internal fun LeftDrawer(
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
    val openThreshold = with(LocalDensity.current) { 32.dp.toPx() }
    val scrimInteraction = remember { MutableInteractionSource() }
    val panelAlpha = if (settings.reduceTransparency) 1f else 0.94f

    BoxWithConstraints(modifier.fillMaxSize().clipToBounds()) {
        val panelWidth = LeftDrawerWidth.coerceAtMost((maxWidth - 24.dp).coerceAtLeast(0.dp))
        val offset by animateDpAsState(
            targetValue = if (open) 12.dp else -(panelWidth + 24.dp),
            animationSpec = tween(220),
            label = "leftDrawerOffset",
        )
        if (open) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.32f))
                    .clickable(
                        interactionSource = scrimInteraction,
                        indication = null,
                        enabled = drag.windowId == null,
                        onClick = onClose,
                    ),
            )
        }
        if (!open) {
            Box(
                Modifier
                    .align(Alignment.CenterStart)
                    .width(12.dp)
                    .fillMaxHeight()
                    .onPressDragOrClick(
                        onDragStart = { dragTotal = 0f },
                        onDrag = { _, delta ->
                            dragTotal += delta.x
                            if (dragTotal > openThreshold) {
                                dragTotal = 0f
                                onOpen()
                            }
                        },
                        onDragEnd = { dragTotal = 0f },
                        onDragCancel = { dragTotal = 0f },
                        onClick = onOpen,
                    ),
                contentAlignment = Alignment.CenterStart,
            ) {
                Box(
                    Modifier
                        .size(width = 5.dp, height = 64.dp)
                        .background(
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.65f),
                            shape = RoundedCornerShape(topEnd = 4.dp, bottomEnd = 4.dp),
                        ),
                )
            }
        }
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = panelAlpha),
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = 4.dp,
            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
            modifier = Modifier
                .align(Alignment.CenterStart)
                .fillMaxHeight()
                .padding(vertical = 12.dp)
                .offset(x = offset)
                .width(panelWidth),
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(12.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                windows.forEach { window ->
                    WindowRow(
                        window = window,
                        wm = wm,
                        drag = drag,
                        onActivated = onClose,
                    )
                }
            }
        }
    }
}

@Composable
private fun WindowRow(
    window: WindowSlot,
    wm: WindowManagerState,
    drag: ShellDragState,
    onActivated: () -> Unit,
) {
    var coords by remember(window.id) { mutableStateOf<LayoutCoordinates?>(null) }
    val workspaceIndex = wm.workspaces.indexOfFirst { window.id in it.windows }
    val onActiveWorkspace = wm.workspaces.getOrNull(workspaceIndex)?.id == wm.activeWorkspaceId
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = when {
            window.isFocused -> MaterialTheme.colorScheme.secondaryContainer
            onActiveWorkspace -> MaterialTheme.colorScheme.surfaceContainerHigh
            else -> MaterialTheme.colorScheme.surfaceContainerLow
        },
        modifier = Modifier
            .fillMaxWidth()
            .onGloballyPositioned { coords = it }
            .onPressDragOrClick(
                onDragStart = { position ->
                    coords?.localToRoot(position)?.let { drag.start(window.id, it) }
                },
                onDrag = { position, _ ->
                    coords?.localToRoot(position)?.let { drag.update(it) }
                },
                onDragEnd = {
                    val target = drag.end()
                    if (target != null) wm.moveToWorkspace(window.id, target)
                },
                onDragCancel = { drag.cancel() },
                onClick = {
                    wm.requestActivateWindow(window.id)
                    onActivated()
                },
            ),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, top = 8.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box {
                WindowThumbnail(window = window, modifier = Modifier.width(96.dp).height(54.dp))
                if (workspaceIndex >= 0) {
                    WorkspaceBadge(workspaceIndex + 1, Modifier.align(Alignment.BottomEnd).padding(3.dp))
                }
            }
            Column(Modifier.weight(1f)) {
                Text(
                    window.title.ifEmpty { window.appId ?: "Untitled" },
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                window.appId?.let { appId ->
                    Text(
                        appId,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (window.id in wm.minimized) {
                ShellIcon(
                    Res.drawable.ic_minimize,
                    "Minimized",
                    Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TooltipIconButton(Res.drawable.ic_close, "Close window", { window.requestClose() }, iconSize = 18.dp)
        }
    }
}

/** Workspace number on a thumbnail; the top drawer shows the workspaces themselves. */
@Composable
private fun WorkspaceBadge(number: Int, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        modifier = modifier,
    ) {
        Text(
            "$number",
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 5.dp),
        )
    }
}
