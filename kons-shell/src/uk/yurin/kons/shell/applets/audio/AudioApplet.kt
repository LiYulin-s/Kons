// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell.applets.audio

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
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
import uk.yurin.kons.resources.ic_bluetooth
import uk.yurin.kons.resources.ic_check
import uk.yurin.kons.resources.ic_headphones
import uk.yurin.kons.resources.ic_mic
import uk.yurin.kons.resources.ic_mic_off
import uk.yurin.kons.resources.ic_speaker
import uk.yurin.kons.resources.ic_volume_down
import uk.yurin.kons.resources.ic_volume_off
import uk.yurin.kons.resources.ic_volume_up
import uk.yurin.kons.scope.AudioControls
import uk.yurin.kons.scope.AudioDeviceFormFactor
import uk.yurin.kons.scope.AudioDeviceSummary
import uk.yurin.kons.scope.AudioState
import uk.yurin.kons.shell.ui.QuickSliderTile
import uk.yurin.kons.shell.ui.SingleChoiceRadioList
import uk.yurin.kons.shell.ui.SingleChoiceSegmentedSelector
import uk.yurin.kons.shell.ui.SectionTitle
import uk.yurin.kons.shell.ui.ShellIcon
import uk.yurin.kons.shell.ui.TooltipIconButton
import uk.yurin.kons.shell.ui.keyboardScrollable

/** Provided from Settings -> Sound to control 100% vs 150% volume cap in Audio controls. */
internal val LocalAudioAllowOverdrive = compositionLocalOf { false }

private fun outputVolumeIcon(state: AudioState): DrawableResource = when {
    state.outputMuted || state.outputVolume <= 0.005f -> Res.drawable.ic_volume_off
    state.outputVolume < 0.5f -> Res.drawable.ic_volume_down
    else -> Res.drawable.ic_volume_up
}

internal fun audioDeviceIcon(device: AudioDeviceSummary, isInput: Boolean): DrawableResource = when (device.formFactor) {
    AudioDeviceFormFactor.Headphones,
    AudioDeviceFormFactor.Headset,
    AudioDeviceFormFactor.HandsFree,
    -> Res.drawable.ic_headphones
    AudioDeviceFormFactor.Microphone -> Res.drawable.ic_mic
    else -> if (device.isBluetooth) Res.drawable.ic_headphones else if (isInput) Res.drawable.ic_mic else Res.drawable.ic_speaker
}

internal val AudioApplet: AppletSpec<Unit> = applet(
    label = "Audio",
    id = "audio",
) {
    defaultPlacement(inTopbar = true, inDrawer = true)
    popoverSize(width = 320.dp, height = 400.dp, wrapHeight = true)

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
            val maxVolume = if (LocalAudioAllowOverdrive.current) 1.5f else 1.0f
            val pct = (state.outputVolume * 100f).roundToInt()
            QuickSliderTile(
                icon = { ShellIcon(outputVolumeIcon(state), null) },
                onToggle = { coroutineScope.launch { system.audio.toggleOutputMute() } },
                toggleDescription = if (state.outputMuted) "Unmute output" else "Mute output",
                sliderValue = state.outputVolume.coerceIn(0f, maxVolume),
                onSliderValueChange = { vol -> coroutineScope.launch { system.audio.setOutputVolume(vol) } },
                sliderRange = 0f..maxVolume,
                sliderDescription = "Output volume",
                valueLabel = if (state.available) "$pct%" else null,
                checked = state.available && !state.outputMuted,
                enabled = state.available,
                expanded = expanded,
                onExpand = ::toggleExpanded,
                expandLabel = "Audio devices",
                modifier = modifier,
            )
        }
    }

    full { _, modifier ->
        val state by system.audio.state.collectAsState()
        AudioFullPanel(
            state = state,
            controls = system.audio,
            maxOutputVolume = if (LocalAudioAllowOverdrive.current) 1.5f else 1.0f,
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AudioFullPanel(
    state: AudioState,
    controls: AudioControls,
    maxOutputVolume: Float,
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
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (!state.available) {
            Text(
                text = "Audio unavailable",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return
        }

        // Output section card
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SectionTitle("Output")
                    Text(
                        text = if (state.outputMuted) "Muted" else "${(state.outputVolume * 100f).roundToInt()}%",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TooltipIconButton(
                        icon = outputVolumeIcon(state),
                        label = if (state.outputMuted) "Unmute output" else "Mute output",
                        onClick = { onAction { controls.toggleOutputMute() } },
                    )
                    Slider(
                        value = state.outputVolume.coerceIn(0f, maxOutputVolume),
                        onValueChange = { vol -> onAction { controls.setOutputVolume(vol) } },
                        valueRange = 0f..maxOutputVolume,
                        modifier = Modifier.weight(1f).semantics { contentDescription = "Output volume" },
                    )
                }
                state.sinks.forEach { sink ->
                    AudioDeviceRow(
                        device = sink,
                        icon = audioDeviceIcon(sink, isInput = false),
                        onSelect = { onAction { controls.setDefaultSink(sink.id) } },
                    )
                }
            }
        }

        // Connected Bluetooth cards whose profile is off or switchable (A2DP / HFP)
        val bluetoothCards = state.cards.filter { card ->
            card.isBluetooth && card.profiles.count { it.available && it.name != "off" } > 0
        }
        if (bluetoothCards.isNotEmpty()) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SectionTitle("Bluetooth profile")
                    bluetoothCards.forEach { card ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            ShellIcon(Res.drawable.ic_bluetooth, null, Modifier.size(15.dp))
                            Text(
                                text = card.description,
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        val availableProfiles = card.profiles.filter { it.available }
                        if (availableProfiles.size <= 3) {
                            SingleChoiceSegmentedSelector(
                                options = availableProfiles,
                                selected = availableProfiles.firstOrNull { it.index == card.activeProfileIndex },
                                onSelect = { profile -> onAction { controls.setCardProfile(card.id, profile.index) } },
                                label = { profile -> shortProfileLabel(profile.name, profile.description) },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            SingleChoiceRadioList(
                                options = availableProfiles,
                                selected = availableProfiles.firstOrNull { it.index == card.activeProfileIndex },
                                onSelect = { profile -> onAction { controls.setCardProfile(card.id, profile.index) } },
                                label = { profile -> shortProfileLabel(profile.name, profile.description) },
                            )
                        }
                    }
                }
            }
        }

        // Input section card
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SectionTitle("Input")
                    Text(
                        text = if (state.inputMuted) "Muted" else "${(state.inputVolume * 100f).roundToInt()}%",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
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
                state.sources.forEach { source ->
                    AudioDeviceRow(
                        device = source,
                        icon = audioDeviceIcon(source, isInput = true),
                        onSelect = { onAction { controls.setDefaultSource(source.id) } },
                    )
                }
            }
        }
    }
}

private fun shortProfileLabel(name: String, description: String): String = when {
    name == "off" -> "Off"
    name.startsWith("a2dp-sink") -> description.substringBefore("(").trim().ifEmpty { "High fidelity" }
    name.startsWith("headset-head-unit") -> "Headset (Mic)"
    else -> description.take(24)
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
        MaterialTheme.colorScheme.surfaceContainer
    }
    val content = if (device.isDefault) {
        MaterialTheme.colorScheme.onSecondaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val shape = MaterialTheme.shapes.small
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
                .heightIn(min = 40.dp)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ShellIcon(icon, null, Modifier.size(18.dp))
            Text(
                text = device.description,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (device.isDefault) {
                ShellIcon(Res.drawable.ic_check, "Selected", Modifier.size(16.dp))
            }
        }
    }
}
