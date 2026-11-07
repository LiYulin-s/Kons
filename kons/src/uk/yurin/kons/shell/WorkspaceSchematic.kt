package uk.yurin.kons.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_apps
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.WindowSlot

@Immutable
internal data class SchematicSlot(val slot: WorkspaceSlot, val rect: DpRect)

/**
 * The workspace exactly as its layout would place it in [viewport]: the same
 * [suggestedSlotRects] the host uses, a fullscreen/maximized window covering
 * everything, Niri columns relative to the current scroll (off-screen columns
 * fall outside the viewport), and Float windows at their saved rects.
 */
internal fun workspaceSchematic(
    workspace: Workspace,
    visible: List<WorkspaceSlot>,
    special: WindowId?,
    viewport: DpSize,
    gap: Dp,
): List<SchematicSlot> {
    if (special != null && visible.any { it == WorkspaceSlot.Window(special) }) {
        return listOf(SchematicSlot(WorkspaceSlot.Window(special), DpRect(0.dp, 0.dp, viewport.width, viewport.height)))
    }
    val rects = suggestedSlotRects(workspace.layout, visible.size, viewport, gap) { index, area ->
        val window = visible.getOrNull(index) as? WorkspaceSlot.Window
        window?.let { workspace.floatRects[it.id] } ?: defaultFloatRect(index, area)
    }
    return visible.zip(rects) { slot, rect -> SchematicSlot(slot, rect) }
}

private val SchematicShape = RoundedCornerShape(10.dp)
private val SchematicCellShape = RoundedCornerShape(4.dp)

/**
 * Miniature of a workspace's layout state with a live thumbnail in every slot.
 * The focused window is outlined; an empty workspace shows its layout icon; a
 * scrolled Niri strip shows a scroll track.
 */
@Composable
internal fun WorkspaceSchematic(
    workspace: Workspace,
    wm: WindowManagerState,
    windows: List<WindowSlot>,
    modifier: Modifier = Modifier,
) {
    val visible = workspace.slots.filter { slot ->
        when (slot) {
            is WorkspaceSlot.Window -> slot.id in wm.presentWindows && slot.id !in wm.minimized
            is WorkspaceSlot.Applet, is WorkspaceSlot.Launcher -> true
        }
    }
    val visibleWindows = visible.mapNotNull { (it as? WorkspaceSlot.Window)?.id }
    val special = wm.fullscreenWindow?.takeIf { it in visibleWindows }
        ?: wm.maximizedWindow?.takeIf { it in visibleWindows }
    val viewport = wm.viewport
    val slots = workspaceSchematic(workspace, visible, special, viewport, wm.windowGap)
    val byId = windows.associateBy { it.id }
    BoxWithConstraints(
        modifier
            .aspectRatio(viewport.width / viewport.height)
            .clip(SchematicShape)
            .background(MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.6f)),
    ) {
        if (slots.isEmpty()) {
            ShellIcon(
                workspace.layout.kind.icon,
                contentDescription = null,
                modifier = Modifier.align(Alignment.Center).size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
            )
        }
        Layout(
            content = {
                slots.forEach { schematic ->
                    key(schematic.slot.toString()) {
                        when (val slot = schematic.slot) {
                            is WorkspaceSlot.Window -> {
                                val window = byId[slot.id]
                                if (window != null) {
                                    WindowThumbnail(window, shape = SchematicCellShape, highlighted = window.isFocused)
                                } else {
                                    Box(
                                        Modifier
                                            .clip(SchematicCellShape)
                                            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                                    )
                                }
                            }
                            is WorkspaceSlot.Applet, is WorkspaceSlot.Launcher -> Box(
                                Modifier
                                    .clip(SchematicCellShape)
                                    .background(MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                // Scaled cells are tiny; the kind icon is the readable signal.
                                val icon = (slot as? WorkspaceSlot.Applet)?.kind?.icon ?: Res.drawable.ic_apps
                                ShellIcon(
                                    icon,
                                    contentDescription = null,
                                    modifier = Modifier.size(10.dp),
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                            }
                        }
                    }
                }
            },
        ) { measurables, constraints ->
            val scale = constraints.maxWidth / viewport.width.value
            // Real gaps shrink to sub-pixels; a fixed inset keeps cells readable.
            val inset = 1.5.dp.roundToPx()
            val placed = measurables.mapIndexed { index, child ->
                val rect = slots[index].rect
                val left = (rect.left.value * scale).roundToInt() + inset
                val top = (rect.top.value * scale).roundToInt() + inset
                val width = ((rect.right - rect.left).value * scale).roundToInt() - 2 * inset
                val height = ((rect.bottom - rect.top).value * scale).roundToInt() - 2 * inset
                Triple(left, top, child.measure(Constraints.fixed(width.coerceAtLeast(1), height.coerceAtLeast(1))))
            }
            layout(constraints.maxWidth, constraints.maxHeight) {
                placed.forEach { (left, top, placeable) -> placeable.place(left, top) }
            }
        }
        val niri = workspace.layout as? Layout.Niri
        if (niri != null && special == null) {
            val perScreen = niriColumnsPerScreen(niri, viewport.width, wm.windowGap)
            if (visible.size > perScreen) {
                val track = maxWidth - 16.dp
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 3.dp)
                        .width(track)
                        .height(3.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f)),
                ) {
                    Box(
                        Modifier
                            .offset(x = track * (niri.firstVisible.toFloat() / visible.size))
                            .width(track * (perScreen.toFloat() / visible.size))
                            .height(3.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary),
                    )
                }
            }
        }
    }
}
