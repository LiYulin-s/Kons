// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell.applets.bluetooth

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.DrawableResource
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.applet.AppletTileSpan
import uk.yurin.kons.applet.applet
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_bluetooth
import uk.yurin.kons.resources.ic_bluetooth_connected
import uk.yurin.kons.resources.ic_bluetooth_disabled
import uk.yurin.kons.resources.ic_bluetooth_searching
import uk.yurin.kons.resources.ic_headphones
import uk.yurin.kons.scope.BluetoothControls
import uk.yurin.kons.scope.BluetoothDeviceSummary
import uk.yurin.kons.scope.BluetoothState
import uk.yurin.kons.shell.ui.QuickControlTile
import uk.yurin.kons.shell.ui.SectionTitle
import uk.yurin.kons.shell.ui.SettingSwitch
import uk.yurin.kons.shell.ui.ShellIcon
import uk.yurin.kons.shell.ui.TooltipIconButton

private fun bluetoothStatusIcon(state: BluetoothState): DrawableResource = when {
    !state.available || !state.powered -> Res.drawable.ic_bluetooth_disabled
    state.devices.any { it.connected } -> Res.drawable.ic_bluetooth_connected
    state.discovering -> Res.drawable.ic_bluetooth_searching
    else -> Res.drawable.ic_bluetooth
}

internal val BluetoothApplet: AppletSpec<Unit> = applet(
    label = "Bluetooth",
    id = "bluetooth",
) {
    defaultPlacement(inTopbar = false, inDrawer = true)
    popoverSize(width = 320.dp, height = 400.dp, wrapHeight = false)

    compact { _, modifier ->
        val state by system.bluetooth.state.collectAsState()
        ShellIcon(bluetoothStatusIcon(state), null, modifier)
    }

    compactLabel { "" }

    grid { _ ->
        item(key = "bluetooth", span = AppletTileSpan.Half) { modifier ->
            val state by system.bluetooth.state.collectAsState()
            val connectedDevices = state.devices.filter { it.connected }
            val label = when {
                connectedDevices.size == 1 -> connectedDevices.first().name
                else -> "Bluetooth"
            }
            val subtitle = when {
                !state.available -> "Unavailable"
                !state.powered -> "Off"
                connectedDevices.size == 1 -> "Connected"
                connectedDevices.isNotEmpty() -> "${connectedDevices.size} connected"
                else -> "On"
            }
            QuickControlTile(
                label = label,
                subtitle = subtitle,
                icon = { ShellIcon(bluetoothStatusIcon(state), null) },
                onClick = { coroutineScope.launch { system.bluetooth.setPowered(!state.powered) } },
                modifier = modifier,
                checked = state.available && state.powered,
                enabled = state.available,
                expanded = expanded,
                onExpand = ::toggleExpanded,
                expandLabel = "Manage Bluetooth",
            )
        }
    }

    full { _, modifier ->
        val state by system.bluetooth.state.collectAsState()
        BluetoothFullPanel(
            state = state,
            controls = system.bluetooth,
            onAction = { block -> coroutineScope.launch { block() } },
            modifier = modifier,
        )
    }
}

@Composable
private fun BluetoothFullPanel(
    state: BluetoothState,
    controls: BluetoothControls,
    onAction: (suspend () -> String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    var actionError by remember { mutableStateOf<String?>(null) }

    DisposableEffect(controls) {
        onDispose {
            if (controls.state.value.discovering) {
                onAction { controls.setDiscovering(false) }
            }
        }
    }

    Column(
        modifier = modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (!state.available) {
            Text(
                text = state.errorMessage ?: "Bluetooth adapter unavailable",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            return
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SettingSwitch(
                label = state.adapterName.ifBlank { "Bluetooth" },
                checked = state.powered,
                modifier = Modifier.weight(1f),
                onChange = { enabled ->
                    onAction { controls.setPowered(enabled).also { actionError = it } }
                },
            )
            TooltipIconButton(
                icon = if (state.discovering) Res.drawable.ic_bluetooth_searching else Res.drawable.ic_bluetooth,
                label = if (state.discovering) "Stop discovery" else "Scan devices",
                enabled = state.powered,
                onClick = {
                    onAction { controls.setDiscovering(!state.discovering).also { actionError = it } }
                },
            )
        }

        val err = actionError ?: state.errorMessage
        if (!err.isNullOrBlank()) {
            Text(
                text = err,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        if (!state.powered) {
            Text(
                text = "Turn on Bluetooth to connect to paired devices or scan",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return
        }

        SectionTitle(if (state.discovering) "Discovering devices…" else "Devices")

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (state.devices.isEmpty()) {
                item(key = "empty") {
                    Text(
                        text = "No paired or discovered devices",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                }
            }
            items(state.devices, key = { it.address }) { dev ->
                BluetoothDeviceCard(
                    device = dev,
                    busy = state.busyAddress.equals(dev.address, ignoreCase = true),
                    onConnect = { onAction { controls.connect(dev.address).also { actionError = it } } },
                    onDisconnect = { onAction { controls.disconnect(dev.address).also { actionError = it } } },
                    onPair = { onAction { controls.pair(dev.address).also { actionError = it } } },
                    onRemove = { onAction { controls.remove(dev.address).also { actionError = it } } },
                )
            }
        }
    }
}

@Composable
private fun BluetoothDeviceCard(
    device: BluetoothDeviceSummary,
    busy: Boolean,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onPair: () -> Unit,
    onRemove: () -> Unit,
) {
    val container = if (device.connected) {
        MaterialTheme.colorScheme.secondaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val content = if (device.connected) {
        MaterialTheme.colorScheme.onSecondaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val supporting = if (device.connected) {
        MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.82f)
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = container,
        contentColor = content,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val iconRes = when {
                    device.icon?.contains("audio") == true || device.icon?.contains("head") == true ->
                        Res.drawable.ic_headphones
                    device.connected -> Res.drawable.ic_bluetooth_connected
                    else -> Res.drawable.ic_bluetooth
                }
                ShellIcon(iconRes, null, Modifier.size(20.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = device.name,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val details = buildList {
                        when {
                            busy -> add("Working…")
                            device.connected -> add("Connected")
                            device.paired -> add("Paired")
                            else -> add("Available")
                        }
                        device.batteryPercentage?.let { add("Battery $it%") }
                    }.joinToString(" · ")
                    Text(
                        text = details,
                        style = MaterialTheme.typography.bodySmall,
                        color = supporting,
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                if (device.paired) {
                    OutlinedButton(onClick = onRemove, enabled = !busy) {
                        Text("Forget")
                    }
                    Spacer(Modifier.width(8.dp))
                }
                when {
                    device.connected -> FilledTonalButton(onClick = onDisconnect, enabled = !busy) {
                        Text("Disconnect")
                    }
                    device.paired -> Button(onClick = onConnect, enabled = !busy) {
                        Text("Connect")
                    }
                    else -> Button(onClick = onPair, enabled = !busy) {
                        Text("Pair")
                    }
                }
            }
        }
    }
}
