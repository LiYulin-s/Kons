package uk.yurin.kons.shell.applets.brightness

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import uk.yurin.kons.scope.DisplayEffects
import uk.yurin.kons.shell.ui.SectionTitle
import uk.yurin.kons.shell.ui.SettingSwitch
import uk.yurin.kons.shell.ui.keyboardScrollable

@Composable
internal fun BrightnessPanel(
    effects: DisplayEffects,
    modifier: Modifier = Modifier,
) {
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    Column(
        modifier
            .fillMaxWidth()
            .keyboardScrollable(scrollState, scope)
            .verticalScroll(scrollState)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        BrightnessControls(effects)
    }
}

@Composable
internal fun BrightnessControls(
    effects: DisplayEffects,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SettingSwitch("Night light", effects.nightLight, onChange = effects::setNightLight)
        BrightnessSlider(effects)
    }
}

@Composable
internal fun BrightnessSlider(
    effects: DisplayEffects,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SectionTitle("Brightness")
            Text(
                text = "${(effects.brightness * 100f).roundToInt()}%",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Slider(
            value = effects.brightness,
            onValueChange = effects::setBrightness,
            valueRange = 0.35f..1f,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Brightness" },
        )
    }
}
