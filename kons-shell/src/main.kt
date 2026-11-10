package uk.yurin.kons

import uk.yurin.kons.runtime.runCompose
import uk.yurin.kons.shell.preview.ShellPreview

fun main() = runCompose {
    App(ShellPreview.fromEnvironment())
}
