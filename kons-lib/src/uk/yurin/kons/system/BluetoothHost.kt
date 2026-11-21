// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.system

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.types.Variant
import org.slf4j.LoggerFactory
import uk.yurin.kons.dbus.DbusCall
import uk.yurin.kons.dbus.DesktopBus
import uk.yurin.kons.scope.BluetoothControls
import uk.yurin.kons.scope.BluetoothDeviceSummary
import uk.yurin.kons.scope.BluetoothState

/**
 * Discovers and controls Bluetooth adapters and devices via `org.bluez` over system D-Bus.
 */
internal class BluetoothHost(
    parentScope: CoroutineScope,
    private val busProvider: SystemBusProvider,
) : BluetoothControls, AutoCloseable {
    private val logger = LoggerFactory.getLogger(BluetoothHost::class.java)
    private val job = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext.minusKey(Job) + job)
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val weStartedDiscovery = AtomicBoolean(false)
    private val stopped = CompletableDeferred<Unit>()
    private val refreshChannel = Channel<Unit>(Channel.CONFLATED)
    private val subscriptions = mutableListOf<AutoCloseable>()

    private val _state = MutableStateFlow(BluetoothState())
    override val state: StateFlow<BluetoothState> = _state.asStateFlow()

    @Volatile
    private var bus: DesktopBus? = null
    @Volatile
    private var adapterPath: String? = null

    fun start() {
        if (closed.get() || !started.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            try {
                val connection = busProvider.getOrConnect()
                if (connection == null || closed.get()) {
                    _state.value = BluetoothState(
                        available = false,
                        errorMessage = busProvider.lastError ?: "System D-Bus unavailable",
                    )
                    return@launch
                }
                bus = connection
                subscriptions += connection.onDisconnect { cause ->
                    logger.debug("BluetoothHost system bus disconnected: {}", cause.message)
                    _state.value = BluetoothState(available = false, errorMessage = cause.message)
                }
                subscriptions += connection.subscribeSignal(
                    interfaceName = DBUS_OBJECT_MANAGER_IFACE,
                    member = "InterfacesAdded",
                    path = "/",
                    listener = { refreshChannel.trySend(Unit) },
                )
                subscriptions += connection.subscribeSignal(
                    interfaceName = DBUS_OBJECT_MANAGER_IFACE,
                    member = "InterfacesRemoved",
                    path = "/",
                    listener = { refreshChannel.trySend(Unit) },
                )
                subscriptions += connection.subscribeSignal(
                    interfaceName = DBUS_PROPERTIES_IFACE,
                    member = "PropertiesChanged",
                    listener = ::onPropertiesChanged,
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
                logger.debug("BluetoothHost stopped with error", error)
                _state.value = BluetoothState(available = false, errorMessage = error.message)
            } finally {
                if (weStartedDiscovery.compareAndSet(true, false)) {
                    val currentAdapter = adapterPath
                    val currentBus = bus
                    if (currentAdapter != null && currentBus != null) {
                        withContext(NonCancellable + Dispatchers.IO) {
                            withTimeoutOrNull(400L) {
                                runCatching {
                                    currentBus.call(
                                        destination = BLUEZ_BUS,
                                        path = currentAdapter,
                                        interfaceName = ADAPTER_IFACE,
                                        member = "StopDiscovery",
                                    ).close()
                                }
                            }
                        }
                    }
                }
                stopped.complete(Unit)
            }
        }
    }

    override suspend fun setPowered(enabled: Boolean): String? = withContext(Dispatchers.IO) {
        val connection = bus ?: return@withContext "System D-Bus unavailable"
        val adapter = adapterPath ?: return@withContext "No Bluetooth adapter found"
        try {
            if (!enabled) weStartedDiscovery.set(false)
            setDbusProperty(
                bus = connection,
                destination = BLUEZ_BUS,
                path = adapter,
                interfaceName = ADAPTER_IFACE,
                propertyName = "Powered",
                value = Variant(enabled),
            )
            refreshChannel.trySend(Unit)
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            val msg = error.message ?: "Failed to update Bluetooth power"
            _state.update { it.copy(errorMessage = msg) }
            msg
        }
    }

    override suspend fun setDiscovering(enabled: Boolean): String? = withContext(Dispatchers.IO) {
        val connection = bus ?: return@withContext "System D-Bus unavailable"
        val adapter = adapterPath ?: return@withContext "No Bluetooth adapter found"
        try {
            if (enabled) {
                weStartedDiscovery.set(true)
                connection.call(
                    destination = BLUEZ_BUS,
                    path = adapter,
                    interfaceName = ADAPTER_IFACE,
                    member = "StartDiscovery",
                ).close()
            } else {
                weStartedDiscovery.set(false)
                runCatching {
                    connection.call(
                        destination = BLUEZ_BUS,
                        path = adapter,
                        interfaceName = ADAPTER_IFACE,
                        member = "StopDiscovery",
                    ).close()
                }
            }
            refreshChannel.trySend(Unit)
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (enabled) weStartedDiscovery.set(false)
            val msg = error.message ?: "Failed to toggle Bluetooth discovery"
            _state.update { it.copy(errorMessage = msg) }
            msg
        }
    }

    override suspend fun connect(address: String): String? = withDevice(address) { conn, devicePath ->
        conn.call(BLUEZ_BUS, devicePath, DEVICE_IFACE, "Connect").close()
    }

    override suspend fun disconnect(address: String): String? = withDevice(address) { conn, devicePath ->
        conn.call(BLUEZ_BUS, devicePath, DEVICE_IFACE, "Disconnect").close()
    }

    override suspend fun pair(address: String): String? = withDevice(address) { conn, devicePath ->
        conn.call(BLUEZ_BUS, devicePath, DEVICE_IFACE, "Pair").close()
        runCatching {
            setDbusProperty(conn, BLUEZ_BUS, devicePath, DEVICE_IFACE, "Trusted", Variant(true))
        }
        runCatching {
            conn.call(BLUEZ_BUS, devicePath, DEVICE_IFACE, "Connect").close()
        }
    }

    override suspend fun remove(address: String): String? = withDevice(address) { conn, devicePath ->
        val adapter = adapterPath ?: error("No Bluetooth adapter found")
        conn.call(
            destination = BLUEZ_BUS,
            path = adapter,
            interfaceName = ADAPTER_IFACE,
            member = "RemoveDevice",
            signature = "o",
            values = listOf(DBusPath(devicePath)),
        ).close()
    }

    private suspend fun withDevice(
        address: String,
        action: suspend (DesktopBus, String) -> Unit,
    ): String? = withContext(Dispatchers.IO) {
        val connection = bus ?: return@withContext "System D-Bus unavailable"
        val device = _state.value.devices.firstOrNull { it.address.equals(address, ignoreCase = true) }
            ?: return@withContext "Device $address not found"
        _state.update { it.copy(busyAddress = device.address, errorMessage = null) }
        try {
            action(connection, device.path)
            refreshState(connection)
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            val msg = error.message ?: "Bluetooth operation failed"
            _state.update { it.copy(errorMessage = msg) }
            msg
        } finally {
            _state.update { it.copy(busyAddress = null) }
        }
    }

    private suspend fun refreshState(connection: DesktopBus) {
        if (!safeHasNameOwner(connection, BLUEZ_BUS)) {
            adapterPath = null
            _state.value = BluetoothState(available = false)
            return
        }

        val managedObjects = runCatching {
            connection.call(
                destination = BLUEZ_BUS,
                path = "/",
                interfaceName = DBUS_OBJECT_MANAGER_IFACE,
                member = "GetManagedObjects",
            ).use { reply ->
                @Suppress("UNCHECKED_CAST")
                reply.values.firstOrNull() as? Map<Any?, Any?>
            }
        }.getOrElse { error ->
            _state.value = BluetoothState(available = false, errorMessage = error.message)
            return
        } ?: emptyMap()

        var foundAdapterPath: String? = null
        var adapterProps: Map<String, Any?> = emptyMap()
        val rawDevices = mutableListOf<BluetoothDeviceSummary>()

        for ((rawPath, rawIfaces) in managedObjects) {
            val path = anyToObjectPath(rawPath) ?: continue
            val ifaces = anyToNestedStringMap(rawIfaces)
            val adapterMap = ifaces[ADAPTER_IFACE]
            if (foundAdapterPath == null && adapterMap != null) {
                foundAdapterPath = path
                adapterProps = anyToNestedStringMap(adapterMap)
            }
        }

        if (foundAdapterPath == null) {
            adapterPath = null
            _state.value = BluetoothState(available = false)
            return
        }
        adapterPath = foundAdapterPath

        for ((rawPath, rawIfaces) in managedObjects) {
            val path = anyToObjectPath(rawPath) ?: continue
            val ifaces = anyToNestedStringMap(rawIfaces)
            val devMap = anyToNestedStringMap(ifaces[DEVICE_IFACE] ?: continue)
            val devAdapter = anyToObjectPath(devMap["Adapter"])
            if (devAdapter != null && devAdapter != foundAdapterPath) continue

            val address = anyToString(devMap["Address"]) ?: continue
            val rawName = anyToString(devMap["Name"]) ?: anyToString(devMap["Alias"])
            val paired = anyToBoolean(devMap["Paired"]) == true
            val trusted = anyToBoolean(devMap["Trusted"]) == true
            val connected = anyToBoolean(devMap["Connected"]) == true
            if (rawName.isNullOrBlank() && !paired && !connected && !trusted) continue

            val batteryProps = ifaces[BATTERY_IFACE]?.let(::anyToNestedStringMap)
            val batteryPct = batteryProps?.get("Percentage")?.let(::anyToUIntPercent)?.coerceIn(0, 100)
            val rssi = anyToInt(devMap["RSSI"])
            val icon = anyToString(devMap["Icon"])
            val name = rawName?.takeIf { it.isNotBlank() } ?: address

            rawDevices += BluetoothDeviceSummary(
                path = path,
                address = address,
                name = name,
                icon = icon,
                paired = paired,
                trusted = trusted,
                connected = connected,
                batteryPercentage = batteryPct,
                rssi = rssi,
            )
        }

        val sortedDevices = rawDevices.sortedWith(
            compareByDescending<BluetoothDeviceSummary> { it.connected }
                .thenByDescending { it.paired }
                .thenByDescending { it.rssi ?: Int.MIN_VALUE }
                .thenBy { it.name.lowercase() },
        )

        val powered = anyToBoolean(adapterProps["Powered"]) == true
        val discovering = anyToBoolean(adapterProps["Discovering"]) == true
        val adapterName = anyToString(adapterProps["Alias"])
            ?: anyToString(adapterProps["Name"])
            ?: "Bluetooth"

        _state.update { prev ->
            BluetoothState(
                available = true,
                powered = powered,
                discovering = discovering,
                adapterName = adapterName,
                devices = sortedDevices,
                busyAddress = prev.busyAddress,
                errorMessage = prev.errorMessage,
            )
        }
    }

    private fun onPropertiesChanged(call: DbusCall) {
        if (closed.get()) return
        val iface = runCatching { call.string(0) }.getOrNull() ?: return
        if (iface == ADAPTER_IFACE || iface == DEVICE_IFACE || iface == BATTERY_IFACE) {
            refreshChannel.trySend(Unit)
        }
    }

    private fun onNameOwnerChanged(call: DbusCall) {
        if (closed.get()) return
        val name = runCatching { call.string(0) }.getOrNull() ?: return
        if (name == BLUEZ_BUS) {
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
        const val BLUEZ_BUS = "org.bluez"
        const val ADAPTER_IFACE = "org.bluez.Adapter1"
        const val DEVICE_IFACE = "org.bluez.Device1"
        const val BATTERY_IFACE = "org.bluez.Battery1"
    }
}
