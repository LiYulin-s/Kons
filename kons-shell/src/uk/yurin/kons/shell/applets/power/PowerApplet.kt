// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell.applets.power

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.DrawableResource
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.applet.AppletTileSpan
import uk.yurin.kons.applet.applet
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_arrow_back
import uk.yurin.kons.resources.ic_battery_1_bar
import uk.yurin.kons.resources.ic_battery_3_bar
import uk.yurin.kons.resources.ic_battery_5_bar
import uk.yurin.kons.resources.ic_battery_charging_full
import uk.yurin.kons.resources.ic_battery_full
import uk.yurin.kons.resources.ic_bedtime
import uk.yurin.kons.resources.ic_bolt
import uk.yurin.kons.resources.ic_eco
import uk.yurin.kons.resources.ic_lock
import uk.yurin.kons.resources.ic_power_settings_new
import uk.yurin.kons.resources.ic_restart_alt
import uk.yurin.kons.resources.ic_speed
import uk.yurin.kons.scope.BatteryStatus
import uk.yurin.kons.scope.PowerControls
import uk.yurin.kons.scope.PowerState
import uk.yurin.kons.shell.lock.LocalLockSession
import uk.yurin.kons.shell.ui.QuickControlTile
import uk.yurin.kons.shell.ui.SectionTitle
import uk.yurin.kons.shell.ui.ShellIcon
import uk.yurin.kons.shell.ui.keyboardScrollable

internal val LocalShellExit = staticCompositionLocalOf<(() -> Unit)?> { null }

private enum class PendingPowerAction(
    val verb: String,
    val prompt: String,
    val destructive: Boolean,
) {
    Reboot("Restart", "Restart now?", true),
    PowerOff("Power off", "Power off now?", true),
    ExitCompositor("Sign out", "Sign out of Kons?", false),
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
    "power-saver" -> "Power saver"
    "balanced" -> "Balanced"
    "performance" -> "Performance"
    else -> profile
}

internal fun formatBatteryStatus(status: BatteryStatus): String = when (status) {
    BatteryStatus.Charging -> "Charging"
    BatteryStatus.Discharging -> "On battery"
    BatteryStatus.Full -> "Fully charged"
    BatteryStatus.Empty -> "Empty"
    BatteryStatus.PendingCharge, BatteryStatus.PendingDischarge -> "Plugged in"
    BatteryStatus.Unknown -> "Battery"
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
    popoverSize(width = 300.dp, height = 380.dp, wrapHeight = true)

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
                !state.available -> if (canExit) "Session" else "Unavailable"
                state.hasBattery && state.activeProfile != null -> formatProfileName(state.activeProfile!!)
                state.hasBattery -> formatBatteryStatus(state.batteryStatus)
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
        val onLock = LocalLockSession.current
        PowerFullPanel(
            state = state,
            controls = system.power,
            onAction = { block -> coroutineScope.launch { block() } },
            onLock = onLock,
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
    onLock: () -> Unit,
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
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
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
                    ShellIcon(powerCompactIcon(state), null, Modifier.size(22.dp))
                    Column {
                        Text(
                            text = "${state.batteryPercentage.roundToInt()}% · ${formatBatteryStatus(state.batteryStatus)}",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        val remaining = when (state.batteryStatus) {
                            BatteryStatus.Charging -> formatDuration(state.timeToFullSeconds).takeIf { it.isNotEmpty() }
                                ?.let { "$it until full" }
                            BatteryStatus.Discharging -> formatDuration(state.timeToEmptySeconds).takeIf { it.isNotEmpty() }
                                ?.let { "$it left" }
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

        if (state.available && state.availableProfiles.isNotEmpty()) {
            SectionTitle("Power mode")
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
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

        val err = actionError ?: state.errorMessage.takeIf { !state.available && it != null }
        if (!err.isNullOrBlank()) {
            Text(
                text = err,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        // In-place transition: selecting Restart / Power off / Sign out replaces the action grid cleanly.
        AnimatedContent(
            targetState = pendingAction,
            transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(110)) },
            label = "powerConfirmTransition",
        ) { confirm ->
            if (confirm != null) {
                PowerInlineConfirm(
                    action = confirm,
                    onCancel = { pendingAction = null },
                    onConfirm = {
                        pendingAction = null
                        if (confirm == PendingPowerAction.ExitCompositor) {
                            onExit?.invoke()
                        } else {
                            onAction {
                                when (confirm) {
                                    PendingPowerAction.Reboot -> controls.reboot()
                                    PendingPowerAction.PowerOff -> controls.powerOff()
                                    PendingPowerAction.ExitCompositor -> null
                                }.also { actionError = it }
                            }
                        }
                    },
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PowerGridTile(
                            label = "Lock",
                            icon = Res.drawable.ic_lock,
                            enabled = true,
                            destructive = false,
                            onClick = onLock,
                            modifier = Modifier.weight(1f).testTag("power-action-lock"),
                        )
                        PowerGridTile(
                            label = "Suspend",
                            icon = Res.drawable.ic_bedtime,
                            enabled = state.available && state.canSuspend,
                            destructive = false,
                            onClick = { onAction { controls.suspendSystem().also { actionError = it } } },
                            modifier = Modifier.weight(1f).testTag("power-action-suspend"),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PowerGridTile(
                            label = "Restart",
                            icon = Res.drawable.ic_restart_alt,
                            enabled = state.available && state.canReboot,
                            destructive = true,
                            onClick = { pendingAction = PendingPowerAction.Reboot },
                            modifier = Modifier.weight(1f).testTag("power-action-reboot"),
                        )
                        PowerGridTile(
                            label = "Power off",
                            icon = Res.drawable.ic_power_settings_new,
                            enabled = state.available && state.canPowerOff,
                            destructive = true,
                            onClick = { pendingAction = PendingPowerAction.PowerOff },
                            modifier = Modifier.weight(1f).testTag("power-action-poweroff"),
                        )
                    }
                    if (onExit != null) {
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.medium)
                                .clickable(role = Role.Button) { pendingAction = PendingPowerAction.ExitCompositor }
                                .testTag("power-action-exit"),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 40.dp)
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                ShellIcon(Res.drawable.ic_arrow_back, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Sign out", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PowerGridTile(
    label: String,
    icon: DrawableResource,
    enabled: Boolean,
    destructive: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val container = when {
        !enabled -> MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.45f)
        destructive -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f)
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val content = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
        destructive -> MaterialTheme.colorScheme.onErrorContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    val shape = MaterialTheme.shapes.medium
    Surface(
        shape = shape,
        color = container,
        contentColor = content,
        modifier = modifier
            .clip(shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ShellIcon(icon, null, Modifier.size(20.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PowerInlineConfirm(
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
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().testTag("power-confirm-card"),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = action.prompt,
                style = MaterialTheme.typography.titleMedium,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier.weight(1f).focusRequester(cancelFocusRequester),
                ) {
                    Text("Cancel")
                }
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
                    modifier = Modifier.weight(1f).testTag("power-confirm-button"),
                ) {
                    Text(action.verb)
                }
            }
        }
    }
}
