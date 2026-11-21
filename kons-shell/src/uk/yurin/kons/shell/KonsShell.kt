package uk.yurin.kons.shell

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalFocusManager
import uk.yurin.kons.shell.chrome.rememberShellNavigation
import uk.yurin.kons.shell.presentation.ShellScene
import uk.yurin.kons.shell.inputmethod.rememberShellInputMethodHost
import uk.yurin.kons.shell.preview.ShellPreview
import uk.yurin.kons.shell.runtime.ShellBindings
import uk.yurin.kons.shell.runtime.ShellSession
import uk.yurin.kons.shell.runtime.rememberShellActions
import uk.yurin.kons.shell.runtime.rememberShellKeybinds
import uk.yurin.kons.shell.runtime.rememberShellScope
import uk.yurin.kons.shell.runtime.rememberShellSession

@Composable
internal fun KonsShell(preview: ShellPreview, session: ShellSession = rememberShellSession()) {
    val navigation = rememberShellNavigation(preview, session.wm, session.drag)
    val actions = rememberShellActions(session, navigation, LocalFocusManager.current)
    val inputMethod = rememberShellInputMethodHost(session.inputMethod, session.scope)
    val keybinds = rememberShellKeybinds(session, actions, inputMethod)
    val scope = rememberShellScope(session, actions, navigation, keybinds, inputMethod)
    ShellBindings(session, navigation, actions, keybinds, inputMethod, scope)
    ShellScene(preview, session, navigation, actions, keybinds, inputMethod, scope)
}
