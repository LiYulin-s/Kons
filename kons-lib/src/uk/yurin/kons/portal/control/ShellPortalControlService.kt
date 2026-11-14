package uk.yurin.kons.portal.control

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uk.yurin.kons.dbus.DbusFailure
import uk.yurin.kons.dbus.DbusInterface
import uk.yurin.kons.dbus.DbusMethod
import uk.yurin.kons.dbus.DbusReply
import uk.yurin.kons.dbus.DesktopBus

/** Activates only the portal inside an existing shell. Never starts a compositor or replaces a name. */
class ShellPortalControlService(
    scope: CoroutineScope,
    private val ensurePortal: suspend () -> Result<Unit>,
    private val connectionFactory: () -> DesktopBus = { DesktopBus.connect() },
) : AutoCloseable {
    private enum class State { Idle, Starting, Running, Failed, Stopping, Closed }
    private val owner = scope.coroutineContext.minusKey(Job)
    private val lifetimeJob = SupervisorJob()
    private val lifetime = CoroutineScope(owner + lifetimeJob)
    private val callsJob = SupervisorJob(lifetimeJob)
    private val calls = CoroutineScope(owner + callsJob)
    private val stopped = CompletableDeferred<Unit>()
    @Volatile private var state = State.Idle
    private var startup: CompletableDeferred<Result<Unit>>? = null
    private var running: Connection? = null

    suspend fun start(): Result<Unit> = withContext(owner) {
        when (state) {
            State.Idle -> {
                val result = CompletableDeferred<Result<Unit>>()
                startup = result
                state = State.Starting
                lifetime.launch {
                    val opened = withContext(NonCancellable + Dispatchers.IO) { runCatching { openConnection() } }
                    if (state != State.Starting) {
                        finishClose(opened.getOrNull())
                    } else if (opened.isSuccess) {
                        running = opened.getOrThrow()
                        state = State.Running
                        result.complete(Result.success(Unit))
                    } else {
                        state = State.Failed
                        result.complete(Result.failure(checkNotNull(opened.exceptionOrNull())))
                    }
                }
                result.await()
            }
            State.Starting, State.Running, State.Failed -> checkNotNull(startup).await()
            State.Stopping, State.Closed -> Result.failure(stopping())
        }
    }

    private fun openConnection(): Connection {
        var bus: DesktopBus? = null
        var exported: AutoCloseable? = null
        var disconnect: AutoCloseable? = null
        var named = false
        try {
            check(state == State.Starting) { "Shell control service is stopping" }
            val connected = connectionFactory()
            bus = connected
            // Compare credentials authenticated by the broker, including this connection's UID.
            val ownUid = connected.getUnixUser(connected.uniqueName)
            disconnect = connected.onDisconnect { error ->
                lifetime.launch {
                    startup?.complete(Result.failure(error))
                    close()
                }
            }
            exported = connected.export(ObjectPath, calls.coroutineContext, listOf(DbusInterface(
                Interface,
                methods = listOf(DbusMethod("EnsurePortal", "", "") { call ->
                    if (state == State.Starting) checkNotNull(startup).await().getOrThrow()
                    if (state != State.Running) throw stopping()
                    val callerUid = withContext(Dispatchers.IO) { connected.getUnixUser(call.sender) }
                    if (callerUid != ownUid) throw DbusFailure("org.freedesktop.DBus.Error.AccessDenied", "Shell control requires the same UID")
                    if (state != State.Running) throw stopping()
                    ensurePortal().getOrThrow()
                    if (state != State.Running) throw stopping()
                    DbusReply()
                }),
            )))
            check(state == State.Starting) { "Shell control service is stopping" }
            if (connected.requestName(ServiceName, 4u) != 1u) {
                throw DbusFailure("org.freedesktop.DBus.Error.NameExists", "$ServiceName is already owned")
            }
            named = true
            check(state == State.Starting) { "Shell control service is stopping" }
            return Connection(connected, exported, disconnect)
        } catch (error: Throwable) {
            runCatching { disconnect?.close() }.exceptionOrNull()?.let(error::addSuppressed)
            runCatching { exported?.close() }.exceptionOrNull()?.let(error::addSuppressed)
            if (named && bus?.isClosed == false) runCatching { bus.releaseName(ServiceName) }.exceptionOrNull()?.let(error::addSuppressed)
            runCatching { bus?.close() }.exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
    }

    override fun close() {
        val previous = state
        if (previous == State.Stopping || previous == State.Closed) return
        state = State.Stopping
        startup?.complete(Result.failure(stopping()))
        if (previous == State.Starting) return
        val connection = running
        running = null
        lifetime.launch { finishClose(connection) }
    }

    suspend fun awaitClosed() {
        stopped.await()
        lifetimeJob.join()
    }

    private suspend fun finishClose(connection: Connection?) {
        callsJob.cancelAndJoin()
        val failure = withContext(NonCancellable + Dispatchers.IO) { runCatching { connection?.close() }.exceptionOrNull() }
        state = State.Closed
        if (failure == null) stopped.complete(Unit) else stopped.completeExceptionally(failure)
        lifetimeJob.complete()
    }

    private class Connection(val bus: DesktopBus, val exported: AutoCloseable, val disconnect: AutoCloseable) : AutoCloseable {
        override fun close() {
            var failure: Throwable? = null
            fun release(action: () -> Unit) {
                try { action() } catch (error: Throwable) {
                    val first = failure
                    if (first == null) failure = error else first.addSuppressed(error)
                }
            }
            release { disconnect.close() }
            release { exported.close() }
            if (!bus.isClosed) release { bus.releaseName(ServiceName) }
            release { bus.close() }
            failure?.let { throw it }
        }
    }

    companion object {
        const val ServiceName = "uk.yurin.kons.Shell"
        const val ObjectPath = "/uk/yurin/kons/Shell"
        const val Interface = "uk.yurin.kons.Shell"
        private fun stopping() = DbusFailure("org.freedesktop.DBus.Error.Failed", "Kons shell control is stopping or closed")
    }
}

suspend fun activateRunningKonsPortal(): Result<Unit> = activateRunningKonsPortal { DesktopBus.connect() }

internal suspend fun activateRunningKonsPortal(connectionFactory: () -> DesktopBus): Result<Unit> {
    var connection: DesktopBus? = null
    return try {
        val completed = withTimeoutOrNull(30_000) {
            val bus = withContext(Dispatchers.IO) { connectionFactory().also { connection = it } }
            val owner = withContext(Dispatchers.IO) { bus.getNameOwner(ShellPortalControlService.ServiceName) }
                ?: throw DbusFailure("org.freedesktop.DBus.Error.NameHasNoOwner", "No running Kons shell on this session bus")
            bus.call(owner, ShellPortalControlService.ObjectPath, ShellPortalControlService.Interface, "EnsurePortal", autoStart = false).use { reply ->
                check(reply.signature.isEmpty() && reply.values.isEmpty()) { "Invalid EnsurePortal reply" }
            }
            true
        }
        if (completed == null) throw DbusFailure("org.freedesktop.DBus.Error.Timeout", "Kons portal activation did not become ready in 30 seconds")
        Result.success(Unit)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (error: Throwable) {
        Result.failure(error)
    } finally {
        withContext(NonCancellable + Dispatchers.IO) { connection?.close() }
    }
}
