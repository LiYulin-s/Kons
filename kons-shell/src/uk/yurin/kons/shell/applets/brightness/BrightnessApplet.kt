package uk.yurin.kons.shell.applets.brightness

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.applet.AppletTileSpan
import uk.yurin.kons.applet.applet
import uk.yurin.kons.keybind.BindingKey
import uk.yurin.kons.keybind.KeyChord
import uk.yurin.kons.keybind.modChords
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_brightness_6
import uk.yurin.kons.shell.ui.QuickControlTile
import uk.yurin.kons.shell.ui.ShellIcon

internal val BrightnessApplet: AppletSpec<Unit> = applet(
    label = "Brightness",
    id = "uk.yurin.kons.shell.BrightnessState",
) {
    compact { _, modifier ->
        ShellIcon(Res.drawable.ic_brightness_6, null, modifier)
    }

    tile(span = AppletTileSpan.Full) { _, modifier, onExpand ->
        val effects = displayEffects
        Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            QuickControlTile(
                label = "Night light",
                icon = { ShellIcon(Res.drawable.ic_brightness_6, null) },
                onClick = { effects.setNightLight(!effects.nightLight) },
                modifier = Modifier.fillMaxWidth(),
                checked = effects.nightLight,
                onExpand = onExpand,
                expandLabel = "Expand Brightness",
            )
            BrightnessSlider(effects, Modifier.fillMaxWidth())
        }
    }

    full { _, modifier ->
        BrightnessPanel(displayEffects, modifier)
    }

    keybinds {
        action(
            id = "up",
            label = "Increase brightness",
            defaultChords = listOf(KeyChord(BindingKey.BrightnessUp)),
        ) {
            displayEffects.setBrightness(displayEffects.brightness + 0.1f)
        }
        action(
            id = "down",
            label = "Decrease brightness",
            defaultChords = listOf(KeyChord(BindingKey.BrightnessDown)),
        ) {
            displayEffects.setBrightness(displayEffects.brightness - 0.1f)
        }
        action(
            id = "night_light",
            label = "Toggle night light",
            defaultChords = modChords(BindingKey.B),
        ) {
            displayEffects.setNightLight(!displayEffects.nightLight)
        }
    }
}
