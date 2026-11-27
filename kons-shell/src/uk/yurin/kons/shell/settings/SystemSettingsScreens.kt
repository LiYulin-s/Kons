package uk.yurin.kons.shell.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_bluetooth
import uk.yurin.kons.resources.ic_check
import uk.yurin.kons.resources.ic_lock
import uk.yurin.kons.resources.ic_mic
import uk.yurin.kons.resources.ic_mic_off
import uk.yurin.kons.resources.ic_volume_off
import uk.yurin.kons.resources.ic_volume_up
import uk.yurin.kons.runtime.LocalCompositorController
import uk.yurin.kons.scope.AudioDeviceSummary
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.shell.applets.audio.audioDeviceIcon
import uk.yurin.kons.shell.lock.LocalLockSession
import uk.yurin.kons.shell.ui.SectionTitle
import uk.yurin.kons.shell.ui.SettingSwitch
import uk.yurin.kons.shell.ui.ShellIcon
import uk.yurin.kons.shell.ui.TooltipIconButton
import uk.yurin.kons.shell.ui.keyboardScrollable
import uk.yurin.wlroots.InputDeviceType
import uk.yurin.wlroots.OutputId
import uk.yurin.wlroots.OutputState

private val ScalePresets = listOf(1.0f, 1.25f, 1.5f, 1.75f, 2.0f, 2.5f, 3.0f)

private val TransformOptions = listOf(
    0 to "0°",
    1 to "90°",
    2 to "180°",
    3 to "270°",
)

private data class PendingDisplayRevert(
    val outputId: OutputId,
    val configKey: String,
    val previous: DisplayOutputPreference,
    val applied: DisplayOutputPreference,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsDisplaysScreen(
    settings: SettingsState,
    onSettingsChange: (SettingsState) -> Unit,
    modifier: Modifier = Modifier,
) {
    val controller = LocalCompositorController.current
    val outputs = controller?.outputs?.collectAsState()?.value.orEmpty()
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()

    var pendingRevert by remember { mutableStateOf<PendingDisplayRevert?>(null) }
    var revertCountdown by remember { mutableIntStateOf(15) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    fun applyOutput(output: OutputState, next: DisplayOutputPreference, allowRevert: Boolean = true) {
        errorMessage = null
        val prev = settings.displays.outputs[output.configKey] ?: DisplayOutputPreference(
            scale = output.scale,
            modeWidth = output.pixelWidth,
            modeHeight = output.pixelHeight,
            modeRefreshMHz = output.refreshMHz.takeIf { it > 0 },
            transform = output.transform,
            enabled = output.enabled,
        )
        val result = controller?.applyOutputConfig(output.id, next.toOutputConfigRequest())
        if (result != null && result.isFailure) {
            errorMessage = result.exceptionOrNull()?.message ?: "Unable to apply display configuration"
            return
        }
        onSettingsChange(
            settings.copy(
                displays = settings.displays.copy(
                    outputs = settings.displays.outputs + (output.configKey to next),
                ),
            ),
        )
        if (allowRevert && controller != null) {
            pendingRevert = PendingDisplayRevert(output.id, output.configKey, prev, next)
            revertCountdown = 15
        }
    }

    LaunchedEffect(pendingRevert) {
        val current = pendingRevert ?: return@LaunchedEffect
        for (sec in 15 downTo 1) {
            revertCountdown = sec
            delay(1_000L)
        }
        // Revert automatically if not confirmed within 15 seconds.
        controller?.applyOutputConfig(current.outputId, current.previous.toOutputConfigRequest())
        onSettingsChange(
            settings.copy(
                displays = settings.displays.copy(
                    outputs = settings.displays.outputs + (current.configKey to current.previous),
                ),
            ),
        )
        pendingRevert = null
    }

    Column(
        modifier = modifier
            .keyboardScrollable(scrollState, scope)
            .verticalScroll(scrollState)
            .padding(16.dp)
            .testTag("settings-displays-screen"),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        pendingRevert?.let { revert ->
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.fillMaxWidth().testTag("display-revert-banner"),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Keep display changes? Reverting in ${revertCountdown}s",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                controller?.applyOutputConfig(revert.outputId, revert.previous.toOutputConfigRequest())
                                onSettingsChange(
                                    settings.copy(
                                        displays = settings.displays.copy(
                                            outputs = settings.displays.outputs + (revert.configKey to revert.previous),
                                        ),
                                    ),
                                )
                                pendingRevert = null
                            },
                        ) {
                            Text("Revert")
                        }
                        Button(onClick = { pendingRevert = null }) {
                            Text("Keep changes")
                        }
                    }
                }
            }
        }

        errorMessage?.let { err ->
            Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }

        if (outputs.isEmpty()) {
            SettingsCardGroup {
                Text(
                    text = "No displays detected",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }
            return
        }

        val enabledCount = outputs.count { it.state.value.enabled }
        outputs.forEach { output ->
            val outState by output.state.collectAsState()
            val saved = settings.displays.outputs[outState.configKey] ?: DisplayOutputPreference(
                scale = outState.scale,
                modeWidth = outState.pixelWidth,
                modeHeight = outState.pixelHeight,
                modeRefreshMHz = outState.refreshMHz.takeIf { it > 0 },
                transform = outState.transform,
                enabled = outState.enabled,
            )

            SectionTitle(outState.description)
            SettingsCardGroup {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    val hzText = if (outState.refreshMHz > 0) {
                        String.format(Locale.US, " · %.0f Hz", outState.refreshMHz / 1000.0)
                    } else {
                        ""
                    }
                    Text(
                        text = "${outState.name} · ${outState.pixelWidth}×${outState.pixelHeight}$hzText (logical ${outState.bounds.width}×${outState.bounds.height})",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    if (outputs.size > 1) {
                        SettingSwitch(
                            label = "Enabled",
                            checked = outState.enabled,
                            enabled = !outState.enabled || enabledCount > 1,
                        ) { enabled ->
                            applyOutput(outState, saved.copy(enabled = enabled))
                        }
                    }

                    if (outState.enabled) {
                        // HiDPI scale selector
                        Text("Scale", style = MaterialTheme.typography.labelLarge)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            ScalePresets.forEach { preset ->
                                val selected = abs(outState.scale - preset) < 0.02f
                                FilterChip(
                                    selected = selected,
                                    onClick = { applyOutput(outState, saved.copy(scale = preset)) },
                                    label = { Text("${(preset * 100f).roundToInt()}%") },
                                )
                            }
                        }

                        // Resolution / refresh mode selector
                        if (outState.modes.isNotEmpty()) {
                            Text("Resolution", style = MaterialTheme.typography.labelLarge)
                            val distinctModes = outState.modes
                                .sortedWith(compareByDescending<uk.yurin.wlroots.OutputMode> { it.width * it.height }
                                    .thenByDescending { it.refreshMHz })
                                .distinctBy { Triple(it.width, it.height, (it.refreshMHz / 1000.0).roundToInt()) }
                                .take(10)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                distinctModes.forEach { mode ->
                                    val isCurrent = mode.width == outState.pixelWidth &&
                                        mode.height == outState.pixelHeight &&
                                        (outState.refreshMHz == 0 || abs(mode.refreshMHz - outState.refreshMHz) < 1000)
                                    val hz = (mode.refreshMHz / 1000.0).roundToInt()
                                    val modeLabel = if (hz > 0) "${mode.width}×${mode.height} @ ${hz}Hz" else "${mode.width}×${mode.height}"
                                    FilterChip(
                                        selected = isCurrent,
                                        onClick = {
                                            applyOutput(
                                                outState,
                                                saved.copy(
                                                    modeWidth = mode.width,
                                                    modeHeight = mode.height,
                                                    modeRefreshMHz = mode.refreshMHz,
                                                ),
                                            )
                                        },
                                        label = { Text(modeLabel) },
                                    )
                                }
                            }
                        }

                        // Rotation selector
                        Text("Rotation", style = MaterialTheme.typography.labelLarge)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            TransformOptions.forEach { (transformVal, label) ->
                                FilterChip(
                                    selected = outState.transform == transformVal,
                                    onClick = { applyOutput(outState, saved.copy(transform = transformVal)) },
                                    label = { Text(label) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsSoundScreen(
    settings: SettingsState,
    onSettingsChange: (SettingsState) -> Unit,
    modifier: Modifier = Modifier,
) {
    val shellScope = LocalShellScope.current
    val audio = shellScope.system.audio
    val state by audio.state.collectAsState()
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    val maxVolume = if (settings.audio.allowOverdrive) 1.5f else 1.0f

    Column(
        modifier = modifier
            .keyboardScrollable(scrollState, scope)
            .verticalScroll(scrollState)
            .padding(16.dp)
            .testTag("settings-sound-screen"),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (!state.available) {
            SettingsCardGroup {
                Text(
                    text = "Audio unavailable",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }
            return
        }

        SectionTitle("Output")
        SettingsCardGroup {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TooltipIconButton(
                        icon = if (state.outputMuted) Res.drawable.ic_volume_off else Res.drawable.ic_volume_up,
                        label = if (state.outputMuted) "Unmute" else "Mute",
                        onClick = { scope.launch { audio.toggleOutputMute() } },
                    )
                    Slider(
                        value = state.outputVolume.coerceIn(0f, maxVolume),
                        onValueChange = { vol -> scope.launch { audio.setOutputVolume(vol) } },
                        valueRange = 0f..maxVolume,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "${(state.outputVolume * 100f).roundToInt()}%",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val visibleSinks = if (settings.audio.showUnavailablePorts) {
                    state.sinks + state.unavailableSinks
                } else {
                    state.sinks
                }
                visibleSinks.forEach { sink ->
                    SoundDeviceOptionRow(
                        device = sink,
                        isInput = false,
                        onSelect = { scope.launch { audio.setDefaultSink(sink.id) } },
                    )
                }
            }
        }

        SectionTitle("Input")
        SettingsCardGroup {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TooltipIconButton(
                        icon = if (state.inputMuted) Res.drawable.ic_mic_off else Res.drawable.ic_mic,
                        label = if (state.inputMuted) "Unmute microphone" else "Mute microphone",
                        onClick = { scope.launch { audio.setInputMuted(!state.inputMuted) } },
                    )
                    Slider(
                        value = state.inputVolume.coerceIn(0f, 1.0f),
                        onValueChange = { vol -> scope.launch { audio.setInputVolume(vol) } },
                        valueRange = 0f..1.0f,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "${(state.inputVolume * 100f).roundToInt()}%",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val visibleSources = if (settings.audio.showUnavailablePorts) {
                    state.sources + state.unavailableSources
                } else {
                    state.sources
                }
                visibleSources.forEach { source ->
                    SoundDeviceOptionRow(
                        device = source,
                        isInput = true,
                        onSelect = { scope.launch { audio.setDefaultSource(source.id) } },
                    )
                }
            }
        }

        val configurableCards = state.cards.filter { it.profiles.size > 1 }
        if (configurableCards.isNotEmpty()) {
            SectionTitle("Device profiles")
            SettingsCardGroup {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    configurableCards.forEachIndexed { idx, card ->
                        if (idx > 0) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (card.isBluetooth) {
                                ShellIcon(Res.drawable.ic_bluetooth, null, Modifier.size(16.dp))
                            }
                            Text(card.description, style = MaterialTheme.typography.titleSmall)
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            card.profiles.filter { it.available }.forEach { profile ->
                                FilterChip(
                                    selected = card.activeProfileIndex == profile.index,
                                    onClick = { scope.launch { audio.setCardProfile(card.id, profile.index) } },
                                    label = {
                                        Text(
                                            text = profile.description,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        SectionTitle("Options")
        SettingsCardGroup {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                SettingSwitch("Allow volume above 100%", settings.audio.allowOverdrive) { allow ->
                    onSettingsChange(settings.copy(audio = settings.audio.copy(allowOverdrive = allow)))
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                SettingSwitch("Show disconnected ports", settings.audio.showUnavailablePorts) { show ->
                    onSettingsChange(settings.copy(audio = settings.audio.copy(showUnavailablePorts = show)))
                }
            }
        }
    }
}

@Composable
private fun SoundDeviceOptionRow(
    device: AudioDeviceSummary,
    isInput: Boolean,
    onSelect: () -> Unit,
) {
    val shape = MaterialTheme.shapes.medium
    Surface(
        shape = shape,
        color = if (device.isDefault) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        contentColor = if (device.isDefault) {
            MaterialTheme.colorScheme.onSecondaryContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        },
        modifier = Modifier.fillMaxWidth().clip(shape).clickable(onClick = onSelect),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ShellIcon(audioDeviceIcon(device, isInput = isInput), null, Modifier.size(18.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = device.description,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!device.available) {
                    Text(
                        text = "Unplugged",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (device.isDefault) {
                ShellIcon(Res.drawable.ic_check, "Default", Modifier.size(16.dp))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsInputDevicesScreen(
    settings: SettingsState,
    onSettingsChange: (SettingsState) -> Unit,
    modifier: Modifier = Modifier,
) {
    val controller = LocalCompositorController.current
    val devices = controller?.inputs?.collectAsState()?.value.orEmpty()
    val pointers = devices.filter { it.type == InputDeviceType.Pointer }
    val touchpads = pointers.filter { it.state.value.isTouchpad }
    val mice = pointers.filter { !it.state.value.isTouchpad }

    val input = settings.input
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()

    fun updateInput(transform: (InputPreferences) -> InputPreferences) {
        onSettingsChange(settings.copy(input = transform(settings.input)))
    }

    Column(
        modifier = modifier
            .keyboardScrollable(scrollState, scope)
            .verticalScroll(scrollState)
            .padding(16.dp)
            .testTag("settings-input-screen"),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // Touchpad section
        SectionTitle(
            if (touchpads.isNotEmpty()) "Touchpad · ${touchpads.first().name}" else "Touchpad",
        )
        SettingsCardGroup {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SettingSwitch("Natural scrolling", input.touchpadNaturalScroll) { enabled ->
                    updateInput { it.copy(touchpadNaturalScroll = enabled) }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                SettingSwitch("Tap to click", input.touchpadTapToClick) { enabled ->
                    updateInput { it.copy(touchpadTapToClick = enabled) }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                SettingSwitch("Tap and drag", input.touchpadTapAndDrag, enabled = input.touchpadTapToClick) { enabled ->
                    updateInput { it.copy(touchpadTapAndDrag = enabled) }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                SettingSwitch("Disable while typing", input.touchpadDisableWhileTyping) { enabled ->
                    updateInput { it.copy(touchpadDisableWhileTyping = enabled) }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                SettingSwitch("Left-handed", input.touchpadLeftHanded) { enabled ->
                    updateInput { it.copy(touchpadLeftHanded = enabled) }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))

                Column(Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Pointer speed", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            String.format(Locale.US, "%+.1f", input.touchpadAccelSpeed),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Slider(
                        value = input.touchpadAccelSpeed,
                        onValueChange = { v -> updateInput { it.copy(touchpadAccelSpeed = v) } },
                        valueRange = -1f..1f,
                    )
                }

                Column(Modifier.padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Scroll speed", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            String.format(Locale.US, "%.1f×", input.touchpadScrollFactor),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Slider(
                        value = input.touchpadScrollFactor,
                        onValueChange = { v -> updateInput { it.copy(touchpadScrollFactor = v) } },
                        valueRange = 0.5f..2.5f,
                    )
                }

                Column(Modifier.padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Scroll method", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("two_finger" to "Two-finger", "edge" to "Edge", "disabled" to "Off").forEach { (id, label) ->
                            FilterChip(
                                selected = input.touchpadScrollMethod == id,
                                onClick = { updateInput { it.copy(touchpadScrollMethod = id) } },
                                label = { Text(label) },
                            )
                        }
                    }
                }

                Column(Modifier.padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Secondary click", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("clickfinger" to "Two-finger click", "button_areas" to "Bottom-right corner").forEach { (id, label) ->
                            FilterChip(
                                selected = input.touchpadClickMethod == id,
                                onClick = { updateInput { it.copy(touchpadClickMethod = id) } },
                                label = { Text(label) },
                            )
                        }
                    }
                }
            }
        }

        // Mouse section
        SectionTitle(
            if (mice.isNotEmpty()) "Mouse · ${mice.first().name}" else "Mouse",
        )
        SettingsCardGroup {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SettingSwitch("Natural scrolling", input.mouseNaturalScroll) { enabled ->
                    updateInput { it.copy(mouseNaturalScroll = enabled) }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                SettingSwitch("Flat pointer acceleration", input.mouseFlatAccel) { enabled ->
                    updateInput { it.copy(mouseFlatAccel = enabled) }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                SettingSwitch("Left-handed", input.mouseLeftHanded) { enabled ->
                    updateInput { it.copy(mouseLeftHanded = enabled) }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                SettingSwitch("Middle-click emulation", input.mouseMiddleEmulation) { enabled ->
                    updateInput { it.copy(mouseMiddleEmulation = enabled) }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))

                Column(Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Pointer speed", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            String.format(Locale.US, "%+.1f", input.mouseAccelSpeed),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Slider(
                        value = input.mouseAccelSpeed,
                        onValueChange = { v -> updateInput { it.copy(mouseAccelSpeed = v) } },
                        valueRange = -1f..1f,
                    )
                }

                Column(Modifier.padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Scroll speed", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            String.format(Locale.US, "%.1f×", input.mouseScrollFactor),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Slider(
                        value = input.mouseScrollFactor,
                        onValueChange = { v -> updateInput { it.copy(mouseScrollFactor = v) } },
                        valueRange = 0.5f..2.5f,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsLockSecurityScreen(
    settings: SettingsState,
    onSettingsChange: (SettingsState) -> Unit,
    modifier: Modifier = Modifier,
) {
    val onLockNow = LocalLockSession.current
    val lockPrefs = settings.lock
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()

    fun updateLock(transform: (LockPreferences) -> LockPreferences) {
        onSettingsChange(settings.copy(lock = transform(settings.lock)))
    }

    Column(
        modifier = modifier
            .keyboardScrollable(scrollState, scope)
            .verticalScroll(scrollState)
            .padding(16.dp)
            .testTag("settings-lock-screen"),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        SectionTitle("Screen lock")
        SettingsCardGroup {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Auto-lock after inactivity", style = MaterialTheme.typography.labelLarge)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    listOf(0 to "Never", 1 to "1 min", 5 to "5 min", 10 to "10 min", 15 to "15 min", 30 to "30 min").forEach { (mins, label) ->
                        FilterChip(
                            selected = lockPrefs.autoLockTimeoutMinutes == mins,
                            onClick = { updateLock { it.copy(autoLockTimeoutMinutes = mins) } },
                            label = { Text(label) },
                        )
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                SettingSwitch("Lock before sleep", lockPrefs.lockBeforeSleep) { enabled ->
                    updateLock { it.copy(lockBeforeSleep = enabled) }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                SettingSwitch("Hide notifications when locked", lockPrefs.hideNotificationsWhenLocked) { enabled ->
                    updateLock { it.copy(hideNotificationsWhenLocked = enabled) }
                }
            }
        }

        Button(
            onClick = onLockNow,
            modifier = Modifier.fillMaxWidth().testTag("settings-lock-now-button"),
        ) {
            ShellIcon(Res.drawable.ic_lock, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Lock screen now")
        }
    }
}
