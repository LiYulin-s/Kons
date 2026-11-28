package uk.yurin.kons.shell.runtime.capabilities

import uk.yurin.kons.scope.ShellChrome

internal class ShellChromeImpl(
    private val onToggleLauncher: () -> Unit,
    private val onClosePanels: () -> Unit,
    private val onToggleAppletPopover: (String) -> Unit = {},
) : ShellChrome {
    override fun toggleLauncher() = onToggleLauncher()
    override fun closePanels() = onClosePanels()
    override fun toggleAppletPopover(appletId: String) = onToggleAppletPopover(appletId)
}
