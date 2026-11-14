package uk.yurin.kons.portal.backend

import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import uk.yurin.kons.dbus.DbusCall
import uk.yurin.kons.dbus.DbusFailure
import uk.yurin.kons.dbus.DbusInterface
import uk.yurin.kons.dbus.DbusMethod
import uk.yurin.kons.dbus.DbusReply
import uk.yurin.kons.dbus.DbusSignalSpec
import uk.yurin.kons.dbus.DesktopBus
import uk.yurin.kons.notification.NotificationHost
import uk.yurin.kons.capture.CaptureService
import uk.yurin.kons.pipewire.PipeWireCaptureController
import uk.yurin.kons.portal.access.AccessPortal
import uk.yurin.kons.portal.appchooser.AppChooserPortal
import uk.yurin.kons.portal.appchooser.PortalApplicationChoice
import uk.yurin.kons.portal.dialog.PortalDialogHost
import uk.yurin.kons.portal.filechooser.FileChooserPortal
import uk.yurin.kons.portal.globalshortcuts.GlobalShortcutsController
import uk.yurin.kons.portal.globalshortcuts.GlobalShortcutsPortal
import uk.yurin.kons.portal.notification.NotificationPortal
import uk.yurin.kons.portal.request.PortalIdentity
import uk.yurin.kons.portal.request.PortalRequest
import uk.yurin.kons.portal.request.PortalRequestRegistry
import uk.yurin.kons.portal.request.PortalRequestState
import uk.yurin.kons.portal.screencast.ScreenCastPortal
import uk.yurin.kons.portal.screencast.ScreenCastSharingSession
import uk.yurin.kons.portal.screenshot.ScreenshotController
import uk.yurin.kons.portal.screenshot.ScreenshotPortal
import uk.yurin.kons.portal.session.PortalSession
import uk.yurin.kons.portal.session.PortalSessionRegistry
import uk.yurin.kons.portal.settings.PortalAppearance
import uk.yurin.kons.portal.settings.SettingsPortal
import uk.yurin.kons.portal.wallpaper.WallpaperPortal
import uk.yurin.kons.portal.wallpaper.WallpaperPortalCapabilities
import uk.yurin.kons.portal.wire.PortalResponse
import uk.yurin.kons.portal.wire.invalidPortalArgument
import uk.yurin.kons.portal.wire.portalAccessDenied

/** Lifecycle mutations, including close(), belong to the injected compositor context. */
enum class PortalBackendState { Idle, Starting, Running, Failed, Stopping, Closed }

class PortalBackendService(
    scope: CoroutineScope,
    private val dialogs: PortalDialogHost,
    private val prepareRequest: (PortalRequest) -> Unit = {},
    applicationLookup: (suspend (List<String>) -> Map<String, PortalApplicationChoice>)? = null,
    appearance: StateFlow<PortalAppearance?>? = null,
    notificationHost: NotificationHost? = null,
    createActivationToken: ((String) -> String?)? = null,
    wallpaper: WallpaperPortalCapabilities? = null,
    globalShortcuts: GlobalShortcutsController? = null,
    screenshot: ScreenshotController? = null,
    captureService: CaptureService? = null,
    mediaController: PipeWireCaptureController? = null,
    private val connectionFactory: () -> DesktopBus = { DesktopBus.connect() },
) : AutoCloseable {
    private val mutableState = MutableStateFlow(PortalBackendState.Idle)
    val state: StateFlow<PortalBackendState> = mutableState.asStateFlow()
    var failure: Throwable? = null
        private set

    internal val requests = PortalRequestRegistry(dialogs)
    internal val sessions = PortalSessionRegistry(requests, dialogs)
    private val ownerContext = scope.coroutineContext.minusKey(Job)
    // Explicit lifetime survives cancellation of individual waiters and composition disposal.
    // Assembly drains awaitClosed() while the compositor dispatcher is still alive.
    private val lifetimeJob = SupervisorJob()
    private val lifetime = CoroutineScope(ownerContext + lifetimeJob)
    private val callsJob = SupervisorJob(lifetimeJob)
    private val calls = CoroutineScope(ownerContext + callsJob)
    private val signalsJob = SupervisorJob(lifetimeJob)
    private val signals = CoroutineScope(ownerContext + signalsJob)
    private val frontend = AtomicReference(FrontendOwner(null, 0))
    private var startup: CompletableDeferred<Result<Unit>>? = null
    private val stopped = CompletableDeferred<Unit>()
    private var transport: Transport? = null
    private val ownerResources = ArrayList<AutoCloseable>()
    private val dynamicPaths = HashSet<String>()
    private val access = AccessPortal(this, dialogs)
    private val fileChooser = FileChooserPortal(this, dialogs)
    private val appChooser = applicationLookup?.let { AppChooserPortal(this, dialogs, calls, it) }
    private val settings = appearance?.let { SettingsPortal(this, it) }
    private val notification = notificationHost?.let { host ->
        val token = requireNotNull(createActivationToken) { "Notification portal requires native activation" }
        val lookup = requireNotNull(applicationLookup) { "Notification portal requires application metadata" }
        NotificationPortal(this, calls, host, token) { id -> lookup(listOf(id))[id] }
    }
    private val wallpaperPortal = wallpaper?.let { WallpaperPortal(this, dialogs, it) }
    private val shortcutsPortal = globalShortcuts?.let { GlobalShortcutsPortal(this, dialogs, signals, it) }
    private val screenshotPortal = screenshot?.let { ScreenshotPortal(this, dialogs, it) }
    private val screenCastPortal = if (captureService != null || mediaController != null) {
        ScreenCastPortal(this, dialogs, calls, requireNotNull(captureService), requireNotNull(mediaController))
    } else null
    val sharing: StateFlow<List<ScreenCastSharingSession>>? get() = screenCastPortal?.sharing

    fun stopSharing(sessionHandle: String) {
        checkNotNull(screenCastPortal) { "Screen sharing is not configured" }.stop(sessionHandle)
    }

    suspend fun start(): Result<Unit> = withContext(ownerContext) {
        when (mutableState.value) {
            PortalBackendState.Running -> Result.success(Unit)
            PortalBackendState.Failed -> Result.failure(checkNotNull(failure))
            PortalBackendState.Stopping, PortalBackendState.Closed -> Result.failure(stoppingError())
            PortalBackendState.Starting -> checkNotNull(startup).await()
            PortalBackendState.Idle -> {
                val result = CompletableDeferred<Result<Unit>>()
                startup = result
                mutableState.value = PortalBackendState.Starting
                lifetime.launch {
                    val opened = withContext(NonCancellable + Dispatchers.IO) { runCatching { openTransport() } }
                    val connection = opened.getOrNull()
                    if (mutableState.value != PortalBackendState.Starting) {
                        finishClose(connection)
                    } else if (connection != null) {
                        transport = connection
                        try {
                            notification?.let { ownerResources.add(it.attach(connection.connection)) }
                            shortcutsPortal?.let { ownerResources.add(it.attach(connection.connection)) }
                            settings?.let { settingsPortal ->
                                calls.launch {
                                    try {
                                        settingsPortal.observe(connection.connection)
                                    } catch (cancellation: CancellationException) {
                                        throw cancellation
                                    } catch (error: Throwable) {
                                        recordFailure(error)
                                        close()
                                    }
                                }
                            }
                            mutableState.value = PortalBackendState.Running
                            result.complete(Result.success(Unit))
                        } catch (error: Throwable) {
                            recordFailure(error)
                            closeOwnerResources()
                            transport = null
                            withContext(NonCancellable + Dispatchers.IO) {
                                runCatching { connection.close() }.exceptionOrNull()?.let(error::addSuppressed)
                            }
                            if (mutableState.value == PortalBackendState.Starting) {
                                mutableState.value = PortalBackendState.Failed
                                result.complete(Result.failure(checkNotNull(failure)))
                            } else finishClose(null)
                        }
                    } else {
                        failure = opened.exceptionOrNull()!!
                        mutableState.value = PortalBackendState.Failed
                        result.complete(Result.failure(checkNotNull(failure)))
                    }
                }
                result.await()
            }
        }
    }

    override fun close() {
        val previous = mutableState.value
        if (previous == PortalBackendState.Stopping || previous == PortalBackendState.Closed) return
        mutableState.value = PortalBackendState.Stopping
        frontend.updateAndGet { FrontendOwner(null, it.generation + 1) }
        startup?.complete(Result.failure(stoppingError()))
        for (resource in listOfNotNull<AutoCloseable>(sessions, requests, dialogs, screenCastPortal)) {
            try { resource.close() } catch (error: Throwable) { recordFailure(error) }
        }
        closeOwnerResources()
        if (previous == PortalBackendState.Starting) return
        val current = transport
        transport = null
        lifetime.launch { finishClose(current) }
    }

    suspend fun awaitClosed() {
        stopped.await()
        lifetimeJob.join()
    }

    private suspend fun finishClose(value: Transport?) {
        callsJob.cancelAndJoin()
        signalsJob.complete()
        signalsJob.join()
        val error = withContext(NonCancellable + Dispatchers.IO) { runCatching { value?.close() }.exceptionOrNull() }
        if (error != null) recordFailure(error)
        mutableState.value = PortalBackendState.Closed
        stopped.complete(Unit)
        lifetimeJob.complete()
    }

    private fun closeOwnerResources() {
        for (resource in ownerResources.asReversed()) {
            try { resource.close() } catch (error: Throwable) { recordFailure(error) }
        }
        ownerResources.clear()
    }

    private fun recordFailure(error: Throwable) {
        val previous = failure
        if (previous == null) failure = error else if (previous !== error) previous.addSuppressed(error)
    }

    private fun openTransport(): Transport {
        val resources = ArrayList<AutoCloseable>()
        var bus: DesktopBus? = null
        var named = false
        try {
            val conn = connectionFactory()
            bus = conn
            checkStarting()
            resources += conn.onDisconnect { error ->
                calls.launch {
                    if (mutableState.value == PortalBackendState.Starting || mutableState.value == PortalBackendState.Running) {
                        recordFailure(error)
                        close()
                    }
                }
            }
            resources += conn.subscribeSignal(
                "org.freedesktop.DBus", "NameOwnerChanged", "/org/freedesktop/DBus", "org.freedesktop.DBus",
            ) { call ->
                if (call.string(0) == FRONTEND_NAME) {
                    val newOwner = call.string(2).ifEmpty { null }
                    val previous = frontend.getAndUpdate { FrontendOwner(newOwner, it.generation + 1) }
                    previous.name?.let { old ->
                        calls.launch {
                            try { sessions.closeOwner(old) } finally { requests.cancelOwner(old) }
                        }
                    }
                }
            }
            val beforeQuery = frontend.get()
            val owner = conn.getNameOwner(FRONTEND_NAME)
            frontend.compareAndSet(beforeQuery, FrontendOwner(owner, beforeQuery.generation + 1))
            checkStarting()
            val interfaces = buildList {
                add(access.definition())
                add(fileChooser.definition())
                appChooser?.let { add(it.definition()) }
                settings?.let { add(it.definition()) }
                notification?.let { add(it.definition()) }
                wallpaperPortal?.let { add(it.definition()) }
                shortcutsPortal?.let { add(it.definition()) }
                screenshotPortal?.let { add(it.definition()) }
                screenCastPortal?.let { add(it.definition()) }
            }
            resources += conn.export(OBJECT_PATH, calls.coroutineContext, interfaces, ::authorize)
            checkStarting()
            if (conn.requestName(SERVICE_NAME) != 1u) {
                throw DbusFailure("org.freedesktop.DBus.Error.NameExists", "The Kons portal backend name is already owned")
            }
            named = true
            checkStarting()
            return Transport(conn, resources)
        } catch (error: Throwable) {
            resources.asReversed().forEach { runCatching { it.close() }.exceptionOrNull()?.let(error::addSuppressed) }
            if (named && bus?.isClosed == false) runCatching { bus.releaseName(SERVICE_NAME) }.exceptionOrNull()?.let(error::addSuppressed)
            runCatching { bus?.close() }.exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
    }

    private fun checkStarting() {
        if (mutableState.value != PortalBackendState.Starting) throw stoppingError()
    }

    /** Called by the bus reader before decoding privileged arguments or dispatching a coroutine. */
    private fun authorize(sender: String) {
        val owner = frontend.get()
        val lifecycle = mutableState.value
        if (owner.name == null || sender != owner.name ||
            (lifecycle != PortalBackendState.Starting && lifecycle != PortalBackendState.Running)
        ) portalAccessDenied()
    }

    internal fun frontendMethod(
        name: String,
        inputSignature: String,
        outputSignature: String,
        inputNames: List<String> = emptyList(),
        outputNames: List<String> = emptyList(),
        handler: suspend (DbusCall) -> DbusReply,
    ) = DbusMethod(
        name, inputSignature, outputSignature, inputNames, outputNames,
        captureContext = { PortalCaller(frontend.get()) },
    ) { call ->
        caller()
        handler(call)
    }

    private suspend fun caller(): String {
        val captured = currentCoroutineContext()[PortalCaller]?.owner ?: portalAccessDenied()
        if (mutableState.value == PortalBackendState.Starting) checkNotNull(startup).await().getOrThrow()
        if (captured != frontend.get() || mutableState.value != PortalBackendState.Running) portalAccessDenied()
        return captured.name ?: portalAccessDenied()
    }

    internal suspend fun ensureFrontendCaller() {
        caller()
    }

    /** Owns the terminal transition through UI, asynchronous IO and external resource completion. */
    internal suspend fun withRequest(
        identity: PortalIdentity,
        owner: String,
        operation: suspend (PortalRequest) -> PortalResponse,
    ): PortalResponse = coroutineScope {
        val request = registerRequest(identity, owner)
        if (request.state != PortalRequestState.Pending) return@coroutineScope PortalResponse(1u)
        val work = async(start = CoroutineStart.UNDISPATCHED) { operation(request) }
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
            request.awaitCancellation()
            work.cancel()
        }
        try {
            val response = work.await()
            when {
                request.state == PortalRequestState.Cancelled -> PortalResponse(1u)
                response.response == 0u -> if (request.complete()) response else PortalResponse(1u)
                else -> { request.cancel(); response }
            }
        } catch (cancellation: CancellationException) {
            if (request.state == PortalRequestState.Cancelled) PortalResponse(1u)
            else {
                request.cancel()
                throw cancellation
            }
        } finally {
            cancelled.cancel()
            if (request.state == PortalRequestState.Pending) request.cancel()
        }
    }

    private fun registerRequest(identity: PortalIdentity, owner: String): PortalRequest {
        lateinit var request: PortalRequest
        val export = exportDynamic(identity.handle, "org.freedesktop.impl.portal.Request") { sender ->
            if (request.owner != sender) portalAccessDenied()
            request.cancel()
        }
        try {
            request = portalArguments { requests.register(identity, owner, export) }
        } catch (error: Throwable) {
            export.close()
            throw error
        }
        try {
            prepareRequest(request)
            return request
        } catch (error: Throwable) {
            request.cancel()
            throw error
        }
    }

    internal fun createSession(
        handle: String,
        owner: String,
        appId: String,
        beforeClosed: suspend () -> Unit = {},
    ): PortalSession {
        if (owner != frontend.get().name || mutableState.value != PortalBackendState.Running) portalAccessDenied()
        val bus = checkNotNull(transport).connection
        lateinit var session: PortalSession
        val export = exportDynamic(handle, "org.freedesktop.impl.portal.Session", session = true) { sender ->
            if (session.owner != sender) portalAccessDenied()
            session.close()
        }
        try {
            session = portalArguments {
                sessions.create(handle, owner, appId, export) {
                    signals.launch {
                        try {
                            beforeClosed()
                            bus.emit(handle, "org.freedesktop.impl.portal.Session", "Closed")
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (error: Throwable) {
                            recordFailure(error)
                        }
                    }
                }
            }
            return session
        } catch (error: Throwable) {
            export.close()
            throw error
        }
    }

    private fun exportDynamic(handle: String, interfaceName: String, session: Boolean = false, close: suspend (String) -> Unit): AutoCloseable {
        if (handle == OBJECT_PATH || !OBJECT_PATH_PATTERN.matches(handle) || !dynamicPaths.add(handle)) {
            invalidPortalArgument("Invalid or already exported handle")
        }
        val exported = try {
            checkNotNull(transport).connection.export(
                handle, calls.coroutineContext,
                listOf(DbusInterface(
                    interfaceName,
                    methods = listOf(frontendMethod("Close", "", "") { call -> close(call.sender); DbusReply() }),
                    properties = if (session) mapOf("version" to Variant(UInt32(1))) else emptyMap(),
                    signals = if (session) listOf(DbusSignalSpec("Closed", "")) else emptyList(),
                )),
                ::authorize,
            )
        } catch (error: Throwable) {
            dynamicPaths.remove(handle)
            throw error
        }
        var live = true
        return AutoCloseable {
            if (live) {
                live = false
                dynamicPaths.remove(handle)
                exported.close()
            }
        }
    }

    private inline fun <T> portalArguments(block: () -> T): T = try {
        block()
    } catch (error: IllegalArgumentException) {
        invalidPortalArgument(error.message ?: "Invalid portal argument")
    }

    private data class FrontendOwner(val name: String?, val generation: Long)
    private class PortalCaller(val owner: FrontendOwner) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<PortalCaller>
    }

    private class Transport(val connection: DesktopBus, private val resources: List<AutoCloseable>) : AutoCloseable {
        override fun close() {
            var failure: Throwable? = null
            fun release(block: () -> Unit) {
                try { block() } catch (error: Throwable) {
                    if (failure == null) failure = error else failure.addSuppressed(error)
                }
            }
            resources.asReversed().forEach { resource -> release { resource.close() } }
            if (!connection.isClosed) release { connection.releaseName(SERVICE_NAME) }
            release { connection.close() }
            failure?.let { throw it }
        }
    }

    companion object {
        const val SERVICE_NAME = "org.freedesktop.impl.portal.desktop.kons"
        const val OBJECT_PATH = "/org/freedesktop/portal/desktop"
        internal const val FRONTEND_NAME = "org.freedesktop.portal.Desktop"
        private val OBJECT_PATH_PATTERN = Regex("/(?:[A-Za-z0-9_]+/)*[A-Za-z0-9_]+")
        private fun stoppingError() = IllegalStateException("Portal backend is stopping or closed")
    }
}
