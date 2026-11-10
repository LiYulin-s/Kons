package uk.yurin.kons.shell.interaction

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import uk.yurin.kons.keybind.KeybindHost
import uk.yurin.kons.keybind.primaryHint
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_close_fullscreen
import uk.yurin.kons.resources.ic_expand_more
import uk.yurin.kons.resources.ic_fullscreen
import uk.yurin.kons.resources.ic_fullscreen_exit
import uk.yurin.kons.resources.ic_open_in_full
import uk.yurin.kons.shell.keybind.ShellAction
import uk.yurin.kons.shell.ui.MenuShortcutBadge
import uk.yurin.kons.shell.ui.ShellIcon
import uk.yurin.kons.shell.ui.TooltipIconButton
import uk.yurin.kons.shell.workspace.MaxWorkspaces
import uk.yurin.kons.shell.workspace.Workspace
import uk.yurin.kons.shell.workspace.WorkspaceId

/** Shared mode and workspace commands, hosted by each content's own header. */
@Composable
internal fun SlotActionsMenu(
    title: String,
    maximized: Boolean,
    fullscreen: Boolean,
    workspaceId: WorkspaceId,
    workspaces: List<Workspace>,
    onMaximizedChange: (Boolean) -> Unit,
    onFullscreenChange: (Boolean) -> Unit,
    onMoveToWorkspace: (WorkspaceId) -> Unit,
    keybinds: KeybindHost? = null,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        TooltipIconButton(Res.drawable.ic_expand_more, "$title actions", { expanded = !expanded })
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            val maxHint = keybinds?.primaryHint(ShellAction.ToggleMaximized.id)
            DropdownMenuItem(
                text = { Text(if (maximized) "Restore" else "Maximize") },
                leadingIcon = {
                    ShellIcon(if (maximized) Res.drawable.ic_close_fullscreen else Res.drawable.ic_open_in_full, null)
                },
                trailingIcon = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (maxHint != null) {
                            MenuShortcutBadge(maxHint)
                        }
                        Checkbox(checked = maximized, onCheckedChange = null)
                    }
                },
                modifier = Modifier.semantics {
                    role = Role.Checkbox
                    toggleableState = ToggleableState(maximized)
                },
                onClick = {
                    expanded = false
                    onMaximizedChange(!maximized)
                },
            )
            val fullHint = keybinds?.primaryHint(ShellAction.ToggleFullscreen.id)
            DropdownMenuItem(
                text = { Text(if (fullscreen) "Exit fullscreen" else "Fullscreen") },
                leadingIcon = {
                    ShellIcon(if (fullscreen) Res.drawable.ic_fullscreen_exit else Res.drawable.ic_fullscreen, null)
                },
                trailingIcon = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (fullHint != null) {
                            MenuShortcutBadge(fullHint)
                        }
                        Checkbox(checked = fullscreen, onCheckedChange = null)
                    }
                },
                modifier = Modifier.semantics {
                    role = Role.Checkbox
                    toggleableState = ToggleableState(fullscreen)
                },
                onClick = {
                    expanded = false
                    onFullscreenChange(!fullscreen)
                },
            )
            HorizontalDivider()
            workspaces.take(MaxWorkspaces).forEachIndexed { index, workspace ->
                val moveHint = ShellAction.moveToWorkspaceAction(index)?.let { keybinds?.primaryHint(it.id) }
                DropdownMenuItem(
                    text = { Text("Move to ${workspace.name}") },
                    trailingIcon = if (moveHint != null) {
                        { MenuShortcutBadge(moveHint) }
                    } else {
                        null
                    },
                    modifier = Modifier.semantics {
                        contentDescription = "Move to ${workspace.name}"
                        if (workspaceId == workspace.id) stateDescription = "Current workspace"
                    },
                    onClick = {
                        expanded = false
                        onMoveToWorkspace(workspace.id)
                    },
                )
            }
        }
    }
}
