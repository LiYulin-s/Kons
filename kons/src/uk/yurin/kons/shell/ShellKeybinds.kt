package uk.yurin.kons.shell

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.KeyEventType
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.WindowSlot

/**
 * Shell key bindings. `Mod` is Super **or** Alt; Ctrl disables every binding.
 *
 * | Keys                          | Action                                   |
 * |-------------------------------|------------------------------------------|
 * | Mod+←↑→↓ / Mod+H J K L        | focus the neighbour in that direction    |
 * | Mod+Shift+←↑→↓ / H J K L      | move the focused window that way         |
 * | Mod+1…6                       | switch to workspace N                    |
 * | Mod+Shift+1…6                 | send the focused window to workspace N   |
 * | Mod+Space / Mod+Shift+N        | raise/take down the launcher in the layout |
 * | Mod+W / Mod+Tab               | toggle the window list / top drawer      |
 * | Mod+Escape                    | close drawers                            |
 * | Mod+, / Mod+.                 | previous / next layout                   |
 * | Mod+F / Mod+M / Mod+N / Mod+Q | fullscreen / maximize / minimize / close |
 *
 * A matched binding is consumed even when its action is a no-op, so a key
 * never reaches the client only some of the time.
 */
internal class ShellKeybinds(
    private val wm: WindowManagerState,
    private val windows: () -> List<WindowSlot>,
    private val toggleDrawer: (ActiveDrawer) -> Unit,
    private val launcher: () -> Unit,
    private val closeDrawers: () -> Unit,
) {
    fun handle(event: KeyEvent): Boolean {
        if (event.type != KeyEventType.KeyDown) return false
        if (!(event.isMetaPressed || event.isAltPressed) || event.isCtrlPressed) return false
        val shift = event.isShiftPressed
        direction(event.key)?.let { direction ->
            val current = focused()
            if (shift) {
                current?.let { wm.moveWindowDirection(it.id, direction) }
            } else {
                focus(wm.neighborInDirection(current?.id, direction))
            }
            return true
        }
        workspaceIndex(event.key)?.let { index ->
            if (shift) focused()?.let { wm.moveToWorkspaceIndex(it.id, index) } else wm.activateWorkspaceIndex(index)
            return true
        }
        if (shift) {
            if (event.key == Key.N) {
                launcher()
                return true
            }
            return false
        }
        when (event.key) {
            Key.Spacebar -> launcher()
            Key.W -> toggleDrawer(ActiveDrawer.Left)
            Key.Tab -> toggleDrawer(ActiveDrawer.Top)
            Key.Escape -> closeDrawers()
            Key.Comma -> cycleLayout(-1)
            Key.Period -> cycleLayout(1)
            Key.F -> focused()?.let { wm.setFullscreen(it.id, wm.fullscreenWindow != it.id) }
            Key.M -> focused()?.let { wm.setMaximized(it.id, wm.maximizedWindow != it.id) }
            Key.N -> focused()?.let { wm.minimize(it.id) }
            Key.Q -> focused()?.requestClose()
            else -> return false
        }
        return true
    }

    private fun focus(id: WindowId?) {
        if (id == null) return
        windows().firstOrNull { it.id == id && it.isAlive && it.isMapped }?.requestFocus()
    }

    /** Native keyboard focus, restricted to the active workspace's visible windows. */
    private fun focused(): WindowSlot? {
        val visible = wm.activeWindows()
        return windows().firstOrNull { it.isFocused && it.isAlive && it.isMapped && it.id in visible }
    }

    private fun cycleLayout(step: Int) {
        val kinds = LayoutKind.entries
        val next = (wm.layout.kind.ordinal + step).mod(kinds.size)
        wm.selectLayout(kinds[next])
    }

    private fun direction(key: Key): Direction? = when (key) {
        Key.DirectionLeft, Key.H -> Direction.Left
        Key.DirectionRight, Key.L -> Direction.Right
        Key.DirectionUp, Key.K -> Direction.Up
        Key.DirectionDown, Key.J -> Direction.Down
        else -> null
    }

    private fun workspaceIndex(key: Key): Int? = when (key) {
        Key.One -> 0
        Key.Two -> 1
        Key.Three -> 2
        Key.Four -> 3
        Key.Five -> 4
        Key.Six -> 5
        else -> null
    }
}
