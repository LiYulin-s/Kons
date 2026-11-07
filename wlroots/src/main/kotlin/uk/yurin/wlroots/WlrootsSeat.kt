package uk.yurin.wlroots

import java.lang.foreign.MemorySegment
import kotlinx.coroutines.flow.StateFlow
import uk.yurin.wlroots.ffm.SignalListener
import uk.yurin.wlroots.ffm.cStringOrNull
import uk.yurin.wlroots.ffm.isNullAddress
import uk.yurin.wlroots.ffm.generated.WlrootsNative
import uk.yurin.wlroots.ffm.generated.wlr_drag
import uk.yurin.wlroots.ffm.generated.wlr_seat
import uk.yurin.wlroots.ffm.generated.wlr_seat_keyboard_focus_change_event
import uk.yurin.wlroots.ffm.generated.wlr_seat_keyboard_state
import uk.yurin.wlroots.ffm.generated.wlr_seat_pointer_focus_change_event
import uk.yurin.wlroots.ffm.generated.wlr_seat_pointer_state

/** The capability set currently advertised by the seat. */
data class SeatCapabilities(
    val pointer: Boolean = false,
    val keyboard: Boolean = false,
    val touch: Boolean = false,
) {
    internal fun toNativeMask(): Int {
        var mask = 0
        if (pointer) mask = mask or WlrootsNative.WL_SEAT_CAPABILITY_POINTER()
        if (keyboard) mask = mask or WlrootsNative.WL_SEAT_CAPABILITY_KEYBOARD()
        if (touch) mask = mask or WlrootsNative.WL_SEAT_CAPABILITY_TOUCH()
        return mask
    }

    companion object {
        internal fun fromNativeMask(mask: Int): SeatCapabilities = SeatCapabilities(
            pointer = (mask and WlrootsNative.WL_SEAT_CAPABILITY_POINTER()) != 0,
            keyboard = (mask and WlrootsNative.WL_SEAT_CAPABILITY_KEYBOARD()) != 0,
            touch = (mask and WlrootsNative.WL_SEAT_CAPABILITY_TOUCH()) != 0,
        )
    }
}

/**
 * Copied seat state. Surface identities are stable backend-assigned ids, never
 * native pointers, and every field is a value type.
 *
 * `activeTouchCount` is read from the native seat after every touch
 * down/up/cancel command; it is not a parallel Kotlin counter. A compositor
 * that changes touch points through a raw escape must call [WlrootsSeat.refreshTouches]
 * afterwards so the published snapshot stays authoritative.
 */
data class SeatState(
    val name: String,
    val capabilities: SeatCapabilities = SeatCapabilities(),
    val pointerFocusedSurfaceId: SurfaceId? = null,
    val keyboardFocusedSurfaceId: SurfaceId? = null,
    val pointerGrabbed: Boolean = false,
    val keyboardGrabbed: Boolean = false,
    val touchGrabbed: Boolean = false,
    val activeTouchCount: Int = 0,
    val selectionPresent: Boolean = false,
    val selectionSerial: Int = 0,
    val dragActive: Boolean = false,
    val isAlive: Boolean = true,
)

/**
 * Backend-owned view of the single `wlr_seat`.
 *
 * Focus, grab, selection and drag fields are driven by the native wlroots
 * signals. Capabilities and touch points have no native notification in
 * wlroots 0.21; their command methods perform the native operation and then
 * publish the resulting state, so callers must use them instead of calling the
 * corresponding `wlr_seat_*` functions directly.
 *
 * Disposal is backend-owned. It releases listeners and publishes a terminal
 * snapshot before [WlrootsBackend] destroys the native seat.
 */
class WlrootsSeat internal constructor(
    private val backend: WlrootsBackend,
    private val seatPtr: MemorySegment,
) {
    init {
        backend.assertThread()
        require(!seatPtr.isNullAddress()) { "Cannot wrap a NULL seat" }
    }

    val name: String = wlr_seat.name(seatPtr).cStringOrNull() ?: "seat0"

    private val nativeState = NativeState(
        initialSeatState(),
        backend::assertThread,
        backend::requestStop,
    )

    private val listeners = ArrayList<SignalListener>(11)
    private var dragDestroyListener: SignalListener? = null
    private var closed: Boolean = false

    /** Copied seat state, safe to observe from any thread. */
    val state: StateFlow<SeatState> = nativeState.flow

    val isAlive: Boolean get() = nativeState.value.isAlive

    /**
     * Live native `wlr_seat` pointer for native adapters. Owner-thread checked
     * and unavailable after backend disposal.
     */
    val handle: MemorySegment
        get() {
            backend.assertThread()
            check(!closed) { "WlrootsSeat '$name' has been closed" }
            return seatPtr
        }

    /**
     * Registers a synchronous owner-thread observer. The current state is
     * replayed immediately. Observations never retain raw wlroots pointers.
     */
    fun observeState(listener: (SeatState) -> Unit): AutoCloseable =
        nativeState.observe(listener)

    init {
        try {
            attachListeners()
        } catch (failure: Throwable) {
            closeListeners()
            nativeState.clearObservers()
            throw failure
        }
    }

    /**
     * Replaces the advertised seat capabilities. This is the authoritative
     * entry point: it calls `wlr_seat_set_capabilities()` and publishes the
     * resulting state. Input-device hotplug must go through this method rather
     * than calling the native function directly.
     */
    fun setCapabilities(capabilities: SeatCapabilities) {
        backend.assertThread()
        checkOpen()
        val mask = capabilities.toNativeMask()
        if (wlr_seat.capabilities(seatPtr) != mask) {
            WlrootsNative.wlr_seat_set_capabilities(seatPtr, mask)
        }
        publishCapabilities(capabilities)
    }

    /**
     * Sends one touch-down notification and refreshes [SeatState.activeTouchCount]
     * from `wlr_seat_touch_num_points()`. Returns the protocol serial (0 when
     * the seat rejected the point).
     */
    fun notifyTouchDown(
        surface: MemorySegment,
        timeMsec: Int,
        touchId: Int,
        sx: Double,
        sy: Double,
    ): Int {
        backend.assertThread()
        checkOpen()
        require(!surface.isNullAddress()) { "Touch down requires a surface" }
        val serial = WlrootsNative.wlr_seat_touch_notify_down(
            seatPtr,
            surface,
            timeMsec,
            touchId,
            sx,
            sy,
        )
        refreshTouchesUnchecked()
        return serial
    }

    /**
     * Sends one touch-up notification and refreshes the active touch count.
     * Returns the protocol serial (0 when no such point existed).
     */
    fun notifyTouchUp(timeMsec: Int, touchId: Int): Int {
        backend.assertThread()
        checkOpen()
        val serial = WlrootsNative.wlr_seat_touch_notify_up(seatPtr, timeMsec, touchId)
        refreshTouchesUnchecked()
        return serial
    }

    /**
     * Sends a touch cancel for every point of [seatClient] and refreshes the
     * active touch count.
     */
    fun notifyTouchCancel(seatClient: MemorySegment) {
        backend.assertThread()
        checkOpen()
        require(!seatClient.isNullAddress()) { "Touch cancel requires a seat client" }
        WlrootsNative.wlr_seat_touch_notify_cancel(seatPtr, seatClient)
        refreshTouchesUnchecked()
    }

    /**
     * Re-reads the number of down touch points. Required after any raw
     * `wlr_seat_touch_*` mutation that bypasses the notify methods above.
     */
    fun refreshTouches() {
        backend.assertThread()
        checkOpen()
        refreshTouchesUnchecked()
    }

    /**
     * Detaches all native listeners and publishes a terminal empty state. The
     * native seat belongs to [WlrootsBackend] and is not destroyed here.
     * Idempotent and owner-thread only.
     */
    internal fun dispose() {
        backend.assertThread()
        finish()
    }

    private fun attachListeners() {
        val seatEvents = wlr_seat.events(seatPtr)

        val pointerState = wlr_seat.pointer_state(seatPtr)
        listeners.add(
            attach(
                wlr_seat_pointer_state.events.focus_change(
                    wlr_seat_pointer_state.events(pointerState),
                ),
            ) { handlePointerFocusChange(it) },
        )

        val keyboardState = wlr_seat.keyboard_state(seatPtr)
        listeners.add(
            attach(
                wlr_seat_keyboard_state.events.focus_change(
                    wlr_seat_keyboard_state.events(keyboardState),
                ),
            ) { handleKeyboardFocusChange(it) },
        )

        listeners.add(attach(wlr_seat.events.pointer_grab_begin(seatEvents)) {
            handlePointerGrab()
        })
        listeners.add(attach(wlr_seat.events.pointer_grab_end(seatEvents)) {
            handlePointerGrab()
        })
        listeners.add(attach(wlr_seat.events.keyboard_grab_begin(seatEvents)) {
            handleKeyboardGrab()
        })
        listeners.add(attach(wlr_seat.events.keyboard_grab_end(seatEvents)) {
            handleKeyboardGrab()
        })
        listeners.add(attach(wlr_seat.events.touch_grab_begin(seatEvents)) {
            handleTouchGrab()
        })
        listeners.add(attach(wlr_seat.events.touch_grab_end(seatEvents)) {
            handleTouchGrab()
        })
        listeners.add(attach(wlr_seat.events.set_selection(seatEvents)) {
            handleSetSelection()
        })
        listeners.add(attach(wlr_seat.events.start_drag(seatEvents)) {
            handleStartDrag(it)
        })
        listeners.add(attach(wlr_seat.events.destroy(seatEvents)) {
            finish()
        })
    }

    private fun handlePointerFocusChange(event: MemorySegment) {
        if (closed || event.isNullAddress()) return
        val surface = wlr_seat_pointer_focus_change_event.new_surface(event)
        val id = surfaceIdOrNull(surface)
        val current = nativeState.value
        if (current.pointerFocusedSurfaceId == id) return
        nativeState.update(current.copy(pointerFocusedSurfaceId = id))
    }

    private fun handleKeyboardFocusChange(event: MemorySegment) {
        if (closed || event.isNullAddress()) return
        val surface = wlr_seat_keyboard_focus_change_event.new_surface(event)
        val id = surfaceIdOrNull(surface)
        val current = nativeState.value
        if (current.keyboardFocusedSurfaceId == id) return
        nativeState.update(current.copy(keyboardFocusedSurfaceId = id))
    }

    private fun handlePointerGrab() {
        if (closed) return
        val grabbed = WlrootsNative.wlr_seat_pointer_has_grab(seatPtr)
        val current = nativeState.value
        if (current.pointerGrabbed == grabbed) return
        nativeState.update(current.copy(pointerGrabbed = grabbed))
    }

    private fun handleKeyboardGrab() {
        if (closed) return
        val grabbed = WlrootsNative.wlr_seat_keyboard_has_grab(seatPtr)
        val current = nativeState.value
        if (current.keyboardGrabbed == grabbed) return
        nativeState.update(current.copy(keyboardGrabbed = grabbed))
    }

    private fun handleTouchGrab() {
        if (closed) return
        val grabbed = WlrootsNative.wlr_seat_touch_has_grab(seatPtr)
        val current = nativeState.value
        if (current.touchGrabbed == grabbed) return
        nativeState.update(current.copy(touchGrabbed = grabbed))
    }

    private fun handleSetSelection() {
        if (closed) return
        val source = wlr_seat.selection_source(seatPtr)
        val present = !source.isNullAddress()
        val serial = wlr_seat.selection_serial(seatPtr)
        val current = nativeState.value
        if (current.selectionPresent == present && current.selectionSerial == serial) return
        nativeState.update(current.copy(selectionPresent = present, selectionSerial = serial))
    }

    private fun handleStartDrag(drag: MemorySegment) {
        if (closed || drag.isNullAddress()) return
        dragDestroyListener?.close()
        dragDestroyListener = attach(wlr_drag.events.destroy(wlr_drag.events(drag))) {
            handleDragDestroyed()
        }
        publishDrag()
    }

    private fun handleDragDestroyed() {
        dragDestroyListener?.close()
        dragDestroyListener = null
        if (closed) return
        publishDrag()
    }

    private fun publishDrag() {
        val active = !wlr_seat.drag(seatPtr).isNullAddress()
        val current = nativeState.value
        if (current.dragActive == active) return
        nativeState.update(current.copy(dragActive = active))
    }

    private fun publishCapabilities(capabilities: SeatCapabilities) {
        val current = nativeState.value
        if (current.capabilities == capabilities) return
        nativeState.update(current.copy(capabilities = capabilities))
    }

    private fun refreshTouchesUnchecked() {
        val count = WlrootsNative.wlr_seat_touch_num_points(seatPtr)
        val current = nativeState.value
        if (current.activeTouchCount == count) return
        nativeState.update(current.copy(activeTouchCount = count))
    }

    private fun surfaceIdOrNull(surface: MemorySegment): SurfaceId? =
        if (surface.isNullAddress()) null else backend.surfaceId(surface)

    private fun initialSeatState(): SeatState = SeatState(
        name = name,
        capabilities = SeatCapabilities.fromNativeMask(wlr_seat.capabilities(seatPtr)),
        pointerFocusedSurfaceId = null,
        keyboardFocusedSurfaceId = null,
        pointerGrabbed = WlrootsNative.wlr_seat_pointer_has_grab(seatPtr),
        keyboardGrabbed = WlrootsNative.wlr_seat_keyboard_has_grab(seatPtr),
        touchGrabbed = WlrootsNative.wlr_seat_touch_has_grab(seatPtr),
        activeTouchCount = WlrootsNative.wlr_seat_touch_num_points(seatPtr),
        selectionPresent = !wlr_seat.selection_source(seatPtr).isNullAddress(),
        selectionSerial = wlr_seat.selection_serial(seatPtr),
        dragActive = !wlr_seat.drag(seatPtr).isNullAddress(),
    )

    private fun finish() {
        if (closed) return
        closed = true
        closeListeners()
        val terminal = nativeState.value.copy(
            capabilities = SeatCapabilities(),
            pointerFocusedSurfaceId = null,
            keyboardFocusedSurfaceId = null,
            pointerGrabbed = false,
            keyboardGrabbed = false,
            touchGrabbed = false,
            activeTouchCount = 0,
            selectionPresent = false,
            selectionSerial = 0,
            dragActive = false,
            isAlive = false,
        )
        nativeState.update(terminal)
        nativeState.clearObservers()
    }

    private fun closeListeners() {
        for (listener in listeners) listener.close()
        listeners.clear()
        dragDestroyListener?.close()
        dragDestroyListener = null
    }

    private fun checkOpen() {
        check(!closed) { "WlrootsSeat '$name' has been closed" }
    }

    private fun attach(signal: MemorySegment, handler: (MemorySegment) -> Unit): SignalListener =
        SignalListener.attach(
            signal,
            backend::requestStop,
            backend.dispatcher::defer,
            handler,
        )

    override fun toString(): String = "WlrootsSeat(name='$name', state=${nativeState.value})"
}
