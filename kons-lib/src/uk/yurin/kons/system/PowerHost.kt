// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.system

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.slf4j.LoggerFactory
import uk.yurin.kons.dbus.DbusCall
import uk.yurin.kons.dbus.DbusReply
import uk.yurin.kons.dbus.DesktopBus
import uk.yurin.kons.scope.BatteryStatus
import uk.yurin.kons.scope.PowerControls
import uk.yurin.kons.scope.PowerState

/** Session lifecycle events reported by `org.freedesktop.login1`. */
sealed interface SessionPowerEvent {
    data object LockRequested : SessionPowerEvent
    data object UnlockRequested : SessionPowerEvent
    data class PrepareForSleep(val starting: Boolean, val onReadyForSleep: () -> Unit) : SessionPowerEvent
}

/**
 * Monitors battery status via `org.freedesktop.UPower`, power profiles via
 * `org.freedesktop.UPower.PowerProfiles` (or `net.hadess.PowerProfiles`), and
 * session power actions via `org.freedesktop.login1`.
 */
internal class PowerHost(
    parentScope: CoroutineScope,
    private val busProvider: SystemBusProvider,
) : PowerControls, AutoCloseable {
    private val logger = LoggerFactory.getLogger(PowerHost::class.java)
    private val job = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext.minusKey(Job) + job)
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val stopped = CompletableDeferred<Unit>()
    private val refreshChannel = Channel<Unit>(Channel.CONFLATED)
    private val subscriptions = mutableListOf<AutoCloseable>()

    private val _state = MutableStateFlow(PowerState())
    override val state: StateFlow<PowerState> = _state.asStateFlow()

    private val _sessionEvents = MutableSharedFlow<SessionPowerEvent>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val sessionEvents: SharedFlow<SessionPowerEvent> = _sessionEvents.asSharedFlow()

    @Volatile
    private var bus: DesktopBus? = null
    @Volatile
    private var activeProfilesService: ProfilesEndpoint? = null
    @Volatile
    private var loginSessionPath: String? = null
    private val inhibitorLock = Any()
    private var sleepInhibitorReply: DbusReply? = null

    fun start() {
        if (closed.get() || !started.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            try {
                val connection = busProvider.getOrConnect()
                if (connection == null || closed.get()) {
                    _state.value = PowerState(
                        available = false,
                        errorMessage = busProvider.lastError ?: "System D-Bus unavailable",
                    )
                    return@launch
                }
                bus = connection
                subscriptions += connection.onDisconnect { cause ->
                    logger.debug("PowerHost system bus disconnected: {}", cause.message)
                    _state.value = PowerState(available = false, errorMessage = cause.message)
                }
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
                subscriptions += connection.subscribeSignal(
                    interfaceName = LOGIN1_MANAGER_IFACE,
                    member = "PrepareForSleep",
                    path = LOGIN1_PATH,
                    listener = ::onPrepareForSleep,
                )
                subscriptions += connection.subscribeSignal(
                    interfaceName = LOGIN1_SESSION_IFACE,
                    member = "Lock",
                    listener = ::onSessionLockSignal,
                )
                subscriptions += connection.subscribeSignal(
                    interfaceName = LOGIN1_SESSION_IFACE,
                    member = "Unlock",
                    listener = ::onSessionUnlockSignal,
                )

                resolveLoginSession(connection)
                acquireSleepInhibitor(connection)
                refreshState(connection)
                for (signal in refreshChannel) {
                    if (closed.get()) break
                    refreshState(connection)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                logger.debug("PowerHost stopped with error", error)
                _state.value = PowerState(available = false, errorMessage = error.message)
            } finally {
                stopped.complete(Unit)
            }
        }
    }

    override suspend fun setPowerProfile(profile: String): String? = withContext(Dispatchers.IO) {
        val connection = bus ?: return@withContext "System D-Bus unavailable"
        val endpoint = activeProfilesService ?: return@withContext "Power profiles service unavailable"
        try {
            setDbusProperty(
                bus = connection,
                destination = endpoint.busName,
                path = endpoint.path,
                interfaceName = endpoint.interfaceName,
                propertyName = "ActiveProfile",
                value = Variant(profile),
            )
            refreshChannel.trySend(Unit)
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            error.message ?: "Failed to set power profile"
        }
    }

    override suspend fun suspendSystem(): String? = callLogin1("Suspend")
    override suspend fun reboot(): String? = callLogin1("Reboot")
    override suspend fun powerOff(): String? = callLogin1("PowerOff")

    fun setLockedHint(locked: Boolean) {
        val connection = bus ?: return
        val sessionPath = loginSessionPath ?: return
        scope.launch(Dispatchers.IO) {
            runCatching {
                connection.call(
                    destination = LOGIN1_BUS,
                    path = sessionPath,
                    interfaceName = LOGIN1_SESSION_IFACE,
                    member = "SetLockedHint",
                    signature = "b",
                    values = listOf(locked),
                ).close()
            }
        }
    }

    private suspend fun resolveLoginSession(connection: DesktopBus) {
        if (!safeHasNameOwner(connection, LOGIN1_BUS)) return
        val envSession = System.getenv("XDG_SESSION_ID")?.takeIf { it.isNotBlank() }
        val resolved = runCatching {
            if (envSession != null) {
                connection.call(
                    destination = LOGIN1_BUS,
                    path = LOGIN1_PATH,
                    interfaceName = LOGIN1_MANAGER_IFACE,
                    member = "GetSession",
                    signature = "s",
                    values = listOf(envSession),
                ).use { (it.values.firstOrNull() as? DBusPath)?.path }
            } else {
                null
            }
        }.getOrNull() ?: runCatching {
            connection.call(
                destination = LOGIN1_BUS,
                path = LOGIN1_PATH,
                interfaceName = LOGIN1_MANAGER_IFACE,
                member = "GetSessionByPID",
                signature = "u",
                values = listOf(UInt32(ProcessHandle.current().pid())),
            ).use { (it.values.firstOrNull() as? DBusPath)?.path }
        }.getOrNull()
        loginSessionPath = resolved
    }

    private suspend fun acquireSleepInhibitor(connection: DesktopBus) {
        if (!connection.fileDescriptorsSupported || !safeHasNameOwner(connection, LOGIN1_BUS)) return
        runCatching {
            val reply = connection.call(
                destination = LOGIN1_BUS,
                path = LOGIN1_PATH,
                interfaceName = LOGIN1_MANAGER_IFACE,
                member = "Inhibit",
                signature = "ssss",
                values = listOf("sleep", "Kons", "Lock screen before suspend", "delay"),
            )
            var previous: DbusReply? = null
            var discardNew = false
            synchronized(inhibitorLock) {
                if (closed.get()) {
                    discardNew = true
                } else {
                    previous = sleepInhibitorReply
                    sleepInhibitorReply = reply
                }
            }
            if (discardNew) runCatching { reply.close() }
            previous?.let { runCatching { it.close() } }
        }
    }

    private fun releaseSleepInhibitor() {
        val existing = synchronized(inhibitorLock) {
            val current = sleepInhibitorReply
            sleepInhibitorReply = null
            current
        }
        existing?.let { runCatching { it.close() } }
    }

    private fun onPrepareForSleep(call: DbusCall) {
        if (closed.get()) return
        val starting = (call.values.firstOrNull() as? Boolean) ?: return
        if (starting) {
            _sessionEvents.tryEmit(SessionPowerEvent.PrepareForSleep(starting = true) {
                releaseSleepInhibitor()
            })
        } else {
            _sessionEvents.tryEmit(SessionPowerEvent.PrepareForSleep(starting = false) {})
            val connection = bus
            if (connection != null) {
                scope.launch(Dispatchers.IO) { acquireSleepInhibitor(connection) }
            }
        }
    }

    private fun onSessionLockSignal(call: DbusCall) {
        if (closed.get()) return
        val expected = loginSessionPath
        if (expected != null && call.path != expected) return
        _sessionEvents.tryEmit(SessionPowerEvent.LockRequested)
    }

    private fun onSessionUnlockSignal(call: DbusCall) {
        if (closed.get()) return
        val expected = loginSessionPath
        if (expected != null && call.path != expected) return
        _sessionEvents.tryEmit(SessionPowerEvent.UnlockRequested)
    }

    private suspend fun callLogin1(member: String): String? = withContext(Dispatchers.IO) {
        val connection = bus ?: return@withContext "System D-Bus unavailable"
        try {
            connection.call(
                destination = LOGIN1_BUS,
                path = LOGIN1_PATH,
                interfaceName = LOGIN1_MANAGER_IFACE,
                member = member,
                signature = "b",
                values = listOf(false),
            ).close()
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            error.message ?: "Power action $member failed"
        }
    }

    private suspend fun refreshState(connection: DesktopBus) {
        var upowerOk = false
        var hasBattery = false
        var pct = 0.0
        var batteryStatus = BatteryStatus.Unknown
        var timeToEmpty = 0L
        var timeToFull = 0L

        if (safeHasNameOwner(connection, UPOWER_BUS)) {
            runCatching {
                val props = readAllDbusProperties(
                    bus = connection,
                    destination = UPOWER_BUS,
                    path = UPOWER_DISPLAY_PATH,
                    interfaceName = UPOWER_DEVICE_IFACE,
                )
                upowerOk = true
                val present = anyToBoolean(props["IsPresent"]) == true
                val type = anyToInt(props["Type"]) ?: 0
                hasBattery = present && (type == UPOWER_TYPE_BATTERY || (anyToDouble(props["Percentage"]) ?: 0.0) > 0.0)
                pct = (anyToDouble(props["Percentage"]) ?: 0.0).coerceIn(0.0, 100.0)
                batteryStatus = mapBatteryState(anyToInt(props["State"]) ?: 0)
                timeToEmpty = (anyToLong(props["TimeToEmpty"]) ?: 0L).coerceAtLeast(0L)
                timeToFull = (anyToLong(props["TimeToFull"]) ?: 0L).coerceAtLeast(0L)
            }
        }

        val endpoint = resolveProfilesEndpoint(connection)
        activeProfilesService = endpoint
        var activeProfile: String? = null
        var availableProfiles: List<String> = emptyList()
        if (endpoint != null) {
            runCatching {
                val props = readAllDbusProperties(
                    bus = connection,
                    destination = endpoint.busName,
                    path = endpoint.path,
                    interfaceName = endpoint.interfaceName,
                )
                activeProfile = anyToString(props["ActiveProfile"])
                val rawList = unwrapVariant(props["Profiles"]) as? Iterable<*>
                availableProfiles = rawList?.mapNotNull { entry ->
                    anyToString(anyToNestedStringMap(entry)["Profile"])
                }.orEmpty()
            }
        }

        var loginOk = false
        var canSuspend = false
        var canReboot = false
        var canPowerOff = false
        if (safeHasNameOwner(connection, LOGIN1_BUS)) {
            loginOk = true
            canSuspend = queryLogin1Can(connection, "CanSuspend")
            canReboot = queryLogin1Can(connection, "CanReboot")
            canPowerOff = queryLogin1Can(connection, "CanPowerOff")
        }

        _state.value = PowerState(
            available = upowerOk || endpoint != null || loginOk,
            hasBattery = hasBattery,
            batteryPercentage = pct,
            batteryStatus = batteryStatus,
            timeToEmptySeconds = timeToEmpty,
            timeToFullSeconds = timeToFull,
            activeProfile = activeProfile,
            availableProfiles = availableProfiles,
            canSuspend = canSuspend,
            canReboot = canReboot,
            canPowerOff = canPowerOff,
            errorMessage = null,
        )
    }

    private suspend fun resolveProfilesEndpoint(connection: DesktopBus): ProfilesEndpoint? =
        PROFILE_ENDPOINTS.firstOrNull { safeHasNameOwner(connection, it.busName) }

    private suspend fun queryLogin1Can(connection: DesktopBus, member: String): Boolean =
        runCatching {
            connection.call(
                destination = LOGIN1_BUS,
                path = LOGIN1_PATH,
                interfaceName = LOGIN1_MANAGER_IFACE,
                member = member,
            ).use { reply ->
                (reply.values.firstOrNull() as? String) == "yes"
            }
        }.getOrDefault(false)

    private fun onPropertiesChanged(call: DbusCall) {
        if (closed.get()) return
        val iface = runCatching { call.string(0) }.getOrNull() ?: return
        if (iface == UPOWER_DEVICE_IFACE ||
            iface == UPOWER_PROFILES_BUS ||
            iface == HADESS_PROFILES_BUS
        ) {
            refreshChannel.trySend(Unit)
        }
    }

    private fun onNameOwnerChanged(call: DbusCall) {
        if (closed.get()) return
        val name = runCatching { call.string(0) }.getOrNull() ?: return
        if (name == UPOWER_BUS || name == UPOWER_PROFILES_BUS || name == HADESS_PROFILES_BUS || name == LOGIN1_BUS) {
            refreshChannel.trySend(Unit)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        releaseSleepInhibitor()
        refreshChannel.close()
        subscriptions.forEach { runCatching { it.close() } }
        subscriptions.clear()
        job.cancel()
    }

    suspend fun awaitClosed() {
        job.join()
        if (started.get()) stopped.await()
    }

    private data class ProfilesEndpoint(
        val busName: String,
        val path: String,
        val interfaceName: String,
    )

    private companion object {
        const val UPOWER_BUS = "org.freedesktop.UPower"
        const val UPOWER_DISPLAY_PATH = "/org/freedesktop/UPower/devices/DisplayDevice"
        const val UPOWER_DEVICE_IFACE = "org.freedesktop.UPower.Device"
        const val UPOWER_TYPE_BATTERY = 2

        const val UPOWER_PROFILES_BUS = "org.freedesktop.UPower.PowerProfiles"
        const val HADESS_PROFILES_BUS = "net.hadess.PowerProfiles"

        val PROFILE_ENDPOINTS = listOf(
            ProfilesEndpoint(
                busName = UPOWER_PROFILES_BUS,
                path = "/org/freedesktop/UPower/PowerProfiles",
                interfaceName = UPOWER_PROFILES_BUS,
            ),
            ProfilesEndpoint(
                busName = HADESS_PROFILES_BUS,
                path = "/net/hadess/PowerProfiles",
                interfaceName = HADESS_PROFILES_BUS,
            ),
        )

        const val LOGIN1_BUS = "org.freedesktop.login1"
        const val LOGIN1_PATH = "/org/freedesktop/login1"
        const val LOGIN1_MANAGER_IFACE = "org.freedesktop.login1.Manager"
        const val LOGIN1_SESSION_IFACE = "org.freedesktop.login1.Session"

        fun mapBatteryState(raw: Int): BatteryStatus = when (raw) {
            1 -> BatteryStatus.Charging
            2 -> BatteryStatus.Discharging
            3 -> BatteryStatus.Empty
            4 -> BatteryStatus.Full
            5 -> BatteryStatus.PendingCharge
            6 -> BatteryStatus.PendingDischarge
            else -> BatteryStatus.Unknown
        }
    }
}
