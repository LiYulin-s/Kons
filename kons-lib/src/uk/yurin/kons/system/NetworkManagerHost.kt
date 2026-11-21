// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.system

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.types.Variant
import org.slf4j.LoggerFactory
import uk.yurin.kons.dbus.DbusCall
import uk.yurin.kons.dbus.DesktopBus
import uk.yurin.kons.scope.NetworkControls
import uk.yurin.kons.scope.NetworkKind
import uk.yurin.kons.scope.NetworkState
import uk.yurin.kons.scope.WifiNetworkSummary

/**
 * Integrates with `org.freedesktop.NetworkManager` over the system D-Bus to
 * manage Wi-Fi radio state, scan results, saved profiles, and inline WPA-PSK connect.
 */
internal class NetworkManagerHost(
    parentScope: CoroutineScope,
    private val busProvider: SystemBusProvider,
) : NetworkControls, AutoCloseable {
    private val logger = LoggerFactory.getLogger(NetworkManagerHost::class.java)
    private val job = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext.minusKey(Job) + job)
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val stopped = CompletableDeferred<Unit>()
    private val refreshChannel = Channel<Unit>(Channel.CONFLATED)
    private val subscriptions = mutableListOf<AutoCloseable>()

    private val _state = MutableStateFlow(NetworkState())
    override val state: StateFlow<NetworkState> = _state.asStateFlow()

    @Volatile
    private var bus: DesktopBus? = null
    @Volatile
    private var cachedWifiDevicePath: String? = null
    @Volatile
    private var cachedSavedBySsid: Map<String, String> = emptyMap()
    @Volatile
    private var scanningFlag = false

    fun start() {
        if (closed.get() || !started.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            try {
                val connection = busProvider.getOrConnect()
                if (connection == null || closed.get()) {
                    _state.value = NetworkState(
                        available = false,
                        errorMessage = busProvider.lastError ?: "System D-Bus unavailable",
                    )
                    return@launch
                }
                bus = connection
                subscriptions += connection.onDisconnect { cause ->
                    logger.debug("NetworkManagerHost system bus disconnected: {}", cause.message)
                    _state.value = NetworkState(available = false, errorMessage = cause.message)
                }
                subscriptions += connection.subscribeSignal(
                    interfaceName = DBUS_PROPERTIES_IFACE,
                    member = "PropertiesChanged",
                    listener = ::onPropertiesChanged,
                )
                subscriptions += connection.subscribeSignal(
                    interfaceName = NM_WIRELESS_IFACE,
                    member = "AccessPointAdded",
                    listener = { refreshChannel.trySend(Unit) },
                )
                subscriptions += connection.subscribeSignal(
                    interfaceName = NM_WIRELESS_IFACE,
                    member = "AccessPointRemoved",
                    listener = { refreshChannel.trySend(Unit) },
                )
                subscriptions += connection.subscribeSignal(
                    interfaceName = DBUS_IFACE,
                    member = "NameOwnerChanged",
                    path = DBUS_PATH,
                    sender = DBUS_IFACE,
                    listener = ::onNameOwnerChanged,
                )

                refreshState(connection)
                for (signal in refreshChannel) {
                    if (closed.get()) break
                    refreshState(connection)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                logger.debug("NetworkManagerHost stopped with error", error)
                _state.value = NetworkState(available = false, errorMessage = error.message)
            } finally {
                stopped.complete(Unit)
            }
        }
    }

    override suspend fun setWifiEnabled(enabled: Boolean): String? = withContext(Dispatchers.IO) {
        val connection = bus ?: return@withContext "System D-Bus unavailable"
        try {
            setDbusProperty(
                bus = connection,
                destination = NM_BUS,
                path = NM_PATH,
                interfaceName = NM_IFACE,
                propertyName = "WirelessEnabled",
                value = Variant(enabled),
            )
            refreshChannel.trySend(Unit)
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            error.message ?: "Failed to update Wi-Fi radio"
        }
    }

    override suspend fun requestScan(): String? = withContext(Dispatchers.IO) {
        val connection = bus ?: return@withContext "System D-Bus unavailable"
        val wifiDev = cachedWifiDevicePath ?: return@withContext "No Wi-Fi device available"
        scanningFlag = true
        _state.update { it.copy(scanning = true, errorMessage = null) }
        try {
            connection.call(
                destination = NM_BUS,
                path = wifiDev,
                interfaceName = NM_WIRELESS_IFACE,
                member = "RequestScan",
                signature = "a{sv}",
                values = listOf(emptyMap<String, Variant<*>>()),
            ).close()
            delay(SCAN_SETTLE_MS)
            refreshState(connection)
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            val msg = error.message ?: "Wi-Fi scan failed"
            _state.update { it.copy(errorMessage = msg) }
            msg
        } finally {
            scanningFlag = false
            _state.update { it.copy(scanning = false) }
        }
    }

    override suspend fun connect(ssid: String, password: String?): String? = withContext(Dispatchers.IO) {
        val connection = bus ?: return@withContext "System D-Bus unavailable"
        val wifiDev = cachedWifiDevicePath ?: return@withContext "No Wi-Fi device available"
        val targetAp = _state.value.networks.firstOrNull { it.ssid == ssid }?.accessPointPath.orEmpty().ifBlank { "/" }
        val savedConn = cachedSavedBySsid[ssid]
        _state.update { it.copy(busySsid = ssid, errorMessage = null) }
        try {
            if (password.isNullOrBlank() && savedConn != null) {
                connection.call(
                    destination = NM_BUS,
                    path = NM_PATH,
                    interfaceName = NM_IFACE,
                    member = "ActivateConnection",
                    signature = "ooo",
                    values = listOf(DBusPath(savedConn), DBusPath(wifiDev), DBusPath(targetAp)),
                ).close()
            } else {
                val settings = buildWifiSettings(ssid, password)
                connection.call(
                    destination = NM_BUS,
                    path = NM_PATH,
                    interfaceName = NM_IFACE,
                    member = "AddAndActivateConnection",
                    signature = "a{sa{sv}}oo",
                    values = listOf(settings, DBusPath(wifiDev), DBusPath(targetAp)),
                ).close()
            }
            refreshState(connection)
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            val msg = error.message ?: "Failed to connect to $ssid"
            _state.update { it.copy(errorMessage = msg) }
            msg
        } finally {
            _state.update { it.copy(busySsid = null) }
        }
    }

    override suspend fun disconnect(): String? = withContext(Dispatchers.IO) {
        val connection = bus ?: return@withContext "System D-Bus unavailable"
        val activeConn = _state.value.activeConnectionPath
        val wifiDev = cachedWifiDevicePath
        try {
            if (activeConn != null && activeConn != "/") {
                connection.call(
                    destination = NM_BUS,
                    path = NM_PATH,
                    interfaceName = NM_IFACE,
                    member = "DeactivateConnection",
                    signature = "o",
                    values = listOf(DBusPath(activeConn)),
                ).close()
            } else if (wifiDev != null) {
                connection.call(
                    destination = NM_BUS,
                    path = wifiDev,
                    interfaceName = NM_DEVICE_IFACE,
                    member = "Disconnect",
                ).close()
            } else {
                return@withContext "No active Wi-Fi connection"
            }
            refreshState(connection)
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            val msg = error.message ?: "Failed to disconnect Wi-Fi"
            _state.update { it.copy(errorMessage = msg) }
            msg
        }
    }

    private suspend fun refreshState(connection: DesktopBus) {
        if (!safeHasNameOwner(connection, NM_BUS)) {
            cachedWifiDevicePath = null
            cachedSavedBySsid = emptyMap()
            _state.value = NetworkState(available = false)
            return
        }

        val rootProps = runCatching {
            readAllDbusProperties(connection, NM_BUS, NM_PATH, NM_IFACE)
        }.getOrElse { error ->
            _state.value = _state.value.copy(available = false, errorMessage = error.message)
            return
        }

        val wifiEnabled = anyToBoolean(rootProps["WirelessEnabled"]) == true
        val hardwareEnabled = anyToBoolean(rootProps["WirelessHardwareEnabled"]) != false
        val primaryConnPath = anyToObjectPath(rootProps["PrimaryConnection"])?.takeIf { it != "/" }
        val primaryTypeStr = anyToString(rootProps["PrimaryConnectionType"]).orEmpty()
        val activeConnPaths = anyToObjectPaths(rootProps["ActiveConnections"])
        val devicePaths = anyToObjectPaths(rootProps["AllDevices"])

        val savedBySsid = readSavedWifiConnections(connection)
        cachedSavedBySsid = savedBySsid

        var wifiDevPath: String? = null
        var ethernetConnected = false
        for (devPath in devicePaths) {
            val devProps = runCatching {
                readAllDbusProperties(connection, NM_BUS, devPath, NM_DEVICE_IFACE)
            }.getOrNull() ?: continue
            val devType = anyToInt(devProps["DeviceType"]) ?: 0
            val devState = anyToInt(devProps["State"]) ?: 0
            when (devType) {
                NM_DEVICE_TYPE_WIFI -> if (wifiDevPath == null) wifiDevPath = devPath
                NM_DEVICE_TYPE_ETHERNET -> if (devState == NM_DEVICE_STATE_ACTIVATED) ethernetConnected = true
            }
        }
        cachedWifiDevicePath = wifiDevPath

        var activeApPath: String? = null
        var activeWifiConnPath: String? = null
        for (connPath in activeConnPaths) {
            if (connPath == "/") continue
            val activeProps = runCatching {
                readAllDbusProperties(connection, NM_BUS, connPath, NM_ACTIVE_CONN_IFACE)
            }.getOrNull() ?: continue
            val connType = anyToString(activeProps["Type"]).orEmpty()
            if (connType == WIFI_CONN_TYPE) {
                activeWifiConnPath = connPath
                val specObj = anyToObjectPath(activeProps["SpecificObject"])?.takeIf { it != "/" }
                if (specObj != null) activeApPath = specObj
                break
            }
        }

        val networks = if (wifiDevPath != null && wifiEnabled) {
            val wirelessProps = runCatching {
                readAllDbusProperties(connection, NM_BUS, wifiDevPath, NM_WIRELESS_IFACE)
            }.getOrDefault(emptyMap())
            if (activeApPath == null) {
                activeApPath = anyToObjectPath(wirelessProps["ActiveAccessPoint"])?.takeIf { it != "/" }
            }
            readAccessPoints(connection, wifiDevPath, activeApPath, savedBySsid)
        } else {
            emptyList()
        }

        val activeWifiNet = networks.firstOrNull { it.connected }
        val primaryKind = when {
            primaryTypeStr == WIFI_CONN_TYPE || activeWifiNet != null || activeWifiConnPath != null -> NetworkKind.Wifi
            primaryTypeStr == ETHERNET_CONN_TYPE || ethernetConnected -> NetworkKind.Ethernet
            primaryConnPath != null -> NetworkKind.Other
            else -> NetworkKind.None
        }

        _state.update { prev ->
            NetworkState(
                available = true,
                wifiEnabled = wifiEnabled,
                wifiHardwareEnabled = hardwareEnabled,
                scanning = scanningFlag,
                primaryType = primaryKind,
                activeSsid = activeWifiNet?.ssid,
                activeStrength = activeWifiNet?.strength ?: 0,
                activeConnectionPath = activeWifiConnPath,
                networks = networks,
                busySsid = prev.busySsid,
                errorMessage = prev.errorMessage,
            )
        }
    }

    private suspend fun readSavedWifiConnections(connection: DesktopBus): Map<String, String> {
        val paths = runCatching {
            connection.call(
                destination = NM_BUS,
                path = NM_SETTINGS_PATH,
                interfaceName = NM_SETTINGS_IFACE,
                member = "ListConnections",
            ).use { reply ->
                anyToObjectPaths(reply.values.firstOrNull())
            }
        }.getOrDefault(emptyList())

        val result = LinkedHashMap<String, String>()
        for (path in paths) {
            val settingsMap = runCatching {
                connection.call(
                    destination = NM_BUS,
                    path = path,
                    interfaceName = NM_SETTINGS_CONN_IFACE,
                    member = "GetSettings",
                ).use { reply ->
                    reply.values.firstOrNull() as? Map<*, *>
                }
            }.getOrNull() ?: continue
            val wifiSection = anyToNestedStringMap(settingsMap[WIFI_CONN_TYPE])
            val ssidBytes = anyToBytes(wifiSection["ssid"]) ?: continue
            val ssid = decodeSsid(ssidBytes) ?: continue
            result.putIfAbsent(ssid, path)
        }
        return result
    }

    private suspend fun readAccessPoints(
        connection: DesktopBus,
        wifiDevPath: String,
        activeApPath: String?,
        savedBySsid: Map<String, String>,
    ): List<WifiNetworkSummary> {
        val apPaths = runCatching {
            connection.call(
                destination = NM_BUS,
                path = wifiDevPath,
                interfaceName = NM_WIRELESS_IFACE,
                member = "GetAccessPoints",
            ).use { reply ->
                anyToObjectPaths(reply.values.firstOrNull())
            }
        }.getOrDefault(emptyList())

        val allPaths = if (activeApPath != null && activeApPath !in apPaths) {
            apPaths + activeApPath
        } else {
            apPaths
        }

        val dedup = LinkedHashMap<String, WifiNetworkSummary>()
        for (apPath in allPaths) {
            val props = runCatching {
                readAllDbusProperties(connection, NM_BUS, apPath, NM_AP_IFACE)
            }.getOrNull() ?: continue
            val ssidBytes = anyToBytes(props["Ssid"]) ?: continue
            val ssid = decodeSsid(ssidBytes) ?: continue
            val strength = (anyToUIntPercent(props["Strength"]) ?: 0).coerceIn(0, 100)
            val flags = anyToInt(props["Flags"]) ?: 0
            val wpaFlags = anyToInt(props["WpaFlags"]) ?: 0
            val rsnFlags = anyToInt(props["RsnFlags"]) ?: 0
            val secured = flags != 0 || wpaFlags != 0 || rsnFlags != 0
            val connected = apPath == activeApPath
            val candidate = WifiNetworkSummary(
                ssid = ssid,
                strength = strength,
                secured = secured,
                connected = connected,
                saved = ssid in savedBySsid,
                accessPointPath = apPath,
            )
            val existing = dedup[ssid]
            if (existing == null ||
                (candidate.connected && !existing.connected) ||
                (!existing.connected && candidate.strength > existing.strength)
            ) {
                dedup[ssid] = candidate
            }
        }
        return dedup.values.sortedWith(
            compareByDescending<WifiNetworkSummary> { it.connected }
                .thenByDescending { it.saved }
                .thenByDescending { it.strength }
                .thenBy { it.ssid.lowercase() },
        )
    }

    private fun buildWifiSettings(
        ssid: String,
        password: String?,
    ): Map<String, Map<String, Variant<*>>> = buildMap {
        put(
            "connection",
            mapOf(
                "type" to Variant(WIFI_CONN_TYPE),
                "id" to Variant(ssid),
            ),
        )
        put(
            WIFI_CONN_TYPE,
            mapOf(
                "ssid" to Variant(ssid.toByteArray(Charsets.UTF_8)),
                "mode" to Variant("infrastructure"),
            ),
        )
        if (!password.isNullOrBlank()) {
            put(
                "802-11-wireless-security",
                mapOf(
                    "key-mgmt" to Variant("wpa-psk"),
                    "psk" to Variant(password),
                ),
            )
        }
    }

    private fun onPropertiesChanged(call: DbusCall) {
        if (closed.get()) return
        val iface = runCatching { call.string(0) }.getOrNull() ?: return
        if (iface.startsWith(NM_IFACE)) {
            refreshChannel.trySend(Unit)
        }
    }

    private fun onNameOwnerChanged(call: DbusCall) {
        if (closed.get()) return
        val name = runCatching { call.string(0) }.getOrNull() ?: return
        if (name == NM_BUS) {
            refreshChannel.trySend(Unit)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        refreshChannel.close()
        subscriptions.forEach { runCatching { it.close() } }
        subscriptions.clear()
        job.cancel()
    }

    suspend fun awaitClosed() {
        job.join()
        if (started.get()) stopped.await()
    }

    private companion object {
        const val NM_BUS = "org.freedesktop.NetworkManager"
        const val NM_PATH = "/org/freedesktop/NetworkManager"
        const val NM_IFACE = "org.freedesktop.NetworkManager"
        const val NM_DEVICE_IFACE = "org.freedesktop.NetworkManager.Device"
        const val NM_WIRELESS_IFACE = "org.freedesktop.NetworkManager.Device.Wireless"
        const val NM_AP_IFACE = "org.freedesktop.NetworkManager.AccessPoint"
        const val NM_ACTIVE_CONN_IFACE = "org.freedesktop.NetworkManager.Connection.Active"
        const val NM_SETTINGS_PATH = "/org/freedesktop/NetworkManager/Settings"
        const val NM_SETTINGS_IFACE = "org.freedesktop.NetworkManager.Settings"
        const val NM_SETTINGS_CONN_IFACE = "org.freedesktop.NetworkManager.Settings.Connection"

        const val NM_DEVICE_TYPE_ETHERNET = 1
        const val NM_DEVICE_TYPE_WIFI = 2
        const val NM_DEVICE_STATE_ACTIVATED = 100

        const val WIFI_CONN_TYPE = "802-11-wireless"
        const val ETHERNET_CONN_TYPE = "802-3-ethernet"
        const val SCAN_SETTLE_MS = 600L

        fun decodeSsid(bytes: ByteArray): String? {
            if (bytes.isEmpty() || bytes.all { it == 0.toByte() }) return null
            return bytes.toString(Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
        }
    }
}
