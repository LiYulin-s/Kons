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
    /**
     * Session input method operations. Selection and the on-screen keyboard act
     * on the real session host; applets must preserve the focused editor.
     */
    val inputMethod: InputMethods
    /** Session MPRIS2 media player discovery and playback controls. */
    val media: MediaControls
    /** Host system controls (network, Bluetooth, audio, battery & power). */
    val system: SystemControls
    /** Session clipboard history and selection publishing controls. */
    val clipboard: ClipboardControls
}

val LocalShellScope = staticCompositionLocalOf<ShellScope> {
    error("ShellScope requires a host")
}
