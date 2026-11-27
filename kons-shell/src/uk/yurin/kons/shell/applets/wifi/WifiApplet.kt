// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell.applets.wifi

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.DrawableResource
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.applet.AppletTileSpan
import uk.yurin.kons.applet.applet
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_lan
import uk.yurin.kons.resources.ic_lock
import uk.yurin.kons.resources.ic_refresh
import uk.yurin.kons.resources.ic_wifi
import uk.yurin.kons.resources.ic_wifi_1_bar
import uk.yurin.kons.resources.ic_wifi_2_bar
import uk.yurin.kons.resources.ic_wifi_off
import uk.yurin.kons.scope.NetworkControls
import uk.yurin.kons.scope.NetworkKind
import uk.yurin.kons.scope.NetworkState
import uk.yurin.kons.scope.WifiNetworkSummary
import uk.yurin.kons.shell.ui.QuickControlTile
import uk.yurin.kons.shell.ui.SectionTitle
import uk.yurin.kons.shell.ui.SettingSwitch
import uk.yurin.kons.shell.ui.ShellIcon
import uk.yurin.kons.shell.ui.TooltipIconButton

private fun signalIcon(strength: Int): DrawableResource = when {
    strength >= 65 -> Res.drawable.ic_wifi
    strength >= 35 -> Res.drawable.ic_wifi_2_bar
    else -> Res.drawable.ic_wifi_1_bar
}

private fun networkIcon(state: NetworkState): DrawableResource = when {
    state.primaryType == NetworkKind.Ethernet && state.activeSsid == null -> Res.drawable.ic_lan
    !state.wifiEnabled || !state.available -> Res.drawable.ic_wifi_off
    state.activeSsid != null -> signalIcon(state.activeStrength)
    else -> Res.drawable.ic_wifi_off
}

internal val WifiApplet: AppletSpec<Unit> = applet(
    label = "Network",
    id = "wifi",
) {
    defaultPlacement(inTopbar = true, inDrawer = true)
    popoverSize(width = 320.dp, height = 400.dp, wrapHeight = true)

    compact { _, modifier ->
        val state by system.network.state.collectAsState()
        ShellIcon(networkIcon(state), null, modifier)
    }

    compactLabel { "" }

    grid { _ ->
        item(key = "wifi", span = AppletTileSpan.Half) { modifier ->
            val state by system.network.state.collectAsState()
            val ethernetOnly = state.primaryType == NetworkKind.Ethernet && !state.wifiEnabled
            val label = when {
                !state.available -> "Network"
                state.activeSsid != null -> state.activeSsid!!
                state.primaryType == NetworkKind.Ethernet -> "Ethernet"
                else -> "Wi-Fi"
            }
            val subtitle = when {
                !state.available -> "Unavailable"
                state.activeSsid != null -> "${state.activeStrength}%"
                state.primaryType == NetworkKind.Ethernet -> "Connected"
                state.wifiEnabled -> "On"
                else -> "Off"
            }
            QuickControlTile(
                label = label,
                subtitle = subtitle,
                icon = { ShellIcon(networkIcon(state), null) },
                onClick = {
                    if (ethernetOnly) {
                        toggleExpanded()
                    } else {
                        coroutineScope.launch { system.network.setWifiEnabled(!state.wifiEnabled) }
                    }
                },
                modifier = modifier,
                checked = state.available && (state.wifiEnabled || state.primaryType == NetworkKind.Ethernet),
                enabled = state.available && (ethernetOnly || state.wifiHardwareEnabled),
                expanded = expanded,
                onExpand = ::toggleExpanded,
                expandLabel = "Manage networks",
            )
        }
    }

    full { _, modifier ->
        val state by system.network.state.collectAsState()
        WifiFullPanel(
            state = state,
            controls = system.network,
            onAction = { block -> coroutineScope.launch { block() } },
            modifier = modifier,
        )
    }
}

@Composable
private fun WifiFullPanel(
    state: NetworkState,
    controls: NetworkControls,
    onAction: (suspend () -> String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    var passwordPromptSsid by remember { mutableStateOf<String?>(null) }
    var passwordInput by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var actionError by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .onPreviewKeyEvent { event ->
                if (passwordPromptSsid != null && event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    passwordPromptSsid = null
                    passwordInput = ""
                    showPassword = false
                    true
                } else {
                    false
                }
            }
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (!state.available) {
            Text(
                text = "Network unavailable",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SettingSwitch(
                label = if (state.wifiHardwareEnabled) "Wi-Fi" else "Wi-Fi (hardware switch off)",
                checked = state.wifiEnabled,
                enabled = state.wifiHardwareEnabled,
                modifier = Modifier.weight(1f),
                onChange = { enabled ->
                    onAction { controls.setWifiEnabled(enabled).also { actionError = it } }
                },
            )
            TooltipIconButton(
                icon = Res.drawable.ic_refresh,
                label = "Scan Wi-Fi",
                enabled = state.wifiEnabled && !state.scanning,
                onClick = {
                    onAction { controls.requestScan().also { actionError = it } }
                },
            )
        }

        if (state.primaryType == NetworkKind.Ethernet) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ShellIcon(Res.drawable.ic_lan, null, Modifier.size(18.dp))
                    Text("Ethernet connected", style = MaterialTheme.typography.bodyMedium)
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

        if (!state.wifiEnabled) return

        SectionTitle(if (state.scanning) "Scanning…" else "Networks")

        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (state.networks.isEmpty()) {
                item(key = "empty") {
                    Text(
                        text = "No networks found",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
            }
            items(state.networks, key = { it.ssid }) { net ->
                WifiNetworkRow(
                    network = net,
                    busy = state.busySsid == net.ssid,
                    expandedForPassword = passwordPromptSsid == net.ssid,
                    password = passwordInput,
                    showPassword = showPassword,
                    onToggleShowPassword = { showPassword = !showPassword },
                    onPasswordChange = { passwordInput = it },
                    onRowClick = {
                        actionError = null
                        if (net.connected) {
                            // Keep explicit Disconnect button so clicking the connected row doesn't accidentally drop Wi-Fi.
                            return@WifiNetworkRow
                        } else if (!net.secured || net.saved) {
                            passwordPromptSsid = null
                            onAction { controls.connect(net.ssid, null).also { actionError = it } }
                        } else {
                            passwordInput = ""
                            showPassword = false
                            passwordPromptSsid = if (passwordPromptSsid == net.ssid) null else net.ssid
                        }
                    },
                    onDisconnect = {
                        actionError = null
                        passwordPromptSsid = null
                        onAction { controls.disconnect().also { actionError = it } }
                    },
                    onSubmitPassword = {
                        val pw = passwordInput
                        passwordPromptSsid = null
                        passwordInput = ""
                        showPassword = false
                        onAction { controls.connect(net.ssid, pw).also { actionError = it } }
                    },
                    onCancelPassword = {
                        passwordPromptSsid = null
                        passwordInput = ""
                        showPassword = false
                    },
                )
            }
        }
    }
}

@Composable
private fun WifiNetworkRow(
    network: WifiNetworkSummary,
    busy: Boolean,
    expandedForPassword: Boolean,
    password: String,
    showPassword: Boolean,
    onToggleShowPassword: () -> Unit,
    onPasswordChange: (String) -> Unit,
    onRowClick: () -> Unit,
    onDisconnect: () -> Unit,
    onSubmitPassword: () -> Unit,
    onCancelPassword: () -> Unit,
) {
    val container = if (network.connected) {
        MaterialTheme.colorScheme.secondaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val content = if (network.connected) {
        MaterialTheme.colorScheme.onSecondaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val supporting = if (network.connected) {
        MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.82f)
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val shape = MaterialTheme.shapes.medium
    Surface(
        shape = shape,
        color = container,
        contentColor = content,
        modifier = Modifier.fillMaxWidth().clip(shape),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !busy && !network.connected, onClick = onRowClick)
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ShellIcon(signalIcon(network.strength), null, Modifier.size(18.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = network.ssid,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val subtitle = when {
                        busy -> "Connecting…"
                        network.connected -> "Connected · ${network.strength}%"
                        network.saved -> "Saved · ${network.strength}%"
                        else -> "${network.strength}%"
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = supporting,
                    )
                }
                if (network.connected) {
                    TextButton(onClick = onDisconnect, enabled = !busy) {
                        Text("Disconnect")
                    }
                } else if (network.secured) {
                    ShellIcon(Res.drawable.ic_lock, "Secured", Modifier.size(16.dp))
                }
            }
            if (expandedForPassword) {
                val passwordFocusRequester = remember { FocusRequester() }
                LaunchedEffect(network.ssid) {
                    withFrameNanos { }
                    runCatching { passwordFocusRequester.requestFocus() }
                }
                Column(
                    modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = password,
                        onValueChange = onPasswordChange,
                        singleLine = true,
                        label = { Text("Password") },
                        trailingIcon = {
                            TextButton(onClick = onToggleShowPassword) {
                                Text(if (showPassword) "Hide" else "Show")
                            }
                        },
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(
                            onDone = { if (password.isNotEmpty() && !busy) onSubmitPassword() },
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(passwordFocusRequester)
                            .onPreviewKeyEvent { event ->
                                if (event.type == KeyEventType.KeyDown &&
                                    (event.key == Key.Enter || event.key == Key.NumPadEnter)
                                ) {
                                    if (password.isNotEmpty() && !busy) onSubmitPassword()
                                    true
                                } else {
                                    false
                                }
                            },
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        OutlinedButton(onClick = onCancelPassword) {
                            Text("Cancel")
                        }
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = onSubmitPassword,
                            enabled = password.isNotEmpty() && !busy,
                        ) {
                            Text("Connect")
                        }
                    }
                }
            }
        }
    }
}
