@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package uk.yurin.kons.input

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.scene.ComposeScenePointer
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import uk.yurin.kons.runtime.CompositorRuntime
import uk.yurin.kons.window.DragPhase
import uk.yurin.kons.window.NativeSurface
import uk.yurin.kons.window.NativeWindow
import uk.yurin.kons.window.WindowRequest
import uk.yurin.kons.window.toSurfaceLocal
import uk.yurin.wlroots.InputDeviceId
import uk.yurin.wlroots.InputDeviceType
import uk.yurin.wlroots.SeatCapabilities
import uk.yurin.wlroots.ToplevelResizeEdge
import uk.yurin.wlroots.WlrootsInputDevice
import uk.yurin.wlroots.WlrootsSeat
import uk.yurin.wlroots.ffm.SignalListener
import uk.yurin.wlroots.ffm.allocateCString
import uk.yurin.wlroots.ffm.isNullAddress
import uk.yurin.wlroots.ffm.generated.WlrootsNative as C
import uk.yurin.wlroots.ffm.generated.wlr_cursor
import uk.yurin.wlroots.ffm.generated.wlr_drag
import uk.yurin.wlroots.ffm.generated.wlr_drag_icon
import uk.yurin.wlroots.ffm.generated.wlr_keyboard
import uk.yurin.wlroots.ffm.generated.wlr_pointer
import uk.yurin.wlroots.ffm.generated.wlr_pointer_axis_event
import uk.yurin.wlroots.ffm.generated.wlr_pointer_button_event
import uk.yurin.wlroots.ffm.generated.wlr_pointer_hold_begin_event
import uk.yurin.wlroots.ffm.generated.wlr_pointer_hold_end_event
import uk.yurin.wlroots.ffm.generated.wlr_pointer_motion_absolute_event
import uk.yurin.wlroots.ffm.generated.wlr_pointer_motion_event
import uk.yurin.wlroots.ffm.generated.wlr_pointer_pinch_begin_event
import uk.yurin.wlroots.ffm.generated.wlr_pointer_pinch_end_event
import uk.yurin.wlroots.ffm.generated.wlr_pointer_pinch_update_event
import uk.yurin.wlroots.ffm.generated.wlr_pointer_swipe_begin_event
import uk.yurin.wlroots.ffm.generated.wlr_pointer_swipe_end_event
import uk.yurin.wlroots.ffm.generated.wlr_pointer_swipe_update_event
import uk.yurin.wlroots.ffm.generated.wlr_seat
import uk.yurin.wlroots.ffm.generated.wlr_seat_pointer_request_set_cursor_event
import uk.yurin.wlroots.ffm.generated.wlr_seat_pointer_state
import uk.yurin.wlroots.ffm.generated.wlr_seat_request_set_primary_selection_event
import uk.yurin.wlroots.ffm.generated.wlr_seat_request_set_selection_event
import uk.yurin.wlroots.ffm.generated.wlr_seat_request_start_drag_event
import uk.yurin.wlroots.ffm.generated.wlr_touch_cancel_event
import uk.yurin.wlroots.ffm.generated.wlr_touch_down_event
import uk.yurin.wlroots.ffm.generated.wlr_touch_motion_event
import uk.yurin.wlroots.ffm.generated.wlr_touch_point
import uk.yurin.wlroots.ffm.generated.wlr_touch_up_event
import uk.yurin.wlroots.ffm.generated.wlr_surface
import uk.yurin.wlroots.ffm.generated.wlr_xdg_surface

/**
 * Value copy of the native pointer event that produced one Compose dispatch.
 * Compose receives this as `nativeEvent`; it never receives a native pointer
 * into the wlroots event struct.
 */
internal data class NativePointerEventData(
    val timeMillis: Int,
    val button: Int = 0,
    val pressed: Boolean = false,
    val axisSource: Int = 0,
    val axisDiscrete: Int = 0,
    val axisDirection: Int = 0,
    val axisValue: Double = 0.0,
    val deltaX: Double = 0.0,
    val deltaY: Double = 0.0,
    val absolute: Boolean = false,
    val touchId: Int = -1,
)

/**
 * The one native pointer/touch sender for the compositor.
 *
 * Compose layout and hit testing decide which native surface receives an
 * event. The window's standard pointer modifier calls [claimPointer] during
 * dispatch, exactly once per physical pointer; [claimPointer] walks the
 * surface tree and registers the leaf through [claim]. The router then emits
 * the matching `wlr_seat_pointer_*` or `wlr_seat_touch_*` notification. A
 * pressed button or a down touch pins its receiver for the whole sequence;
 * subsequent motion is mapped through the window presentation's latest inverse
 * transform, including out-of-bounds positions and input-region changes.
 *
 * When a popup or drag-and-drop seat grab is active, [rootInputModifier]
 * consumes the Initial pointer pass so Compose widgets cannot start gestures
 * underneath. The grab owner's window may still claim through
 * [canClaimConsumed]; an outside gesture is delivered to the grab so wlroots
 * can dismiss the popup, and it is never replayed to underlying controls.
 */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
internal class SeatInputRouter(
    private val runtime: CompositorRuntime,
) : AutoCloseable {

    private val backend = runtime.backend
    private val cursor: MemorySegment = backend.cursor
    private val seat: WlrootsSeat = backend.seat
    private val seatHandle: MemorySegment = backend.seat.handle
    private val xcursorManager: MemorySegment = backend.xcursorManager

    private val arena = Arena.ofShared()
    private val lx = arena.allocate(ValueLayout.JAVA_DOUBLE)
    private val ly = arena.allocate(ValueLayout.JAVA_DOUBLE)
    private val touchPointOut = arena.allocate(ValueLayout.ADDRESS)
    private val defaultCursorName = arena.allocateCString("default")
    private val shapeNameCache = HashMap<String, MemorySegment>()
    private var inputConfig: InputDeviceConfig = InputDeviceConfig()
    private var externalLockFocusedSurface: MemorySegment = MemorySegment.NULL

    internal val keyboard: KeyboardAdapter = KeyboardAdapter(runtime) { event -> sendKeyToScene(event) }

    private var scene: ComposeScene? = null
    private var closed = false

    private val cursorListeners = ArrayList<SignalListener>(10)
    private val seatListeners = ArrayList<SignalListener>(3)
    private var seatObservation: AutoCloseable? = null
    private val deviceStates = LinkedHashMap<InputDeviceId, DeviceBinding>()

    private var pointerDeviceCount = 0
    private var touchDeviceCount = 0

    private var pointerCapture: PointerCapture? = null
    private val pressedButtons = LinkedHashSet<Int>()
    private val physicalButtons = PhysicalInputState()
    private val physicalTouches = PhysicalInputState()
    private var pointerSequenceTransitions = 0
    private var interaction: ClientInteraction? = null

    private var enteredSurface: NativeSurface? = null
    private var cursorOwnerWindow: NativeWindow? = null
    private var cursorSurfaceCommit: SignalListener? = null
    private var cursorSurfaceDestroy: SignalListener? = null

    /** Identity-only cursor ownership for window capture; native cursor textures stay on owner. */
    internal val captureCursorWindow: uk.yurin.kons.window.WindowId?
        get() = cursorOwnerWindow?.takeIf { it.isAlive && it.isMapped }?.id

    private val touchCaptures = LinkedHashMap<Long, TouchCapture>()
    private val activeTouchPointers = LinkedHashMap<Long, ComposeScenePointer>()
    private val touchDeviceOrdinals = HashMap<Long, Long>()
    private var nextTouchOrdinal = 0L

    private var pointerFramePending = false
    private var touchFramePending = false

    // Per-dispatch state filled by the window pointer handler through claimPointer().
    private var pendingHoverClaim: ClaimTarget? = null
    private val pendingTouchClaims = HashMap<Long, ClaimTarget>()

    private var drag: MemorySegment = MemorySegment.NULL
    private var dragDestroyListener: SignalListener? = null

    /** Real drag-icon surface while a native DnD icon exists; null otherwise. */
    internal val dragIconSurface: MemorySegment?
        get() {
            if (drag.isNullAddress()) return null
            val icon = wlr_drag.icon(drag)
            if (icon.isNullAddress()) return null
            val surface = wlr_drag_icon.surface(icon)
            return surface.takeUnless { it.isNullAddress() }
        }

    /** Invoked whenever the drag icon surface or its lifetime changes. */
    internal var onDragIconChanged: (() -> Unit)? = { runtime.invalidate() }

    init {
        // The backend creates the cursor without an image; install the default
        // before any client can connect so the pointer is visible even before
        // the first surface enter or Compose pointer icon.
        resetDefaultCursor()
        attachCursorListeners()
        attachSeatListeners()
        seatObservation = seat.observeState(runtime.portalModalInputGate::updateSeat)
        updateCapabilities()
        publishPortalModalInputState()
    }

    /** Installs the Compose scene that receives every physical input event. */
    fun setScene(scene: ComposeScene) {
        backend.assertThread()
        this.scene = scene
    }

    /**
     * Consumes Initial-pass pointer/touch events while a native seat grab is
     * active. Applied around all scene content by the Compose host; consumed
     * events remain claimable by the grab owner's window pointer handler.
     */
    fun rootInputModifier(): Modifier = Modifier.pointerInput(this) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (isSeatReserved()) {
                    event.changes.forEach { it.consume() }
                }
            }
        }
    }

    /**
     * Reports the native hit target for one pointer during Compose dispatch.
     * [surfaceLocalPosition] is already in the leaf surface's coordinate
     * space. Returns false for dead surfaces, empty input regions and a pointer
     * that is already captured by a different surface.
     */
    fun claim(surface: NativeSurface, surfaceLocalPosition: Offset, pointerId: Long): Boolean {
        backend.assertThread()
        if (closed || runtime.isSessionLocked) return false
        if (!surface.isAlive || !surface.isMapped) return false
        val window = surface.window
        if (!window.isAlive || !window.isMapped) return false
        if (surfaceLocalPosition.x.isNaN() || surfaceLocalPosition.y.isNaN()) return false
        if (!C.wlr_surface_point_accepts_input(
                surface.handle,
                surfaceLocalPosition.x.toDouble(),
                surfaceLocalPosition.y.toDouble(),
            )
        ) {
            return false
        }

        if (isTouchPointer(pointerId)) {
            val capture = touchCaptures[pointerId]
            if (capture != null) {
                if (capture.surface !== surface) return false
                capture.local = surfaceLocalPosition
                return true
            }
            if (pointerCapture != null) return false
            val existing = pendingTouchClaims[pointerId]
            if (existing == null) {
                pendingTouchClaims[pointerId] = ClaimTarget(window, surface, surfaceLocalPosition)
                return true
            }
            if (existing.surface === surface) {
                existing.local = surfaceLocalPosition
                return true
            }
            return false
        }

        val capture = pointerCapture
        if (capture != null && !seatGrabActive()) {
            if (pointerId != MOUSE_POINTER_ID || capture.surface !== surface) return false
            capture.local = surfaceLocalPosition
            return true
        }
        if (touchCaptures.isNotEmpty() && !dragActive()) return false
        val existing = pendingHoverClaim
        if (existing == null) {
            pendingHoverClaim = ClaimTarget(window, surface, surfaceLocalPosition)
            return true
        }
        if (existing.surface === surface) {
            existing.local = surfaceLocalPosition
            return true
        }
        return false
    }

    /**
     * Claims one pointer/touch change for [window] during Compose Final-pass
     * front-to-back native arbitration, after ordinary Compose controls.
     *
     * [positionInWindow] is the change position in the window root layout
     * node's coordinate space (the same space as `PointerInputChange.position`
     * in a `.pointerInput` applied to that window). Committed client content
     * shares that space 1:1: the measured frame never scales the surface, so
     * the position is used directly and only the surface offset is removed.
     * The helper walks the surface tree front-to-back and registers the first
     * native input region that accepts input.
     *
     * [newlyPressed] must be true only for the press transition
     * (`change.pressed && !change.previousPressed`). An accepted press requests
     * the window's Compose focus synchronously, so the next physical key is
     * offered to this window's key modifier before any frame runs. Native
     * keyboard focus itself is moved by the router after the Compose dispatch.
     *
     * Returns true when the change was claimed; the caller must consume the
     * change in the same pass. Pass [consumed] from the change so a Compose
     * control that already handled the event keeps priority, except for the
     * popup/drag reservation marker which remains claimable by its owner.
     */
    fun claimPointer(
        window: NativeWindow,
        positionInWindow: Offset,
        pointerId: Long,
        consumed: Boolean,
        newlyPressed: Boolean = false,
    ): Boolean {
        backend.assertThread()
        if (closed || !window.isAlive || !window.isMapped) return false
        if (positionInWindow.x.isNaN() || positionInWindow.y.isNaN()) return false
        val presentation = window.presentation ?: return false
        val geometry = window.contentGeometry
        if (geometry.width <= 0 || geometry.height <= 0) return false
        for (index in window.surfaces.indices.reversed()) {
            val surface = window.surfaces[index]
            if (!surface.isAlive || !surface.isMapped) continue
            if (surface.inputRegions.isEmpty()) continue
            if (consumed && !canClaimConsumed(surface)) continue
            val local = toSurfaceLocal(positionInWindow, surface.x, surface.y)
            if (!claim(surface, local, pointerId)) continue
            if (newlyPressed) presentation.requestComposeFocus(true)
            return true
        }
        return false
    }

    /**
     * Offers one Compose key event to the native keyboard receiver for
     * [window]. Call from the window's `onKeyEvent` and return the result:
     * every claimed physical key-down is consumed before Compose's default
     * focus traversal (arrow/Tab/Enter cannot move focus and quit the client),
     * and the adapter forwards the raw key once. Ancestor preview shortcuts run
     * earlier and can still consume the event; a descendant handler that
     * consumes it also wins because the bubble pass stops before this node.
     * Returns false for key-up and for synthetic (non-native) events; key-up
     * ownership is decided solely by the adapter's held-key bookkeeping.
     */
    fun claimKeyboard(window: NativeWindow, event: KeyEvent): Boolean {
        backend.assertThread()
        if (runtime.isSessionLocked) return false
        if (event.type != KeyEventType.KeyDown) return false
        return keyboard.claim(window, explicit = true)
    }

    /** Applies mouse & touchpad settings to all live pointer devices and retains them for hotplug. */
    fun applyInputConfig(config: InputDeviceConfig) {
        backend.assertThread()
        inputConfig = config
        if (closed) return
        for (binding in deviceStates.values) {
            if (binding.type == InputDeviceType.Pointer && binding.device.isAlive) {
                applyPointerConfigToDevice(binding.device)
            }
        }
    }

    private fun applyPointerConfigToDevice(device: WlrootsInputDevice) {
        val deviceConfig = if (device.state.value.isTouchpad) {
            inputConfig.touchpad.toPointerDeviceConfig()
        } else {
            inputConfig.mouse.toPointerDeviceConfig()
        }
        device.applyPointerConfig(deviceConfig)
    }

    /** Clears all native captures, grabs, and client focus when entering session lock. */
    fun enterSessionLock() {
        backend.assertThread()
        if (closed) return
        finishInteraction(DragPhase.Cancel)
        pointerCapture = null
        pressedButtons.clear()
        pendingHoverClaim = null
        pendingTouchClaims.clear()
        cancelAllTouches()
        if (seat.isAlive) {
            if (C.wlr_seat_pointer_has_grab(seatHandle)) C.wlr_seat_pointer_end_grab(seatHandle)
            if (C.wlr_seat_keyboard_has_grab(seatHandle)) C.wlr_seat_keyboard_end_grab(seatHandle)
            if (C.wlr_seat_touch_has_grab(seatHandle)) C.wlr_seat_touch_end_grab(seatHandle)
            C.wlr_seat_pointer_notify_clear_focus(seatHandle)
            C.wlr_seat_keyboard_notify_clear_focus(seatHandle)
        }
        enteredSurface = null
        cursorOwnerWindow = null
        externalLockFocusedSurface = MemorySegment.NULL
        runtime.focusedWindow?.let { it.isFocused = false }
        runtime.focusedWindow = null
        keyboard.focusSurface(null)
        keyboard.forgetClientHeldKeys()
        resetDefaultCursor()
        scene?.cancelPointerInput()
        publishPortalModalInputState()
        syncExternalLockFocus()
    }

    /** Focuses the primary external `ext-session-lock-v1` lock surface when an external locker is active. */
    fun syncExternalLockFocus() {
        backend.assertThread()
        if (closed) return
        val extState = backend.sessionLock.state.value
        if (!extState.active) {
            if (!externalLockFocusedSurface.isNullAddress()) {
                externalLockFocusedSurface = MemorySegment.NULL
                if (seat.isAlive) {
                    C.wlr_seat_pointer_notify_clear_focus(seatHandle)
                    C.wlr_seat_keyboard_notify_clear_focus(seatHandle)
                }
                keyboard.focusSurface(null)
            }
            return
        }
        val surface = extState.surfaces.firstOrNull { it.mapped }?.surface ?: return
        if (externalLockFocusedSurface.address() != surface.address()) {
            externalLockFocusedSurface = surface
            keyboard.focusSurface(surface)
        }
    }

    /** Handles `wp_cursor_shape_v1` client requests for a named cursor shape. */
    fun handleCursorShapeRequested(seatClient: MemorySegment, serial: Int, shapeName: String) {
        backend.assertThread()
        if (closed || runtime.isSessionLocked) return
        val pointerState = wlr_seat.pointer_state(seatHandle)
        val focusedClient = wlr_seat_pointer_state.focused_client(pointerState)
        if (focusedClient.isNullAddress() || seatClient.isNullAddress()) return
        if (seatClient.address() != focusedClient.address()) return
        if (!C.wlr_seat_client_validate_event_serial(focusedClient, serial)) return
        clearCursorSurfaceObservation()
        val cName = shapeNameCache.getOrPut(shapeName) { arena.allocateCString(shapeName) }
        C.wlr_cursor_set_xcursor(cursor, xcursorManager, cName)
        runtime.host.invalidateAppliedPointerIcon()
        runtime.captureCursorChanged()
    }

    private fun cancelAllTouches() {
        val activeClients = touchCaptures.values.mapNotNull {
            it.seatClient.takeUnless { client -> client.isNullAddress() }
        }.distinctBy { it.address() }
        touchCaptures.clear()
        activeTouchPointers.clear()
        for (client in activeClients) {
            seat.notifyTouchCancel(client)
        }
        if (seat.isAlive) {
            C.wlr_seat_touch_notify_frame(seatHandle)
            seat.refreshTouches()
        }
        touchFramePending = false
    }

    /**
     * True only while a popup/DnD seat grab reserves input and [surface]
     * belongs to a window the grab may still deliver to. Compose nodes use this
     * to distinguish "consumed by a UI control" from "consumed by the seat
     * reservation marker".
     */
    fun canClaimConsumed(surface: NativeSurface): Boolean {
        backend.assertThread()
        if (closed || !surface.isAlive || !surface.isMapped) return false
        if (!seatGrabActive()) return false
        if (!wlr_seat.drag(seatHandle).isNullAddress()) return true
        // Popup grab: surfaces of the grab-owning window may claim so the
        // router can decide inside/outside. Pointer routing still treats a
        // non-popup surface as an outside press that must dismiss the grab.
        val focused = pointerFocusedSurface()
        if (focused != null && surface === focused) return true
        val focusedWindow = focused?.window
            ?: runtime.focusedWindow
        return focusedWindow != null && surface.window === focusedWindow
    }

    /** Focuses [window] for keyboard input without raising or reordering it. */
    fun focusWindow(window: NativeWindow?): Boolean {
        backend.assertThread()
        if (closed) return false
        if (window != null && (!window.isAlive || !window.isMapped)) return false

        val current = runtime.focusedWindow
        if (current !== window) {
            if (current != null) {
                current.isFocused = false
                if (current.isAlive) {
                    current.toplevel.setActivated(false)
                }
            }
            runtime.focusedWindow = window
            if (window != null) {
                window.isFocused = true
                window.toplevel.setActivated(true)
            }
            runtime.invalidate()
        } else if (window != null && !window.isFocused) {
            window.isFocused = true
            runtime.invalidate()
        }

        keyboard.focusSurface(window?.let(::keyboardTargetFor))
        return true
    }

    /**
     * Handles a native CSD move/resize request. The request is accepted only
     * when the seat client, origin surface and serial all match the currently
     * focused native surface and no incompatible grab is active. Accepted
     * interactions become Move/Resize Start/Update/End/Cancel requests whose
     * deltas are in desktop scene coordinates.
     */
    fun requestClientMove(
        window: NativeWindow,
        seatClient: MemorySegment,
        serial: Int,
        edge: ToplevelResizeEdge?,
    ): Boolean {
        backend.assertThread()
        if (closed || !window.isAlive || !window.isMapped) return false
        if (interaction != null) return false
        if (seatClient.isNullAddress()) return false
        if (C.wlr_seat_pointer_has_grab(seatHandle) || C.wlr_seat_touch_has_grab(seatHandle)) return false

        var origin: NativeSurface? = null
        var pointerOrigin = false
        var touchId: Int? = null
        val pointerState = wlr_seat.pointer_state(seatHandle)
        val focusedClient = wlr_seat_pointer_state.focused_client(pointerState)
        val focusedSurface = wlr_seat_pointer_state.focused_surface(pointerState)
        if (!focusedClient.isNullAddress() && focusedClient.address() == seatClient.address() &&
            !focusedSurface.isNullAddress()
        ) {
            val native = window.surfaces.firstOrNull {
                it.isAlive && it.handle.address() == focusedSurface.address()
            }
            if (native != null && native.window === window) {
                pointerOrigin = C.wlr_seat_validate_pointer_grab_serial(seatHandle, focusedSurface, serial)
                if (pointerOrigin) origin = native
            }
        }

        if (!pointerOrigin) {
            touchPointOut.set(ValueLayout.ADDRESS, 0, MemorySegment.NULL)
            val valid = C.wlr_seat_validate_touch_grab_serial(seatHandle, MemorySegment.NULL, serial, touchPointOut)
            if (valid) {
                val pointPtr = touchPointOut.get(ValueLayout.ADDRESS, 0)
                if (!pointPtr.isNullAddress()) {
                    val pointClient = wlr_touch_point.client(pointPtr)
                    val pointSurface = wlr_touch_point.surface(pointPtr)
                    if (!pointClient.isNullAddress() && pointClient.address() == seatClient.address() &&
                        !pointSurface.isNullAddress()
                    ) {
                        val native = window.surfaces.firstOrNull {
                            it.isAlive && it.handle.address() == pointSurface.address()
                        }
                        if (native != null && native.window === window) {
                            origin = native
                            touchId = wlr_touch_point.touch_id(pointPtr)
                        }
                    }
                }
            }
        }

        val target = origin ?: return false
        val accepted = when (edge) {
            null -> window.request(WindowRequest.Move(DragPhase.Start, Offset.Zero))
            else -> window.request(WindowRequest.Resize(DragPhase.Start, edge, Offset.Zero))
        }
        if (!accepted) return false

        interaction = ClientInteraction(
            window = window,
            surface = target,
            touchId = touchId,
            lastScenePosition = currentScenePosition(),
            edge = edge,
        )
        return true
    }

    /** Drops every routing reference to a surface that is going away. */
    fun removeSurface(surface: NativeSurface) {
        backend.assertThread()
        val capture = pointerCapture
        if (capture != null && capture.surface === surface) {
            pointerCapture = null
            pressedButtons.clear()
        }
        val activeInteraction = interaction
        if (activeInteraction != null && activeInteraction.surface === surface) {
            finishInteraction(DragPhase.Cancel)
        }
        if (enteredSurface === surface) {
            enteredSurface = null
            cursorOwnerWindow = null
            if (!closed) {
                C.wlr_seat_pointer_notify_clear_focus(seatHandle)
                resetDefaultCursor()
            }
        }
        if (pendingHoverClaim?.surface === surface) pendingHoverClaim = null
        pendingTouchClaims.values.removeAll { it.surface === surface }

        val removedTouches = touchCaptures.values.filter { it.surface === surface }
        for (touch in removedTouches) {
            touchCaptures.remove(touch.pointerId)
            activeTouchPointers.remove(touch.pointerId)
        }
        cancelTouchPoints(removedTouches)
        publishPortalModalInputState()
    }

    /** Forgets a window whose native role is being destroyed. */
    fun forgetWindow(window: NativeWindow) {
        backend.assertThread()
        val capture = pointerCapture
        if (capture != null && capture.window === window) {
            pointerCapture = null
            pressedButtons.clear()
        }
        if (interaction?.window === window) finishInteraction(DragPhase.Cancel)

        val removedTouches = touchCaptures.values.filter { it.window === window }
        for (touch in removedTouches) {
            touchCaptures.remove(touch.pointerId)
            activeTouchPointers.remove(touch.pointerId)
        }
        cancelTouchPoints(removedTouches)

        if (enteredSurface?.window === window) {
            enteredSurface = null
            cursorOwnerWindow = null
            if (!closed) {
                C.wlr_seat_pointer_notify_clear_focus(seatHandle)
                resetDefaultCursor()
            }
        }

        if (runtime.focusedWindow === window) {
            runtime.focusedWindow = null
            window.isFocused = false
            keyboard.focusSurface(null)
            keyboard.forgetClientHeldKeys()
            runtime.invalidate()
        }
        publishPortalModalInputState()
    }

    // ---- device lifecycle ----

    fun addDevice(device: WlrootsInputDevice) {
        backend.assertThread()
        if (closed || !device.isAlive) return
        if (deviceStates.containsKey(device.id)) return
        val handle = device.handle

        when (device.type) {
            InputDeviceType.Keyboard -> {
                val keyboardHandle = C.wlr_keyboard_from_input_device(handle)
                if (keyboardHandle.isNullAddress()) return
                if (!keyboard.attach(handle, keyboardHandle)) return
            }
            InputDeviceType.Pointer -> {
                val pointer = C.wlr_pointer_from_input_device(handle)
                for (index in 0L until wlr_pointer.button_count(pointer)) {
                    physicalButtons.press(handle.address(), wlr_pointer.buttons(pointer, index))
                }
                publishPortalModalInputState()
                applyPointerConfigToDevice(device)
                C.wlr_cursor_attach_input_device(cursor, handle)
                pointerDeviceCount++
            }
            InputDeviceType.Touch -> {
                C.wlr_cursor_attach_input_device(cursor, handle)
                touchDeviceCount++
            }
            else -> return
        }

        val binding = DeviceBinding(device, handle.address())
        deviceStates[device.id] = binding
        // The device wrapper owns the one native destroy registration. Its
        // state is published synchronously on the compositor thread, so the
        // router observes death without registering a second destroy listener.
        binding.observation = device.observeState { snapshot ->
            if (!snapshot.isAlive) removeDevice(device.id)
        }
        updateCapabilities()
        publishPortalModalInputState()
    }

    private fun removeDevice(deviceId: InputDeviceId) {
        val binding = deviceStates.remove(deviceId) ?: return
        binding.observation?.close()
        binding.observation = null

        when (binding.type) {
            InputDeviceType.Keyboard -> {
                keyboard.detach(binding.deviceAddress)
            }
            InputDeviceType.Pointer -> {
                pointerSequenceTransitions++
                try {
                    val heldButtonsRemoved = physicalButtons.removeDevice(binding.deviceAddress)
                    if (pointerDeviceCount > 0) pointerDeviceCount--
                    // wlr_cursor detaches the native device itself. Its pointer
                    // must not be dereferenced by this death observation.
                    if (pointerDeviceCount == 0 || (heldButtonsRemoved && !physicalButtons.hasHeldInputs)) {
                        pointerCapture = null
                        pressedButtons.clear()
                        pendingHoverClaim = null
                        clearPointerFocus()
                        finishInteraction(DragPhase.Cancel)
                        scene?.cancelPointerInput()
                    }
                } finally {
                    pointerSequenceTransitions--
                    publishPortalModalInputState()
                }
            }
            InputDeviceType.Touch -> {
                if (touchDeviceCount > 0) touchDeviceCount--
                cancelTouchesForDevice(binding.deviceAddress)
                physicalTouches.removeDevice(binding.deviceAddress)
            }
            else -> Unit
        }
        updateCapabilities()
        publishPortalModalInputState()
    }

    private fun updateCapabilities() {
        if (closed || !seat.isAlive) return
        seat.setCapabilities(
            SeatCapabilities(
                pointer = pointerDeviceCount > 0,
                keyboard = keyboard.isAvailable,
                touch = touchDeviceCount > 0,
            ),
        )
    }

    // ---- cursor signal dispatch ----

    private fun attachCursorListeners() {
        val events = wlr_cursor.events(cursor)
        cursorListeners.add(listener(wlr_cursor.events.motion(events)) { handlePointerMotion(it) })
        cursorListeners.add(listener(wlr_cursor.events.motion_absolute(events)) { handlePointerMotionAbsolute(it) })
        cursorListeners.add(listener(wlr_cursor.events.button(events)) { handlePointerButton(it) })
        cursorListeners.add(listener(wlr_cursor.events.axis(events)) { handlePointerAxis(it) })
        cursorListeners.add(listener(wlr_cursor.events.frame(events)) { handlePointerFrame() })
        cursorListeners.add(listener(wlr_cursor.events.touch_down(events)) { handleTouchDown(it) })
        cursorListeners.add(listener(wlr_cursor.events.touch_motion(events)) { handleTouchMotion(it) })
        cursorListeners.add(listener(wlr_cursor.events.touch_up(events)) { handleTouchUp(it) })
        cursorListeners.add(listener(wlr_cursor.events.touch_cancel(events)) { handleTouchCancel(it) })
        cursorListeners.add(listener(wlr_cursor.events.touch_frame(events)) { handleTouchFrame() })
        cursorListeners.add(listener(wlr_cursor.events.swipe_begin(events)) { handleSwipeBegin(it) })
        cursorListeners.add(listener(wlr_cursor.events.swipe_update(events)) { handleSwipeUpdate(it) })
        cursorListeners.add(listener(wlr_cursor.events.swipe_end(events)) { handleSwipeEnd(it) })
        cursorListeners.add(listener(wlr_cursor.events.pinch_begin(events)) { handlePinchBegin(it) })
        cursorListeners.add(listener(wlr_cursor.events.pinch_update(events)) { handlePinchUpdate(it) })
        cursorListeners.add(listener(wlr_cursor.events.pinch_end(events)) { handlePinchEnd(it) })
        cursorListeners.add(listener(wlr_cursor.events.hold_begin(events)) { handleHoldBegin(it) })
        cursorListeners.add(listener(wlr_cursor.events.hold_end(events)) { handleHoldEnd(it) })
    }

    private fun handleSwipeBegin(event: MemorySegment) {
        if (closed || runtime.isSessionLocked) return
        runtime.recordUserActivity()
        C.wlr_pointer_gestures_v1_send_swipe_begin(
            backend.pointerGestures,
            seatHandle,
            wlr_pointer_swipe_begin_event.time_msec(event),
            wlr_pointer_swipe_begin_event.fingers(event),
        )
    }

    private fun handleSwipeUpdate(event: MemorySegment) {
        if (closed || runtime.isSessionLocked) return
        runtime.recordUserActivity()
        C.wlr_pointer_gestures_v1_send_swipe_update(
            backend.pointerGestures,
            seatHandle,
            wlr_pointer_swipe_update_event.time_msec(event),
            wlr_pointer_swipe_update_event.dx(event),
            wlr_pointer_swipe_update_event.dy(event),
        )
    }

    private fun handleSwipeEnd(event: MemorySegment) {
        if (closed || runtime.isSessionLocked) return
        C.wlr_pointer_gestures_v1_send_swipe_end(
            backend.pointerGestures,
            seatHandle,
            wlr_pointer_swipe_end_event.time_msec(event),
            wlr_pointer_swipe_end_event.cancelled(event),
        )
    }

    private fun handlePinchBegin(event: MemorySegment) {
        if (closed || runtime.isSessionLocked) return
        runtime.recordUserActivity()
        C.wlr_pointer_gestures_v1_send_pinch_begin(
            backend.pointerGestures,
            seatHandle,
            wlr_pointer_pinch_begin_event.time_msec(event),
            wlr_pointer_pinch_begin_event.fingers(event),
        )
    }

    private fun handlePinchUpdate(event: MemorySegment) {
        if (closed || runtime.isSessionLocked) return
        runtime.recordUserActivity()
        C.wlr_pointer_gestures_v1_send_pinch_update(
            backend.pointerGestures,
            seatHandle,
            wlr_pointer_pinch_update_event.time_msec(event),
            wlr_pointer_pinch_update_event.dx(event),
            wlr_pointer_pinch_update_event.dy(event),
            wlr_pointer_pinch_update_event.scale(event),
            wlr_pointer_pinch_update_event.rotation(event),
        )
    }

    private fun handlePinchEnd(event: MemorySegment) {
        if (closed || runtime.isSessionLocked) return
        C.wlr_pointer_gestures_v1_send_pinch_end(
            backend.pointerGestures,
            seatHandle,
            wlr_pointer_pinch_end_event.time_msec(event),
            wlr_pointer_pinch_end_event.cancelled(event),
        )
    }

    private fun handleHoldBegin(event: MemorySegment) {
        if (closed || runtime.isSessionLocked) return
        runtime.recordUserActivity()
        C.wlr_pointer_gestures_v1_send_hold_begin(
            backend.pointerGestures,
            seatHandle,
            wlr_pointer_hold_begin_event.time_msec(event),
            wlr_pointer_hold_begin_event.fingers(event),
        )
    }

    private fun handleHoldEnd(event: MemorySegment) {
        if (closed || runtime.isSessionLocked) return
        C.wlr_pointer_gestures_v1_send_hold_end(
            backend.pointerGestures,
            seatHandle,
            wlr_pointer_hold_end_event.time_msec(event),
            wlr_pointer_hold_end_event.cancelled(event),
        )
    }

    private fun attachSeatListeners() {
        val events = wlr_seat.events(seatHandle)
        seatListeners.add(listener(wlr_seat.events.request_set_cursor(events)) { handleRequestSetCursor(it) })
        seatListeners.add(listener(wlr_seat.events.request_set_selection(events)) { handleRequestSetSelection(it) })
        seatListeners.add(listener(wlr_seat.events.request_set_primary_selection(events)) { handleRequestSetPrimarySelection(it) })
        seatListeners.add(listener(wlr_seat.events.request_start_drag(events)) { handleRequestStartDrag(it) })
        seatListeners.add(listener(wlr_seat.events.start_drag(events)) { handleStartDrag(it) })
    }

    private fun handlePointerMotion(event: MemorySegment) {
        if (closed) return
        runtime.recordUserActivity()
        val pointer = wlr_pointer_motion_event.pointer(event)
        val dev = if (!pointer.isNullAddress()) wlr_pointer.base(pointer) else MemorySegment.NULL
        C.wlr_cursor_move(cursor, dev, wlr_pointer_motion_event.delta_x(event), wlr_pointer_motion_event.delta_y(event))
        runtime.captureCursorChanged()
        if (routeExternalLockPointerMotion(wlr_pointer_motion_event.time_msec(event))) return
        val scenePosition = currentScenePosition()
        runtime.inputMethod.pointerPosition(scenePosition.x, scenePosition.y)
        handlePointerMove(scenePosition, wlr_pointer_motion_event.time_msec(event), NativePointerEventData(
            timeMillis = wlr_pointer_motion_event.time_msec(event),
            deltaX = wlr_pointer_motion_event.delta_x(event),
            deltaY = wlr_pointer_motion_event.delta_y(event),
        ))
    }

    private fun handlePointerMotionAbsolute(event: MemorySegment) {
        if (closed) return
        runtime.recordUserActivity()
        val time = wlr_pointer_motion_absolute_event.time_msec(event)
        val pointer = wlr_pointer_motion_absolute_event.pointer(event)
        val dev = if (!pointer.isNullAddress()) wlr_pointer.base(pointer) else MemorySegment.NULL
        C.wlr_cursor_warp_absolute(
            cursor,
            dev,
            wlr_pointer_motion_absolute_event.x(event),
            wlr_pointer_motion_absolute_event.y(event),
        )
        runtime.captureCursorChanged()
        if (routeExternalLockPointerMotion(time)) return
        val scenePosition = currentScenePosition()
        runtime.inputMethod.pointerPosition(scenePosition.x, scenePosition.y)
        handlePointerMove(scenePosition, time, NativePointerEventData(
            timeMillis = time,
            absolute = true,
        ))
    }

    private fun routeExternalLockPointerMotion(time: Int): Boolean {
        val extState = backend.sessionLock.state.value
        if (!extState.active) return false
        val cx = wlr_cursor.x(cursor)
        val cy = wlr_cursor.y(cursor)
        val output = backend.outputs.value.firstOrNull {
            val b = it.state.value.bounds
            it.isAlive && it.state.value.enabled && cx >= b.left && cx < b.right && cy >= b.top && cy < b.bottom
        } ?: backend.outputs.value.firstOrNull { it.isAlive && it.state.value.enabled }
        val lockSurface = output?.let { backend.sessionLock.surfaceForOutput(it.id) }
            ?: extState.surfaces.firstOrNull { it.mapped }
            ?: return true
        val bounds = output?.state?.value?.bounds ?: backend.desktopBounds
        val sx = (cx - bounds.left).coerceAtLeast(0.0)
        val sy = (cy - bounds.top).coerceAtLeast(0.0)
        if (externalLockFocusedSurface.address() != lockSurface.surface.address()) {
            externalLockFocusedSurface = lockSurface.surface
            C.wlr_seat_pointer_notify_enter(seatHandle, lockSurface.surface, sx, sy)
            keyboard.focusSurface(lockSurface.surface)
        } else {
            C.wlr_seat_pointer_notify_motion(seatHandle, time, sx, sy)
        }
        pointerFramePending = true
        return true
    }

    private fun handlePointerButton(event: MemorySegment) {
        if (closed) return
        runtime.recordUserActivity()
        val time = wlr_pointer_button_event.time_msec(event)
        val button = wlr_pointer_button_event.button(event)
        val pressed = wlr_pointer_button_event.state(event) == C.WL_POINTER_BUTTON_STATE_PRESSED()
        val device = wlr_pointer_button_event.pointer(event).address()
        pointerSequenceTransitions++
        if (pressed) physicalButtons.press(device, button) else physicalButtons.release(device, button)
        publishPortalModalInputState()
        try {
            if (backend.sessionLock.state.value.active) {
                syncExternalLockFocus()
                notifyButton(time, button, pressed)
                return
            }
            dispatchPointerButton(time, button, pressed, currentScenePosition())
        } finally {
            pointerSequenceTransitions--
            publishPortalModalInputState()
        }
    }

    private fun dispatchPointerButton(time: Int, button: Int, pressed: Boolean, scenePosition: Offset) {
        updateDragIconPosition(scenePosition)

        val buttonIndex = composeButtonIndex(button)
        val composeButton = buttonIndex?.let { PointerButton(it) }
        val reserved = seatGrabActive()
        if (pointerCapture != null && reserved) {
            // A popup/DnD grab took over the sequence; the old implicit
            // receiver must not keep seeing events behind the grab.
            pointerCapture = null
            pressedButtons.clear()
        }
        val capture = pointerCapture
        if (capture != null) {
            if (!isPointerSurfaceUsable(capture.surface)) {
                pointerCapture = null
                pressedButtons.clear()
                clearPointerFocus()
            } else {
                val local = surfaceLocal(scenePosition, capture.surface) ?: capture.local
                capture.local = local
                notifyButton(time, button, pressed)
                updateInteraction(scenePosition)
                if (!pressed) {
                    pressedButtons.remove(button)
                    if (pressedButtons.isEmpty()) {
                        pointerCapture = null
                        finishInteraction(DragPhase.End)
                    }
                }
                return
            }
        }

        beginDispatch()
        val currentScene = prepareScene()
        if (pressed) runtime.inputMethod.pointerActivated(
            uk.yurin.kons.inputmethod.InputSource.Pointer, scenePosition.x, scenePosition.y,
        )
        if (currentScene != null) {
            currentScene.sendPointerEvent(
                eventType = if (pressed) PointerEventType.Press else PointerEventType.Release,
                position = scenePosition,
                timeMillis = time.toLong(),
                type = PointerType.Mouse,
                buttons = composeButtons(),
                keyboardModifiers = keyboard.pointerModifiers(),
                nativeEvent = NativePointerEventData(timeMillis = time, button = button, pressed = pressed),
                button = composeButton,
            )
        }
        val claim = pendingHoverClaim
        endDispatch()

        if (claim == null && !reserved) runtime.host.applyPointerIcon()
        if (claim != null) {
            if (pressed && reserved && popupGrabActive() && !isPopupSurface(claim.surface)) {
                // A click on the client's own toplevel is still outside the
                // popup. Clearing focus makes the popup grab's button handler
                // end the grab instead of delivering a click underneath.
                clearPointerFocus()
                notifyButton(time, button, true)
                return
            }
            if (pressed) {
                focusWindow(claim.window)
                applyKeyboardTarget(claim)
                notifyEnterIfNeeded(claim)
                if (!reserved) {
                    pointerCapture = PointerCapture(
                        window = claim.window,
                        surface = claim.surface,
                        local = claim.local,
                    )
                    pressedButtons.add(button)
                    notifyButton(time, button, true)
                    currentScene?.cancelPointerInput()
                } else {
                    // A popup/DnD grab owns the sequence. It receives the
                    // button through notify_* and is responsible for ending
                    // itself; the router must not pin a second receiver.
                    notifyButton(time, button, true)
                }
            } else if (reserved) {
                notifyEnterIfNeeded(claim)
                notifyButton(time, button, false)
            }
            updateInteraction(scenePosition)
            return
        }

        if (reserved) {
            // Outside gesture for a popup/DnD grab. It must reach the grab for
            // dismissal but must never start an underlying Compose gesture.
            clearPointerFocus()
            notifyButton(time, button, pressed)
            updateInteraction(scenePosition)
        }
    }

    private fun handlePointerAxis(event: MemorySegment) {
        if (closed) return
        runtime.recordUserActivity()
        val time = wlr_pointer_axis_event.time_msec(event)
        val orientation = wlr_pointer_axis_event.orientation(event)
        val rawValue = wlr_pointer_axis_event.delta(event)
        val discrete = wlr_pointer_axis_event.delta_discrete(event)
        val source = wlr_pointer_axis_event.source(event)
        val direction = wlr_pointer_axis_event.relative_direction(event)
        val isTouchpadAxis = source == C.WL_POINTER_AXIS_SOURCE_FINGER() ||
            source == C.WL_POINTER_AXIS_SOURCE_CONTINUOUS()
        val factor = (if (isTouchpadAxis) inputConfig.touchpad.scrollFactor else inputConfig.mouse.scrollFactor)
            .coerceIn(0.25f, 3.0f)
        val value = rawValue * factor.toDouble()
        if (backend.sessionLock.state.value.active) {
            C.wlr_seat_pointer_notify_axis(seatHandle, time, orientation, value, discrete, source, direction)
            pointerFramePending = true
            return
        }
        val scenePosition = currentScenePosition()
        updateDragIconPosition(scenePosition)
        val composeAmount = when {
            rawValue == 0.0 && discrete == 0 -> 0f
            !isTouchpadAxis && discrete != 0 -> (discrete / 40f) * factor
            isTouchpadAxis -> (value / 15.0).toFloat()
            else -> (value / 5.0).toFloat()
        }
        val scrollDelta = when (orientation) {
            C.WL_POINTER_AXIS_HORIZONTAL_SCROLL() -> Offset(composeAmount, 0f)
            else -> Offset(0f, composeAmount)
        }
        val native = NativePointerEventData(
            timeMillis = time,
            axisSource = source,
            axisDiscrete = discrete,
            axisDirection = direction,
            axisValue = value,
        )

        val capture = pointerCapture
        beginDispatch()
        val currentScene = prepareScene()
        if ((capture == null || seatGrabActive()) && currentScene != null && composeAmount != 0f) {
            currentScene.sendPointerEvent(
                eventType = PointerEventType.Scroll,
                position = scenePosition,
                scrollDelta = scrollDelta,
                timeMillis = time.toLong(),
                type = PointerType.Mouse,
                buttons = composeButtons(),
                keyboardModifiers = keyboard.pointerModifiers(),
                nativeEvent = native,
            )
        }
        val claim = pendingHoverClaim
        endDispatch()

        val target = when {
            capture != null && !seatGrabActive() -> ClaimTarget(capture.window, capture.surface, capture.local)
            claim != null -> claim
            else -> null
        }
        if (target == null) {
            if (seatGrabActive()) {
                C.wlr_seat_pointer_notify_axis(seatHandle, time, orientation, value, discrete, source, direction)
                pointerFramePending = true
            } else {
                runtime.host.applyPointerIcon()
            }
            return
        }
        notifyEnterIfNeeded(target)
        C.wlr_seat_pointer_notify_axis(seatHandle, time, orientation, value, discrete, source, direction)
        pointerFramePending = true
    }

    private fun handlePointerFrame() {
        if (closed) return
        if (!pointerFramePending) return
        pointerFramePending = false
        C.wlr_seat_pointer_notify_frame(seatHandle)
        if (interaction != null) runtime.invalidate()
    }

    private fun handlePointerMove(scenePosition: Offset, time: Int, native: NativePointerEventData) {
        updateDragIconPosition(scenePosition)
        val reservedNow = seatGrabActive()
        if (pointerCapture != null && reservedNow) {
            pointerCapture = null
            pressedButtons.clear()
            publishPortalModalInputState()
        }
        val capture = pointerCapture
        if (capture != null) {
            if (!isPointerSurfaceUsable(capture.surface)) {
                pointerCapture = null
                pressedButtons.clear()
                clearPointerFocus()
                publishPortalModalInputState()
            } else {
                val local = surfaceLocal(scenePosition, capture.surface) ?: capture.local
                capture.local = local
                C.wlr_seat_pointer_notify_motion(seatHandle, time, local.x.toDouble(), local.y.toDouble())
                pointerFramePending = true
                updateInteraction(scenePosition)
                return
            }
        }

        val reserved = reservedNow
        beginDispatch()
        val currentScene = prepareScene()
        if (currentScene != null) {
            currentScene.sendPointerEvent(
                eventType = PointerEventType.Move,
                position = scenePosition,
                timeMillis = time.toLong(),
                type = PointerType.Mouse,
                // During a seat grab Compose is only used as the hit-test
                // source. Reporting no pressed buttons makes the scene
                // re-hit-test the surface under the pointer instead of reusing
                // the press path.
                buttons = if (reserved) PointerButtons(0) else composeButtons(),
                keyboardModifiers = keyboard.pointerModifiers(),
                nativeEvent = native,
            )
        }
        val claim = pendingHoverClaim
        endDispatch()

        if (claim != null) {
            if (reserved && popupGrabActive() && !isPopupSurface(claim.surface)) {
                clearPointerFocus()
                return
            }
            if (reserved && popupGrabActive() && isPopupSurface(claim.surface) &&
                (runtime.focusedWindow) === claim.window
            ) {
                // A popup owns keyboard focus while its grab is active.
                keyboard.focusSurface(claim.surface.handle)
            }
            notifyEnterIfNeeded(claim)
            C.wlr_seat_pointer_notify_motion(seatHandle, time, claim.local.x.toDouble(), claim.local.y.toDouble())
            pointerFramePending = true
        } else {
            if (reserved || enteredSurface != null) clearPointerFocus()
            if (!reserved) runtime.host.applyPointerIcon()
        }
        updateInteraction(scenePosition)
    }

    private fun notifyEnterIfNeeded(target: ClaimTarget) {
        if (!isPointerSurfaceUsable(target.surface)) return
        if (enteredSurface === target.surface) return
        if (enteredSurface != null) clearPointerFocus()
        C.wlr_seat_pointer_notify_enter(seatHandle, target.surface.handle, target.local.x.toDouble(), target.local.y.toDouble())
        enteredSurface = target.surface
        if (cursorOwnerWindow !== target.window) {
            cursorOwnerWindow = target.window
            resetDefaultCursor()
        }
    }

    private fun notifyButton(time: Int, button: Int, pressed: Boolean) {
        C.wlr_seat_pointer_notify_button(
            seatHandle,
            time,
            button,
            if (pressed) C.WL_POINTER_BUTTON_STATE_PRESSED() else C.WL_POINTER_BUTTON_STATE_RELEASED(),
        )
        pointerFramePending = true
    }

    private fun clearPointerFocus() {
        val hadFocus = enteredSurface != null
        enteredSurface = null
        cursorOwnerWindow = null
        C.wlr_seat_pointer_notify_clear_focus(seatHandle)
        if (hadFocus) resetDefaultCursor()
    }

    // ---- touch ----

    private fun handleTouchDown(event: MemorySegment) {
        if (closed) return
        val touchDevice = wlr_touch_down_event.touch(event)
        val touchId = wlr_touch_down_event.touch_id(event)
        val time = wlr_touch_down_event.time_msec(event)
        val scenePosition = touchScenePosition(
            touchDevice,
            wlr_touch_down_event.x(event),
            wlr_touch_down_event.y(event),
        )
        val pointerId = touchPointerId(touchDevice, touchId)
        physicalTouches.press(touchDevice.address(), touchId)
        activeTouchPointers[pointerId] = ComposeScenePointer(
            id = PointerId(pointerId),
            position = scenePosition,
            pressed = true,
            type = PointerType.Touch,
        )
        publishPortalModalInputState()

        beginDispatch()
        val currentScene = prepareScene()
        runtime.inputMethod.pointerActivated(
            uk.yurin.kons.inputmethod.InputSource.Touch, scenePosition.x, scenePosition.y,
        )
        if (currentScene != null) {
            currentScene.sendPointerEvent(
                eventType = PointerEventType.Press,
                pointers = composeTouchPointers(),
                buttons = PointerButtons(0),
                keyboardModifiers = keyboard.pointerModifiers(),
                scrollDelta = Offset.Zero,
                timeMillis = time.toLong(),
                nativeEvent = NativePointerEventData(timeMillis = time, touchId = touchId),
            )
        }
        val claim = pendingTouchClaims[pointerId]
        endDispatch()

        if (claim == null) {
            // wl_touch has no way to report an outside point to a popup grab.
            // Dismiss it through the grab's pointer interface only; the event
            // is never delivered to a client and Compose stays blocked.
            if (popupGrabActive()) dismissPopupGrab(time)
            return
        }
        focusWindow(claim.window)
        applyKeyboardTarget(claim)
        val serial = seat.notifyTouchDown(
            claim.surface.handle,
            time,
            touchId,
            claim.local.x.toDouble(),
            claim.local.y.toDouble(),
        )
        if (serial == 0) return
        val point = C.wlr_seat_touch_get_point(seatHandle, touchId)
        val client = if (point.isNullAddress()) MemorySegment.NULL else wlr_touch_point.client(point)
        touchCaptures[pointerId] = TouchCapture(
            pointerId = pointerId,
            touchId = touchId,
            device = touchDevice,
            window = claim.window,
            surface = claim.surface,
            local = claim.local,
            seatClient = if (client.isNullAddress()) MemorySegment.NULL else client,
        )
        touchFramePending = true
        currentScene?.cancelPointerInput()
    }

    private fun dismissPopupGrab(time: Int) {
        clearPointerFocus()
        C.wlr_seat_pointer_notify_button(seatHandle, time, BTN_LEFT, C.WL_POINTER_BUTTON_STATE_PRESSED())
        C.wlr_seat_pointer_notify_button(seatHandle, time, BTN_LEFT, C.WL_POINTER_BUTTON_STATE_RELEASED())
        pointerFramePending = true
    }

    private fun handleTouchMotion(event: MemorySegment) {
        if (closed) return
        val touchDevice = wlr_touch_motion_event.touch(event)
        val touchId = wlr_touch_motion_event.touch_id(event)
        val time = wlr_touch_motion_event.time_msec(event)
        val scenePosition = touchScenePosition(
            touchDevice,
            wlr_touch_motion_event.x(event),
            wlr_touch_motion_event.y(event),
        )
        val pointerId = touchPointerId(touchDevice, touchId)
        val capture = touchCaptures[pointerId]
        if (capture != null) {
            if (!isPointerSurfaceUsable(capture.surface)) {
                touchCaptures.remove(pointerId)
                activeTouchPointers.remove(pointerId)
                publishPortalModalInputState()
                return
            }
            val local = resolveTouchDragTarget(scenePosition, time, touchId, capture)
            C.wlr_seat_touch_notify_motion(seatHandle, time, touchId, local.x.toDouble(), local.y.toDouble())
            touchFramePending = true
            updateInteraction(scenePosition)
            return
        }

        val pointer = activeTouchPointers[pointerId] ?: return
        activeTouchPointers[pointerId] = ComposeScenePointer(
            id = pointer.id,
            position = scenePosition,
            pressed = pointer.pressed,
            type = PointerType.Touch,
        )
        val currentScene = prepareScene() ?: return
        beginDispatch()
        currentScene.sendPointerEvent(
            eventType = PointerEventType.Move,
            pointers = composeTouchPointers(),
            buttons = PointerButtons(0),
            keyboardModifiers = keyboard.pointerModifiers(),
            scrollDelta = Offset.Zero,
            timeMillis = time.toLong(),
            nativeEvent = NativePointerEventData(timeMillis = time, touchId = touchId),
        )
        endDispatch()
    }

    /**
     * A touch drag reports the drop target through the touch point's focus
     * surface. Compose hit testing cannot use a pressed touch path here (the
     * down belongs to the native drag), so a no-button mouse event is used only
     * as a scene hit-test probe; the resulting surface is fed back through
     * wlr_seat_touch_point_focus, never as a synthetic client event.
     */
    private fun resolveTouchDragTarget(
        scenePosition: Offset,
        time: Int,
        touchId: Int,
        capture: TouchCapture,
    ): Offset {
        if (!dragActive()) {
            return surfaceLocal(scenePosition, capture.surface) ?: capture.local
        }
        beginDispatch()
        val currentScene = prepareScene()
        if (currentScene != null) {
            currentScene.sendPointerEvent(
                eventType = PointerEventType.Move,
                position = scenePosition,
                timeMillis = time.toLong(),
                type = PointerType.Mouse,
                buttons = PointerButtons(0),
                keyboardModifiers = keyboard.pointerModifiers(),
                nativeEvent = NativePointerEventData(timeMillis = time, touchId = touchId),
            )
        }
        val target = pendingHoverClaim
        endDispatch()
        if (target == null || !isPointerSurfaceUsable(target.surface)) {
            C.wlr_seat_touch_point_clear_focus(seatHandle, time, touchId)
            return capture.local
        }
        val local = surfaceLocal(scenePosition, target.surface) ?: target.local
        C.wlr_seat_touch_point_focus(seatHandle, target.surface.handle, time, touchId, local.x.toDouble(), local.y.toDouble())
        capture.local = local
        return local
    }

    private fun handleTouchUp(event: MemorySegment) {
        if (closed) return
        val touchDevice = wlr_touch_up_event.touch(event)
        val touchId = wlr_touch_up_event.touch_id(event)
        val time = wlr_touch_up_event.time_msec(event)
        try {
            dispatchTouchUp(touchDevice, touchId, time)
        } finally {
            physicalTouches.release(touchDevice.address(), touchId)
            publishPortalModalInputState()
        }
    }

    private fun dispatchTouchUp(touchDevice: MemorySegment, touchId: Int, time: Int) {
        val pointerId = touchPointerId(touchDevice, touchId)
        val capture = touchCaptures.remove(pointerId)
        val pointer = activeTouchPointers.remove(pointerId)

        if (capture != null) {
            seat.notifyTouchUp(time, touchId)
            touchFramePending = true
            if (interaction?.touchId == touchId) finishInteraction(DragPhase.End)
            return
        }
        if (pointer == null) return
        val currentScene = prepareScene() ?: return
        val pointers = composeTouchPointers() + ComposeScenePointer(
            id = pointer.id,
            position = pointer.position,
            pressed = false,
            type = PointerType.Touch,
        )
        beginDispatch()
        currentScene.sendPointerEvent(
            eventType = PointerEventType.Release,
            pointers = pointers,
            buttons = PointerButtons(0),
            keyboardModifiers = keyboard.pointerModifiers(),
            scrollDelta = Offset.Zero,
            timeMillis = time.toLong(),
            nativeEvent = NativePointerEventData(timeMillis = time, touchId = touchId),
        )
        endDispatch()
    }

    private fun handleTouchCancel(event: MemorySegment) {
        if (closed) return
        val touchDevice = wlr_touch_cancel_event.touch(event)
        val touchId = wlr_touch_cancel_event.touch_id(event)
        try {
            dispatchTouchCancel(touchDevice, touchId)
        } finally {
            physicalTouches.release(touchDevice.address(), touchId)
            publishPortalModalInputState()
        }
    }

    private fun dispatchTouchCancel(touchDevice: MemorySegment, touchId: Int) {
        val pointerId = touchPointerId(touchDevice, touchId)
        activeTouchPointers.remove(pointerId)
        val capture = touchCaptures.remove(pointerId)
        if (capture != null) {
            cancelTouchClient(capture)
            touchFramePending = true
        } else {
            scene?.cancelPointerInput()
        }
        if (interaction?.touchId == touchId) finishInteraction(DragPhase.Cancel)
    }

    private fun handleTouchFrame() {
        if (closed) return
        if (!touchFramePending) return
        touchFramePending = false
        C.wlr_seat_touch_notify_frame(seatHandle)
    }

    private fun cancelTouchesForDevice(device: Long) {
        val ordinal = touchDeviceOrdinals.remove(device)
        if (ordinal != null) {
            activeTouchPointers.keys.removeAll { (it - TOUCH_POINTER_BASE) ushr 32 == ordinal }
            pendingTouchClaims.keys.removeAll { (it - TOUCH_POINTER_BASE) ushr 32 == ordinal }
        }
        val removed = touchCaptures.values.filter { it.device.address() == device }
        if (removed.isEmpty()) {
            if (seat.isAlive) seat.refreshTouches()
            scene?.cancelPointerInput()
            return
        }
        val clients = LinkedHashMap<Long, MemorySegment>()
        for (capture in removed) {
            touchCaptures.remove(capture.pointerId)
            activeTouchPointers.remove(capture.pointerId)
            if (!capture.seatClient.isNullAddress()) {
                clients[capture.seatClient.address()] = capture.seatClient
            }
        }
        // wlr_seat_touch_notify_cancel cancels every point of the client, not
        // only the points of this device; drop all of the client's captures.
        for (client in clients.values) {
            val cancelled = touchCaptures.values.filter { it.seatClient.address() == client.address() }
            for (other in cancelled) {
                touchCaptures.remove(other.pointerId)
                activeTouchPointers.remove(other.pointerId)
            }
            seat.notifyTouchCancel(client)
        }
        C.wlr_seat_touch_notify_frame(seatHandle)
        touchFramePending = false
        scene?.cancelPointerInput()
    }

    private fun cancelTouchPoints(touches: List<TouchCapture>) {
        if (touches.isEmpty()) return
        val clients = LinkedHashMap<Long, MemorySegment>()
        for (touch in touches) {
            val point = C.wlr_seat_touch_get_point(seatHandle, touch.touchId)
            if (point.isNullAddress()) continue
            val client = wlr_touch_point.client(point)
            if (!client.isNullAddress()) clients[client.address()] = client
        }
        for (client in clients.values) {
            seat.notifyTouchCancel(client)
        }
        C.wlr_seat_touch_notify_frame(seatHandle)
        touchFramePending = false
        // A surface/client destruction may already have removed the native
        // point before this cleanup runs; the cancel loop then has no client to
        // notify. Re-read the real seat count so the published state never
        // drifts from wlroots.
        if (seat.isAlive) seat.refreshTouches()
    }

    private fun cancelTouchClient(capture: TouchCapture) {
        if (capture.seatClient.isNullAddress()) return
        val clientAddress = capture.seatClient.address()
        val cancelled = touchCaptures.values.filter { it.seatClient.address() == clientAddress }
        for (other in cancelled) {
            touchCaptures.remove(other.pointerId)
            activeTouchPointers.remove(other.pointerId)
        }
        seat.notifyTouchCancel(capture.seatClient)
    }

    private fun touchScenePosition(touchDevice: MemorySegment, x: Double, y: Double): Offset {
        C.wlr_cursor_absolute_to_layout_coords(cursor, touchDevice, x, y, lx, ly)
        val bounds = backend.desktopBounds
        return Offset((lx.get(ValueLayout.JAVA_DOUBLE, 0) - bounds.left).toFloat(), (ly.get(ValueLayout.JAVA_DOUBLE, 0) - bounds.top).toFloat())
    }

    private fun composeTouchPointers(): List<ComposeScenePointer> {
        if (touchCaptures.isEmpty()) return activeTouchPointers.values.toList()
        return activeTouchPointers.values.filter { touchCaptures[it.id.value] == null }
    }

    private fun touchPointerId(device: MemorySegment, touchId: Int): Long {
        val ordinal = touchDeviceOrdinals.getOrPut(device.address()) { nextTouchOrdinal++ }
        return TOUCH_POINTER_BASE + (ordinal shl 32) + (touchId.toLong() and 0xFFFF_FFFFL)
    }

    // ---- native request handlers ----

    private fun handleRequestSetCursor(event: MemorySegment) {
        if (closed) return
        val pointerState = wlr_seat.pointer_state(seatHandle)
        val focusedClient = wlr_seat_pointer_state.focused_client(pointerState)
        if (focusedClient.isNullAddress()) return
        val eventClient = wlr_seat_pointer_request_set_cursor_event.seat_client(event)
        if (eventClient.isNullAddress() || eventClient.address() != focusedClient.address()) return
        val serial = wlr_seat_pointer_request_set_cursor_event.serial(event)
        if (!C.wlr_seat_client_validate_event_serial(focusedClient, serial)) return

        val surface = wlr_seat_pointer_request_set_cursor_event.surface(event)
        clearCursorSurfaceObservation()
        runtime.host.invalidateAppliedPointerIcon()
        C.wlr_cursor_set_surface(
            cursor,
            surface,
            wlr_seat_pointer_request_set_cursor_event.hotspot_x(event),
            wlr_seat_pointer_request_set_cursor_event.hotspot_y(event),
        )
        if (!surface.isNullAddress()) {
            val events = wlr_surface.events(surface)
            cursorSurfaceCommit = listener(wlr_surface.events.commit(events)) {
                runtime.captureCursorChanged()
            }
            cursorSurfaceDestroy = listener(wlr_surface.events.destroy(events)) {
                clearCursorSurfaceObservation()
                runtime.captureCursorChanged()
            }
        }
        // wl_pointer.set_cursor(NULL) means hidden, not a request for the default theme cursor.
        runtime.captureCursorChanged()
    }

    private fun handleRequestSetSelection(event: MemorySegment) {
        if (closed) return
        C.wlr_seat_set_selection(
            seatHandle,
            wlr_seat_request_set_selection_event.source(event),
            wlr_seat_request_set_selection_event.serial(event),
        )
    }

    private fun handleRequestSetPrimarySelection(event: MemorySegment) {
        if (closed) return
        C.wlr_seat_set_primary_selection(
            seatHandle,
            wlr_seat_request_set_primary_selection_event.source(event),
            wlr_seat_request_set_primary_selection_event.serial(event),
        )
    }

    private fun handleRequestStartDrag(event: MemorySegment) {
        if (closed) return
        val dragPtr = wlr_seat_request_start_drag_event.drag(event)
        val origin = wlr_seat_request_start_drag_event.origin(event)
        val serial = wlr_seat_request_start_drag_event.serial(event)
        if (dragPtr.isNullAddress()) return
        if (!wlr_seat.drag(seatHandle).isNullAddress()) return

        if (C.wlr_seat_validate_pointer_grab_serial(seatHandle, origin, serial)) {
            C.wlr_seat_start_pointer_drag(seatHandle, dragPtr, serial)
            return
        }
        touchPointOut.set(ValueLayout.ADDRESS, 0, MemorySegment.NULL)
        val touchValid = C.wlr_seat_validate_touch_grab_serial(seatHandle, origin, serial, touchPointOut)
        val pointPtr = touchPointOut.get(ValueLayout.ADDRESS, 0)
        if (touchValid && !pointPtr.isNullAddress()) {
            C.wlr_seat_start_touch_drag(seatHandle, dragPtr, serial, pointPtr)
        }
    }

    private fun handleStartDrag(dragPtr: MemorySegment) {
        if (closed || dragPtr.isNullAddress()) return
        clearDrag()
        drag = dragPtr
        publishPortalModalInputState()
        // wlr_seat_start_pointer_drag() clears wlroots pointer focus. Mirror
        // that locally so the first drop-target motion still sends an enter.
        enteredSurface = null
        cursorOwnerWindow = null
        runtime.captureCursorChanged()
        dragDestroyListener = listener(wlr_drag.events.destroy(wlr_drag.events(drag))) {
            clearDrag()
            onDragIconChanged?.invoke()
        }
        onDragIconChanged?.invoke()
    }

    private fun clearDrag() {
        dragDestroyListener?.close()
        dragDestroyListener = null
        drag = MemorySegment.NULL
        // The drag grab may have cleared wlroots pointer focus. Re-enter on the
        // next motion instead of trusting a stale local surface identity.
        enteredSurface = null
        cursorOwnerWindow = null
        publishPortalModalInputState()
    }

    private fun updateDragIconPosition(scenePosition: Offset) {
        if (drag.isNullAddress()) return
        if (wlr_drag.icon(drag).isNullAddress()) return
        // The drag icon is anchored at the cursor; the host draws it after the
        // scene using dragIconSurface. Invalidate so the icon
        // follows the pointer even when no client commits new content.
        onDragIconChanged?.invoke()
    }

    // ---- capture mapping ----

    private fun surfaceLocal(scenePosition: Offset, surface: NativeSurface): Offset? {
        if (!surface.isAlive) return null
        val presentation = surface.window.presentation ?: return null
        // Inverting the caller's Compose transform here is the only mapping;
        // content and frame share one 1:1 native coordinate space.
        val local = presentation.toLocal(scenePosition) ?: return null
        return toSurfaceLocal(local, surface.x, surface.y)
    }

    private fun keyboardTargetFor(window: NativeWindow): MemorySegment {
        if (!window.isAlive) return MemorySegment.NULL
        val entered = enteredSurface
        if (entered != null && entered.isAlive && entered.isMapped && entered.window === window && isPopupSurface(entered)) {
            return entered.handle
        }
        if (seatGrabActive()) {
            val focused = pointerFocusedSurface()
            if (focused != null && focused.window === window && isPopupSurface(focused)) {
                return focused.handle
            }
            val popup = window.surfaces.lastOrNull { it.isAlive && it.isMapped && isPopupSurface(it) }
            if (popup != null) return popup.handle
        }
        return window.surface
    }

    private fun applyKeyboardTarget(claim: ClaimTarget) {
        val target = if (isPopupSurface(claim.surface)) claim.surface.handle
        else claim.window.surface
        keyboard.focusSurface(target)
    }

    private fun isPopupSurface(surface: NativeSurface): Boolean {
        if (!surface.isAlive || surface.handle.isNullAddress()) return false
        val xdg = C.wlr_xdg_surface_try_from_wlr_surface(surface.handle)
        if (xdg.isNullAddress()) return false
        return wlr_xdg_surface.role(xdg) == C.WLR_XDG_SURFACE_ROLE_POPUP()
    }

    private fun isPointerSurfaceUsable(surface: NativeSurface): Boolean =
        surface.isAlive && surface.isMapped && surface.window.isAlive && surface.window.isMapped && !surface.handle.isNullAddress()

    private fun pointerFocusedSurface(): NativeSurface? {
        val pointerState = wlr_seat.pointer_state(seatHandle)
        val focused = wlr_seat_pointer_state.focused_surface(pointerState)
        if (focused.isNullAddress()) return null
        val window = runtime.registry.windowForSurface(focused) ?: return null
        return window.surfaces.firstOrNull { it.isAlive && it.handle.address() == focused.address() }
    }

    private fun seatGrabActive(): Boolean =
        C.wlr_seat_pointer_has_grab(seatHandle) || C.wlr_seat_touch_has_grab(seatHandle) || !wlr_seat.drag(seatHandle).isNullAddress()

    private fun popupGrabActive(): Boolean =
        C.wlr_seat_pointer_has_grab(seatHandle) && wlr_seat.drag(seatHandle).isNullAddress()

    private fun dragActive(): Boolean = !wlr_seat.drag(seatHandle).isNullAddress()

    // ---- interaction tracking ----

    private fun updateInteraction(scenePosition: Offset) {
        val active = interaction ?: return
        val delta = scenePosition - active.lastScenePosition
        active.lastScenePosition = scenePosition
        if (delta == Offset.Zero) return
        when (val edge = active.edge) {
            null -> active.window.request(WindowRequest.Move(DragPhase.Update, delta))
            else -> active.window.request(WindowRequest.Resize(DragPhase.Update, edge, delta))
        }
    }

    private fun finishInteraction(phase: DragPhase) {
        val active = interaction ?: return
        interaction = null
        when (val edge = active.edge) {
            null -> active.window.request(WindowRequest.Move(phase, Offset.Zero))
            else -> active.window.request(WindowRequest.Resize(phase, edge, Offset.Zero))
        }
    }

    // ---- Compose plumbing ----

    private fun sendKeyToScene(event: KeyEvent): Boolean {
        if (closed) return false
        val current = scene ?: return false
        runtime.host.beforeInput()
        return current.sendKeyEvent(event)
    }

    private fun prepareScene(): ComposeScene? {
        val current = scene ?: return null
        runtime.host.beforeInput()
        return current
    }

    private fun beginDispatch() {
        pendingHoverClaim = null
        pendingTouchClaims.clear()
    }

    private fun endDispatch() {
        pendingHoverClaim = null
        pendingTouchClaims.clear()
    }

    internal fun isSeatReserved(): Boolean = seatGrabActive()

    private fun publishPortalModalInputState() {
        if (closed) return
        runtime.portalModalInputGate.updateRouter(
            // Re-entrant native grab/drag-end observers must not expose a
            // modal between removing a button and dispatching its release.
            physicalButtonsHeld = physicalButtons.hasHeldInputs || pointerSequenceTransitions != 0,
            pointerCaptured = pointerCapture != null,
            physicalTouchesHeld = physicalTouches.hasHeldInputs,
            touchCaptured = touchCaptures.isNotEmpty(),
            touchPointersActive = activeTouchPointers.isNotEmpty(),
            dragActive = !drag.isNullAddress(),
        )
    }

    private fun listener(signal: MemorySegment, handler: (MemorySegment) -> Unit): SignalListener =
        SignalListener.attach(signal, { backend.requestStop(it) }, backend.dispatcher::defer, handler)

    override fun close() {
        if (closed) return
        backend.assertThread()
        closed = true
        runtime.portalModalInputGate.close()
        seatObservation?.close()
        seatObservation = null
        interaction?.let { active ->
            when (val edge = active.edge) {
                null -> active.window.request(WindowRequest.Move(DragPhase.Cancel, Offset.Zero))
                else -> active.window.request(WindowRequest.Resize(DragPhase.Cancel, edge, Offset.Zero))
            }
        }
        interaction = null
        pointerCapture = null
        pressedButtons.clear()
        physicalButtons.clear()
        physicalTouches.clear()
        touchDeviceOrdinals.clear()
        touchCaptures.clear()
        activeTouchPointers.clear()
        pendingHoverClaim = null
        pendingTouchClaims.clear()

        clearCursorSurfaceObservation()
        cursorListeners.forEach { it.close() }
        cursorListeners.clear()
        seatListeners.forEach { it.close() }
        seatListeners.clear()
        deviceStates.values.forEach { it.observation?.close() }
        deviceStates.clear()
        clearDrag()
        drag = MemorySegment.NULL

        if (seat.isAlive) {
            seat.setCapabilities(SeatCapabilities())
            C.wlr_seat_pointer_notify_clear_focus(seatHandle)
            C.wlr_seat_keyboard_notify_clear_focus(seatHandle)
        }
        resetDefaultCursor()
        keyboard.close()
        enteredSurface = null
        cursorOwnerWindow = null
        scene = null
        arena.close()
    }

    private fun currentScenePosition(): Offset {
        val bounds = backend.desktopBounds
        return Offset(
            (wlr_cursor.x(cursor) - bounds.left).toFloat(),
            (wlr_cursor.y(cursor) - bounds.top).toFloat(),
        )
    }

    private fun resetDefaultCursor() {
        clearCursorSurfaceObservation()
        C.wlr_cursor_set_xcursor(cursor, xcursorManager, defaultCursorName)
        if (runtime.isHostInitialized) runtime.host.invalidateAppliedPointerIcon()
        runtime.captureCursorChanged()
    }

    private fun clearCursorSurfaceObservation() {
        cursorSurfaceCommit?.close()
        cursorSurfaceCommit = null
        cursorSurfaceDestroy?.close()
        cursorSurfaceDestroy = null
    }

    private fun composeButtons(): PointerButtons = PointerButtons(
        isPrimaryPressed = physicalButtons.contains(BTN_LEFT),
        isSecondaryPressed = physicalButtons.contains(BTN_RIGHT),
        isTertiaryPressed = physicalButtons.contains(BTN_MIDDLE),
        isBackPressed = physicalButtons.contains(BTN_SIDE) || physicalButtons.contains(BTN_BACK),
        isForwardPressed = physicalButtons.contains(BTN_FORWARD) || physicalButtons.contains(BTN_EXTRA),
    )

    private fun composeButtonIndex(button: Int): Int? = when (button) {
        BTN_LEFT -> 0
        BTN_RIGHT -> 1
        BTN_MIDDLE -> 2
        BTN_SIDE, BTN_BACK -> 3
        BTN_FORWARD, BTN_EXTRA -> 4
        else -> null
    }

    private class ClaimTarget(
        val window: NativeWindow,
        val surface: NativeSurface,
        var local: Offset,
    )

    private class PointerCapture(
        val window: NativeWindow,
        val surface: NativeSurface,
        var local: Offset,
    )

    private class TouchCapture(
        val pointerId: Long,
        val touchId: Int,
        val device: MemorySegment,
        val window: NativeWindow,
        val surface: NativeSurface,
        var local: Offset,
        val seatClient: MemorySegment,
    )

    private class ClientInteraction(
        val window: NativeWindow,
        val surface: NativeSurface,
        val touchId: Int?,
        var lastScenePosition: Offset,
        val edge: ToplevelResizeEdge?,
    )

    private inner class DeviceBinding(
        val device: WlrootsInputDevice,
        val deviceAddress: Long,
    ) {
        val type: InputDeviceType get() = device.type
        var observation: AutoCloseable? = null
    }

    private companion object {
        const val MOUSE_POINTER_ID = 0L
        const val TOUCH_POINTER_BASE = 1L shl 32
        const val BTN_LEFT = 0x110
        const val BTN_RIGHT = 0x111
        const val BTN_MIDDLE = 0x112
        const val BTN_SIDE = 0x113
        const val BTN_EXTRA = 0x114
        const val BTN_FORWARD = 0x115
        const val BTN_BACK = 0x116

        fun isTouchPointer(pointerId: Long): Boolean = pointerId >= TOUCH_POINTER_BASE
    }
}
