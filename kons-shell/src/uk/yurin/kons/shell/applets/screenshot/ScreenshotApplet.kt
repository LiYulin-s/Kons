package uk.yurin.kons.shell.applets.screenshot

import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.launch
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.applet.AppletTileSpan
import uk.yurin.kons.applet.applet
import uk.yurin.kons.keybind.BindingKey
import uk.yurin.kons.keybind.KeyChord
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_photo_camera
import uk.yurin.kons.shell.ui.QuickControlTile
import uk.yurin.kons.shell.ui.ShellIcon

internal val ScreenshotApplet: AppletSpec<ScreenshotPreferences> = applet(
    label = "Screenshot",
    defaultPreferences = { ScreenshotPreferences() },
    id = "uk.yurin.kons.shell.ScreenshotState",
) {
    compact { _, modifier ->
        ShellIcon(Res.drawable.ic_photo_camera, null, modifier)
    }

    tile(span = AppletTileSpan.Half) { preferences, modifier, onExpand ->
        val capture = screenCapture
        QuickControlTile(
            label = if (capture.isCapturing) "Capturing…" else "Capture screen",
            icon = { ShellIcon(Res.drawable.ic_photo_camera, null) },
            onClick = {
                coroutineScope.launch {
                    capture.capture(notify = preferences.value.notifyOnCapture)
                }
            },
            modifier = modifier.testTag("capture-screen-tile"),
            enabled = !capture.isCapturing,
            emphasized = true,
            onExpand = onExpand,
            expandLabel = "Expand Screenshot",
        )
    }

    full { preferences, modifier ->
        ScreenshotPanel(preferences, this, modifier)
    }

    configurator { preferences, modifier ->
        ScreenshotPreferenceControls(preferences, modifier)
    }

    keybinds { preferences ->
        action(
            id = "capture",
            label = "Capture screenshot",
            defaultChords = listOf(KeyChord(BindingKey.PrintScreen)),
        ) {
            screenCapture.capture(notify = preferences.value.notifyOnCapture)
        }
    }
}
