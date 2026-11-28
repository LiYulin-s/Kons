package uk.yurin.kons.shell.runtime

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import uk.yurin.kons.inputmethod.InputMethodErrorCode
import uk.yurin.kons.inputmethod.InputMethodResult
import uk.yurin.kons.scope.Applications
import uk.yurin.kons.scope.ClipboardControls
import uk.yurin.kons.scope.DisplayEffects
import uk.yurin.kons.scope.InputMethodCatalog
import uk.yurin.kons.scope.InputMethodSessionState
import uk.yurin.kons.scope.InputMethods
import uk.yurin.kons.scope.MediaControls
import uk.yurin.kons.scope.Notifications
import uk.yurin.kons.scope.ScreenCapture
import uk.yurin.kons.scope.ShellChrome
import uk.yurin.kons.scope.ShellScope
import uk.yurin.kons.scope.Shortcuts
import uk.yurin.kons.scope.SystemControls
import uk.yurin.kons.scope.WindowManagement
import uk.yurin.kons.shell.chrome.ShellNavigationState
import uk.yurin.kons.shell.inputmethod.ShellInputMethodHost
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
    override val inputMethod: InputMethods,
    override val media: MediaControls,
    override val system: SystemControls,
    override val clipboard: ClipboardControls,
) : ShellScope

@Composable
internal fun rememberShellScope(
    session: ShellSession,
    actions: ShellActions,
    navigation: ShellNavigationState,
    keybinds: ShellKeybinds,
    inputMethod: ShellInputMethodHost,
): ShellScope = remember(session, actions, navigation, keybinds, inputMethod) {
    ShellScopeImpl(
        coroutineScope = session.scope,
        wm = WindowManagementImpl(session.wm, { session.windows }, navigation::closePanels),
        applications = ApplicationsImpl(session.applications, actions::launch),
        notifications = session.notifications,
        screenCapture = session.screenCapture,
        displayEffects = session.displayEffects,
        chrome = ShellChromeImpl(
            onToggleLauncher = actions::toggleLauncher,
            onClosePanels = navigation::closePanels,
            onToggleAppletPopover = { appletId ->
                val spec = session.applets.topbarApplets.firstOrNull { it.id == appletId }
                if (spec != null) {
                    navigation.selectTopbarApplet(if (navigation.selectedTopbarApplet == spec) null else spec)
                }
            },
        ),
        shortcuts = keybinds.host,
        inputMethod = SessionInputMethodControls(session, inputMethod),
        media = session.media,
        system = session.system,
        clipboard = session.clipboard,
    )
}

/**
 * The session's input method capability for SDK components: projects engine
 * transport state into lightweight SDK summaries without leaking `:ime`
 * internals into `:kons-api`, and routes panel toggling through the shell host.
 */
private class SessionInputMethodControls(
    private val session: ShellSession,
    private val host: ShellInputMethodHost,
) : InputMethods {
    override val state: StateFlow<InputMethodSessionState> get() = host.sdkState
    override val methods: StateFlow<InputMethodCatalog> get() = host.sdkMethods

    override suspend fun select(id: String): String? = session.inputMethod.setCurrent(id).toErrorMessage()
    override suspend fun next(): String? = session.inputMethod.next().toErrorMessage()
    override suspend fun toggle(): String? = session.inputMethod.toggle().toErrorMessage()
    override fun togglePanel() = host.toggle()
}

private fun InputMethodResult.toErrorMessage(): String? = when (this) {
    is InputMethodResult.Success -> null
    is InputMethodResult.Failure -> error.message.takeIf { error.code != InputMethodErrorCode.StaleContext }
}
