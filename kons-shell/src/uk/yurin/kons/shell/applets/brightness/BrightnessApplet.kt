package uk.yurin.kons.shell.applets.brightness

import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.applet.AppletTileSpan
import uk.yurin.kons.applet.applet
import uk.yurin.kons.keybind.BindingKey
import uk.yurin.kons.keybind.KeyChord
import uk.yurin.kons.keybind.modChords
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_brightness_6
import uk.yurin.kons.shell.ui.QuickSliderTile
import uk.yurin.kons.shell.ui.ShellIcon

internal val BrightnessApplet: AppletSpec<Unit> = applet(
    label = "Brightness",
    id = "uk.yurin.kons.shell.BrightnessState",
) {
    popoverSize(width = 280.dp, height = 240.dp, wrapHeight = true)

    compact { _, modifier ->
        ShellIcon(Res.drawable.ic_brightness_6, null, modifier)
    }

    compactLabel { _ ->
        val pct = (displayEffects.brightness * 100f).roundToInt()
        if (pct < 100) "$pct%" else ""
    }

    grid { _ ->
        item(key = "brightness", span = AppletTileSpan.Full) { modifier ->
            val effects = displayEffects
            QuickSliderTile(
                icon = { ShellIcon(Res.drawable.ic_brightness_6, null) },
                onToggle = { effects.setNightLight(!effects.nightLight) },
                toggleDescription = "Night light",
                toggleLabel = "Night light",
                valueLabel = "${(effects.brightness * 100f).roundToInt()}%",
                sliderValue = effects.brightness,
                onSliderValueChange = effects::setBrightness,
                sliderRange = 0.35f..1f,
                sliderDescription = "Brightness",
                checked = effects.nightLight,
                expanded = expanded,
                onExpand = ::toggleExpanded,
                expandLabel = "Expand Brightness",
                modifier = modifier,
            )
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
