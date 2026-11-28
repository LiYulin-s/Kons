@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)

package uk.yurin.kons.runtime

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.unit.IntSize
import java.lang.foreign.MemorySegment
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CoroutineScope
import uk.yurin.kons.inputmethod.InputMethodCoordinator
import uk.yurin.kons.inputmethod.NativeTextInputBridge
import uk.yurin.kons.inputmethod.LocalInputMethodPlatform
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.jetbrains.skia.Canvas
import uk.yurin.kons.capture.CaptureService
import uk.yurin.kons.capture.LocalCaptureService
import uk.yurin.kons.clipboard.CompositorClipboardPlatform
import uk.yurin.kons.clipboard.LocalClipboardPlatform
import uk.yurin.kons.input.InputDeviceConfig
import uk.yurin.kons.input.SeatInputRouter
import uk.yurin.kons.portal.platform.CompositorPortalPlatform
import uk.yurin.kons.portal.platform.LocalPortalPlatform
import uk.yurin.kons.window.*
import uk.yurin.skiko.wlroots.TextureSampling
import uk.yurin.skiko.wlroots.WlrootsGraphics
import uk.yurin.wlroots.NativeRect
import uk.yurin.wlroots.OutputConfigRequest
import uk.yurin.wlroots.OutputId
import uk.yurin.wlroots.SeatState
import uk.yurin.wlroots.WlrootsBackend
import uk.yurin.wlroots.WlrootsEvents
import uk.yurin.wlroots.WlrootsOutput
import uk.yurin.wlroots.WlrootsInputDevice
import uk.yurin.wlroots.WlrootsToplevel
import uk.yurin.wlroots.ToplevelConfigure
import uk.yurin.wlroots.ToplevelId

/** Runs the compositor on the calling thread. Layout is supplied entirely by [content]. */
fun runCompose(content: @Composable () -> Unit) {
    val runtime = CompositorRuntime(content)
    try {
        runtime.run()
    } finally {
        runtime.close()
    }
    runtime.backend.failure?.let { throw IllegalStateException("Compositor terminated after a native/rendering failure", it) }
}

internal class CompositorRuntime(content: @Composable () -> Unit) : WlrootsEvents, ComposeHostCallbacks, AutoCloseable {
    internal val runtimeStartNanos = System.nanoTime()
    internal val portalModalInputGate = PortalModalInputGate()
    internal val canPresentPortalModal: StateFlow<Boolean> = portalModalInputGate.canPresent
    override val backend = WlrootsBackend(this)
    internal val lifecycle = CompositorLifecycle(backend)
    private val portalPlatform = CompositorPortalPlatform(this)
    private val clipboardPlatform = CompositorClipboardPlatform(backend)
    internal var focusedWindow: NativeWindow? = null
        set(value) {
            if (field === value) return
            field = value
            if (::capture.isInitialized) capture.refresh()
        }
    /** WM key bindings consulted by the keyboard adapter before Compose. */
    internal val keyBindings = KeyBindings(
        assertThread = backend::assertThread,
        timestampMillis = { ((System.nanoTime() - runtimeStartNanos) / 1_000_000).toULong() },
        keysymResolver = { name -> if (::input.isInitialized) input.keyboard.resolveKeysym(name) else null },
    )
    lateinit var registry: WindowRegistry
        private set
    lateinit var input: SeatInputRouter
        private set
    lateinit var host: ComposeSceneHost
        private set
    internal val isHostInitialized: Boolean get() = ::host.isInitialized
    private var builtinLocked = false
    private val _sessionLocked = MutableStateFlow(false)
    private val _externalLockActive = MutableStateFlow(false)
    private val _externalLockCrashCount = MutableStateFlow(0L)
    private val _lastActivityNanos = MutableStateFlow(System.nanoTime())
    internal val isSessionLocked: Boolean get() = _sessionLocked.value

    private val controller = object : CompositorController {
        override val outputs: StateFlow<List<WlrootsOutput>> get() = backend.outputs
        override val inputs: StateFlow<List<WlrootsInputDevice>> get() = backend.inputs
        override val sessionLocked: StateFlow<Boolean> = _sessionLocked.asStateFlow()
        override val externalLockActive: StateFlow<Boolean> = _externalLockActive.asStateFlow()
        override val externalLockCrashCount: StateFlow<Long> = _externalLockCrashCount.asStateFlow()
        override val idleInhibited: StateFlow<Boolean> get() = backend.idleInhibited
        override val lastActivityNanos: StateFlow<Long> = _lastActivityNanos.asStateFlow()

        override fun setBuiltinLockActive(locked: Boolean) {
            backend.assertThread()
            if (closed || builtinLocked == locked) return
            builtinLocked = locked
            syncLockState()
        }

        override fun applyInputConfig(config: InputDeviceConfig) {
            backend.assertThread()
            if (!closed && ::input.isInitialized) input.applyInputConfig(config)
        }

        override fun applyOutputConfig(outputId: OutputId, request: OutputConfigRequest): Result<Unit> {
            backend.assertThread()
            if (closed) return Result.failure(IllegalStateException("Compositor is closed"))
            val output = backend.outputs.value.firstOrNull { it.id == outputId }
                ?: return Result.failure(IllegalArgumentException("Display not found"))
            val result = output.applyConfig(request)
            if (result.isSuccess) {
                syncOutputScale()
                if (::registry.isInitialized) registry.syncSurfaceOutputs()
                invalidate()
            }
            return result
        }
    }
    internal lateinit var inputMethod: InputMethodCoordinator
        private set
    private lateinit var nativeTextInput: NativeTextInputBridge
    override lateinit var graphics: WlrootsGraphics
        private set
    internal lateinit var capture: CaptureService
        private set
    private lateinit var dragIcon: DragIconRenderer
    private val configurations = LinkedHashSet<NativeWindow>()
    private val terminated = CountDownLatch(1)
    private var closed = false
    private var pointerFocusTransitions = 0
    private val shutdown = Thread({
        backend.requestStop()
        terminated.await(5, TimeUnit.SECONDS)
    }, "kons-shutdown")

    init {
        try {
            registry = WindowRegistry(this)
            input = SeatInputRouter(this)
            inputMethod = InputMethodCoordinator(
                CoroutineScope(backend.dispatcher), backend::assertThread,
                portalModalInputGate::updateInputMethodPending,
            )
            inputMethod.routesInvalidated = input.keyboard::invalidateInputMethodRoutes
            inputMethod.forwardKey = input.keyboard::forwardInputMethodKey
            inputMethod.virtualRepeatPolicy = input.keyboard::virtualRepeatPolicy
            nativeTextInput = NativeTextInputBridge(this, inputMethod, input.keyboard::sendVirtualKey)
            host = ComposeSceneHost(this, inputMethod)
            graphics = WlrootsGraphics(backend, host) { output, time ->
                registry.sendFrameDone(output, time)
                if (::dragIcon.isInitialized) dragIcon.framePresented(output, time)
            }
            // The drag icon is WM policy and needs both the seat router and the
            // graphics service; construct it only after both exist.
            dragIcon = DragIconRenderer(this)
            // Skia graphics are runtime-owned; seed any outputs already
            // published by the native backend.
            for (output in backend.outputs.value) graphics.outputAdded(output)
            graphics.desktopChanged(backend.desktopBounds)
            capture = CaptureService(this)
            capture.desktopChanged()
            input.setScene(host.scene)
            input.onDragIconChanged = ::invalidate
            host.setContent {
                CompositionLocalProvider(
                    LocalWindows provides registry.windowSlots,
                    LocalKeyBindings provides keyBindings,
                    LocalPortalPlatform provides portalPlatform,
                    LocalCaptureService provides capture,
                    LocalClipboardPlatform provides clipboardPlatform,
                    LocalInputMethodPlatform provides inputMethod,
                    LocalCompositorController provides controller,
                ) {
                    content()
                }
            }
            syncOutputScale()
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    fun run() {
        Runtime.getRuntime().addShutdownHook(shutdown)
        try {
            backend.start()
            backend.run()
        } finally {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdown)
            } catch (_: IllegalStateException) {
                // JVM shutdown is already executing this hook.
            }
        }
    }

    override fun invalidate() {
        if (closed) return
        if (::graphics.isInitialized) graphics.contentChanged()
        if (::capture.isInitialized) capture.sceneChanged()
        backend.invalidateOutputs()
    }

    internal fun captureWindowChanged(id: WindowId) {
        if (::capture.isInitialized && !closed) capture.windowChanged(id)
    }

    internal fun captureCursorChanged() {
        if (::capture.isInitialized && !closed) capture.cursorChanged()
    }

    override fun afterLayout() {
        flushConfigurations()
        if (::registry.isInitialized) registry.syncSurfaceOutputs()
        if (::nativeTextInput.isInitialized) nativeTextInput.afterLayout()
    }

    override fun rootModifier(): Modifier = input.rootInputModifier()

    override fun drawOverlay(canvas: Canvas, frameTimeNanos: Long) {
        if (closed) return
        val extLock = backend.sessionLock.state.value
        if (extLock.active) {
            val desktop = backend.desktopBounds
            val paint = org.jetbrains.skia.Paint().apply { color = 0xFF000000.toInt() }
            try {
                canvas.drawRect(
                    org.jetbrains.skia.Rect.makeXYWH(0f, 0f, desktop.width.toFloat(), desktop.height.toFloat()),
                    paint,
                )
            } finally {
                paint.close()
            }
            for (output in backend.outputs.value) {
                val outState = output.state.value
                if (!outState.isAlive || !outState.enabled) continue
                val lockSurface = extLock.surfaces.firstOrNull { it.outputId == output.id && it.mapped } ?: continue
                graphics.drawSurface(
                    canvas = canvas,
                    surface = lockSurface.surface,
                    generation = lockSurface.generation,
                    x = (outState.bounds.left - desktop.left).toFloat(),
                    y = (outState.bounds.top - desktop.top).toFloat(),
                    sampling = TextureSampling.Copy,
                )
            }
            return
        }
        if (!::dragIcon.isInitialized) return
        dragIcon.draw(canvas, frameTimeNanos)
    }

    internal fun recordUserActivity() {
        if (closed) return
        _lastActivityNanos.value = System.nanoTime()
        backend.notifyUserActivity()
    }

    internal fun outputScaleForPoint(layoutX: Float, layoutY: Float): Float {
        val hit = backend.outputs.value.firstOrNull {
            val b = it.state.value.bounds
            it.isAlive && it.state.value.enabled && layoutX >= b.left && layoutX < b.right && layoutY >= b.top && layoutY < b.bottom
        }
        return hit?.state?.value?.scale?.coerceAtLeast(1f)
            ?: backend.outputs.value.filter { it.isAlive && it.state.value.enabled }
                .maxOfOrNull { it.state.value.scale }
                ?.coerceAtLeast(1f)
            ?: 1f
    }

    private fun syncOutputScale() {
        if (!::host.isInitialized) return
        val maxScale = backend.outputs.value
            .asSequence()
            .map { it.state.value }
            .filter { it.isAlive && it.enabled }
            .map { it.scale }
            .maxOrNull()
            ?: 1f
        host.updateOutputScale(maxScale)
    }

    private fun syncLockState() {
        val extActive = backend.sessionLock.state.value.active
        _externalLockActive.value = extActive
        val wasLocked = _sessionLocked.value
        val nowLocked = builtinLocked || extActive
        _sessionLocked.value = nowLocked
        portalModalInputGate.updateSessionLocked(nowLocked)
        if (nowLocked && !wasLocked && ::input.isInitialized) {
            input.enterSessionLock()
        } else if (::input.isInitialized) {
            input.syncExternalLockFocus()
        }
        invalidate()
    }

    /**
     * Marks a Compose focus transaction as pointer-driven. Native focus is
     * changed by [SeatInputRouter] after the pointer dispatch, so focus
     * callbacks triggered inside [requestComposeFocus] must not steal or
     * clear native keyboard focus (and its held-key bookkeeping).
     */
    fun beginPointerFocusTransition() {
        pointerFocusTransitions++
    }

    fun endPointerFocusTransition() {
        if (pointerFocusTransitions > 0) pointerFocusTransitions--
    }

    val inPointerFocusTransition: Boolean get() = pointerFocusTransitions > 0

    /**
     * Requests Compose focus for a window presentation. Pointer-driven
     * requests suppress the `onFocusChanged` native-focus synchronisation:
     * the router moves native keyboard focus after the pointer dispatch, and
     * clearing it in the middle would drop the transfer of held keys.
     * Returns whether the request was accepted by an attached focus target.
     */
    fun requestComposeFocus(requester: FocusRequester, suppressNativeFocusSync: Boolean): Boolean {
        if (suppressNativeFocusSync) beginPointerFocusTransition()
        return try {
            requester.requestFocus()
        } catch (_: IllegalStateException) {
            // The focus target is not attached yet.
            false
        } finally {
            if (suppressNativeFocusSync) endPointerFocusTransition()
        }
    }

    fun attachPresentation(window: NativeWindow, presentation: WindowPresentation) {
        backend.assertThread()
        check(window.isAlive) { "Window ${window.id} has been destroyed" }
        check(window.presentation == null || window.presentation === presentation) {
            "Window ${window.id} is already presented by another Compose node"
        }
        window.presentation = presentation
        invalidate()
    }

    fun detachPresentation(window: NativeWindow, presentation: WindowPresentation) {
        backend.assertThread()
        if (window.presentation !== presentation) return
        unplacePresentation(window, presentation)
        window.presentation = null
        for (surface in window.surfaces) graphics.forgetSurface(surface.handle)
        invalidate()
    }

    /**
     * Clears one presentation's placement after it left layout.
     *
     * The identity check first is what makes stale `onUnplaced`/global
     * callbacks and a late detach harmless: they must never clear a newer
     * presentation's coordinates, pending configure or focus.
     */
    fun unplacePresentation(window: NativeWindow, presentation: WindowPresentation) {
        backend.assertThread()
        if (window.presentation !== presentation) return
        presentation.clearPlacement()
        window.desiredSize = null
        configurations.remove(window)
        input.forgetWindow(window)
    }

    fun updatePresentation(
        window: NativeWindow,
        presentation: WindowPresentation,
        size: IntSize,
        configuration: WindowConfiguration,
    ) {
        backend.assertThread()
        if (!window.isAlive || !window.isMapped) return
        if (window.presentation !== presentation) return
        if (!presentation.isPlaced) return
        if (size.width <= 0 || size.height <= 0) return
        presentation.size = size
        window.desiredSize = size
        window.desiredConfiguration = configuration
        configurations.add(window)
    }

    fun flushConfigurations() {
        backend.assertThread()
        val iterator = configurations.iterator()
        while (iterator.hasNext()) {
            val window = iterator.next()
            iterator.remove()
            if (!window.isAlive || !window.isMapped) continue
            val presentation = window.presentation ?: continue
            if (!presentation.isPlaced) continue
            val size = window.desiredSize ?: continue
            if (size.width <= 0 || size.height <= 0) continue
            val configuration = window.desiredConfiguration
            window.toplevel.configure(
                ToplevelConfigure(
                    size = size.toNativeSize(),
                    maximized = configuration.maximized,
                    fullscreen = configuration.fullscreen,
                    resizing = configuration.resizing,
                    tiled = configuration.tiled,
                ),
            )
        }
    }

    override fun outputAdded(output: WlrootsOutput) {
        if (closed) return
        graphics.outputAdded(output)
        if (::capture.isInitialized) capture.outputAdded(output)
        syncOutputScale()
        if (::registry.isInitialized) registry.syncSurfaceOutputs()
    }

    override fun outputRemoved(output: WlrootsOutput) {
        if (closed) return
        if (::capture.isInitialized) capture.outputRemoved(output)
        graphics.outputRemoved(output)
        syncOutputScale()
        if (::registry.isInitialized) registry.syncSurfaceOutputs()
    }

    override fun outputLayoutChanged(bounds: NativeRect) {
        if (closed) return
        syncOutputScale()
        graphics.desktopChanged(bounds)
        if (::capture.isInitialized) capture.desktopChanged()
        if (::registry.isInitialized) registry.syncSurfaceOutputs()
        host.resize(IntSize(bounds.width.coerceAtLeast(0), bounds.height.coerceAtLeast(0)))
    }

    override fun outputFrame(output: WlrootsOutput) {
        if (closed) return
        graphics.frame(output)
    }

    override fun newInput(device: WlrootsInputDevice) {
        if (!closed) input.addDevice(device)
    }

    override fun newToplevel(toplevel: WlrootsToplevel) {
        if (!closed) registry.newToplevel(toplevel)
    }

    override fun newPopup(popup: MemorySegment) {
        if (!closed) registry.newPopup(popup)
    }

    override fun activationRequested(id: ToplevelId) {
        if (!closed && !isSessionLocked) portalPlatform.activationRequested(id)
    }

    override fun cursorShapeRequested(seatClient: MemorySegment, serial: Int, shapeName: String) {
        if (!closed && ::input.isInitialized) input.handleCursorShapeRequested(seatClient, serial, shapeName)
    }

    override fun externalSessionLockChanged() {
        if (!closed) syncLockState()
    }

    override fun externalSessionLockClientDied() {
        if (closed) return
        // Per ext-session-lock-v1 safety: keep session locked via built-in lock screen when external locker crashes.
        builtinLocked = true
        _externalLockCrashCount.value += 1L
        syncLockState()
    }

    override fun close() {
        if (closed) return
        closed = true
        portalModalInputGate.close()
        fun release(block: () -> Unit) {
            try { block() } catch (failure: Throwable) { backend.requestStop(failure) }
        }
        try {
            release { lifecycle.close() }
            release { keyBindings.close() }
            if (::capture.isInitialized) release { capture.close() }
            if (::nativeTextInput.isInitialized) release { nativeTextInput.close() }
            if (::inputMethod.isInitialized) {
                release { inputMethod.close() }
                release { lifecycle.drain { inputMethod.awaitClosed() } }
            }
            release { backend.destroyClients() }
            if (::registry.isInitialized) release { registry.close() }
            if (::input.isInitialized) release { input.close() }
            if (::dragIcon.isInitialized) release { dragIcon.close() }
            if (::host.isInitialized) {
                release { host.close() }
                release { lifecycle.drain { host.awaitClosed() } }
            }
            if (::graphics.isInitialized) release { graphics.close() }
            release { backend.close() }
        } finally {
            terminated.countDown()
        }
    }
}

/**
 * Owner-thread input barrier for portal presentation. Native observations and
 * router transitions publish only availability edges, never frame-driven work.
 */
internal class PortalModalInputGate : AutoCloseable {
    private val presentation = MutableStateFlow(false)
    val canPresent: StateFlow<Boolean> = presentation.asStateFlow()

    private var seatAvailable = false
    private var seatBusy = true
    private var routerInitialized = false
    private var routerBusy = true
    private var keyboardBusy = false
    private var inputMethodPending = false
    private var sessionLocked = false
    private var closed = false

    fun updateSeat(state: SeatState) {
        if (closed) return
        val busy = state.keyboardGrabbed || state.pointerGrabbed || state.touchGrabbed ||
            state.activeTouchCount != 0 || state.dragActive
        if (seatAvailable == state.isAlive && seatBusy == busy) return
        seatAvailable = state.isAlive
        seatBusy = busy
        publish()
    }

    fun updateKeyboard(hasPhysicalHeldKeys: Boolean) {
        if (closed || keyboardBusy == hasPhysicalHeldKeys) return
        keyboardBusy = hasPhysicalHeldKeys
        publish()
    }

    fun updateInputMethodPending(pending: Boolean) {
        if (closed || inputMethodPending == pending) return
        inputMethodPending = pending
        publish()
    }

    fun updateSessionLocked(locked: Boolean) {
        if (closed || sessionLocked == locked) return
        sessionLocked = locked
        publish()
    }

    fun updateRouter(
        physicalButtonsHeld: Boolean,
        pointerCaptured: Boolean,
        physicalTouchesHeld: Boolean,
        touchCaptured: Boolean,
        touchPointersActive: Boolean,
        dragActive: Boolean,
    ) {
        if (closed) return
        val busy = physicalButtonsHeld || pointerCaptured || physicalTouchesHeld ||
            touchCaptured || touchPointersActive || dragActive
        if (routerInitialized && routerBusy == busy) return
        routerInitialized = true
        routerBusy = busy
        publish()
    }

    private fun publish() {
        val available = !closed && !sessionLocked && seatAvailable && routerInitialized && !seatBusy && !routerBusy &&
            !keyboardBusy && !inputMethodPending
        if (presentation.value != available) presentation.value = available
    }

    override fun close() {
        if (closed) return
        closed = true
        publish()
    }
}
