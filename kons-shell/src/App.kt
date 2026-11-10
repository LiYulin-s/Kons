package uk.yurin.kons

import androidx.compose.runtime.Composable
import uk.yurin.kons.shell.KonsShell
import uk.yurin.kons.shell.preview.ShellPreview

/** This is the application's shell, not a placement mode built into the compositor. */
@Composable
internal fun App(preview: ShellPreview = ShellPreview.None) {
    KonsShell(preview)
}
