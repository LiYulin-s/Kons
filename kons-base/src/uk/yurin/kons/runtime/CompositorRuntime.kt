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
import uk.yurin.kons.input.SeatInputRouter
import uk.yurin.kons.portal.platform.CompositorPortalPlatform
import uk.yurin.kons.portal.platform.LocalPortalPlatform
import uk.yurin.kons.window.*
import uk.yurin.skiko.wlroots.WlrootsGraphics
import uk.yurin.wlroots.NativeRect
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
                    LocalInputMethodPlatform provides inputMethod,
                ) {
                    content()
                }
            }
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
        if (::nativeTextInput.isInitialized) nativeTextInput.afterLayout()
    }

    override fun rootModifier(): Modifier = input.rootInputModifier()

    override fun drawOverlay(canvas: Canvas, frameTimeNanos: Long) {
        if (closed || !::dragIcon.isInitialized) return
        dragIcon.draw(canvas, frameTimeNanos)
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
    }

    override fun outputRemoved(output: WlrootsOutput) {
        if (closed) return
        if (::capture.isInitialized) capture.outputRemoved(output)
        graphics.outputRemoved(output)
    }

    override fun outputLayoutChanged(bounds: NativeRect) {
        if (closed) return
        graphics.desktopChanged(bounds)
        if (::capture.isInitialized) capture.desktopChanged()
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
        if (!closed) portalPlatform.activationRequested(id)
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
        val available = !closed && seatAvailable && routerInitialized && !seatBusy && !routerBusy &&
            !keyboardBusy && !inputMethodPending
        if (presentation.value != available) presentation.value = available
    }

    override fun close() {
        if (closed) return
        closed = true
        publish()
    }
}
