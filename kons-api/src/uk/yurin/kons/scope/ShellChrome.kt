package uk.yurin.kons.scope

import androidx.compose.runtime.Stable

@Stable
interface ShellChrome {
    fun toggleLauncher()
    /** Closes drawers, popovers and shortcut panels without changing display effects. */
    fun closePanels()
}
