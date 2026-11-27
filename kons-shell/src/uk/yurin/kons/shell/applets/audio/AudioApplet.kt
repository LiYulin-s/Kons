// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell.applets.audio

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.DrawableResource
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.applet.AppletTileSpan
import uk.yurin.kons.applet.applet
import uk.yurin.kons.keybind.BindingKey
import uk.yurin.kons.keybind.KeyChord
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_check
import uk.yurin.kons.resources.ic_mic
import uk.yurin.kons.resources.ic_mic_off
import uk.yurin.kons.resources.ic_speaker
import uk.yurin.kons.resources.ic_volume_down
import uk.yurin.kons.resources.ic_volume_off
import uk.yurin.kons.resources.ic_volume_up
import uk.yurin.kons.scope.AudioControls
import uk.yurin.kons.scope.AudioDeviceSummary
import uk.yurin.kons.scope.AudioState
import uk.yurin.kons.shell.ui.QuickSliderTile
import uk.yurin.kons.shell.ui.SectionTitle
import uk.yurin.kons.shell.ui.ShellIcon
import uk.yurin.kons.shell.ui.TooltipIconButton
import uk.yurin.kons.shell.ui.keyboardScrollable

private fun outputVolumeIcon(state: AudioState): DrawableResource = when {
    state.outputMuted || state.outputVolume <= 0.005f -> Res.drawable.ic_volume_off
    state.outputVolume < 0.5f -> Res.drawable.ic_volume_down
    else -> Res.drawable.ic_volume_up
}

internal val AudioApplet: AppletSpec<Unit> = applet(
    label = "Audio",
    id = "audio",
) {
    defaultPlacement(inTopbar = true, inDrawer = true)
    popoverSize(width = 320.dp, height = 380.dp, wrapHeight = true)

    compact { _, modifier ->
        val state by system.audio.state.collectAsState()
        ShellIcon(outputVolumeIcon(state), null, modifier)
    }

    compactLabel { _ ->
        val state by system.audio.state.collectAsState()
        if (!state.available) "" else if (state.outputMuted) "Muted" else "${(state.outputVolume * 100f).roundToInt()}%"
    }

    grid { _ ->
        item(key = "audio", span = AppletTileSpan.Full) { modifier ->
            val state by system.audio.state.collectAsState()
            val pct = (state.outputVolume * 100f).roundToInt()
            QuickSliderTile(
                icon = { ShellIcon(outputVolumeIcon(state), null) },
                onToggle = { coroutineScope.launch { system.audio.toggleOutputMute() } },
                toggleDescription = if (state.outputMuted) "Unmute output" else "Mute output",
                sliderValue = state.outputVolume.coerceIn(0f, 1.5f),
                onSliderValueChange = { vol -> coroutineScope.launch { system.audio.setOutputVolume(vol) } },
                sliderRange = 0f..1.5f,
                sliderDescription = "Output volume",
                valueLabel = if (state.available) "$pct%" else null,
                checked = state.available && !state.outputMuted,
                enabled = state.available,
                expanded = expanded,
                onExpand = ::toggleExpanded,
                expandLabel = "Audio settings",
                modifier = modifier,
            )
        }
    }

    full { _, modifier ->
        val state by system.audio.state.collectAsState()
        AudioFullPanel(
            state = state,
            controls = system.audio,
            onAction = { block -> coroutineScope.launch { block() } },
            modifier = modifier,
        )
    }

    keybinds(group = "Audio") {
        action(
            id = "volume_up",
            label = "Increase volume",
            defaultChords = listOf(KeyChord(BindingKey.VolumeUp)),
        ) {
            system.audio.adjustOutputVolume(+0.05f)
        }
        action(
            id = "volume_down",
            label = "Decrease volume",
            defaultChords = listOf(KeyChord(BindingKey.VolumeDown)),
        ) {
            system.audio.adjustOutputVolume(-0.05f)
        }
        action(
            id = "volume_mute",
            label = "Toggle mute",
            defaultChords = listOf(KeyChord(BindingKey.VolumeMute)),
        ) {
            system.audio.toggleOutputMute()
        }
    }
}

@Composable
private fun AudioFullPanel(
    state: AudioState,
    controls: AudioControls,
    onAction: (suspend () -> String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    Column(
        modifier = modifier
            .fillMaxWidth()
            .keyboardScrollable(scrollState, scope)
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!state.available) {
            Text(
                text = state.errorMessage ?: "PipeWire audio is unavailable",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            return
        }

        SectionTitle("Output · ${(state.outputVolume * 100f).roundToInt()}%")
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TooltipIconButton(
                icon = outputVolumeIcon(state),
                label = if (state.outputMuted) "Unmute output" else "Mute output",
                onClick = { onAction { controls.toggleOutputMute() } },
            )
            Slider(
                value = state.outputVolume.coerceIn(0f, 1.5f),
                onValueChange = { vol -> onAction { controls.setOutputVolume(vol) } },
                valueRange = 0f..1.5f,
                modifier = Modifier.weight(1f).semantics { contentDescription = "Output volume" },
            )
        }

        if (state.sinks.isNotEmpty()) {
            SectionTitle("Output devices")
            state.sinks.forEach { sink ->
                AudioDeviceRow(
                    device = sink,
                    icon = Res.drawable.ic_speaker,
                    onSelect = { onAction { controls.setDefaultSink(sink.id) } },
                )
            }
        }

        SectionTitle("Input · ${(state.inputVolume * 100f).roundToInt()}%")
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TooltipIconButton(
                icon = if (state.inputMuted) Res.drawable.ic_mic_off else Res.drawable.ic_mic,
                label = if (state.inputMuted) "Unmute microphone" else "Mute microphone",
                onClick = { onAction { controls.setInputMuted(!state.inputMuted) } },
            )
            Slider(
                value = state.inputVolume.coerceIn(0f, 1.0f),
                onValueChange = { vol -> onAction { controls.setInputVolume(vol) } },
                valueRange = 0f..1.0f,
                modifier = Modifier.weight(1f).semantics { contentDescription = "Input volume" },
            )
        }

        if (state.sources.isNotEmpty()) {
            SectionTitle("Input devices")
            state.sources.forEach { source ->
                AudioDeviceRow(
                    device = source,
                    icon = Res.drawable.ic_mic,
                    onSelect = { onAction { controls.setDefaultSource(source.id) } },
                )
            }
        }
    }
}

@Composable
private fun AudioDeviceRow(
    device: AudioDeviceSummary,
    icon: DrawableResource,
    onSelect: () -> Unit,
) {
    val container = if (device.isDefault) {
        MaterialTheme.colorScheme.secondaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val content = if (device.isDefault) {
        MaterialTheme.colorScheme.onSecondaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val shape = MaterialTheme.shapes.medium
    Surface(
        shape = shape,
        color = container,
        contentColor = content,
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable(onClick = onSelect),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ShellIcon(icon, null, Modifier.size(18.dp))
            Text(
                text = device.description,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (device.isDefault) {
                ShellIcon(Res.drawable.ic_check, "Selected", Modifier.size(18.dp))
            }
        }
    }
}
