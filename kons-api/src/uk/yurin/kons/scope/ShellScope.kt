package uk.yurin.kons.scope

import androidx.compose.runtime.Stable
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CoroutineScope

@Stable
interface ShellScope {
    val coroutineScope: CoroutineScope
    val wm: WindowManagement
    val applications: Applications
    val notifications: Notifications
    val screenCapture: ScreenCapture
    val displayEffects: DisplayEffects
    val chrome: ShellChrome
    val shortcuts: Shortcuts
}

val LocalShellScope = staticCompositionLocalOf<ShellScope> {
    error("ShellScope requires a host")
}
