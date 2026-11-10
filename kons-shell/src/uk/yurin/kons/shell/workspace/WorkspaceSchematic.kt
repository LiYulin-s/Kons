package uk.yurin.kons.shell.workspace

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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.CompositionLocalProvider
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
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.layout.LayoutGeometryContext
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_apps
import uk.yurin.kons.window.WindowSlot
import uk.yurin.kons.shell.layout.icon
import uk.yurin.kons.shell.ui.ShellIcon
import uk.yurin.kons.shell.window.WindowThumbnail

@Immutable
internal data class SchematicSlot(val slot: SlotId, val rect: DpRect)

/**
 * The workspace exactly as its layout would place it in [viewport]: the same
 * [suggestedSlotRects] the host uses, an exclusive slot covering everything,
 * and Niri columns relative to the current scroll (off-screen columns fall outside
 * the viewport).
 */
internal fun workspaceSchematic(
    workspace: Workspace,
    visible: List<SlotId>,
    special: SlotId?,
    viewport: DpSize,
    gap: Dp,
): List<SchematicSlot> {
    if (special != null && special in visible) {
        return listOf(SchematicSlot(special, DpRect(0.dp, 0.dp, viewport.width, viewport.height)))
    }
    val rects = workspace.layout.suggestedSlotRects(workspace.layout, visible.size, viewport, gap)
    return visible.zip(rects) { slot, rect -> SchematicSlot(slot, rect) }
}

/**
 * Miniature of a workspace's layout state with a live thumbnail in every slot.
 * The focused native thumbnail is outlined; an empty workspace shows its layout
 * icon; a scrolled Niri strip shows a scroll track.
 */
@Composable
internal fun WorkspaceSchematic(
    workspace: Workspace,
    wm: WindowManagerState,
    windows: List<WindowSlot>,
    applets: AppletHost,
    modifier: Modifier = Modifier,
) {
    val cellShape = MaterialTheme.shapes.extraSmall
    val invalidHints = windows.mapNotNullTo(HashSet()) { window ->
        window.id.takeUnless { window.hasValidHints() }
    }
    val render = workspaceRenderRecord(wm, invalidHints, workspace.id)
    val visible = render.slots
    val special = render.fullscreenSlot ?: render.maximizedSlot
    val viewport = wm.viewport
    val slots = workspaceSchematic(workspace, visible, special, viewport, render.windowGap)
    val bySlot = buildMap {
        for (window in windows) wm.slotId(window.id)?.let { put(it, window) }
    }
    BoxWithConstraints(
        modifier
            .aspectRatio(viewport.width / viewport.height)
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surfaceContainerLowest),
    ) {
        if (slots.isEmpty()) {
            ShellIcon(
                workspace.layout.kind.icon,
                contentDescription = null,
                modifier = Modifier.align(Alignment.Center).size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Layout(
            content = {
                slots.forEach { schematic ->
                    key(schematic.slot) {
                        when (val content = requireNotNull(wm.entry(schematic.slot)).content) {
                            is WorkspaceContent.Window -> {
                                val window = bySlot[schematic.slot]
                                if (window != null) {
                                    WindowThumbnail(window, shape = cellShape, highlighted = wm.focusedSlot == schematic.slot)
                                } else {
                                    Box(
                                        Modifier
                                            .clip(cellShape)
                                            .background(MaterialTheme.colorScheme.surfaceContainer),
                                    )
                                }
                            }
                            is WorkspaceContent.Applet, WorkspaceContent.Launcher -> Box(
                                Modifier
                                    .clip(cellShape)
                                    .background(MaterialTheme.colorScheme.secondaryContainer),
                                contentAlignment = Alignment.Center,
                            ) {
                                // Scaled cells are tiny; the kind icon is the readable signal.
                                CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSecondaryContainer) {
                                    if (content is WorkspaceContent.Applet) {
                                        applets.RenderCompact(content.kind, Modifier.size(10.dp))
                                    } else {
                                        ShellIcon(
                                            Res.drawable.ic_apps,
                                            contentDescription = null,
                                            modifier = Modifier.size(10.dp),
                                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                        )
                                    }
                                }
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
        val scrollProgress = if (special == null) {
            workspace.layout.spec.scrollProgress?.invoke(
                LayoutGeometryContext(visible.size, viewport, render.windowGap),
                workspace.layout,
            )
        } else {
            null
        }
        if (scrollProgress != null) {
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
                        .offset(x = track * scrollProgress.offsetFraction)
                        .width(track * scrollProgress.visibleFraction)
                        .height(3.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary),
                )
            }
        }
    }
}
