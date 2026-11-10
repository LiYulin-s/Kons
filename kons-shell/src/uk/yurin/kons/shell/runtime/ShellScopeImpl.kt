package uk.yurin.kons.shell.runtime

import androidx.compose.runtime.Stable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlinx.coroutines.CoroutineScope
import uk.yurin.kons.scope.Applications
import uk.yurin.kons.scope.DisplayEffects
import uk.yurin.kons.scope.Notifications
import uk.yurin.kons.scope.ScreenCapture
import uk.yurin.kons.scope.ShellChrome
import uk.yurin.kons.scope.ShellScope
import uk.yurin.kons.scope.Shortcuts
import uk.yurin.kons.scope.WindowManagement
import uk.yurin.kons.shell.chrome.ShellNavigationState
import uk.yurin.kons.shell.keybind.ShellKeybinds
import uk.yurin.kons.shell.runtime.capabilities.ApplicationsImpl
import uk.yurin.kons.shell.runtime.capabilities.ShellChromeImpl
import uk.yurin.kons.shell.runtime.capabilities.WindowManagementImpl

@Stable
internal class ShellScopeImpl(
    override val coroutineScope: CoroutineScope,
    override val wm: WindowManagement,
    override val applications: Applications,
    override val notifications: Notifications,
    override val screenCapture: ScreenCapture,
    override val displayEffects: DisplayEffects,
    override val chrome: ShellChrome,
    override val shortcuts: Shortcuts,
) : ShellScope

@Composable
internal fun rememberShellScope(
    session: ShellSession,
    actions: ShellActions,
    navigation: ShellNavigationState,
    keybinds: ShellKeybinds,
): ShellScope = remember(session, actions, navigation, keybinds) {
    ShellScopeImpl(
        coroutineScope = session.scope,
        wm = WindowManagementImpl(session.wm, { session.windows }, navigation::closePanels),
        applications = ApplicationsImpl(session.applications, actions::launch),
        notifications = session.notifications,
        screenCapture = session.screenCapture,
        displayEffects = session.displayEffects,
        chrome = ShellChromeImpl(actions::toggleLauncher, navigation::closePanels),
        shortcuts = keybinds.host,
    )
}
