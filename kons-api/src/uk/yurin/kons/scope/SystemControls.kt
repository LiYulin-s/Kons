// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.scope

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import kotlinx.coroutines.flow.StateFlow

/** Primary uplink type reported by the host network manager. */
enum class NetworkKind {
    None,
    Wifi,
    Ethernet,
    Other,
}

/** Read-only summary of a visible Wi-Fi network (deduplicated by SSID). */
@Immutable
data class WifiNetworkSummary(
    val ssid: String,
    val strength: Int,
    val secured: Boolean,
    val connected: Boolean,
    val saved: Boolean,
    val accessPointPath: String = "",
)

/** Session network state exposed to SDK applets. */
@Immutable
data class NetworkState(
    val available: Boolean = false,
    val wifiEnabled: Boolean = false,
    val wifiHardwareEnabled: Boolean = true,
    val scanning: Boolean = false,
    val primaryType: NetworkKind = NetworkKind.None,
    val activeSsid: String? = null,
    val activeStrength: Int = 0,
    val activeConnectionPath: String? = null,
    val networks: List<WifiNetworkSummary> = emptyList(),
    val busySsid: String? = null,
    val errorMessage: String? = null,
)

/** Host Wi-Fi and network controls. Operations return `null` on success or an error message. */
@Stable
interface NetworkControls {
    val state: StateFlow<NetworkState>
    suspend fun setWifiEnabled(enabled: Boolean): String?
    suspend fun requestScan(): String?
    suspend fun connect(ssid: String, password: String? = null): String?
    suspend fun disconnect(): String?
}

/** Read-only summary of one Bluetooth device discovered or paired by BlueZ. */
@Immutable
data class BluetoothDeviceSummary(
    val path: String,
    val address: String,
    val name: String,
    val icon: String? = null,
    val paired: Boolean = false,
    val trusted: Boolean = false,
    val connected: Boolean = false,
    val batteryPercentage: Int? = null,
    val rssi: Int? = null,
)

/** Session Bluetooth adapter and device state. */
@Immutable
data class BluetoothState(
    val available: Boolean = false,
    val powered: Boolean = false,
    val discovering: Boolean = false,
    val adapterName: String = "",
    val devices: List<BluetoothDeviceSummary> = emptyList(),
    val busyAddress: String? = null,
    val errorMessage: String? = null,
)

/** Host Bluetooth adapter and device controls. Operations return `null` on success or an error message. */
@Stable
interface BluetoothControls {
    val state: StateFlow<BluetoothState>
    suspend fun setPowered(enabled: Boolean): String?
    suspend fun setDiscovering(enabled: Boolean): String?
    suspend fun connect(address: String): String?
    suspend fun disconnect(address: String): String?
    suspend fun pair(address: String): String?
    suspend fun remove(address: String): String?
}

/** Visual/semantic form factor for an audio device. */
enum class AudioDeviceFormFactor {
    Speaker,
    Headphones,
    Headset,
    HandsFree,
    Microphone,
    Hdmi,
    LineOut,
    Unknown,
}

/** One selectable profile on an audio card (e.g. Bluetooth A2DP vs HSP/HFP). */
@Immutable
data class AudioProfileSummary(
    val index: Int,
    val name: String,
    val description: String,
    val available: Boolean = true,
)

/** Read-only summary of an audio card (`PipeWire:Interface:Device`), such as `bluez_card.*` or `alsa_card.*`. */
@Immutable
data class AudioCardSummary(
    val id: Int,
    val name: String,
    val description: String,
    val isBluetooth: Boolean = false,
    val activeProfileIndex: Int = -1,
    val profiles: List<AudioProfileSummary> = emptyList(),
)

/** Read-only summary of an audio sink or source node. */
@Immutable
data class AudioDeviceSummary(
    val id: Int,
    val name: String,
    val description: String,
    val volume: Float,
    val muted: Boolean,
    val isDefault: Boolean,
    val cardId: Int? = null,
    val isBluetooth: Boolean = false,
    val formFactor: AudioDeviceFormFactor = AudioDeviceFormFactor.Unknown,
    val available: Boolean = true,
)

/** Session audio volume and device routing snapshot. */
@Immutable
data class AudioState(
    val available: Boolean = false,
    val outputVolume: Float = 0f,
    val outputMuted: Boolean = false,
    val defaultSinkId: Int? = null,
    val sinks: List<AudioDeviceSummary> = emptyList(),
    val inputVolume: Float = 0f,
    val inputMuted: Boolean = false,
    val defaultSourceId: Int? = null,
    val sources: List<AudioDeviceSummary> = emptyList(),
    val cards: List<AudioCardSummary> = emptyList(),
    val unavailableSinks: List<AudioDeviceSummary> = emptyList(),
    val unavailableSources: List<AudioDeviceSummary> = emptyList(),
    val errorMessage: String? = null,
)

/** Host audio controls. Operations return `null` on success or an error message. */
@Stable
interface AudioControls {
    val state: StateFlow<AudioState>
    suspend fun setOutputVolume(volume: Float): String?
    suspend fun adjustOutputVolume(delta: Float): String?
    suspend fun setOutputMuted(muted: Boolean): String?
    suspend fun toggleOutputMute(): String?
    suspend fun setDefaultSink(id: Int): String?
    suspend fun setInputVolume(volume: Float): String?
    suspend fun setInputMuted(muted: Boolean): String?
    suspend fun setDefaultSource(id: Int): String?
    suspend fun setCardProfile(cardId: Int, profileIndex: Int): String? = null
}

/** Battery charging/discharging state reported by UPower. */
enum class BatteryStatus {
    Unknown,
    Charging,
    Discharging,
    Empty,
    Full,
    PendingCharge,
    PendingDischarge,
}

/** Session battery, power profile, and power action capabilities. */
@Immutable
data class PowerState(
    val available: Boolean = false,
    val hasBattery: Boolean = false,
    val batteryPercentage: Double = 0.0,
    val batteryStatus: BatteryStatus = BatteryStatus.Unknown,
    val timeToEmptySeconds: Long = 0L,
    val timeToFullSeconds: Long = 0L,
    val activeProfile: String? = null,
    val availableProfiles: List<String> = emptyList(),
    val canSuspend: Boolean = false,
    val canReboot: Boolean = false,
    val canPowerOff: Boolean = false,
    val errorMessage: String? = null,
)

/** Host power profile and session power actions. */
@Stable
interface PowerControls {
    val state: StateFlow<PowerState>
    suspend fun setPowerProfile(profile: String): String?
    suspend fun suspendSystem(): String?
    suspend fun reboot(): String?
    suspend fun powerOff(): String?
}

/** Grouped host system controls exposed through [ShellScope]. */
@Stable
interface SystemControls {
    val network: NetworkControls
    val bluetooth: BluetoothControls
    val audio: AudioControls
    val power: PowerControls
}
