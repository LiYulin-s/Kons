package uk.yurin.kons.shell.portal.runtime

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.IntRect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import uk.yurin.kons.apps.ApplicationRepository
import uk.yurin.kons.capture.CaptureService
import uk.yurin.kons.pipewire.PipeWireCaptureController
import uk.yurin.kons.portal.screenshot.ScreenshotController
import uk.yurin.kons.portal.control.ShellPortalControlService
import uk.yurin.kons.notification.NotificationHost
import uk.yurin.kons.portal.appchooser.PortalApplicationChoice
import uk.yurin.kons.portal.settings.PortalAppearance
import uk.yurin.kons.portal.backend.PortalBackendService
import uk.yurin.kons.portal.dialog.PortalDialogHost
import uk.yurin.kons.portal.request.PortalIdentity
import uk.yurin.kons.portal.globalshortcuts.GlobalShortcutsController
import uk.yurin.kons.preferences.PreferenceStore
import uk.yurin.kons.shell.appearance.ShellWallpaperPortal
import uk.yurin.kons.shell.settings.SettingsHost
import uk.yurin.kons.portal.platform.PortalPlatform
import uk.yurin.kons.portal.request.PortalRequest
import uk.yurin.kons.shell.portal.dialog.PortalDialogState
import uk.yurin.kons.window.WindowId

/** Binds plain portal requests to native parent lifetimes without leaking native handles into UI. */
internal class ShellPortalSession(
    scope: CoroutineScope,
    val platform: PortalPlatform,
    applications: ApplicationRepository,
    notifications: NotificationHost,
    settings: SettingsHost,
    preferences: PreferenceStore,
    capture: CaptureService,
) : AutoCloseable {
    private class ParentLink(val window: WindowId)
    private val parents = HashMap<String, ParentLink>()
    private var prepareModal: (() -> Unit)? = null
    private var closed = false
    private var closeFailure: Throwable? = null
    private val initialization = CompletableDeferred<Result<Unit>>()
    private var activationObserver: AutoCloseable? = null
    var activationWindow: WindowId? by mutableStateOf(null)
        private set
    val dialogState = PortalDialogState()
    val appearance = MutableStateFlow<PortalAppearance?>(null)
    val globalShortcuts = GlobalShortcutsController(scope, preferences)
    private val screenshots = ScreenshotController(scope, capture)
    private val media = PipeWireCaptureController(scope, capture)
    val dialogs = PortalDialogHost(scope) { prompt ->
        check(platform.outputBounds(parents[prompt.identity.handle]?.window) != null) { "No output available for a portal dialog" }
        if (prompt.modal) checkNotNull(prepareModal) { "Portal scene is not attached" }.invoke()
    }
    val backend = PortalBackendService(
        scope, dialogs, prepareRequest = ::prepareRequest,
        applicationLookup = { ids ->
            applications.lookupMetadata(ids).mapValues { (id, value) ->
                PortalApplicationChoice(id, value.name, value.icon)
            }
        },
        appearance = appearance,
        notificationHost = notifications,
        createActivationToken = platform::createActivationToken,
        wallpaper = ShellWallpaperPortal(settings).capabilities,
        globalShortcuts = globalShortcuts,
        screenshot = screenshots,
        captureService = capture,
        mediaController = media,
    )
    val control = ShellPortalControlService(scope, ::start)
    val sharing get() = checkNotNull(backend.sharing)
    private val inputGate: Job

    init {
        dialogs.setCanPresentModal(false)
        inputGate = scope.launch {
            platform.canPresentPortalModal.collect { ready ->
                dialogs.setCanPresentModal(!closed && prepareModal != null && ready)
            }
        }
    }

    val modalVisible: Boolean get() = dialogs.prompt.value?.modal == true
    val ownsFocus: Boolean get() = modalVisible || dialogState.ownsKeyboardFocus
    val keyboardFocusReady: Boolean get() = dialogState.isKeyboardReadyFor(dialogs.prompt.value)

    fun bindScene(beforeModal: () -> Unit): AutoCloseable {
        check(!closed) { "Portal session is closed" }
        check(prepareModal == null) { "Portal scene is already attached" }
        prepareModal = beforeModal
        dialogs.setCanPresentModal(platform.canPresentPortalModal.value)
        return AutoCloseable {
            if (prepareModal === beforeModal) {
                prepareModal = null
                dialogs.setCanPresentModal(false)
            }
        }
    }

    fun initialized(result: Result<Unit>) {
        initialization.complete(result)
    }

    suspend fun start(): Result<Unit> {
        val ready = initialization.await()
        if (ready.isFailure) return ready
        if (closed) return Result.failure(IllegalStateException("Portal session is closed"))
        check(prepareModal != null) { "Portal scene must be attached before starting the backend" }
        return backend.start()
    }

    fun outputBounds(handle: String): IntRect? = platform.outputBounds(parents[handle]?.window)

    fun requestActivation(window: WindowId) {
        if (closed) return
        clearActivation()
        activationWindow = window
        activationObserver = platform.observeParentDestroyed(window) { clearActivation() }
    }

    fun clearActivation() {
        activationWindow = null
        val observer = activationObserver
        activationObserver = null
        observer?.close()
    }

    private fun prepareRequest(request: PortalRequest) {
        request.own(prepareSessionDialog(request.identity, request::cancel))
    }

    fun prepareSessionDialog(identity: PortalIdentity, cancel: () -> Unit): AutoCloseable {
        check(!closed) { "Portal session is closed" }
        val parent = platform.resolveParent(identity.parentWindow) ?: return AutoCloseable { }
        check(identity.handle !in parents) { "Portal dialog already has a parent lease" }
        val link = ParentLink(parent)
        parents[identity.handle] = link
        val observer = try {
            platform.observeParentDestroyed(parent, cancel)
        } catch (error: Throwable) {
            parents.remove(identity.handle, link)
            throw error
        }
        return AutoCloseable {
            parents.remove(identity.handle, link)
            observer.close()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        initialization.complete(Result.failure(IllegalStateException("Portal session is closed")))
        prepareModal = null
        inputGate.cancel()
        fun stop(action: () -> Unit) {
            try { action() } catch (error: Throwable) {
                val first = closeFailure
                if (first == null) closeFailure = error else first.addSuppressed(error)
            }
        }
        stop { clearActivation() }
        for (resource in listOf<AutoCloseable>(control, backend, globalShortcuts, screenshots, media)) {
            stop { resource.close() }
        }
    }

    suspend fun awaitClosed() {
        var failure = closeFailure
        suspend fun drain(action: suspend () -> Unit) {
            try { action() } catch (error: Throwable) {
                val first = failure
                if (first == null) failure = error else first.addSuppressed(error)
            }
        }
        drain { control.awaitClosed() }
        drain { backend.awaitClosed() }
        drain { globalShortcuts.awaitClosed() }
        drain { screenshots.awaitClosed() }
        drain { media.closeAndJoin() }
        failure?.let { throw it }
    }
}
