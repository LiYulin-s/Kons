package uk.yurin.kons.shell.window

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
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
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.ButtonGroupScope
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.DrawableResource
import uk.yurin.kons.keybind.KeybindHost
import uk.yurin.kons.keybind.KeycapChord
import uk.yurin.kons.keybind.primaryHintChord
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_close
import uk.yurin.kons.resources.ic_close_fullscreen
import uk.yurin.kons.resources.ic_drag_indicator
import uk.yurin.kons.resources.ic_fullscreen
import uk.yurin.kons.resources.ic_fullscreen_exit
import uk.yurin.kons.resources.ic_minimize
import uk.yurin.kons.resources.ic_open_in_full
import uk.yurin.kons.shell.interaction.SlotHandleDrag
import uk.yurin.kons.shell.interaction.slotDragHandle
import uk.yurin.kons.shell.keybind.ShellAction
import uk.yurin.kons.shell.ui.KbdChord
import uk.yurin.kons.shell.ui.ShellIcon
import uk.yurin.kons.shell.ui.TooltipIconButton
import uk.yurin.kons.shell.workspace.MaxWorkspaces
import uk.yurin.kons.shell.workspace.Workspace
import uk.yurin.kons.shell.workspace.WorkspaceId

/**
 * The native window's floating handle and action card.
 *
 * The 64×16dp hit target contains a 48×6dp grip. Hovering or pinning opens
 * an action card without affecting the size of the slot's content.
 */
@Composable
internal fun WindowDecorator(
    title: String,
    focused: Boolean,
    maximized: Boolean,
    fullscreen: Boolean,
    workspaceId: WorkspaceId,
    workspaces: List<Workspace>,
    pinned: Boolean,
    onPinnedChange: (Boolean) -> Unit,
    onFocus: () -> Unit,
    onMove: SlotHandleDrag,
    onClose: () -> Unit,
    onMaximizedChange: (Boolean) -> Unit,
    onFullscreenChange: (Boolean) -> Unit,
    onMoveToWorkspace: (WorkspaceId) -> Unit,
    badge: @Composable () -> Unit,
    onMinimize: (() -> Unit)? = null,
    keybinds: KeybindHost? = null,
    modifier: Modifier = Modifier,
) {
    val hoverSource = remember { MutableInteractionSource() }
    val hovered by hoverSource.collectIsHoveredAsState()
    val expanded = hovered || pinned

    Column(
        modifier.hoverable(hoverSource),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(width = 64.dp, height = 16.dp)
                .semantics {
                    contentDescription = "Window actions for $title"
                    stateDescription = if (expanded) "Expanded" else "Collapsed"
                }
                .slotDragHandle(
                    onFocus = onFocus,
                    onMove = onMove,
                    onClickLabel = "Window actions for $title",
                    onClick = { onPinnedChange(!pinned) },
                ),
            contentAlignment = Alignment.Center,
        ) {
            val gripWidth by animateDpAsState(
                targetValue = if (expanded) 56.dp else 48.dp,
                animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
                label = "gripWidth",
            )
            val gripColor by animateColorAsState(
                targetValue = if (focused || expanded) {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.9f)
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
                },
                animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
                label = "gripColor",
            )
            Surface(
                shape = CircleShape,
                color = gripColor,
                shadowElevation = 2.dp,
                modifier = Modifier.size(width = gripWidth, height = 6.dp),
            ) {}
        }
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn() + expandVertically(expandFrom = Alignment.Top),
            exit = fadeOut() + shrinkVertically(shrinkTowards = Alignment.Top),
        ) {
            WindowActionCard(
                title = title,
                maximized = maximized,
                fullscreen = fullscreen,
                workspaceId = workspaceId,
                workspaces = workspaces,
                dragArea = Modifier.slotDragHandle(onFocus = onFocus, onMove = onMove),
                onClose = onClose,
                onMaximizedChange = onMaximizedChange,
                onFullscreenChange = onFullscreenChange,
                onMoveToWorkspace = onMoveToWorkspace,
                badge = badge,
                onMinimize = onMinimize,
                keybinds = keybinds,
                onDone = { onPinnedChange(false) },
            )
        }
    }
}

@Composable
private fun WindowActionCard(
    title: String,
    maximized: Boolean,
    fullscreen: Boolean,
    workspaceId: WorkspaceId,
    workspaces: List<Workspace>,
    dragArea: Modifier,
    onClose: () -> Unit,
    onMaximizedChange: (Boolean) -> Unit,
    onFullscreenChange: (Boolean) -> Unit,
    onMoveToWorkspace: (WorkspaceId) -> Unit,
    badge: @Composable () -> Unit,
    onMinimize: (() -> Unit)?,
    keybinds: KeybindHost?,
    onDone: () -> Unit,
) {
    ElevatedCard(
        shape = MaterialTheme.shapes.largeIncreased,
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
                    Modifier.weight(1f).clip(MaterialTheme.shapes.medium).then(dragArea),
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
                        badge()
                    }
                    Text(
                        title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                TooltipIconButton(Res.drawable.ic_close, "Close window", {
                    onClose()
                    onDone()
                })
            }
            WindowActionGroup(
                maximized = maximized,
                fullscreen = fullscreen,
                onMaximizedChange = onMaximizedChange,
                onFullscreenChange = onFullscreenChange,
                onMinimize = onMinimize,
                keybinds = keybinds,
                onDone = onDone,
            )
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                workspaces.take(MaxWorkspaces).forEach { workspace ->
                    val isCurrent = workspaceId == workspace.id
                    AssistChip(
                        onClick = {
                            onMoveToWorkspace(workspace.id)
                            onDone()
                        },
                        label = { Text(workspace.name, maxLines = 1) },
                        modifier = Modifier.semantics {
                            contentDescription = "Move to ${workspace.name}"
                            if (isCurrent) stateDescription = "Current workspace"
                        },
                        colors = AssistChipDefaults.assistChipColors(
                            containerColor = if (isCurrent) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            },
                            labelColor = if (isCurrent) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        ),
                    )
                }
            }
        }
    }
}

/** Native window actions as an M3 Expressive button group. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun WindowActionGroup(
    maximized: Boolean,
    fullscreen: Boolean,
    onMaximizedChange: (Boolean) -> Unit,
    onFullscreenChange: (Boolean) -> Unit,
    onMinimize: (() -> Unit)?,
    keybinds: KeybindHost?,
    onDone: () -> Unit,
) {
    ButtonGroup(
        overflowIndicator = { menu -> ButtonGroupDefaults.OverflowIndicator(menu) },
        modifier = Modifier.fillMaxWidth(),
    ) {
        if (onMinimize != null) {
            slotActionItem(
                icon = Res.drawable.ic_minimize,
                label = "Minimize",
                shortcut = keybinds?.primaryHintChord(ShellAction.MinimizeWindow.id),
            ) {
                onMinimize()
                onDone()
            }
        }
        slotToggleItem(
            icon = if (maximized) Res.drawable.ic_close_fullscreen else Res.drawable.ic_open_in_full,
            label = if (maximized) "Restore" else "Maximize",
            checked = maximized,
            shortcut = keybinds?.primaryHintChord(ShellAction.ToggleMaximized.id),
            onCheckedChange = onMaximizedChange,
        )
        slotToggleItem(
            icon = if (fullscreen) Res.drawable.ic_fullscreen_exit else Res.drawable.ic_fullscreen,
            label = if (fullscreen) "Exit fullscreen" else "Fullscreen",
            checked = fullscreen,
            shortcut = keybinds?.primaryHintChord(ShellAction.ToggleFullscreen.id),
            onCheckedChange = onFullscreenChange,
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun ButtonGroupScope.slotActionItem(
    icon: DrawableResource,
    label: String,
    shortcut: KeycapChord? = null,
    onClick: () -> Unit,
) = customItem(
    buttonGroupContent = {
        val interaction = remember { MutableInteractionSource() }
        FilledTonalIconButton(
            onClick = onClick,
            interactionSource = interaction,
            modifier = Modifier.weight(1f).animateWidth(interaction),
        ) {
            ShellIcon(icon, label)
        }
    },
    menuContent = { menu ->
        DropdownMenuItem(
            text = { Text(label) },
            leadingIcon = { ShellIcon(icon, null) },
            trailingIcon = if (shortcut != null) {
                { KbdChord(shortcut) }
            } else {
                null
            },
            onClick = {
                onClick()
                menu.dismiss()
            },
        )
    },
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun ButtonGroupScope.slotToggleItem(
    icon: DrawableResource,
    label: String,
    checked: Boolean,
    shortcut: KeycapChord? = null,
    onCheckedChange: (Boolean) -> Unit,
) = customItem(
    buttonGroupContent = {
        val interaction = remember { MutableInteractionSource() }
        FilledTonalIconToggleButton(
            checked = checked,
            onCheckedChange = onCheckedChange,
            interactionSource = interaction,
            modifier = Modifier.weight(1f).animateWidth(interaction),
        ) {
            ShellIcon(icon, label)
        }
    },
    menuContent = { menu ->
        DropdownMenuItem(
            text = { Text(label) },
            leadingIcon = { ShellIcon(icon, null) },
            trailingIcon = {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (shortcut != null) {
                        KbdChord(shortcut)
                    }
                    Checkbox(checked = checked, onCheckedChange = null)
                }
            },
            modifier = Modifier.semantics {
                role = Role.Checkbox
                toggleableState = ToggleableState(checked)
            },
            onClick = {
                onCheckedChange(!checked)
                menu.dismiss()
            },
        )
    },
)
