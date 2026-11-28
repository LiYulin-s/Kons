package uk.yurin.kons.scope

import androidx.compose.runtime.Stable

@Stable
interface ShellChrome {
    fun toggleLauncher()
    /** Closes drawers, popovers and shortcut panels without changing display effects. */
    fun closePanels()
    /** Toggles the top-bar popover for the registered applet with [appletId], if enabled. */
    fun toggleAppletPopover(appletId: String) {}
}
