package uk.yurin.kons.shell.applets

import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.shell.applets.audio.AudioApplet
import uk.yurin.kons.shell.applets.bluetooth.BluetoothApplet
import uk.yurin.kons.shell.applets.brightness.BrightnessApplet
import uk.yurin.kons.shell.applets.clipboard.ClipboardApplet
import uk.yurin.kons.shell.applets.clock.ClockCalendarApplet
import uk.yurin.kons.shell.applets.inputmethod.InputMethodApplet
import uk.yurin.kons.shell.applets.media.MediaApplet
import uk.yurin.kons.shell.applets.power.PowerApplet
import uk.yurin.kons.shell.applets.screenshot.ScreenshotApplet
import uk.yurin.kons.shell.applets.wifi.WifiApplet

internal val BuiltInApplets: List<AppletSpec<*>> = listOf(
    BrightnessApplet,
    ScreenshotApplet,
    PowerApplet,
    WifiApplet,
    BluetoothApplet,
    AudioApplet,
    InputMethodApplet,
    ClipboardApplet,
    MediaApplet,
    ClockCalendarApplet,
)
