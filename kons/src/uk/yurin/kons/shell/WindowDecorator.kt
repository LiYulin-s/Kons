package uk.yurin.kons.shell

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.DrawableResource
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_close
import uk.yurin.kons.resources.ic_close_fullscreen
import uk.yurin.kons.resources.ic_drag_indicator
import uk.yurin.kons.resources.ic_fullscreen
import uk.yurin.kons.resources.ic_fullscreen_exit
import uk.yurin.kons.resources.ic_minimize
import uk.yurin.kons.resources.ic_open_in_full
import uk.yurin.kons.window.DragPhase
import uk.yurin.kons.window.WindowSlot

/**
 * One step of a window drag from its handle: [delta] since the last step in
 * scene pixels and the pointer position in root coordinates.
 */
internal typealias WindowHandleDrag = (phase: DragPhase, delta: Offset, rootPosition: Offset) -> Unit

/**
 * Android 15-style floating window handle.
 *
 * - Collapsed: a 48×6dp tonal grip centred on the window's top edge (inside a
 *   64×16dp hit target). Drag moves/reorders the window; click pins the card.
 * - Expanded (hover or [pinned]): an elevated floating card below the grip
 *   with an app badge and title (drag area), close, an M3 button group for
 *   Minimize/Maximize/Fullscreen and workspace quick-move chips. The card
 *   overlays the window and never reflows its content.
 */
@Composable
internal fun WindowDecorator(
    window: WindowSlot,
    wm: WindowManagerState,
    pinned: Boolean,
    onPinnedChange: (Boolean) -> Unit,
    onMove: WindowHandleDrag,
    modifier: Modifier = Modifier,
) {
    val hoverSource = remember(window.id) { MutableInteractionSource() }
    val hovered by hoverSource.collectIsHoveredAsState()
    val expanded = hovered || pinned

    @Composable
    fun windowDrag(onClick: () -> Unit): Modifier {
        val area = remember { CoordinatesHolder() }
        fun root(position: Offset) = area.coordinates?.takeIf { it.isAttached }?.localToRoot(position) ?: Offset.Unspecified
        return Modifier
            .onGloballyPositioned { area.coordinates = it }
            .onPressDragOrClick(
                onPress = { window.requestFocus() },
                onDragStart = { position -> onMove(DragPhase.Start, Offset.Zero, root(position)) },
                onDrag = { position, delta -> onMove(DragPhase.Update, delta, root(position)) },
                onDragEnd = { onMove(DragPhase.End, Offset.Zero, Offset.Unspecified) },
                onDragCancel = { onMove(DragPhase.Cancel, Offset.Zero, Offset.Unspecified) },
                onClick = onClick,
            )
    }

    Column(
        modifier.hoverable(hoverSource),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(width = 64.dp, height = 16.dp)
                .then(windowDrag { onPinnedChange(!pinned) }),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                shape = RoundedCornerShape(3.dp),
                color = if (window.isFocused || expanded) {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.9f)
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
                },
                shadowElevation = 2.dp,
                modifier = Modifier.size(width = 48.dp, height = 6.dp),
            ) {}
        }
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn() + expandVertically(expandFrom = Alignment.Top),
            exit = fadeOut() + shrinkVertically(shrinkTowards = Alignment.Top),
        ) {
            WindowActionCard(
                window = window,
                wm = wm,
                dragArea = windowDrag {},
                onDone = { onPinnedChange(false) },
            )
        }
    }
}

private class CoordinatesHolder {
    var coordinates: LayoutCoordinates? = null
}

@Composable
private fun WindowActionCard(
    window: WindowSlot,
    wm: WindowManagerState,
    dragArea: Modifier,
    onDone: () -> Unit,
) {
    val title = window.title.ifEmpty { window.appId ?: "Window" }
    ElevatedCard(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.elevatedCardColors(),
        elevation = CardDefaults.elevatedCardElevation(),
        modifier = Modifier.widthIn(max = 320.dp).padding(8.dp),
    ) {
        Column(
            Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).then(dragArea),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ShellIcon(
                        Res.drawable.ic_drag_indicator,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Box(
                        Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            windowInitial(window),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                    Text(
                        title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                TooltipIconButton(Res.drawable.ic_close, "Close window", { window.requestClose() })
            }
            WindowActionGroup(window, wm, onDone)
            val current = wm.workspaceOf(window.id)
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                wm.workspaces.take(MaxWorkspaces).forEach { workspace ->
                    FilterChip(
                        selected = current == workspace.id,
                        onClick = {
                            wm.moveToWorkspace(window.id, workspace.id)
                            onDone()
                        },
                        label = { Text(workspace.name, maxLines = 1) },
                    )
                }
            }
        }
    }
}

/** Minimize / Maximize / Fullscreen as an M3 Expressive button group; the toggles show their state. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun WindowActionGroup(window: WindowSlot, wm: WindowManagerState, onDone: () -> Unit) {
    val maximized = wm.maximizedWindow == window.id
    val fullscreen = wm.fullscreenWindow == window.id
    ButtonGroup(
        overflowIndicator = { menu -> ButtonGroupDefaults.OverflowIndicator(menu) },
        modifier = Modifier.fillMaxWidth(),
    ) {
        fun action(icon: DrawableResource, label: String, checked: Boolean?, onClick: () -> Unit) = customItem(
            buttonGroupContent = {
                val interaction = remember { MutableInteractionSource() }
                val itemModifier = Modifier.weight(1f).animateWidth(interaction)
                if (checked == null) {
                    FilledTonalIconButton(onClick = onClick, interactionSource = interaction, modifier = itemModifier) {
                        ShellIcon(icon, label)
                    }
                } else {
                    FilledTonalIconToggleButton(
                        checked = checked,
                        onCheckedChange = { onClick() },
                        interactionSource = interaction,
                        modifier = itemModifier,
                    ) {
                        ShellIcon(icon, label)
                    }
                }
            },
            menuContent = { menu ->
                DropdownMenuItem(
                    text = { Text(label) },
                    leadingIcon = { ShellIcon(icon, null) },
                    onClick = {
                        onClick()
                        menu.dismiss()
                    },
                )
            },
        )
        action(Res.drawable.ic_minimize, "Minimize", checked = null) {
            wm.minimize(window.id)
            onDone()
        }
        action(
            if (maximized) Res.drawable.ic_close_fullscreen else Res.drawable.ic_open_in_full,
            if (maximized) "Restore" else "Maximize",
            checked = maximized,
        ) { wm.setMaximized(window.id, !maximized) }
        action(
            if (fullscreen) Res.drawable.ic_fullscreen_exit else Res.drawable.ic_fullscreen,
            if (fullscreen) "Exit fullscreen" else "Fullscreen",
            checked = fullscreen,
        ) { wm.setFullscreen(window.id, !fullscreen) }
    }
}

/** First letter of the app name (last reverse-DNS segment of the app id), else of the title. */
internal fun windowInitial(window: WindowSlot): String {
    val app = window.appId?.substringAfterLast('.')?.takeIf { it.isNotBlank() }
    return (app ?: window.title).trim().take(1).uppercase().ifEmpty { "?" }
}
