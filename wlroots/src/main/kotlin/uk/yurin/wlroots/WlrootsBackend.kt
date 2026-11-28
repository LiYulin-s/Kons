package uk.yurin.wlroots

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.StateFlow
import uk.yurin.wlroots.ffm.generated.wlr_xdg_toplevel_decoration_v1
import uk.yurin.wlroots.ffm.SignalListener
import uk.yurin.wlroots.ffm.allocateCString
import uk.yurin.wlroots.ffm.cStringOrNull
import uk.yurin.wlroots.ffm.isNullAddress
import uk.yurin.wlroots.ffm.generated.WlrootsNative.getenv
import uk.yurin.wlroots.ffm.generated.WlrootsNative.setenv
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wl_display_add_socket_auto
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wl_display_create
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wl_display_destroy
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wl_display_destroy_clients
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wl_display_flush_clients
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wl_display_get_event_loop
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wl_display_run
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wl_display_terminate
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_allocator_autocreate
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_allocator_destroy
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_backend_autocreate
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_backend_destroy
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_backend_start
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_compositor_create
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_cursor_attach_output_layout
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_cursor_create
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_cursor_destroy
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_cursor_shape_manager_v1_create
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_cursor_shape_v1_name
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_data_control_manager_v1_create
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_data_device_manager_create
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_ext_data_control_manager_v1_create
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_fractional_scale_manager_v1_create
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_idle_inhibit_v1_create
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_idle_notifier_v1_create
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_idle_notifier_v1_notify_activity
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_idle_notifier_v1_set_inhibited
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_output_layout_create
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_output_layout_destroy
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_output_layout_get_box
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_pointer_gestures_v1_create
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_primary_selection_v1_device_manager_create
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_renderer_autocreate
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_renderer_destroy
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_renderer_init_wl_display
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_renderer_is_gles2
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_seat_create
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_seat_destroy
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_subcompositor_create
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_viewporter_create
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_xcursor_manager_create
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_xcursor_manager_destroy
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_xcursor_manager_load
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_xdg_decoration_manager_v1_create
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_xdg_output_manager_v1_create
import uk.yurin.wlroots.ffm.generated.WlrootsNative.wlr_xdg_shell_create
import uk.yurin.wlroots.ffm.generated.wlr_backend
import uk.yurin.wlroots.ffm.generated.wlr_box
import uk.yurin.wlroots.ffm.generated.wlr_cursor_shape_manager_v1
import uk.yurin.wlroots.ffm.generated.wlr_cursor_shape_manager_v1_request_set_shape_event
import uk.yurin.wlroots.ffm.generated.wlr_idle_inhibit_manager_v1
import uk.yurin.wlroots.ffm.generated.wlr_idle_inhibitor_v1
import uk.yurin.wlroots.ffm.generated.wlr_output_layout
import uk.yurin.wlroots.ffm.generated.wlr_renderer
import uk.yurin.wlroots.ffm.generated.wlr_xdg_decoration_manager_v1
import uk.yurin.wlroots.ffm.generated.wlr_xdg_shell

/**
 * Notifications from the native compositor host. Every callback runs on the
 * single compositor thread. The raw segments in the input/window callbacks are
 * owned by wlroots and stay valid only according to their protocol role; the
 * receiver must attach its own listeners or copy data before returning when it
 * needs them later.
 */
public interface WlrootsEvents {
    fun outputAdded(output: WlrootsOutput) {}
    fun outputRemoved(output: WlrootsOutput) {}
    fun outputFrame(output: WlrootsOutput) {}
    fun outputLayoutChanged(bounds: NativeRect) {}
    fun newInput(device: WlrootsInputDevice) {}
    fun newToplevel(toplevel: WlrootsToplevel) {}
    fun newPopup(popup: MemorySegment) {}
    /** A validated xdg-activation request; the host applies normal WM/placement focus policy. */
    fun activationRequested(id: ToplevelId) {}
    /** Client cursor-shape-v1 request for a pointer shape name (e.g. "pointer", "text"). */
    fun cursorShapeRequested(seatClient: MemorySegment, serial: Int, shapeName: String) {}
    /** Invoked when external `ext-session-lock-v1` state or surfaces change. */
    fun externalSessionLockChanged() {}
    /** Invoked when an external `ext-session-lock-v1` client dies while holding a lock. */
    fun externalSessionLockClientDied() {}
}

/**
 * Owns the wlroots/display lifecycle for the single-seat compositor host.
 *
 * Startup is intentionally split from the event loop:
 *  - the constructor creates the display,
 *    backend, renderer, allocator, protocol globals, output layout, cursor and
 *    seat, and registers the backend/protocol listeners;
 *  - [start] creates the compositor socket and starts the backend, which may
 *    emit the first outputs immediately;
 *  - [run] dispatches the Wayland event loop until [requestStop] (or a fatal
 *    callback failure) terminates it.
 *
 * The backend owns no GPU rendering state. Output, frame and layout
 * notifications are forwarded verbatim through [WlrootsEvents]; a rendering
 * host attaches its own renderer and forwards those notifications. The host
 * must close that renderer before closing the backend, because closing the
 * backend destroys the renderer, allocator and outputs it uses. UI toolkits
 * and window-management policy stay in the caller.
 */
public class WlrootsBackend(val events: WlrootsEvents = object : WlrootsEvents {}) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val failureRef = AtomicReference<Throwable?>(null)

    private val scratchArena = Arena.ofShared()
    private val boxScratch = scratchArena.allocate(wlr_box.layout())

    private var displayPtr: MemorySegment = MemorySegment.NULL
    private var eventLoopPtr: MemorySegment = MemorySegment.NULL
    private var backendPtr: MemorySegment = MemorySegment.NULL
    private var rendererPtr: MemorySegment = MemorySegment.NULL
    private var allocatorPtr: MemorySegment = MemorySegment.NULL
    private var compositorPtr: MemorySegment = MemorySegment.NULL
    private var outputLayoutPtr: MemorySegment = MemorySegment.NULL
    private var cursorPtr: MemorySegment = MemorySegment.NULL
    private var xcursorManagerPtr: MemorySegment = MemorySegment.NULL
    private var seatPtr: MemorySegment = MemorySegment.NULL
    private var xdgShellPtr: MemorySegment = MemorySegment.NULL
    private var decorationManagerPtr: MemorySegment = MemorySegment.NULL
    private var pointerGesturesPtr: MemorySegment = MemorySegment.NULL
    private var cursorShapeManagerPtr: MemorySegment = MemorySegment.NULL
    private var idleNotifierPtr: MemorySegment = MemorySegment.NULL
    private var idleInhibitManagerPtr: MemorySegment = MemorySegment.NULL

    private var dispatcherValue: CompositorDispatcher? = null

    private val outputList = ArrayList<WlrootsOutput>()
    private val outputObservation = NativeState<List<WlrootsOutput>>(emptyList(), ::assertThread, ::reportFailure)
    private var nextOutputId: Long = 1L
    private val toplevelList = LinkedHashMap<Long, WlrootsToplevel>()
    private val toplevelObservation = NativeState<List<WlrootsToplevel>>(emptyList(), ::assertThread, ::reportFailure)
    private val inputList = LinkedHashMap<Long, WlrootsInputDevice>()
    private val inputObservation = NativeState<List<WlrootsInputDevice>>(emptyList(), ::assertThread, ::reportFailure)
    private val observation = NativeState(BackendState(), ::assertThread, ::reportFailure)
    private val surfaceIds = SurfaceIds(this)
    private var nextToplevelId = 1L
    private var nextInputId = 1L
    private var seatValue: WlrootsSeat? = null
    private var clipboardValue: WlrootsClipboard? = null
    private var textInputManagerValue: WlrootsTextInputManager? = null
    private var desktopProtocols: XdgDesktopProtocols? = null
    private var sessionLockValue: WlrootsSessionLock? = null
    private val idleInhibitors = LinkedHashMap<Long, SignalListener>()
    private val idleInhibitedObservation = NativeState(false, ::assertThread, ::reportFailure)

    private var socketNameValue: String? = null
    private var desktopBoundsValue: NativeRect = NativeRect.Empty
    private var reportedBounds: NativeRect? = null

    private var started: Boolean = false
    private var ran: Boolean = false
    @Volatile
    private var stopRequested: Boolean = false
    private var terminateSignalled: Boolean = false
    private var effectiveRenderer: String = ""
    private var effectiveBackends: String = ""

    private var setupDepth: Int = 0
    private var refreshingLayout: Boolean = false

    private var backendNewOutputListener: SignalListener? = null
    private var backendNewInputListener: SignalListener? = null
    private var backendDestroyListener: SignalListener? = null
    private var rendererLostListener: SignalListener? = null
    private var xdgNewToplevelListener: SignalListener? = null
    private var xdgNewPopupListener: SignalListener? = null
    private var decorationNewToplevelListener: SignalListener? = null
    private var layoutChangeListener: SignalListener? = null
    private var newSurfaceListener: SignalListener? = null
    private var cursorShapeRequestListener: SignalListener? = null
    private var newIdleInhibitorListener: SignalListener? = null

    val display: MemorySegment get() = displayPtr
    val eventLoop: MemorySegment get() = eventLoopPtr
    val backend: MemorySegment get() = backendPtr
    val renderer: MemorySegment get() = rendererPtr
    val allocator: MemorySegment get() = allocatorPtr
    val outputLayout: MemorySegment get() = outputLayoutPtr
    val cursor: MemorySegment get() = cursorPtr
    val xcursorManager: MemorySegment get() = xcursorManagerPtr
    val seat: WlrootsSeat get() = checkNotNull(seatValue) { "Seat is not initialized" }
    /** Backend-owned clipboard bridge; native operations require the owner thread. */
    val clipboard: WlrootsClipboard
        get() = checkNotNull(clipboardValue) { "Clipboard is not initialized or has been closed" }
    /** Backend-owned text-input-v3 manager; protocol events require the owner thread. */
    val textInputManager: WlrootsTextInputManager
        get() = checkNotNull(textInputManagerValue) { "Text input manager is not initialized or has been closed" }
    val xdgShell: MemorySegment get() = xdgShellPtr
    val decorationManager: MemorySegment get() = decorationManagerPtr
    val pointerGestures: MemorySegment get() = pointerGesturesPtr
    val idleNotifier: MemorySegment get() = idleNotifierPtr
    val sessionLock: WlrootsSessionLock
        get() = checkNotNull(sessionLockValue) { "Session lock manager is not initialized" }
    val idleInhibited: StateFlow<Boolean> get() = idleInhibitedObservation.flow

    fun notifyUserActivity() {
        assertThread()
        if (closed.get() || idleNotifierPtr.isNullAddress() || seatPtr.isNullAddress()) return
        wlr_idle_notifier_v1_notify_activity(idleNotifierPtr, seatPtr)
    }

    val dispatcher: CompositorDispatcher
        get() = checkNotNull(dispatcherValue) { "WlrootsBackend is not initialized" }

    /** Membership snapshots; object commands still require the owner thread. */
    val outputs: StateFlow<List<WlrootsOutput>> get() = outputObservation.flow
    val toplevels: StateFlow<List<WlrootsToplevel>> get() = toplevelObservation.flow
    val inputs: StateFlow<List<WlrootsInputDevice>> get() = inputObservation.flow
    val state: StateFlow<BackendState> get() = observation.flow
    fun observeState(listener: (BackendState) -> Unit): AutoCloseable = observation.observe(listener)
    /** The caller must supply a live wl_surface on the owner thread. */
    fun surfaceId(surface: MemorySegment): SurfaceId = surfaceIds.get(surface)
    val socketName: String? get() = socketNameValue
    val desktopBounds: NativeRect get() = desktopBoundsValue
    val failure: Throwable? get() = failureRef.get()

    @Volatile
    var isRendererLost: Boolean = false
        private set

    init {
        WlrootsLibrary.load()
        try {
            configureEnvironment()
            requireRuntimeDirectory()

            displayPtr = wl_display_create().also {
                check(!it.isNullAddress()) { "wl_display_create() returned NULL" }
            }
            eventLoopPtr = wl_display_get_event_loop(displayPtr).also {
                check(!it.isNullAddress()) {
                    "wl_display_get_event_loop() returned NULL for the compositor display"
                }
            }
            dispatcherValue = CompositorDispatcher(eventLoopPtr, ::reportFailure)
            bindCurrentDispatcher(dispatcher)

            backendPtr = wlr_backend_autocreate(eventLoopPtr, MemorySegment.NULL).also {
                check(!it.isNullAddress()) { backendCreationFailureMessage() }
            }
            rendererPtr = wlr_renderer_autocreate(backendPtr).also {
                check(!it.isNullAddress()) {
                    "wlr_renderer_autocreate() failed (WLR_RENDERER=$effectiveRenderer); " +
                        "Kons requires the GLES2 renderer and does not fall back to Pixman/CPU"
                }
            }
            check(wlr_renderer_is_gles2(rendererPtr)) {
                "wlr_renderer_autocreate() created a non-GLES2 renderer; " +
                    "Kons requires GLES2 and does not support Pixman/Vulkan fallback"
            }
            check(wlr_renderer_init_wl_display(rendererPtr, displayPtr)) {
                "wlr_renderer_init_wl_display() failed for the GLES2 renderer"
            }

            allocatorPtr = wlr_allocator_autocreate(backendPtr, rendererPtr).also {
                check(!it.isNullAddress()) {
                    "wlr_allocator_autocreate() failed for the GLES2 renderer"
                }
            }

            compositorPtr = wlr_compositor_create(displayPtr, COMPOSITOR_VERSION, rendererPtr).also {
                check(!it.isNullAddress()) { "wlr_compositor_create() failed (version=$COMPOSITOR_VERSION)" }
            }
            check(!wlr_subcompositor_create(displayPtr).isNullAddress()) {
                "wlr_subcompositor_create() failed"
            }
            check(!wlr_data_device_manager_create(displayPtr).isNullAddress()) {
                "wlr_data_device_manager_create() failed"
            }
            check(!wlr_ext_data_control_manager_v1_create(displayPtr, 1).isNullAddress()) {
                "wlr_ext_data_control_manager_v1_create() failed"
            }
            check(!wlr_data_control_manager_v1_create(displayPtr).isNullAddress()) {
                "wlr_data_control_manager_v1_create() failed"
            }
            check(!wlr_primary_selection_v1_device_manager_create(displayPtr).isNullAddress()) {
                "wlr_primary_selection_v1_device_manager_create() failed"
            }
            xdgShellPtr = wlr_xdg_shell_create(displayPtr, XDG_SHELL_VERSION).also {
                check(!it.isNullAddress()) {
                    "wlr_xdg_shell_create() failed (version=$XDG_SHELL_VERSION)"
                }
            }
            decorationManagerPtr = wlr_xdg_decoration_manager_v1_create(displayPtr, DECORATION_VERSION).also {
                check(!it.isNullAddress()) {
                    "wlr_xdg_decoration_manager_v1_create() failed"
                }
            }
            check(!wlr_viewporter_create(displayPtr).isNullAddress()) {
                "wlr_viewporter_create() failed"
            }
            check(!wlr_fractional_scale_manager_v1_create(displayPtr, 1).isNullAddress()) {
                "wlr_fractional_scale_manager_v1_create() failed"
            }

            outputLayoutPtr = wlr_output_layout_create(displayPtr).also {
                check(!it.isNullAddress()) { "wlr_output_layout_create() failed" }
            }
            check(!wlr_xdg_output_manager_v1_create(displayPtr, outputLayoutPtr).isNullAddress()) {
                "wlr_xdg_output_manager_v1_create() failed"
            }
            pointerGesturesPtr = wlr_pointer_gestures_v1_create(displayPtr).also {
                check(!it.isNullAddress()) { "wlr_pointer_gestures_v1_create() failed" }
            }
            cursorShapeManagerPtr = wlr_cursor_shape_manager_v1_create(displayPtr, 1).also {
                check(!it.isNullAddress()) { "wlr_cursor_shape_manager_v1_create() failed" }
            }
            idleNotifierPtr = wlr_idle_notifier_v1_create(displayPtr).also {
                check(!it.isNullAddress()) { "wlr_idle_notifier_v1_create() failed" }
            }
            idleInhibitManagerPtr = wlr_idle_inhibit_v1_create(displayPtr).also {
                check(!it.isNullAddress()) { "wlr_idle_inhibit_v1_create() failed" }
            }
            sessionLockValue = WlrootsSessionLock(
                backend = this,
                onStateChanged = { if (!closed.get() && !stopRequested) events.externalSessionLockChanged() },
                onLockClientDiedWhileLocked = {
                    if (!closed.get() && !stopRequested) events.externalSessionLockClientDied()
                },
            )
            cursorPtr = wlr_cursor_create().also {
                check(!it.isNullAddress()) { "wlr_cursor_create() failed" }
            }
            wlr_cursor_attach_output_layout(cursorPtr, outputLayoutPtr)

            xcursorManagerPtr = wlr_xcursor_manager_create(MemorySegment.NULL, CURSOR_SIZE).also {
                check(!it.isNullAddress()) { "wlr_xcursor_manager_create() failed" }
            }
            // A missing theme is not fatal: clients may still set their own
            // cursor image, and the compositor can retry after a scale change.
            wlr_xcursor_manager_load(xcursorManagerPtr, 1.0f)

            val seatName = scratchArena.allocateCString("seat0")
            seatPtr = wlr_seat_create(displayPtr, seatName).also {
                check(!it.isNullAddress()) { "wlr_seat_create(display, \"seat0\") failed" }
            }
            seatValue = WlrootsSeat(this, seatPtr)
            clipboardValue = WlrootsClipboard(this, seatPtr)
            textInputManagerValue = WlrootsTextInputManager(this)
            desktopProtocols = XdgDesktopProtocols(
                backend = this,
                findToplevel = { handle ->
                    toplevelList[handle.address()]?.takeIf { it.state.value.isAlive }?.id
                },
                onActivationRequested = { id ->
                    if (!closed.get() && !stopRequested) events.activationRequested(id)
                },
            )

            registerNativeListeners()
        } catch (error: Throwable) {
            closed.set(true)
            failureRef.compareAndSet(null, error)
            try {
                closeInternal()
            } catch (closeError: Throwable) {
                error.addSuppressed(closeError)
            }
            throw error
        }
    }

    /**
     * Creates the auto-named socket and starts the backend. The single line
     * printed by this method is `WAYLAND_DISPLAY=<name>` so external clients
     * can connect without parsing diagnostics.
     */
    fun start(): String {
        assertThread()
        check(!closed.get()) { "Cannot start a closed WlrootsBackend" }
        check(!ran) { "Cannot start WlrootsBackend after run() has begun" }
        if (started) return checkNotNull(socketNameValue)

        try {
            val nameSegment = wl_display_add_socket_auto(displayPtr)
            val name = nameSegment.cStringOrNull()
                ?: throw IllegalStateException(
                    "wl_display_add_socket_auto() failed; " +
                        "check XDG_RUNTIME_DIR=${getEnvironment("XDG_RUNTIME_DIR")}",
                )
            socketNameValue = name

            if (!wlr_backend_start(backendPtr)) {
                throw IllegalStateException(
                    "wlr_backend_start() failed (WLR_BACKENDS=$effectiveBackends, " +
                        "WLR_RENDERER=$effectiveRenderer)",
                )
            }
            failureRef.get()?.let { startupError ->
                throw IllegalStateException(
                    "Compositor startup failed while starting the backend",
                    startupError,
                )
            }
            started = true
            observation.update(observation.value.copy(phase = BackendPhase.Started, socketName = name))
            println("WAYLAND_DISPLAY=$name")
            System.out.flush()
            return name
        } catch (error: Throwable) {
            closed.set(true)
            failureRef.compareAndSet(null, error)
            try {
                closeInternal()
            } catch (closeError: Throwable) {
                error.addSuppressed(closeError)
            }
            throw error
        }
    }

    /**
     * Runs the Wayland event loop on the owner thread until [requestStop] is
     * called or a fatal native callback failure terminates it. The first
     * failure is retained in [failure]; callers inspect it after this returns.
     */
    fun run() {
        assertThread()
        check(!closed.get()) { "Cannot run a closed WlrootsBackend" }
        check(started) { "WlrootsBackend.start() must be called before run()" }
        check(!ran) { "WlrootsBackend.run() may only be called once" }
        ran = true
        observation.update(observation.value.copy(phase = BackendPhase.Running))

        try {
            wl_display_run(displayPtr)
        } catch (error: Throwable) {
            reportFailure(error)
        } finally {
            stopRequested = true
            publishStopping()
            if (!closed.get() && !displayPtr.isNullAddress()) {
                try {
                    wl_display_flush_clients(displayPtr)
                } catch (error: Throwable) {
                    reportFailure(error)
                }
            }
        }
    }

    /**
     * Requests an orderly event-loop stop. Safe from any thread: the actual
     * `wl_display_terminate` call is queued onto the compositor thread.
     */
    fun requestStop(cause: Throwable? = null) {
        if (cause is RendererLostException) isRendererLost = true
        if (cause != null) failureRef.compareAndSet(null, cause)
        if (closed.get() || stopRequested) return
        stopRequested = true
        dispatcherValue?.post(Runnable { terminateOnce() })
    }

    /** Destroys all connected Wayland clients. Must run on the owner thread. */
    fun destroyClients() {
        if (closed.get()) return
        assertThread()
        destroyClientsInternal()
    }

    /**
     * Schedules a native frame on every live output without changing any
     * rendering state. A rendering host that needs the frame content marked
     * dirty does so on its own renderer before calling this method.
     */
    fun invalidateOutputs() {
        if (closed.get() || stopRequested) return
        assertThread()
        for (output in outputList) output.scheduleFrame()
    }

    /**
     * Resolves an xdg-foreign v2 export's raw handle to an existing stable id.
     * Call on the owner thread, without the portal's `wayland:` prefix. Unknown,
     * revoked and X11 handles have no mapping.
     */
    fun resolveForeignToplevel(handle: String): ToplevelId? {
        assertThread()
        if (closed.get() || stopRequested) return null
        return desktopProtocols?.resolveForeignToplevel(handle)
    }

    /**
     * Issues a single-use, 30-second xdg-activation token for a trusted local
     * user action. The caller must invoke this from the explicit confirmation,
     * notification action or shortcut activation, never merely on receipt of an
     * application request. [appId] is only a launch hint, not authorization.
     *
     * Uses the real seat and its current display serial. There is no invented
     * client source surface for compositor-owned UI, and no arbitrary token
     * import. Call on the owner thread before deferring the user action.
     */
    fun createActivationToken(appId: String): String? {
        assertThread()
        if (closed.get() || stopRequested) return null
        return desktopProtocols?.createActivationToken(appId)
    }

    /** Throws unless called on the compositor/dispatcher owner thread. */
    fun assertThread() {
        dispatcherValue?.assertThread()
    }

    override fun close() {
        if (closed.get()) return
        assertThread()
        if (!closed.compareAndSet(false, true)) return
        closeInternal()
    }

    private fun closeInternal() {
        stopRequested = true
        destroyClientsInternal()
        clipboardValue?.close()
        clipboardValue = null
        textInputManagerValue?.dispose()
        textInputManagerValue = null
        sessionLockValue?.close()
        sessionLockValue = null
        desktopProtocols?.close()
        desktopProtocols = null
        for (inhibitorListener in idleInhibitors.values) closeListener(inhibitorListener)
        idleInhibitors.clear()
        idleInhibitedObservation.update(false)
        idleInhibitedObservation.clearObservers()
        closeNativeListeners()
        for (toplevel in toplevelList.values.toList()) toplevel.dispose()
        toplevelList.clear()
        toplevelObservation.update(emptyList())
        toplevelObservation.clearObservers()
        for (input in inputList.values.toList()) input.dispose()
        inputList.clear()
        inputObservation.update(emptyList())
        inputObservation.clearObservers()
        seatValue?.dispose()
        surfaceIds.close()

        val outputsToDispose = outputList.toList()
        outputList.clear()
        for (output in outputsToDispose) {
            try {
                output.dispose()
            } catch (error: Throwable) {
                failureRef.compareAndSet(null, error)
            }
        }
        outputObservation.update(emptyList())
        outputObservation.clearObservers()

        val dispatcher = dispatcherValue
        dispatcher?.let {
            try {
                unbindCurrentDispatcher(it)
                it.close()
            } catch (error: Throwable) {
                failureRef.compareAndSet(null, error)
            }
        }

        xcursorManagerPtr = destroyAndNull(xcursorManagerPtr) {
            wlr_xcursor_manager_destroy(it)
        }
        cursorPtr = destroyAndNull(cursorPtr) { wlr_cursor_destroy(it) }
        outputLayoutPtr = destroyAndNull(outputLayoutPtr) { wlr_output_layout_destroy(it) }
        seatPtr = destroyAndNull(seatPtr) { wlr_seat_destroy(it) }
        allocatorPtr = destroyAndNull(allocatorPtr) { wlr_allocator_destroy(it) }
        rendererPtr = destroyAndNull(rendererPtr) { wlr_renderer_destroy(it) }
        backendPtr = destroyAndNull(backendPtr) { wlr_backend_destroy(it) }

        if (!displayPtr.isNullAddress()) {
            wl_display_destroy(displayPtr)
            displayPtr = MemorySegment.NULL
        }
        eventLoopPtr = MemorySegment.NULL
        xdgShellPtr = MemorySegment.NULL
        decorationManagerPtr = MemorySegment.NULL
        pointerGesturesPtr = MemorySegment.NULL
        cursorShapeManagerPtr = MemorySegment.NULL
        idleNotifierPtr = MemorySegment.NULL
        idleInhibitManagerPtr = MemorySegment.NULL

        // Native destruction can emit late destroy callbacks. Their deferred
        // listener-arena cleanup must run outside the native stack.
        try {
            dispatcher?.drainDeferredAfterClose()
        } catch (error: Throwable) {
            failureRef.compareAndSet(null, error)
        }
        scratchArena.close()
        observation.update(observation.value.copy(
            phase = BackendPhase.Closed,
            desktopBounds = NativeRect.Empty,
            failureMessage = failureRef.get()?.message,
        ))
        observation.clearObservers()
    }

    private fun registerNativeListeners() {
        val compositorEvents = uk.yurin.wlroots.ffm.generated.wlr_compositor.events(compositorPtr)
        newSurfaceListener = attachListener(
            uk.yurin.wlroots.ffm.generated.wlr_compositor.events.new_surface(compositorEvents),
        ) { surfaceIds.created(it) }
        rendererLostListener = attachListener(wlr_renderer.events.lost(wlr_renderer.events(rendererPtr))) {
            reportFailure(RendererLostException("The wlroots GLES2 renderer was lost"))
        }
        val backendEvents = wlr_backend.events(backendPtr)
        backendNewOutputListener = attachListener(wlr_backend.events.new_output(backendEvents)) {
            handleNewOutput(it)
        }
        backendNewInputListener = attachListener(wlr_backend.events.new_input(backendEvents)) {
            if (!closed.get() && !it.isNullAddress()) handleNewInput(it)
        }
        backendDestroyListener = attachListener(wlr_backend.events.destroy(backendEvents)) {
            handleBackendDestroyed()
        }

        val xdgEvents = wlr_xdg_shell.events(xdgShellPtr)
        xdgNewToplevelListener = attachListener(wlr_xdg_shell.events.new_toplevel(xdgEvents)) {
            if (!closed.get() && !it.isNullAddress()) handleNewToplevel(it)
        }
        xdgNewPopupListener = attachListener(wlr_xdg_shell.events.new_popup(xdgEvents)) {
            if (!closed.get() && !it.isNullAddress()) events.newPopup(it)
        }

        val decorationEvents = wlr_xdg_decoration_manager_v1.events(decorationManagerPtr)
        decorationNewToplevelListener = attachListener(
            wlr_xdg_decoration_manager_v1.events.new_toplevel_decoration(decorationEvents),
        ) {
            if (!closed.get() && !it.isNullAddress()) {
                val top = wlr_xdg_toplevel_decoration_v1.toplevel(it)
                toplevelList[top.address()]?.attachDecoration(it)
            }
        }

        layoutChangeListener = attachListener(
            wlr_output_layout.events.change(wlr_output_layout.events(outputLayoutPtr)),
        ) {
            handleLayoutChanged()
        }
        cursorShapeRequestListener = attachListener(
            wlr_cursor_shape_manager_v1.events.request_set_shape(
                wlr_cursor_shape_manager_v1.events(cursorShapeManagerPtr),
            ),
        ) { event ->
            if (!closed.get() && !stopRequested && !event.isNullAddress()) {
                val deviceType = wlr_cursor_shape_manager_v1_request_set_shape_event.device_type(event)
                if (deviceType == uk.yurin.wlroots.ffm.generated.WlrootsNative.WLR_CURSOR_SHAPE_MANAGER_V1_DEVICE_TYPE_POINTER()) {
                    val seatClient = wlr_cursor_shape_manager_v1_request_set_shape_event.seat_client(event)
                    val serial = wlr_cursor_shape_manager_v1_request_set_shape_event.serial(event)
                    val shape = wlr_cursor_shape_manager_v1_request_set_shape_event.shape(event)
                    val shapeName = wlr_cursor_shape_v1_name(shape).cStringOrNull() ?: "default"
                    events.cursorShapeRequested(seatClient, serial, shapeName)
                }
            }
        }
        newIdleInhibitorListener = attachListener(
            wlr_idle_inhibit_manager_v1.events.new_inhibitor(
                wlr_idle_inhibit_manager_v1.events(idleInhibitManagerPtr),
            ),
        ) { inhibitor ->
            if (!closed.get() && !inhibitor.isNullAddress()) {
                val addr = inhibitor.address()
                val destroyListener = attachListener(
                    wlr_idle_inhibitor_v1.events.destroy(wlr_idle_inhibitor_v1.events(inhibitor)),
                ) {
                    idleInhibitors.remove(addr)?.close()
                    updateIdleInhibited()
                }
                idleInhibitors[addr] = destroyListener
                updateIdleInhibited()
            }
        }
    }

    private fun handleNewOutput(data: MemorySegment) {
        if (closed.get() || data.isNullAddress()) return

        setupDepth++
        var added = false
        try {
            val output = WlrootsOutput(
                id = OutputId(nextOutputId++),
                handle = data,
                outputLayout = outputLayoutPtr,
                assertOwner = { dispatcherValue?.assertThread() },
                deferClose = ::deferCleanup,
                onBoundsChanged = { _ ->
                    if (!closed.get() && setupDepth == 0 && !refreshingLayout) {
                        publishDesktopBounds(force = true)
                    }
                },
                onFrame = { frameOutput ->
                    if (!closed.get() && !stopRequested) events.outputFrame(frameOutput)
                },
                onDestroyed = ::handleOutputDestroyed,
                onError = ::reportFailure,
            )
            try {
                output.initialize(allocatorPtr, rendererPtr)
            } catch (error: Throwable) {
                output.dispose()
                throw error
            }
            outputList.add(output)
            added = true
            outputObservation.update(immutableList(outputList))
            events.outputAdded(output)
        } catch (error: Throwable) {
            reportFailure(error)
        } finally {
            setupDepth--
            if (added && setupDepth == 0) {
                publishDesktopBounds(force = true)
            }
        }
    }

    private fun handleOutputDestroyed(output: WlrootsOutput) {
        val removed = outputList.remove(output)
        if (!removed) return
        outputObservation.update(immutableList(outputList))
        if (!closed.get()) {
            try {
                events.outputRemoved(output)
            } catch (error: Throwable) {
                reportFailure(error)
            }
        }
        // Let the output-layout addon finish removing its entry (and emit the
        // layout change) before publishing the new desktop extents.
        deferCleanup(Runnable { publishDesktopBounds() })
    }

    private fun handleBackendDestroyed() {
        backendPtr = MemorySegment.NULL
        closeBackendListeners()
        if (closed.get()) return
        reportFailure(
            IllegalStateException(
                "The wlroots backend was destroyed while the compositor was running",
            ),
        )
    }

    private fun handleLayoutChanged() {
        if (closed.get()) return
        var anyOutputChanged = false
        refreshingLayout = true
        try {
            for (output in outputList) {
                val before = output.state.value
                output.refreshBounds()
                val after = output.state.value
                if (after.bounds != before.bounds ||
                    after.pixelWidth != before.pixelWidth ||
                    after.pixelHeight != before.pixelHeight ||
                    after.scale != before.scale ||
                    after.transform != before.transform
                ) {
                    anyOutputChanged = true
                }
            }
        } finally {
            refreshingLayout = false
        }
        publishDesktopBounds(force = anyOutputChanged)
        sessionLockValue?.onOutputsChanged()
    }

    private fun updateIdleInhibited() {
        val inhibited = idleInhibitors.isNotEmpty()
        idleInhibitedObservation.update(inhibited)
        if (!idleNotifierPtr.isNullAddress()) {
            wlr_idle_notifier_v1_set_inhibited(idleNotifierPtr, inhibited)
        }
    }

    private fun publishDesktopBounds(force: Boolean = false) {
        if (closed.get() || outputLayoutPtr.isNullAddress()) return
        wlr_output_layout_get_box(outputLayoutPtr, MemorySegment.NULL, boxScratch)
        val left = wlr_box.x(boxScratch)
        val top = wlr_box.y(boxScratch)
        val bounds = NativeRect(
            left,
            top,
            left + wlr_box.width(boxScratch),
            top + wlr_box.height(boxScratch),
        )
        desktopBoundsValue = bounds
        observation.update(observation.value.copy(desktopBounds = bounds))
        if (setupDepth > 0) return
        if (!force && bounds == reportedBounds) return
        reportedBounds = bounds
        try {
            events.outputLayoutChanged(bounds)
        } catch (error: Throwable) {
            reportFailure(error)
        }
    }

    private fun attachListener(
        signal: MemorySegment,
        handler: (MemorySegment) -> Unit,
    ): SignalListener = SignalListener.attach(
        signal,
        onError = ::reportFailure,
        deferClose = ::deferCleanup,
        onEvent = handler,
    )

    private fun deferCleanup(task: Runnable) {
        val dispatcher = dispatcherValue
        if (dispatcher == null) {
            task.run()
        } else {
            dispatcher.defer(task)
        }
    }

    private fun terminateOnce() {
        if (terminateSignalled || closed.get() || displayPtr.isNullAddress()) return
        terminateSignalled = true
        publishStopping()
        wl_display_terminate(displayPtr)
    }

    private fun publishStopping() {
        observation.update(observation.value.copy(
            phase = BackendPhase.Stopping,
            failureMessage = failureRef.get()?.message,
        ))
    }

    private fun handleNewToplevel(handle: MemorySegment) {
        val address = handle.address()
        val top = WlrootsToplevel(this, ToplevelId(nextToplevelId++), handle) { destroyed ->
            if (toplevelList[address] === destroyed) {
                toplevelList.remove(address)
                toplevelObservation.update(immutableList(toplevelList.values))
            }
        }
        toplevelList[address] = top
        events.newToplevel(top)
        if (toplevelList[address] === top) {
            toplevelObservation.update(immutableList(toplevelList.values))
        }
    }

    private fun handleNewInput(handle: MemorySegment) {
        val address = handle.address()
        val input = WlrootsInputDevice(this, InputDeviceId(nextInputId++), handle) { destroyed ->
            if (inputList[address] === destroyed) {
                inputList.remove(address)
                inputObservation.update(immutableList(inputList.values))
            }
        }
        inputList[address] = input
        events.newInput(input)
        if (inputList[address] === input) inputObservation.update(immutableList(inputList.values))
    }

    private fun <T> immutableList(values: Collection<T>): List<T> =
        if (values.isEmpty()) emptyList() else Collections.unmodifiableList(ArrayList(values))

    private fun destroyClientsInternal() {
        if (!displayPtr.isNullAddress()) {
            wl_display_destroy_clients(displayPtr)
        }
    }

    private fun reportFailure(error: Throwable) {
        if (closed.get() && failureRef.get() != null) return
        requestStop(error)
    }

    private fun closeNativeListeners() {
        backendNewOutputListener = closeListener(backendNewOutputListener)
        backendNewInputListener = closeListener(backendNewInputListener)
        backendDestroyListener = closeListener(backendDestroyListener)
        rendererLostListener = closeListener(rendererLostListener)
        xdgNewToplevelListener = closeListener(xdgNewToplevelListener)
        xdgNewPopupListener = closeListener(xdgNewPopupListener)
        decorationNewToplevelListener = closeListener(decorationNewToplevelListener)
        layoutChangeListener = closeListener(layoutChangeListener)
        newSurfaceListener = closeListener(newSurfaceListener)
        cursorShapeRequestListener = closeListener(cursorShapeRequestListener)
        newIdleInhibitorListener = closeListener(newIdleInhibitorListener)
    }

    private fun closeBackendListeners() {
        backendNewOutputListener = closeListener(backendNewOutputListener)
        backendNewInputListener = closeListener(backendNewInputListener)
        backendDestroyListener = closeListener(backendDestroyListener)
    }

    private fun closeListener(listener: SignalListener?): SignalListener? {
        try {
            listener?.close()
        } catch (error: Throwable) {
            failureRef.compareAndSet(null, error)
        }
        return null
    }

    private inline fun destroyAndNull(
        pointer: MemorySegment,
        destroy: (MemorySegment) -> Unit,
    ): MemorySegment {
        if (!pointer.isNullAddress()) {
            destroy(pointer)
        }
        return MemorySegment.NULL
    }

    private fun configureEnvironment() {
        val explicitRenderer = getEnvironment("WLR_RENDERER")
        if (!explicitRenderer.isNullOrEmpty() && explicitRenderer != "gles2") {
            throw IllegalStateException(
                "Unsupported WLR_RENDERER=$explicitRenderer; Kons requires gles2 " +
                    "and does not fall back to Pixman/CPU readback",
            )
        }
        effectiveRenderer = if (explicitRenderer.isNullOrEmpty()) "gles2" else explicitRenderer
        if (explicitRenderer.isNullOrEmpty()) {
            setEnvironment("WLR_RENDERER", "gles2")
        }

        val explicitBackends = getEnvironment("WLR_BACKENDS")
        effectiveBackends = if (explicitBackends.isNullOrEmpty()) {
            if (hasParentWayland()) "wayland" else "drm,libinput"
        } else {
            explicitBackends
        }
        if (explicitBackends.isNullOrEmpty()) {
            setEnvironment("WLR_BACKENDS", effectiveBackends)
        } else if (explicitBackends.split(',').any { it == "wayland" } && !hasParentWayland()) {
            throw IllegalStateException(
                "WLR_BACKENDS=$explicitBackends requests the Wayland backend, but neither " +
                    "WAYLAND_DISPLAY nor WAYLAND_SOCKET is set for the parent compositor",
            )
        }
    }

    private fun requireRuntimeDirectory() {
        val runtimeDirectory = getEnvironment("XDG_RUNTIME_DIR")
        if (runtimeDirectory.isNullOrEmpty()) {
            throw IllegalStateException(
                "XDG_RUNTIME_DIR is required to create the compositor socket; " +
                    "Kons does not create a replacement runtime directory",
            )
        }
        val path = try {
            Path.of(runtimeDirectory)
        } catch (error: Throwable) {
            throw IllegalStateException("XDG_RUNTIME_DIR is not a valid path: $runtimeDirectory", error)
        }
        if (!Files.isDirectory(path)) {
            throw IllegalStateException(
                "XDG_RUNTIME_DIR does not name an existing directory: $runtimeDirectory",
            )
        }
    }

    private fun getEnvironment(name: String): String? =
        getenv(scratchArena.allocateCString(name)).cStringOrNull()

    private fun setEnvironment(name: String, value: String) {
        val result = setenv(
            scratchArena.allocateCString(name),
            scratchArena.allocateCString(value),
            1,
        )
        check(result == 0) { "setenv($name, $value) failed with errno-style result $result" }
    }

    private fun hasParentWayland(): Boolean =
        !getEnvironment("WAYLAND_DISPLAY").isNullOrEmpty() ||
            !getEnvironment("WAYLAND_SOCKET").isNullOrEmpty()

    private fun backendCreationFailureMessage(): String =
        "wlr_backend_autocreate() failed (WLR_BACKENDS=$effectiveBackends, " +
            "WLR_RENDERER=$effectiveRenderer, " +
            "WAYLAND_DISPLAY=${getEnvironment("WAYLAND_DISPLAY")}, " +
            "WAYLAND_SOCKET=${getEnvironment("WAYLAND_SOCKET")}, " +
            "DISPLAY=${getEnvironment("DISPLAY")})"

    public companion object {
        private val ownerDispatcher = ThreadLocal<CompositorDispatcher>()

        /**
         * The dispatcher owned by the [WlrootsBackend] created on the current
         * thread. Host toolkits whose ABI requires a JVM main dispatcher use
         * this accessor instead of introducing an AWT/Swing loop.
         */
        public val currentDispatcher: CompositorDispatcher
            get() = checkNotNull(ownerDispatcher.get()) {
                "No WlrootsBackend owns the current thread; the compositor dispatcher is only " +
                    "available on the thread that created the backend"
            }

        internal fun bindCurrentDispatcher(dispatcher: CompositorDispatcher) {
            check(ownerDispatcher.get() == null) {
                "This thread already owns a wlroots compositor dispatcher"
            }
            ownerDispatcher.set(dispatcher)
        }

        internal fun unbindCurrentDispatcher(dispatcher: CompositorDispatcher) {
            if (ownerDispatcher.get() === dispatcher) ownerDispatcher.remove()
        }

        private const val COMPOSITOR_VERSION = 6
        private const val XDG_SHELL_VERSION = 3
        /** xdg-decoration-unstable-v1 protocol version advertised to clients. */
        private const val DECORATION_VERSION = 1
        private const val CURSOR_SIZE = 24
    }
}
