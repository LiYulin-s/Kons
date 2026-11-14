package uk.yurin.kons.notification

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.freedesktop.dbus.types.UInt32
import org.slf4j.LoggerFactory
import uk.yurin.kons.dbus.DbusFailure
import uk.yurin.kons.dbus.DbusInterface
import uk.yurin.kons.dbus.DbusMethod
import uk.yurin.kons.dbus.DbusReply
import uk.yurin.kons.dbus.DbusSignalSpec
import uk.yurin.kons.dbus.DesktopBus

/** Freedesktop notifications exported with dbus-java on the host's owner context. */
class DbusNotificationService(
    private val host: NotificationHost,
    scope: CoroutineScope,
    private val connectionFactory: () -> DesktopBus = { DesktopBus.connect() },
) : AutoCloseable {
    private enum class State { Idle, Starting, Running, Failed, Stopping, Closed }

    private data class PendingSignal(val member: String, val signature: String, val values: List<Any?>)

    private data class Running(
        val bus: DesktopBus,
        val export: AutoCloseable,
        val signals: Channel<PendingSignal>,
        val signalJob: Job,
        val disconnect: AutoCloseable,
        val subscription: AutoCloseable,
    )

    private val logger = LoggerFactory.getLogger(DbusNotificationService::class.java)
    private val lock = Any()
    private val handlerJob = SupervisorJob(scope.coroutineContext[Job])
    private val handlerContext = scope.coroutineContext.minusKey(Job) + handlerJob
    // Teardown must outlive composition cancellation, including a connection still being opened on IO.
    private val lifecycleJob = SupervisorJob()
    private val lifecycleScope = CoroutineScope(scope.coroutineContext.minusKey(Job) + lifecycleJob)
    private val stopped = CompletableDeferred<Unit>()
    private var state = State.Idle
    private var startupResult: CompletableDeferred<Result<Unit>>? = null
    private var startupJob: Job? = null
    private var running: Running? = null
    private val notificationListener: (NotificationEvent) -> Unit = { event ->
        if (event.item.origin == NotificationOrigin.Desktop) {
            when (event) {
                is NotificationEvent.Closed -> enqueueSignal(PendingSignal(
                    "NotificationClosed", "uu", listOf(UInt32(event.item.id.toLong()), UInt32(event.reason.code.toLong())),
                ))
                is NotificationEvent.ActionInvoked -> enqueueSignal(PendingSignal(
                    "ActionInvoked", "us", listOf(UInt32(event.item.id.toLong()), event.actionKey),
                ))
                is NotificationEvent.Discarded -> Unit
            }
        }
    }

    /** One startup attempt; concurrent callers await the same readiness result. */
    suspend fun start(): Result<Unit> {
        val result = synchronized(lock) {
            when (state) {
                State.Idle -> CompletableDeferred<Result<Unit>>().also { result ->
                    state = State.Starting
                    startupResult = result
                    startupJob = lifecycleScope.launch(start = CoroutineStart.LAZY) { startOnce(result) }
                }
                State.Starting, State.Running, State.Failed -> checkNotNull(startupResult)
                State.Stopping, State.Closed -> return Result.failure(closedFailure())
            }
        }
        startupJob?.start()
        return result.await()
    }

    private suspend fun startOnce(result: CompletableDeferred<Result<Unit>>) {
        var bus: DesktopBus? = null
        var export: AutoCloseable? = null
        var disconnect: AutoCloseable? = null
        var ownsName = false
        try {
            synchronized(lock) { if (state != State.Starting) throw closedFailure() }
            val connected = withContext(Dispatchers.IO) { connectionFactory() }
            bus = connected
            disconnect = connected.onDisconnect { error ->
                lifecycleScope.launch {
                    synchronized(lock) { startupResult?.complete(Result.failure(error)) }
                    logger.warn("Notification D-Bus connection lost", error)
                    close()
                }
            }
            val exported = synchronized(lock) {
                if (state != State.Starting) throw closedFailure()
                connected.export(OBJECT_PATH, handlerContext, listOf(notificationInterface()))
            }
            export = exported
            val nameResult = withContext(Dispatchers.IO) {
                synchronized(lock) { if (state != State.Starting) throw closedFailure() }
                connected.requestName(SERVICE_NAME, 4u)
            }
            if (nameResult != 1u) {
                throw DbusFailure("org.freedesktop.DBus.Error.NameExists", "$SERVICE_NAME already has an owner")
            }
            ownsName = true
            synchronized(lock) {
                if (state != State.Starting) throw closedFailure()
                val signals = Channel<PendingSignal>(Channel.UNLIMITED)
                val signalJob = lifecycleScope.launch {
                    for (signal in signals) {
                        try {
                            connected.emit(OBJECT_PATH, INTERFACE_NAME, signal.member, signal.signature, signal.values)
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (error: Throwable) {
                            logger.warn("Unable to emit notification signal ${signal.member}", error)
                        }
                    }
                }
                running = Running(connected, exported, signals, signalJob, checkNotNull(disconnect), host.subscribe(notificationListener))
                state = State.Running
                result.complete(Result.success(Unit))
            }
        } catch (error: Throwable) {
            runCatching { disconnect?.close() }.exceptionOrNull()?.let(error::addSuppressed)
            release(export, bus, ownsName)?.let(error::addSuppressed)
            synchronized(lock) {
                if (state == State.Starting) state = State.Failed
                result.complete(Result.failure(error))
            }
        }
    }

    private fun notificationInterface() = DbusInterface(
        name = INTERFACE_NAME,
        methods = listOf(
            DbusMethod(
                name = "GetCapabilities",
                inputSignature = "",
                outputSignature = "as",
                outputNames = listOf("capabilities"),
                handler = { whileRunning { DbusReply("as", listOf(CAPABILITIES)) } },
            ),
            DbusMethod(
                name = "Notify",
                inputSignature = "susssasa{sv}i",
                outputSignature = "u",
                inputNames = listOf("app_name", "replaces_id", "app_icon", "summary", "body", "actions", "hints", "expire_timeout"),
                outputNames = listOf("id"),
                handler = { call ->
                    whileRunning {
                        val timeout = call.values[7] as? Int
                            ?: throw DbusFailure("org.freedesktop.DBus.Error.InvalidArgs", "expire_timeout must be int32")
                        val id = host.notify(
                            appName = call.string(0),
                            replacesId = call.uint(1),
                            appIcon = call.string(2),
                            summary = call.string(3),
                            body = call.string(4),
                            actions = call.strings(5),
                            hints = call.options(6),
                            expireTimeout = timeout,
                        )
                        DbusReply("u", listOf(UInt32(id.toLong())))
                    }
                },
            ),
            DbusMethod(
                name = "CloseNotification",
                inputSignature = "u",
                outputSignature = "",
                inputNames = listOf("id"),
                handler = { call -> whileRunning { host.closeFromDbus(call.uint(0)); DbusReply() } },
            ),
            DbusMethod(
                name = "GetServerInformation",
                inputSignature = "",
                outputSignature = "ssss",
                outputNames = listOf("name", "vendor", "version", "spec_version"),
                handler = { whileRunning { DbusReply("ssss", SERVER_INFORMATION) } },
            ),
        ),
        signals = listOf(
            DbusSignalSpec("NotificationClosed", "uu", listOf("id", "reason")),
            DbusSignalSpec("ActionInvoked", "us", listOf("id", "action_key")),
        ),
    )

    private fun whileRunning(block: () -> DbusReply): DbusReply = synchronized(lock) {
        if (state != State.Running) throw closedFailure()
        block()
    }

    private fun enqueueSignal(signal: PendingSignal) = synchronized(lock) {
        if (state == State.Running) checkNotNull(running).signals.trySend(signal).getOrThrow()
    }

    override fun close() {
        synchronized(lock) {
            if (state == State.Stopping || state == State.Closed) return
            state = State.Stopping
            lifecycleScope.launch { stopOnce() }
        }
    }

    /** Waits for owner handlers, queued signals and IO connection teardown after [close]. */
    suspend fun awaitClosed() {
        stopped.await()
        lifecycleJob.join()
    }

    private suspend fun stopOnce() {
        startupJob?.join()
        val active = synchronized(lock) { running.also { running = null } }
        var failure: Throwable? = null
        fun record(error: Throwable) {
            if (failure == null) failure = error else failure.addSuppressed(error)
        }
        try {
            active?.export?.close()
        } catch (error: Throwable) {
            record(error)
        }
        try {
            active?.disconnect?.close()
        } catch (error: Throwable) {
            record(error)
        }
        try {
            active?.subscription?.close()
        } catch (error: Throwable) {
            record(error)
        }
        handlerJob.cancelAndJoin()
        active?.signals?.close()
        active?.signalJob?.join()
        release(null, active?.bus, active != null)?.let(::record)
        synchronized(lock) { state = State.Closed }
        failure?.let(stopped::completeExceptionally) ?: stopped.complete(Unit)
        lifecycleJob.complete()
    }

    private suspend fun release(export: AutoCloseable?, bus: DesktopBus?, ownsName: Boolean): Throwable? =
        withContext(Dispatchers.IO) {
            var failure: Throwable? = null
            fun clean(action: () -> Unit) {
                try {
                    action()
                } catch (error: Throwable) {
                    if (failure == null) failure = error else failure.addSuppressed(error)
                }
            }
            clean { export?.close() }
            if (ownsName && bus != null && !bus.isClosed) clean { bus.releaseName(SERVICE_NAME) }
            clean { bus?.close() }
            failure
        }

    private fun closedFailure() = DbusFailure("org.freedesktop.DBus.Error.Disconnected", "Notification service is not running")

    companion object {
        const val SERVICE_NAME = "org.freedesktop.Notifications"
        const val OBJECT_PATH = "/org/freedesktop/Notifications"
        const val INTERFACE_NAME = "org.freedesktop.Notifications"
        val CAPABILITIES = listOf("actions", "body", "body-markup", "icon-static", "persistence")
        private val SERVER_INFORMATION = listOf("Kons", "yurin", "1.0", "1.2")
    }
}
