package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_brightness_6

/** Compact rendering for the topbar; the chip supplies the label. */
@Composable
internal fun Applet.CompactView(modifier: Modifier = Modifier) {
    when (this) {
        is Applet.Brightness -> ShellIcon(Res.drawable.ic_brightness_6, null, modifier)
    }
}

/** Full rendering, used by the applet drawer section and by a layout slot. */
@Composable
internal fun Applet.FullView(onChange: (Applet) -> Unit, modifier: Modifier = Modifier) {
    when (this) {
        is Applet.Brightness -> BrightnessPanel(this, { onChange(it) }, modifier)
    }
}

@Composable
internal fun BrightnessPanel(
    state: Applet.Brightness,
    onChange: (Applet.Brightness) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SettingSwitch("Night light", state.nightLight) { onChange(state.copy(nightLight = it)) }
        SectionTitle("Brightness")
        Slider(
            value = state.level,
            onValueChange = { onChange(state.copy(level = it.coerceIn(0.35f, 1f))) },
            valueRange = 0.35f..1f,
        )
        Text(
            "Applets apply local visual effects; they do not fake hardware switches.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun SettingSwitch(
    label: String,
    checked: Boolean,
    modifier: Modifier = Modifier,
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
