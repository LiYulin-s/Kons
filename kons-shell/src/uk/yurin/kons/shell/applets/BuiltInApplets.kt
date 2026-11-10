package uk.yurin.kons.shell.applets

import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.shell.applets.brightness.BrightnessApplet
import uk.yurin.kons.shell.applets.screenshot.ScreenshotApplet

internal val BuiltInApplets: List<AppletSpec<*>> = listOf(
    BrightnessApplet,
    ScreenshotApplet,
)
