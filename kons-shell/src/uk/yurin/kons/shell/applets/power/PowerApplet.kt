// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell.applets.power

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.DrawableResource
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.applet.AppletTileSpan
import uk.yurin.kons.applet.applet
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_battery_1_bar
import uk.yurin.kons.resources.ic_battery_3_bar
import uk.yurin.kons.resources.ic_battery_5_bar
import uk.yurin.kons.resources.ic_battery_charging_full
import uk.yurin.kons.resources.ic_battery_full
import uk.yurin.kons.resources.ic_bedtime
import uk.yurin.kons.resources.ic_bolt
import uk.yurin.kons.resources.ic_eco
import uk.yurin.kons.resources.ic_power_settings_new
import uk.yurin.kons.resources.ic_restart_alt
import uk.yurin.kons.resources.ic_speed
import uk.yurin.kons.scope.BatteryStatus
import uk.yurin.kons.scope.PowerControls
import uk.yurin.kons.scope.PowerState
import uk.yurin.kons.shell.ui.QuickControlTile
import uk.yurin.kons.shell.ui.SectionTitle
import uk.yurin.kons.shell.ui.ShellIcon
import uk.yurin.kons.shell.ui.keyboardScrollable

internal val LocalShellExit = staticCompositionLocalOf<(() -> Unit)?> { null }

private enum class PendingPowerAction(
    val label: String,
    val destructive: Boolean,
) {
    Suspend("Suspend", false),
    Reboot("Reboot", true),
    PowerOff("Power Off", true),
    ExitCompositor("Exit Kons", false),
}

private fun powerCompactIcon(state: PowerState): DrawableResource {
    if (!state.hasBattery) return Res.drawable.ic_bolt
    if (state.batteryStatus == BatteryStatus.Charging) return Res.drawable.ic_battery_charging_full
    val pct = state.batteryPercentage
    return when {
        pct >= 85.0 -> Res.drawable.ic_battery_full
        pct >= 55.0 -> Res.drawable.ic_battery_5_bar
        pct >= 25.0 -> Res.drawable.ic_battery_3_bar
        else -> Res.drawable.ic_battery_1_bar
    }
}

private fun profileIcon(profile: String): DrawableResource = when (profile) {
    "power-saver" -> Res.drawable.ic_eco
    "performance" -> Res.drawable.ic_speed
    else -> Res.drawable.ic_bolt
}

private fun formatProfileName(profile: String): String = when (profile) {
    "power-saver" -> "Power Saver"
    "balanced" -> "Balanced"
    "performance" -> "Performance"
    else -> profile
}

private fun formatDuration(seconds: Long): String {
    if (seconds <= 0L) return ""
    val mins = (seconds / 60L).coerceAtLeast(1L)
    val hrs = mins / 60L
    val remMins = mins % 60L
    return if (hrs > 0L) "${hrs}h ${remMins}m" else "${remMins}m"
}

internal val PowerApplet: AppletSpec<Unit> = applet(
    label = "Power",
    id = "power",
) {
    defaultPlacement(inTopbar = true, inDrawer = true)
    popoverSize(width = 300.dp, height = 420.dp, wrapHeight = true)

    compact { _, modifier ->
        val state by system.power.state.collectAsState()
        ShellIcon(powerCompactIcon(state), null, modifier)
    }

    compactLabel { _ ->
        val state by system.power.state.collectAsState()
        if (state.hasBattery) "${state.batteryPercentage.roundToInt()}%" else ""
    }

    grid { _ ->
        item(key = "power", span = AppletTileSpan.Half) { modifier ->
            val state by system.power.state.collectAsState()
            val canExit = LocalShellExit.current != null
            val title = when {
                state.hasBattery -> "${state.batteryPercentage.roundToInt()}%"
                state.activeProfile != null -> formatProfileName(state.activeProfile!!)
                else -> "Power"
            }
            val subtitle = when {
                !state.available -> if (canExit) "Exit Kons" else "Unavailable"
                state.hasBattery -> state.batteryStatus.name
                state.activeProfile != null -> "Power mode"
                else -> "Session"
            }
            QuickControlTile(
                label = title,
                subtitle = subtitle,
                icon = { ShellIcon(powerCompactIcon(state), null) },
                onClick = {
                    val profiles = state.availableProfiles
                    if (state.available && profiles.size > 1) {
                        val idx = profiles.indexOf(state.activeProfile)
                        val next = profiles[(idx + 1) % profiles.size]
                        coroutineScope.launch { system.power.setPowerProfile(next) }
                    } else {
                        toggleExpanded()
                    }
                },
                modifier = modifier,
                enabled = state.available || canExit,
                expanded = expanded,
                onExpand = ::toggleExpanded,
                expandLabel = "Power options",
            )
        }
    }

    full { _, modifier ->
        val state by system.power.state.collectAsState()
        PowerFullPanel(
            state = state,
            controls = system.power,
            onAction = { block -> coroutineScope.launch { block() } },
            onExit = LocalShellExit.current,
            modifier = modifier,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PowerFullPanel(
    state: PowerState,
    controls: PowerControls,
    onAction: (suspend () -> String?) -> Unit,
    onExit: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    var pendingAction by remember { mutableStateOf<PendingPowerAction?>(null) }
    var actionError by remember { mutableStateOf<String?>(null) }
    var hadPendingAction by remember { mutableStateOf(false) }
    val panelFocusRequester = remember { FocusRequester() }
    LaunchedEffect(pendingAction) {
        if (hadPendingAction && pendingAction == null) {
            withFrameNanos { }
            runCatching { panelFocusRequester.requestFocus() }
        }
        hadPendingAction = pendingAction != null
    }

    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    Column(
        modifier = modifier
            .fillMaxWidth()
            .focusRequester(panelFocusRequester)
            .focusGroup()
            .onPreviewKeyEvent { event ->
                if (pendingAction != null && event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    pendingAction = null
                    true
                } else {
                    false
                }
            }
            .keyboardScrollable(scrollState, scope)
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!state.available) {
            Text(
                text = state.errorMessage ?: "UPower / logind unavailable",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            if (onExit != null) {
                SectionTitle("Session")
                pendingAction?.let { action ->
                    PowerConfirmCard(
                        action = action,
                        onCancel = { pendingAction = null },
                        onConfirm = {
                            pendingAction = null
                            onExit()
                        },
                    )
                }
                PowerActionButton(
                    label = "Exit Kons",
                    icon = Res.drawable.ic_power_settings_new,
                    enabled = true,
                    onClick = { pendingAction = PendingPowerAction.ExitCompositor },
                )
            }
            return
        }

        if (state.hasBattery) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    ShellIcon(powerCompactIcon(state), null, Modifier.size(24.dp))
                    Column {
                        Text(
                            text = "${state.batteryPercentage.roundToInt()}% · ${state.batteryStatus.name}",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        val remaining = when (state.batteryStatus) {
                            BatteryStatus.Charging -> formatDuration(state.timeToFullSeconds).takeIf { it.isNotEmpty() }
                                ?.let { "$it until full" }
                            BatteryStatus.Discharging -> formatDuration(state.timeToEmptySeconds).takeIf { it.isNotEmpty() }
                                ?.let { "$it remaining" }
                            else -> null
                        }
                        if (remaining != null) {
                            Text(
                                text = remaining,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        if (state.availableProfiles.isNotEmpty()) {
            SectionTitle("Power profile")
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                state.availableProfiles.forEach { profile ->
                    FilterChip(
                        selected = state.activeProfile == profile,
                        onClick = { onAction { controls.setPowerProfile(profile).also { actionError = it } } },
                        leadingIcon = { ShellIcon(profileIcon(profile), null, Modifier.size(16.dp)) },
                        label = { Text(formatProfileName(profile)) },
                    )
                }
            }
        }

        val err = actionError ?: state.errorMessage
        if (!err.isNullOrBlank()) {
            Text(
                text = err,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        SectionTitle("Session")
        pendingAction?.let { action ->
            PowerConfirmCard(
                action = action,
                onCancel = { pendingAction = null },
                onConfirm = {
                    val target = action
                    pendingAction = null
                    if (target == PendingPowerAction.ExitCompositor) {
                        onExit?.invoke()
                    } else {
                        onAction {
                            when (target) {
                                PendingPowerAction.Suspend -> controls.suspendSystem()
                                PendingPowerAction.Reboot -> controls.reboot()
                                PendingPowerAction.PowerOff -> controls.powerOff()
                                PendingPowerAction.ExitCompositor -> null
                            }.also { actionError = it }
                        }
                    }
                },
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PowerActionButton(
                label = "Suspend",
                icon = Res.drawable.ic_bedtime,
                enabled = state.canSuspend,
                onClick = { pendingAction = PendingPowerAction.Suspend },
            )
            PowerActionButton(
                label = "Reboot",
                icon = Res.drawable.ic_restart_alt,
                enabled = state.canReboot,
                onClick = { pendingAction = PendingPowerAction.Reboot },
            )
            PowerActionButton(
                label = "Power Off",
                icon = Res.drawable.ic_power_settings_new,
                enabled = state.canPowerOff,
                onClick = { pendingAction = PendingPowerAction.PowerOff },
            )
            if (onExit != null) {
                PowerActionButton(
                    label = "Exit Kons",
                    icon = Res.drawable.ic_power_settings_new,
                    enabled = true,
                    onClick = { pendingAction = PendingPowerAction.ExitCompositor },
                )
            }
        }
    }
}

@Composable
private fun PowerConfirmCard(
    action: PendingPowerAction,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    val cancelFocusRequester = remember { FocusRequester() }
    LaunchedEffect(action) {
        withFrameNanos { }
        runCatching { cancelFocusRequester.requestFocus() }
    }
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = if (action == PendingPowerAction.ExitCompositor) "Exit compositor now?" else "${action.label} system now?",
                style = MaterialTheme.typography.titleSmall,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier.focusRequester(cancelFocusRequester),
                ) {
                    Text("Cancel")
                }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = onConfirm,
                    colors = if (action.destructive) {
                        ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        )
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                ) {
                    Text("Confirm ${action.label}")
                }
            }
        }
    }
}

@Composable
private fun PowerActionButton(
    label: String,
    icon: DrawableResource,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
    ) {
        ShellIcon(icon, null, Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(label)
    }
}
