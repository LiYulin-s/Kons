package uk.yurin.kons.shell.runtime

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalFocusManager
import kotlinx.coroutines.withTimeoutOrNull
import uk.yurin.kons.runtime.LocalWlroots
import uk.yurin.kons.runtime.runCompose
import uk.yurin.kons.shell.chrome.ActiveDrawer
import uk.yurin.kons.shell.chrome.rememberShellNavigation
import uk.yurin.kons.shell.inputmethod.rememberShellInputMethodHost
import uk.yurin.kons.shell.presentation.ShellScene
import uk.yurin.kons.shell.preview.ShellPreview
import uk.yurin.kons.shell.settings.SettingsRoute

/**
 * Runs a bounded headless compositor cycle that renders the core desktop shell,
 * drawers, notification shade, settings screens, and shortcut overlay, then
 * stops cleanly so OpenJDK's `-XX:AOTCacheOutput` can assemble the AOT cache.
 */
internal fun runAotTraining() {
    runCompose {
        val wlroots = LocalWlroots.current
        val session = rememberShellSession()
        val navigation = rememberShellNavigation(ShellPreview.None, session.wm, session.drag)
        val actions = rememberShellActions(session, navigation, LocalFocusManager.current)
        val inputMethod = rememberShellInputMethodHost(session.inputMethod, session.scope)
        val keybinds = rememberShellKeybinds(session, actions, inputMethod)
        val scope = rememberShellScope(session, actions, navigation, keybinds, inputMethod)
        ShellBindings(session, navigation, actions, keybinds, inputMethod, scope)
        ShellScene(ShellPreview.None, session, navigation, actions, keybinds, inputMethod, scope)

        LaunchedEffect(wlroots, navigation) {
            try {
                withTimeoutOrNull(15_000L) {
                    suspend fun renderFrames(count: Int = 2) {
                        repeat(count) {
                            wlroots.invalidateOutputs()
                            withFrameNanos { }
                        }
                    }

                    renderFrames(3)

                    navigation.openDrawer(ActiveDrawer.Left)
                    renderFrames(2)

                    navigation.openDrawer(ActiveDrawer.Top)
                    renderFrames(2)

                    navigation.openNotifications()
                    renderFrames(2)

                    navigation.expandNotificationControls()
                    renderFrames(2)

                    for (route in listOf(
                        SettingsRoute.Home,
                        SettingsRoute.Appearance,
                        SettingsRoute.Applets,
                        SettingsRoute.Credits,
                    )) {
                        navigation.settingsBackStack.add(route)
                        renderFrames(2)
                    }

                    navigation.shortcutSheetOpen = true
                    renderFrames(2)

                    navigation.closePanels()
                    renderFrames(2)
                }
            } finally {
                wlroots.requestStop()
            }
        }
    }
}
