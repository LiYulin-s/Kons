package uk.yurin.kons

import uk.yurin.kons.runtime.runCompose
import uk.yurin.kons.shell.ShellPreview

fun main() = runCompose {
    App(ShellPreview.fromEnvironment())
}
