package uk.yurin.kons.input

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import uk.yurin.kons.runtime.CompositorRuntime
import uk.yurin.kons.inputmethod.TargetInputMethodOperation
import uk.yurin.kons.inputmethod.InputKeySource
import uk.yurin.kons.inputmethod.InputMethodEvent
import uk.yurin.kons.inputmethod.InputMethodResult
import uk.yurin.kons.inputmethod.InputMethodValue
import uk.yurin.kons.inputmethod.InputTargetToken
import uk.yurin.kons.inputmethod.KeyState
import uk.yurin.kons.inputmethod.KeyRepeatPolicy
import uk.yurin.kons.inputmethod.repeatKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import androidx.compose.ui.input.pointer.isCapsLockOn
import androidx.compose.ui.input.pointer.isNumLockOn
import androidx.compose.ui.input.pointer.isAltGraphPressed
import androidx.compose.ui.input.pointer.isScrollLockOn
import uk.yurin.kons.runtime.KeyBindingEvent
import uk.yurin.kons.window.NativeWindow
import uk.yurin.wlroots.ffm.SignalListener
import uk.yurin.wlroots.ffm.allocateCString
import uk.yurin.wlroots.ffm.isNullAddress
import uk.yurin.wlroots.ffm.generated.WlrootsNative as C
import uk.yurin.wlroots.ffm.generated.wlr_keyboard
import uk.yurin.wlroots.ffm.generated.wlr_keyboard.repeat_info
import uk.yurin.wlroots.ffm.generated.wlr_keyboard_key_event
import uk.yurin.wlroots.ffm.generated.wlr_keyboard_modifiers

/** Physical input ownership is independent of client/Compose routing ownership. */
internal class PhysicalInputState {
    private val heldByDevice = HashMap<Long, MutableSet<Int>>()
    private var heldCount = 0

    val hasHeldInputs: Boolean get() = heldCount != 0

    fun press(device: Long, code: Int): Boolean {
        if (!heldByDevice.getOrPut(device) { HashSet() }.add(code)) return false
        heldCount++
        return true
    }

    fun release(device: Long, code: Int): Boolean {
        if (heldByDevice[device]?.remove(code) != true) return false
        heldCount--
        return true
    }

    fun removeDevice(device: Long): Boolean {
        val held = heldByDevice.remove(device) ?: return false
        heldCount -= held.size
        return held.isNotEmpty()
    }

    fun contains(code: Int): Boolean {
        if (!hasHeldInputs) return false
        for (held in heldByDevice.values) {
            if (code in held) return true
        }
        return false
    }

    fun contains(device: Long, code: Int): Boolean = heldByDevice[device]?.contains(code) == true

    fun clear() {
        heldByDevice.clear()
        heldCount = 0
    }
}

/**
 * Owns the seat keyboard protocol state: xkb keymap installation, modifier
 * interpretation, held-key tracking and keyboard focus enter/leave.
 *
 * Consumed leases keep their tails. New presses observe native-grab priority,
 * then shell bindings, then the asynchronous input method. Only its ordered
 * unconsumed continuation reaches Compose/native routing. No borrowed native
 * event survives the upcall; pending delivery and physical held state are separate.
 */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
internal class KeyboardAdapter(
    private val runtime: CompositorRuntime,
    private val sendToCompose: (KeyEvent) -> Boolean,
) : AutoCloseable {

    private val backend = runtime.backend
    private val seat: MemorySegment = backend.seat.handle
    private val arena = Arena.ofShared()

    private val ctrlName = arena.allocateCString("Control")
    private val altName = arena.allocateCString("Mod1")
    private val superName = arena.allocateCString("Mod4")
    private val shiftName = arena.allocateCString("Shift")
    private val capsName = arena.allocateCString("Lock")
    private val numName = arena.allocateCString("Mod2")
    private val scrollName = arena.allocateCString("Mod3")
    private val altGrName = arena.allocateCString("Mod5")

    private val symsOut = arena.allocate(ValueLayout.ADDRESS)
    private val emptyModifiers = arena.allocate(wlr_keyboard_modifiers.layout())
    private val heldKeycodes = arena.allocate(ValueLayout.JAVA_INT, MAX_HELD_KEYS.toLong())

    private val xkbContext: MemorySegment = C.xkb_context_new(XKB_CONTEXT_NO_FLAGS)
    private val synthetic: SyntheticKeyboard

    private val keyboards = LinkedHashMap<Long, KeyboardDevice>()
    private var nextDeviceId = 0L
    private val devicesById = HashMap<Long, KeyboardDevice>()
    private val inputLeases = HashMap<Long, MutableMap<Int, InputLease>>()
    private val nativeHeldByDevice = HashMap<Long, MutableSet<Int>>()
    private val repeatScope = CoroutineScope(backend.dispatcher + SupervisorJob())
    private val deliveredModifiers = arena.allocate(wlr_keyboard_modifiers.layout())
    private var lastDeliveredModifiers: ModifierSnapshot? = null
    private var routeGeneration = 0L
    private var nextSequence = 0L
    private var nextForwardSequence = Long.MAX_VALUE
    private val forwardedHeld = HashMap<Int, Long>()

    private var activeKeyboard: MemorySegment = MemorySegment.NULL
    private var repeatRate: Int = 25
    private var repeatDelay: Int = 600

    private var ctrlIndex = -1
    private var altIndex = -1
    private var superIndex = -1
    private var shiftIndex = -1
    private var capsIndex = -1
    private var numIndex = -1
    private var scrollIndex = -1
    private var altGrIndex = -1

    private val clientHeld = LinkedHashSet<Int>()
    private val physicalKeys = PhysicalInputState()

    private var focusSurface: MemorySegment = MemorySegment.NULL

    private var dispatching = false
    private var pendingClaimWindow: NativeWindow? = null
    private var pendingClaimExplicit = false

    private var modifiers = PointerKeyboardModifiers()
    private var closed = false

    init {
        if (xkbContext.isNullAddress()) {
            arena.close()
            throw IllegalStateException("xkb_context_new() failed")
        }
        synthetic = SyntheticKeyboard(backend, xkbContext)
        activeKeyboard = synthetic.handle
        C.wlr_seat_set_keyboard(seat, activeKeyboard)
        updateModIndices(activeKeyboard)
    }

    /** The compositor-owned keyboard also serves clients on touch-only seats. */
    val isAvailable: Boolean get() = !closed

    /** Includes consumed bindings, Compose keys, native grabs and unclaimed keys. */
    internal val hasPhysicalHeldKeys: Boolean get() = physicalKeys.hasHeldInputs

    /** Last observed Compose-facing modifier state. */
    fun pointerModifiers(): PointerKeyboardModifiers = modifiers

    /**
     * Registers the native keyboard receiver for the key currently being
     * dispatched to Compose.
     *
     * Only the window that owns native keyboard focus may claim, and the claim
     * is discarded when the dispatch returns. [explicit] marks a key the WM key
     * handler consumed itself for the native client: its raw event must still
     * reach the client even though the scene reports the event as consumed.
     * A claim without explicit consumption only forwards the key when Compose
     * leaves it unconsumed.
     */
    fun claim(window: NativeWindow, explicit: Boolean): Boolean {
        backend.assertThread()
        if (closed || !dispatching) return false
        if (!window.isAlive || !window.isMapped) return false
        if (runtime.focusedWindow !== window) return false
        if (focusSurface.isNullAddress()) return false
        pendingClaimWindow = window
        if (explicit) pendingClaimExplicit = true
        return true
    }

    /**
     * Registers a native keyboard device. The keyboard is configured with the
     * environment-selected XKB layout and repeat settings. Returns false when
     * the device does not expose a usable wlr_keyboard.
     */
    fun attach(device: MemorySegment, keyboard: MemorySegment): Boolean {
        backend.assertThread()
        if (closed || device.isNullAddress() || keyboard.isNullAddress()) return false
        val key = device.address()
        if (keyboards.containsKey(key)) return true

        nextDeviceId = Math.incrementExact(nextDeviceId)
        val keyboardDevice = KeyboardDevice(nextDeviceId, keyboard)
        keyboards[key] = keyboardDevice
        devicesById[keyboardDevice.id] = keyboardDevice
        try {
            configureKeymap(keyboardDevice)
            attachKeyboardListeners(keyboardDevice)
            for (index in 0L until wlr_keyboard.num_keycodes(keyboard)) {
                physicalKeys.press(keyboardDevice.id, wlr_keyboard.keycodes(keyboard, index))
            }
            publishPhysicalKeys()
            activeKeyboard = keyboard
            C.wlr_seat_set_keyboard(seat, keyboard)
            C.wlr_keyboard_set_repeat_info(keyboard, repeatRate, repeatDelay)
            refreshModifiers()
            if (!focusSurface.isNullAddress()) {
                val count = heldCount()
                C.wlr_seat_keyboard_notify_enter(
                    seat,
                    focusSurface,
                    heldKeycodes(),
                    count.toLong(),
                    modifiersPointer(keyboard),
                )
            }
        } catch (failure: Throwable) {
            keyboards.remove(key)
            devicesById.remove(keyboardDevice.id)
            keyboardDevice.close()
            physicalKeys.removeDevice(keyboardDevice.id)
            publishPhysicalKeys()
            throw failure
        }
        return true
    }

    /**
     * Removes a keyboard device by its native address. The input-device
     * wrapper may already have published its death, so the adapter must not
     * dereference the device pointer here; it only closes the keyboard-specific
     * listeners it owns.
     */
    fun detach(deviceAddress: Long) {
        backend.assertThread()
        if (deviceAddress == 0L) return
        val removed = keyboards.remove(deviceAddress) ?: return
        devicesById.remove(removed.id)
        inputLeases.remove(removed.id)?.values?.forEach { it.valid = false; it.repeatJob?.cancel() }
        releaseNativeDevice(removed.id)
        runtime.inputMethod.invalidateRoutes()
        try {
            runtime.keyBindings.removeDevice(removed.id)
        } finally {
            removed.close()
            if (activeKeyboard.address() == removed.keyboard.address()) {
                activeKeyboard = MemorySegment.NULL
                val replacement = keyboards.values.firstOrNull()?.keyboard
                if (replacement != null && !replacement.isNullAddress()) {
                    activeKeyboard = replacement
                    C.wlr_seat_set_keyboard(seat, replacement)
                    updateModIndices(replacement)
                } else {
                    activeKeyboard = synthetic.handle
                    C.wlr_seat_set_keyboard(seat, activeKeyboard)
                    updateModIndices(activeKeyboard)
                }
            }
            if (keyboards.isEmpty()) {
                clientHeld.clear()
                publishModifiers(PointerKeyboardModifiers())
            }
            physicalKeys.removeDevice(removed.id)
            publishPhysicalKeys()
        }
    }

    /**
     * Directs keyboard events for the focused native client. A NULL surface
     * clears client focus and drops client-held ownership, because the held
     * key now belongs to Compose. A transfer between two clients keeps held
     * keys so the new enter declares them and their releases transfer.
     */
    fun focusSurface(surface: MemorySegment?) {
        backend.assertThread()
        val target = surface ?: MemorySegment.NULL
        if (target.address() == focusSurface.address()) {
            if (target.isNullAddress()) return
            // Re-enter is not needed, but the new surface may need the current
            // held state if the caller re-established the same focus after a
            // grab; wlr_seat_keyboard_enter is idempotent for the same surface.
            val keyboard = activeKeyboardOrNull() ?: return
            val count = heldCount()
            C.wlr_seat_keyboard_notify_enter(seat, target, heldKeycodes(), count.toLong(), modifiersPointer(keyboard))
            return
        }

        invalidateInputMethodRoutes()
        val previousWasClient = !focusSurface.isNullAddress()
        focusSurface = target

        if (target.isNullAddress()) {
            C.wlr_seat_keyboard_notify_clear_focus(seat)
            // These keys are no longer owned by a native client. Their releases
            // must not leak into a later client enter.
            clientHeld.clear()
            nativeHeldByDevice.clear()
            refreshModifiers()
            return
        }

        val keyboard = activeKeyboardOrNull() ?: return
        if (!previousWasClient) {
            // Do not fabricate held state for a client that never received a
            // key-down while it was focused.
            clientHeld.clear()
            nativeHeldByDevice.clear()
        }
        val count = heldCount()
        C.wlr_seat_keyboard_notify_enter(
            seat,
            target,
            heldKeycodes(),
            count.toLong(),
            modifiersPointer(keyboard),
        )
        refreshModifiers()
    }

    /**
     * Drops client-held key ownership without touching Compose-held keys.
     * Used when the focused native window is destroyed: a later client must
     * not inherit stale held state from a dead surface.
     */
    fun forgetClientHeldKeys() {
        clientHeld.clear()
        nativeHeldByDevice.clear()
    }

    internal fun sendVirtualKey(key: TargetInputMethodOperation.Key): Boolean {
        backend.assertThread()
        if (closed || focusSurface.isNullAddress()) return false
        return synthetic.send(key, activeKeyboardOrNull())
    }

    internal fun virtualRepeatPolicy(symbol: Int): KeyRepeatPolicy {
        val keyboard = activeKeyboardOrNull() ?: synthetic.handle
        val info = wlr_keyboard.repeat_info(keyboard)
        return KeyRepeatPolicy(repeat_info.rate(info), repeat_info.delay(info), synthetic.repeats(symbol))
    }

    internal fun invalidateInputMethodRoutes() {
        routeGeneration = Math.incrementExact(routeGeneration)
        synthetic.cancel()
        forwardedHeld.clear()
        lastDeliveredModifiers = null
        for (device in inputLeases.values) for (lease in device.values) {
            lease.repeatJob?.cancel()
            lease.valid = false
        }
    }

    internal fun forwardInputMethodKey(target: InputTargetToken, event: InputMethodEvent.ForwardKey) {
        if (closed || runtime.inputMethod.uiState.value.target != target) return
        val symbol = event.keysym.toInt()
        val sequence = if (event.pressed) forwardedHeld.getOrPut(symbol) { --nextForwardSequence }
            else forwardedHeld.remove(symbol) ?: return
        val key = TargetInputMethodOperation.Key(
            InputKeySource.Osk, sequence, 0, event.evdevCode ?: 0, event.keysym,
            C.xkb_keysym_to_utf32(symbol), event.states, event.pressed, false, event.timeMillis,
        )
        if (!focusSurface.isNullAddress()) sendVirtualKey(key) else runtime.inputMethod.fallbackKey(key)
    }

    private fun handleKey(device: KeyboardDevice, event: MemorySegment) {
        backend.assertThread()
        if (closed || event.isNullAddress()) return
        val evdevCode = wlr_keyboard_key_event.keycode(event)
        val pressed = wlr_keyboard_key_event.state(event) == C.WL_KEYBOARD_KEY_STATE_PRESSED()
        val newPress = pressed && physicalKeys.press(device.id, evdevCode)
        if (newPress) publishPhysicalKeys()
        try {
            dispatchKey(device, event, evdevCode, pressed, newPress)
        } finally {
            // Keep the physical sequence reserved until its release has reached
            // the original routing path, including synchronous native grab ends.
            if (!pressed && physicalKeys.release(device.id, evdevCode)) publishPhysicalKeys()
        }
    }

    private fun publishPhysicalKeys() {
        runtime.portalModalInputGate.updateKeyboard(hasPhysicalHeldKeys)
    }

    private fun dispatchKey(device: KeyboardDevice, event: MemorySegment, evdevCode: Int, pressed: Boolean, newPress: Boolean) {
        runtime.recordUserActivity()
        val keyboard = device.keyboard
        selectKeyboard(keyboard)
        val time = wlr_keyboard_key_event.time_msec(event)
        if (runtime.backend.sessionLock.state.value.active) {
            C.wlr_seat_keyboard_notify_key(
                seat,
                time,
                evdevCode,
                if (pressed) C.WL_KEYBOARD_KEY_STATE_PRESSED() else C.WL_KEYBOARD_KEY_STATE_RELEASED(),
            )
            return
        }
        val xkbState = wlr_keyboard.xkb_state(keyboard)
        val keycode = evdevCode + XKB_KEYCODE_OFFSET
        val keysym = if (!xkbState.isNullAddress()) C.xkb_state_key_get_one_sym(xkbState, keycode) else 0
        val codePoint = if (pressed && !xkbState.isNullAddress()) C.xkb_state_key_get_utf32(xkbState, keycode) else 0
        refreshModifiers()
        val physical = KeyBindingEvent(device.id, evdevCode, runtime.keyBindings.timestampMillis())
        val keymap = wlr_keyboard.keymap(keyboard)
        val info = wlr_keyboard.repeat_info(keyboard)
        if (newPress && keysym !in XKB_KEY_Shift_L..XKB_KEY_Hyper_R &&
            keysym != XKB_KEY_Num_Lock && keysym != XKB_KEY_Scroll_Lock &&
            keysym != XKB_KEY_ISO_Level3_Shift && keysym != 0xfe11 && keysym != 0xff7e) {
            runtime.inputMethod.physicalKeyActivated()
        }
        val snapshot = KeySnapshot(
            device.id, evdevCode, time, keysym, codePoint, mapKey(keyboard, keycode, keysym),
            modifiers, sampleModifiers(keyboard), physical, pressed, pressed && !newPress,
            routeGeneration, runtime.inputMethod.uiState.value.target,
            !keymap.isNullAddress() && C.xkb_keymap_key_repeats(keymap, keycode) != 0,
            repeat_info.rate(info), repeat_info.delay(info),
        )
        val existing = inputLeases[device.id]?.get(evdevCode)?.takeUnless { newPress && it.released }
        if (existing != null) {
            if (!pressed) { existing.released = true; existing.repeatJob?.cancel() }
            routeHeld(snapshot, existing)
            return
        }
        val composeEvent = snapshot.composeEvent()
        if (runtime.keyBindings.dispatchHeld(composeEvent, physical)) return
        val grabbed = C.wlr_seat_keyboard_has_grab(seat)
        if (newPress && !grabbed && runtime.keyBindings.dispatchPress(composeEvent, physical)) return
        if (!newPress) return
        nextSequence = Math.incrementExact(nextSequence)
        val lease = InputLease(nextSequence, snapshot)
        inputLeases.getOrPut(device.id) { HashMap() }[evdevCode] = lease
        if (grabbed) {
            lease.decision = Decision.Native
            nativePress(snapshot)
            return
        }
        lease.engineOwned = true
        if (!runtime.inputMethod.offerKey(snapshot.inputKey(lease.sequence),
                eligible = { lease.valid && routeMatches(lease.press) },
            ) { result -> engineCompleted(snapshot, lease, result) }) {
            lease.engineOwned = false
            resumeUnconsumed(snapshot, lease)
            startRepeat(lease)
        }
    }

    private fun routeHeld(snapshot: KeySnapshot, lease: InputLease) {
        if (!lease.valid || !routeMatches(lease.press)) {
            if (!snapshot.pressed) {
                if (lease.decision == Decision.Native) nativeRelease(snapshot)
                finishLease(lease)
            }
            return
        }
        if (lease.engineOwned) {
            if (runtime.inputMethod.offerKey(snapshot.inputKey(lease.sequence),
                    eligible = { lease.valid && routeMatches(lease.press) &&
                        (!snapshot.repeat || lease.decision != Decision.Native) },
                ) { result -> engineCompleted(snapshot, lease, result) }) return
            // Lost helper results are never replayed. A delivered native press
            // still owns its release, including a focus-enter transfer.
            if (!snapshot.pressed) {
                if (lease.decision == Decision.Native) nativeRelease(snapshot)
                finishLease(lease)
            }
            return
        }
        runtime.inputMethod.ordered {
            if (!snapshot.pressed && lease.decision == Decision.Native) nativeRelease(snapshot)
            else if (lease.valid && routeMatches(lease.press)) resumeUnconsumed(snapshot, lease)
            if (!snapshot.pressed) finishLease(lease)
        }
    }

    private fun engineCompleted(snapshot: KeySnapshot, lease: InputLease, result: InputMethodResult) {
        if (closed) return
        val acknowledgement = (result as? InputMethodResult.Success)?.value as? InputMethodValue.Key
        if (!snapshot.pressed) {
            if (lease.decision == Decision.Native) nativeRelease(snapshot)
            else if (acknowledgement != null && lease.valid && routeMatches(lease.press) && lease.decision == Decision.Compose) {
                sendToCompose(snapshot.composeEvent())
            }
            finishLease(lease)
            return
        }
        if (acknowledgement == null || !lease.valid || !routeMatches(lease.press)) {
            if (lease.decision == Decision.Pending) lease.decision = Decision.Dropped
            return
        }
        if (snapshot.repeat) {
            if (!acknowledgement.consumed) {
                if (lease.decision == Decision.Compose) resumeUnconsumed(snapshot, lease)
                else if (lease.decision == Decision.Engine) resumeEngineRepeat(snapshot)
            }
            return
        }
        if (acknowledgement.consumed) lease.decision = Decision.Engine
        else resumeUnconsumed(snapshot, lease)
        startRepeat(lease)
    }

    private fun resumeEngineRepeat(snapshot: KeySnapshot) {
        if (!routeMatches(snapshot)) return
        if (!focusSurface.isNullAddress()) {
            val key = snapshot.inputKey(--nextForwardSequence).copy(source = InputKeySource.Osk, repeat = false)
            if (runtime.inputMethod.fallbackKey(key) && routeMatches(snapshot)) {
                runtime.inputMethod.fallbackKey(key.copy(pressed = false))
            }
        } else {
            sendToCompose(snapshot.composeEvent())
            if (!routeMatches(snapshot)) return
            if (!snapshot.modifiers.isCtrlPressed && !snapshot.modifiers.isAltPressed && !snapshot.modifiers.isMetaPressed) {
                runtime.inputMethod.fallbackKey(snapshot.inputKey(--nextForwardSequence))
            }
            if (routeMatches(snapshot)) sendToCompose(snapshot.copy(pressed = false, repeat = false).composeEvent())
        }
    }

    /** Continuation only: never re-enters bindings, native grabs, or the IM. */
    private fun resumeUnconsumed(snapshot: KeySnapshot, lease: InputLease) {
        if (!routeMatches(lease.press) || !lease.valid) return
        val device = devicesById[snapshot.deviceId] ?: return
        selectKeyboard(device.keyboard)
        if (!snapshot.pressed) {
            if (lease.decision == Decision.Native) nativeRelease(snapshot)
            else if (lease.decision == Decision.Compose) sendToCompose(snapshot.composeEvent())
            return
        }
        if (lease.decision == Decision.Native) {
            if (!snapshot.repeat) nativePress(snapshot)
            return
        }
        var consumed: Boolean
        val claimed: Boolean
        val explicit: Boolean
        pendingClaimWindow = null
        pendingClaimExplicit = false
        dispatching = true
        try {
            consumed = sendToCompose(snapshot.composeEvent())
        } finally {
            dispatching = false
            claimed = pendingClaimWindow != null
            explicit = pendingClaimExplicit
            pendingClaimWindow = null
            pendingClaimExplicit = false
        }
        if (!lease.valid || !routeMatches(lease.press)) return
        if (!claimed && !snapshot.modifiers.isCtrlPressed && !snapshot.modifiers.isMetaPressed &&
            !snapshot.modifiers.isAltPressed && snapshot.codePoint > 0) {
            if (runtime.inputMethod.fallbackKey(snapshot.inputKey(lease.sequence))) consumed = true
        }
        if (claimed && !focusSurface.isNullAddress() && (!consumed || explicit)) {
            if (!snapshot.repeat) nativePress(snapshot)
            lease.decision = Decision.Native
        } else if (consumed) {
            lease.decision = Decision.Compose
        } else if (lease.decision == Decision.Pending) lease.decision = Decision.Dropped
    }

    private fun startRepeat(lease: InputLease) {
        val press = lease.press
        if (lease.repeatJob != null || lease.released || !press.repeatable || press.rate <= 0 ||
            lease.decision != Decision.Engine && lease.decision != Decision.Compose) return
        lease.repeatJob = repeatKey(
            repeatScope, KeyRepeatPolicy(press.rate, press.delayMillis, press.repeatable),
            active = { !closed && lease.valid && !lease.released && routeMatches(press) &&
                physicalKeys.contains(press.deviceId, press.evdevCode) },
            tick = {
                val device = devicesById[press.deviceId] ?: return@repeatKey
                selectKeyboard(device.keyboard)
                refreshModifiers()
                val xkb = wlr_keyboard.xkb_state(device.keyboard)
                val code = press.evdevCode + XKB_KEYCODE_OFFSET
                val repeated = press.copy(
                    time = (System.nanoTime() / 1_000_000).toInt(),
                    physical = press.physical.copy(timestampMillis = runtime.keyBindings.timestampMillis()),
                    keysym = if (xkb.isNullAddress()) 0 else C.xkb_state_key_get_one_sym(xkb, code),
                    codePoint = if (xkb.isNullAddress()) 0 else C.xkb_state_key_get_utf32(xkb, code),
                    modifiers = modifiers,
                    nativeModifiers = sampleModifiers(device.keyboard),
                    repeat = true,
                )
                routeHeld(repeated, lease)
            },
        )
    }

    private fun finishLease(lease: InputLease) {
        lease.repeatJob?.cancel()
        val keys = inputLeases[lease.press.deviceId] ?: return
        if (keys[lease.press.evdevCode] === lease) keys.remove(lease.press.evdevCode)
        if (keys.isEmpty()) inputLeases.remove(lease.press.deviceId)
    }

    private fun routeMatches(snapshot: KeySnapshot): Boolean = snapshot.route == routeGeneration &&
        snapshot.target == runtime.inputMethod.uiState.value.target && devicesById.containsKey(snapshot.deviceId)

    private fun selectKeyboard(keyboard: MemorySegment) {
        if (activeKeyboardAddress() == keyboard.address()) return
        activeKeyboard = keyboard
        C.wlr_seat_set_keyboard(seat, keyboard)
        updateModIndices(keyboard)
        lastDeliveredModifiers = null
    }

    private fun nativePress(snapshot: KeySnapshot) {
        nativeHeldByDevice.getOrPut(snapshot.deviceId) { HashSet() }.add(snapshot.evdevCode)
        deliverModifiers(snapshot.nativeModifiers)
        if (clientHeld.add(snapshot.evdevCode)) {
            C.wlr_seat_keyboard_notify_key(seat, snapshot.time, snapshot.evdevCode, C.WL_KEYBOARD_KEY_STATE_PRESSED())
        }
    }

    private fun nativeRelease(snapshot: KeySnapshot) {
        val held = nativeHeldByDevice[snapshot.deviceId]
        held?.remove(snapshot.evdevCode)
        if (held?.isEmpty() == true) nativeHeldByDevice.remove(snapshot.deviceId)
        if (nativeHeldByDevice.values.any { snapshot.evdevCode in it }) return
        if (clientHeld.remove(snapshot.evdevCode)) {
            devicesById[snapshot.deviceId]?.let { selectKeyboard(it.keyboard) }
            deliverModifiers(snapshot.nativeModifiers)
            C.wlr_seat_keyboard_notify_key(seat, snapshot.time, snapshot.evdevCode, C.WL_KEYBOARD_KEY_STATE_RELEASED())
        }
    }

    private fun releaseNativeDevice(deviceId: Long) {
        val codes = nativeHeldByDevice.remove(deviceId) ?: return
        for (code in codes) {
            if (nativeHeldByDevice.values.none { code in it } && clientHeld.remove(code)) {
                C.wlr_seat_keyboard_notify_key(seat, (System.nanoTime() / 1_000_000).toInt(), code, C.WL_KEYBOARD_KEY_STATE_RELEASED())
            }
        }
    }

    private fun sampleModifiers(keyboard: MemorySegment): ModifierSnapshot {
        val value = modifiersPointer(keyboard)
        return ModifierSnapshot(wlr_keyboard_modifiers.depressed(value), wlr_keyboard_modifiers.latched(value),
            wlr_keyboard_modifiers.locked(value), wlr_keyboard_modifiers.group(value))
    }

    private fun deliverModifiers(value: ModifierSnapshot) {
        if (focusSurface.isNullAddress() || lastDeliveredModifiers == value) return
        wlr_keyboard_modifiers.depressed(deliveredModifiers, value.depressed)
        wlr_keyboard_modifiers.latched(deliveredModifiers, value.latched)
        wlr_keyboard_modifiers.locked(deliveredModifiers, value.locked)
        wlr_keyboard_modifiers.group(deliveredModifiers, value.group)
        C.wlr_seat_keyboard_notify_modifiers(seat, deliveredModifiers)
        lastDeliveredModifiers = value
    }

    private fun handleModifiers(keyboard: MemorySegment) {
        backend.assertThread()
        if (closed || keyboard.isNullAddress()) return
        refreshModifiers()
        if (!focusSurface.isNullAddress() && activeKeyboardAddress() == keyboard.address()) {
            val snapshot = sampleModifiers(keyboard)
            val route = routeGeneration
            runtime.inputMethod.ordered { if (route == routeGeneration) deliverModifiers(snapshot) }
        }
    }

    private fun handleKeymap(keyboard: MemorySegment) {
        backend.assertThread()
        if (closed || keyboard.isNullAddress()) return
        updateModIndices(keyboard)
        refreshModifiers()
        runtime.inputMethod.invalidateRoutes()
    }

    private fun handleRepeatInfo(keyboard: MemorySegment) {
        backend.assertThread()
        if (closed || keyboard.isNullAddress()) return
        val info = wlr_keyboard.repeat_info(keyboard)
        repeatRate = repeat_info.rate(info)
        repeatDelay = repeat_info.delay(info)
    }

    private fun configureKeymap(device: KeyboardDevice) {
        val keymap = C.xkb_keymap_new_from_names(xkbContext, MemorySegment.NULL, XKB_KEYMAP_COMPILE_NO_FLAGS)
        if (keymap.isNullAddress()) {
            throw IllegalStateException(
                "xkb_keymap_new_from_names() failed; check the host XKB configuration",
            )
        }
        try {
            check(C.wlr_keyboard_set_keymap(device.keyboard, keymap)) {
                "wlr_keyboard_set_keymap() rejected the XKB keymap"
            }
        } finally {
            C.xkb_keymap_unref(keymap)
        }
        updateModIndices(device.keyboard)
    }

    private fun attachKeyboardListeners(device: KeyboardDevice) {
        val events = wlr_keyboard.events(device.keyboard)
        device.listeners.add(listener(wlr_keyboard.events.key(events)) { handleKey(device, it) })
        device.listeners.add(listener(wlr_keyboard.events.modifiers(events)) { handleModifiers(device.keyboard) })
        device.listeners.add(listener(wlr_keyboard.events.keymap(events)) { handleKeymap(device.keyboard) })
        device.listeners.add(listener(wlr_keyboard.events.repeat_info(events)) { handleRepeatInfo(device.keyboard) })
    }

    private fun listener(signal: MemorySegment, handler: (MemorySegment) -> Unit): SignalListener =
        SignalListener.attach(signal, { backend.requestStop(it) }, backend.dispatcher::defer, handler)

    private fun updateModIndices(keyboard: MemorySegment) {
        val keymap = wlr_keyboard.keymap(keyboard)
        if (keymap.isNullAddress()) {
            ctrlIndex = -1; altIndex = -1; superIndex = -1; shiftIndex = -1
            capsIndex = -1; numIndex = -1; scrollIndex = -1; altGrIndex = -1
            return
        }
        ctrlIndex = C.xkb_keymap_mod_get_index(keymap, ctrlName)
        altIndex = C.xkb_keymap_mod_get_index(keymap, altName)
        superIndex = C.xkb_keymap_mod_get_index(keymap, superName)
        shiftIndex = C.xkb_keymap_mod_get_index(keymap, shiftName)
        capsIndex = C.xkb_keymap_mod_get_index(keymap, capsName)
        numIndex = C.xkb_keymap_mod_get_index(keymap, numName)
        scrollIndex = C.xkb_keymap_mod_get_index(keymap, scrollName)
        altGrIndex = C.xkb_keymap_mod_get_index(keymap, altGrName)
    }

    private fun refreshModifiers() {
        val keyboard = activeKeyboardOrNull()
        if (keyboard == null) {
            publishModifiers(PointerKeyboardModifiers())
            return
        }
        val state = wlr_keyboard.xkb_state(keyboard)
        if (state.isNullAddress()) {
            publishModifiers(PointerKeyboardModifiers())
            return
        }
        publishModifiers(
            PointerKeyboardModifiers(
                isCtrlPressed = active(state, ctrlIndex),
                isMetaPressed = active(state, superIndex),
                isAltPressed = active(state, altIndex),
                isShiftPressed = active(state, shiftIndex),
                isAltGraphPressed = active(state, altGrIndex),
                isCapsLockOn = active(state, capsIndex),
                isScrollLockOn = active(state, scrollIndex),
                isNumLockOn = active(state, numIndex),
            ),
        )
    }

    private fun publishModifiers(value: PointerKeyboardModifiers) {
        if (modifiers == value) return
        modifiers = value
        runtime.host.updateModifiers(value)
    }

    private fun active(state: MemorySegment, index: Int): Boolean =
        index >= 0 && C.xkb_state_mod_index_is_active(state, index, XKB_STATE_MODS_EFFECTIVE) > 0

    private fun activeKeyboardOrNull(): MemorySegment? =
        activeKeyboard.takeUnless { it.isNullAddress() }

    private fun activeKeyboardAddress(): Long = activeKeyboard.address()

    private fun heldCount(): Int {
        var count = 0
        for (code in clientHeld) {
            if (count >= MAX_HELD_KEYS) break
            heldKeycodes.setAtIndex(ValueLayout.JAVA_INT, count.toLong(), code)
            count++
        }
        return count
    }

    private fun heldKeycodes(): MemorySegment = heldKeycodes

    private fun modifiersPointer(keyboard: MemorySegment): MemorySegment {
        val pointer = wlr_keyboard.modifiers(keyboard)
        return if (pointer.isNullAddress()) emptyModifiers else pointer
    }

    /** Current keyboard and effective layout only; absence never fabricates a default keymap. */
    internal fun resolveKeysym(name: String): Key? {
        backend.assertThread()
        if (closed) return null
        val keyboard = activeKeyboardOrNull() ?: return null
        val keymap = wlr_keyboard.keymap(keyboard)
        if (keymap.isNullAddress()) return null
        val state = wlr_keyboard.xkb_state(keyboard)
        val layout = if (state.isNullAddress()) 0
        else C.xkb_state_serialize_layout(state, XKB_STATE_LAYOUT_EFFECTIVE)
        return resolveKeymapKeysym(keymap, layout, name)
    }

    private fun mapKey(keyboard: MemorySegment, keycode: Int, keysym: Int): Key {
        val keymap = wlr_keyboard.keymap(keyboard)
        if (!keymap.isNullAddress()) {
            val state = wlr_keyboard.xkb_state(keyboard)
            val layout = if (state.isNullAddress()) 0
            else C.xkb_state_serialize_layout(state, XKB_STATE_LAYOUT_EFFECTIVE)
            val count = C.xkb_keymap_key_get_syms_by_level(keymap, keycode, layout, 0, symsOut)
            if (count > 0) {
                val pointer = symsOut.get(ValueLayout.ADDRESS, 0)
                if (!pointer.isNullAddress()) {
                    val level0 = pointer.reinterpret(ValueLayout.JAVA_INT.byteSize()).get(ValueLayout.JAVA_INT, 0)
                    if (level0 != 0) return keyForKeysym(level0)
                }
            }
        }
        return keyForKeysym(keysym)
    }

    override fun close() {
        if (closed) return
        backend.assertThread()
        closed = true
        try {
            runtime.keyBindings.close()
        } finally {
            for (device in keyboards.values.toList()) device.close()
            keyboards.clear()
            clientHeld.clear()
            nativeHeldByDevice.clear()
            inputLeases.clear()
            devicesById.clear()
            repeatScope.cancel()
            dispatching = false
            physicalKeys.clear()
            publishPhysicalKeys()
            pendingClaimWindow = null
            pendingClaimExplicit = false
            focusSurface = MemorySegment.NULL
            activeKeyboard = MemorySegment.NULL
            publishModifiers(PointerKeyboardModifiers())
            synthetic.close()
            if (!xkbContext.isNullAddress()) {
                C.xkb_context_unref(xkbContext)
            }
            arena.close()
        }
    }

    private inner class KeyboardDevice(
        val id: Long,
        val keyboard: MemorySegment,
    ) : AutoCloseable {
        val listeners = ArrayList<SignalListener>(4)

        override fun close() {
            listeners.forEach { it.close() }
            listeners.clear()
        }
    }

    private enum class Decision { Pending, Engine, Compose, Native, Dropped }

    private class InputLease(val sequence: Long, val press: KeySnapshot) {
        var decision = Decision.Pending
        var engineOwned = false
        var valid = true
        var released = false
        var repeatJob: Job? = null
    }

    private data class ModifierSnapshot(val depressed: Int, val latched: Int, val locked: Int, val group: Int)

    /** Values only; no event, surface, device, or XKB pointer crosses an await. */
    private data class KeySnapshot(
        val deviceId: Long,
        val evdevCode: Int,
        val time: Int,
        val keysym: Int,
        val codePoint: Int,
        val key: Key,
        val modifiers: PointerKeyboardModifiers,
        val nativeModifiers: ModifierSnapshot,
        val physical: KeyBindingEvent,
        val pressed: Boolean,
        val repeat: Boolean,
        val route: Long,
        val target: InputTargetToken?,
        val repeatable: Boolean,
        val rate: Int,
        val delayMillis: Int,
    ) {
        private val event = KeyEvent(
            key = key,
            type = if (pressed) KeyEventType.KeyDown else KeyEventType.KeyUp,
            codePoint = if (codePoint > 0xffff) Character.highSurrogate(codePoint).code else codePoint.coerceAtLeast(0),
            isCtrlPressed = modifiers.isCtrlPressed,
            isMetaPressed = modifiers.isMetaPressed,
            isAltPressed = modifiers.isAltPressed,
            isShiftPressed = modifiers.isShiftPressed,
            nativeEvent = physical,
        )

        fun composeEvent(): KeyEvent = event

        fun inputKey(sequence: Long): TargetInputMethodOperation.Key {
            var states = 0u
            if (modifiers.isShiftPressed) states = states or KeyState.Shift.state
            if (modifiers.isCtrlPressed) states = states or KeyState.Ctrl.state
            if (modifiers.isAltPressed) states = states or KeyState.Alt.state
            if (modifiers.isMetaPressed) states = states or KeyState.Super.state
            if (modifiers.isCapsLockOn) states = states or KeyState.CapsLock.state
            if (modifiers.isNumLockOn) states = states or KeyState.NumLock.state
            if (modifiers.isScrollLockOn) states = states or KeyState.Hyper.state
            if (modifiers.isAltGraphPressed) states = states or KeyState.Mod5.state
            if (repeat) states = states or KeyState.Repeat.state
            return TargetInputMethodOperation.Key(InputKeySource.Physical, sequence, deviceId, evdevCode,
                keysym.toUInt().toLong(), codePoint, states.toLong(), pressed, repeat, time.toUInt().toLong())
        }
    }

    private companion object {
        // Stable xkbcommon enum values; these are ABI constants and are not
        // generated by jextract because the enums are consumed by value.
        const val XKB_CONTEXT_NO_FLAGS = 0
        const val XKB_KEYMAP_COMPILE_NO_FLAGS = 0
        const val XKB_STATE_MODS_EFFECTIVE = (1 shl 0) or (1 shl 1) or (1 shl 2)
        const val XKB_STATE_LAYOUT_EFFECTIVE = (1 shl 3) or (1 shl 4) or (1 shl 5)
        const val XKB_KEYCODE_OFFSET = 8
        const val MAX_HELD_KEYS = 64
    }
}

/** Uses the same current-layout level-zero identity as native key dispatch, not evdev/US positions. */
internal fun resolveKeymapKeysym(keymap: MemorySegment, layout: Int, name: String): Key? {
    if (keymap.isNullAddress() || name.isEmpty() || '\u0000' in name) return null
    Arena.ofConfined().use { arena ->
        val requested = C.xkb_keysym_from_name(arena.allocateCString(name), 0)
        if (requested == 0) return null
        val symsOut = arena.allocate(ValueLayout.ADDRESS)
        val minimum = C.xkb_keymap_min_keycode(keymap)
        val maximum = C.xkb_keymap_max_keycode(keymap)
        for (keycode in minimum..maximum) {
            val count = C.xkb_keymap_key_get_syms_by_level(keymap, keycode, layout, 0, symsOut)
            if (count <= 0) continue
            val pointer = symsOut.get(ValueLayout.ADDRESS, 0)
            if (pointer.isNullAddress()) continue
            val symbols = pointer.reinterpret(count.toLong() * ValueLayout.JAVA_INT.byteSize())
            for (index in 0 until count) {
                if (symbols.getAtIndex(ValueLayout.JAVA_INT, index.toLong()) != requested) continue
                val key = keyForKeysym(symbols.getAtIndex(ValueLayout.JAVA_INT, 0))
                if (key != Key.Unknown) return key
            }
        }
    }
    return null
}

// ---- xkbcommon keysym values used for Compose key identity ----

private const val XKB_KEY_BackSpace = 0xff08
private const val XKB_KEY_Tab = 0xff09
private const val XKB_KEY_Return = 0xff0d
private const val XKB_KEY_Pause = 0xff13
private const val XKB_KEY_Scroll_Lock = 0xff14
private const val XKB_KEY_Sys_Req = 0xff15
private const val XKB_KEY_Escape = 0xff1b
private const val XKB_KEY_Home = 0xff50
private const val XKB_KEY_Left = 0xff51
private const val XKB_KEY_Up = 0xff52
private const val XKB_KEY_Right = 0xff53
private const val XKB_KEY_Down = 0xff54
private const val XKB_KEY_Prior = 0xff55
private const val XKB_KEY_Next = 0xff56
private const val XKB_KEY_End = 0xff57
private const val XKB_KEY_Insert = 0xff63
private const val XKB_KEY_Menu = 0xff67
private const val XKB_KEY_Help = 0xff6a
private const val XKB_KEY_Num_Lock = 0xff7f
private const val XKB_KEY_KP_Enter = 0xff8d
private const val XKB_KEY_KP_Equal = 0xffbd
private const val XKB_KEY_KP_Multiply = 0xffaa
private const val XKB_KEY_KP_Add = 0xffab
private const val XKB_KEY_KP_Separator = 0xffac
private const val XKB_KEY_KP_Subtract = 0xffad
private const val XKB_KEY_KP_Decimal = 0xffae
private const val XKB_KEY_KP_Divide = 0xffaf
private const val XKB_KEY_KP_Home = 0xff95
private const val XKB_KEY_KP_Left = 0xff96
private const val XKB_KEY_KP_Up = 0xff97
private const val XKB_KEY_KP_Right = 0xff98
private const val XKB_KEY_KP_Down = 0xff99
private const val XKB_KEY_KP_Prior = 0xff9a
private const val XKB_KEY_KP_Next = 0xff9b
private const val XKB_KEY_KP_End = 0xff9c
private const val XKB_KEY_KP_Insert = 0xff9e
private const val XKB_KEY_KP_Delete = 0xff9f
private const val XKB_KEY_Shift_L = 0xffe1
private const val XKB_KEY_Shift_R = 0xffe2
private const val XKB_KEY_Control_L = 0xffe3
private const val XKB_KEY_Control_R = 0xffe4
private const val XKB_KEY_Caps_Lock = 0xffe5
private const val XKB_KEY_Shift_Lock = 0xffe6
private const val XKB_KEY_Meta_L = 0xffe7
private const val XKB_KEY_Meta_R = 0xffe8
private const val XKB_KEY_Alt_L = 0xffe9
private const val XKB_KEY_Alt_R = 0xffea
private const val XKB_KEY_Super_L = 0xffeb
private const val XKB_KEY_Super_R = 0xffec
private const val XKB_KEY_Hyper_L = 0xffed
private const val XKB_KEY_Hyper_R = 0xffee
private const val XKB_KEY_Delete = 0xffff
private const val XKB_KEY_Print = 0xff61
private const val XKB_KEY_ISO_Level3_Shift = 0xfe03

private const val XKB_KEY_F1 = 0xffbe
private const val XKB_KEY_F12 = 0xffc9
private const val XKB_KEY_KP_0 = 0xffb0
private const val XKB_KEY_KP_9 = 0xffb9
private const val XKB_KEY_a = 0x61
private const val XKB_KEY_z = 0x7a
private const val XKB_KEY_A = 0x41
private const val XKB_KEY_Z = 0x5a
private const val XKB_KEY_0 = 0x30
private const val XKB_KEY_9 = 0x39
private const val XKB_KEY_space = 0x20
private const val XKB_KEY_apostrophe = 0x27
private const val XKB_KEY_comma = 0x2c
private const val XKB_KEY_minus = 0x2d
private const val XKB_KEY_period = 0x2e
private const val XKB_KEY_slash = 0x2f
private const val XKB_KEY_plus = 0x2b
private const val XKB_KEY_asterisk = 0x2a
private const val XKB_KEY_semicolon = 0x3b
private const val XKB_KEY_equal = 0x3d
private const val XKB_KEY_bracketleft = 0x5b
private const val XKB_KEY_backslash = 0x5c
private const val XKB_KEY_bracketright = 0x5d
private const val XKB_KEY_grave = 0x60

private const val XKB_KEY_XF86Back = 0x1008ff26
private const val XKB_KEY_XF86Forward = 0x1008ff27
private const val XKB_KEY_XF86Refresh = 0x1008ff29
private const val XKB_KEY_XF86MonBrightnessDown = 0x1008ff03
private const val XKB_KEY_XF86MonBrightnessUp = 0x1008ff02
private const val XKB_KEY_XF86AudioRaiseVolume = 0x1008ff13
private const val XKB_KEY_XF86AudioLowerVolume = 0x1008ff11
private const val XKB_KEY_XF86AudioMute = 0x1008ff12
private const val XKB_KEY_XF86AudioPlay = 0x1008ff14
private const val XKB_KEY_XF86AudioPause = 0x1008ff31
private const val XKB_KEY_XF86AudioStop = 0x1008ff15
private const val XKB_KEY_XF86AudioPrev = 0x1008ff16
private const val XKB_KEY_XF86AudioNext = 0x1008ff17
private const val XKB_KEY_XF86ScreenSaver = 0x1008ff2d

private val LETTER_KEYS = arrayOf(
    Key.A, Key.B, Key.C, Key.D, Key.E, Key.F, Key.G, Key.H, Key.I, Key.J, Key.K, Key.L, Key.M,
    Key.N, Key.O, Key.P, Key.Q, Key.R, Key.S, Key.T, Key.U, Key.V, Key.W, Key.X, Key.Y, Key.Z,
)
private val DIGIT_KEYS = arrayOf(
    Key.Zero, Key.One, Key.Two, Key.Three, Key.Four, Key.Five,
    Key.Six, Key.Seven, Key.Eight, Key.Nine,
)
private val FUNCTION_KEYS = arrayOf(
    Key.F1, Key.F2, Key.F3, Key.F4, Key.F5, Key.F6,
    Key.F7, Key.F8, Key.F9, Key.F10, Key.F11, Key.F12,
)
private val NUMPAD_KEYS = arrayOf(
    Key.NumPad0, Key.NumPad1, Key.NumPad2, Key.NumPad3, Key.NumPad4,
    Key.NumPad5, Key.NumPad6, Key.NumPad7, Key.NumPad8, Key.NumPad9,
)

/** Maps xkbcommon keysyms to the stable Compose key identity. */
private fun keyForKeysym(keysym: Int): Key {
    if (keysym in XKB_KEY_a..XKB_KEY_z) return LETTER_KEYS[keysym - XKB_KEY_a]
    if (keysym in XKB_KEY_A..XKB_KEY_Z) return LETTER_KEYS[keysym - XKB_KEY_A]
    if (keysym in XKB_KEY_0..XKB_KEY_9) return DIGIT_KEYS[keysym - XKB_KEY_0]
    if (keysym in XKB_KEY_KP_0..XKB_KEY_KP_9) return NUMPAD_KEYS[keysym - XKB_KEY_KP_0]
    if (keysym in XKB_KEY_F1..XKB_KEY_F12) return FUNCTION_KEYS[keysym - XKB_KEY_F1]

    return when (keysym) {
        XKB_KEY_BackSpace -> Key.Backspace
        XKB_KEY_Tab -> Key.Tab
        XKB_KEY_Return -> Key.Enter
        XKB_KEY_Escape -> Key.Escape
        XKB_KEY_space -> Key.Spacebar
        XKB_KEY_Delete -> Key.Delete
        XKB_KEY_Insert -> Key.Insert
        XKB_KEY_Home -> Key.MoveHome
        XKB_KEY_End -> Key.MoveEnd
        XKB_KEY_Prior -> Key.PageUp
        XKB_KEY_Next -> Key.PageDown
        XKB_KEY_Left -> Key.DirectionLeft
        XKB_KEY_Right -> Key.DirectionRight
        XKB_KEY_Up -> Key.DirectionUp
        XKB_KEY_Down -> Key.DirectionDown
        XKB_KEY_Menu -> Key.Menu
        XKB_KEY_Print -> Key.PrintScreen
        XKB_KEY_Pause, XKB_KEY_Sys_Req -> Key.Break
        XKB_KEY_Scroll_Lock -> Key.ScrollLock
        XKB_KEY_Num_Lock -> Key.NumLock
        XKB_KEY_Caps_Lock -> Key.CapsLock
        XKB_KEY_Shift_Lock -> Key.CapsLock
        XKB_KEY_Shift_L -> Key.ShiftLeft
        XKB_KEY_Shift_R -> Key.ShiftRight
        XKB_KEY_Control_L -> Key.CtrlLeft
        XKB_KEY_Control_R -> Key.CtrlRight
        XKB_KEY_Alt_L -> Key.AltLeft
        XKB_KEY_Alt_R -> Key.AltRight
        XKB_KEY_Meta_L -> Key.MetaLeft
        XKB_KEY_Meta_R -> Key.MetaRight
        XKB_KEY_Super_L -> Key.MetaLeft
        XKB_KEY_Super_R -> Key.MetaRight
        XKB_KEY_Hyper_L, XKB_KEY_Hyper_R, XKB_KEY_ISO_Level3_Shift -> Key.AltRight
        XKB_KEY_Help -> Key.Help

        XKB_KEY_KP_Enter -> Key.NumPadEnter
        XKB_KEY_KP_Equal -> Key.NumPadEquals
        XKB_KEY_KP_Multiply -> Key.NumPadMultiply
        XKB_KEY_KP_Add -> Key.NumPadAdd
        XKB_KEY_KP_Separator -> Key.NumPadComma
        XKB_KEY_KP_Subtract -> Key.NumPadSubtract
        XKB_KEY_KP_Decimal -> Key.NumPadDot
        XKB_KEY_KP_Divide -> Key.NumPadDivide
        XKB_KEY_KP_Home -> Key.MoveHome
        XKB_KEY_KP_End -> Key.MoveEnd
        XKB_KEY_KP_Prior -> Key.PageUp
        XKB_KEY_KP_Next -> Key.PageDown
        XKB_KEY_KP_Left -> Key.DirectionLeft
        XKB_KEY_KP_Right -> Key.DirectionRight
        XKB_KEY_KP_Up -> Key.DirectionUp
        XKB_KEY_KP_Down -> Key.DirectionDown
        XKB_KEY_KP_Insert -> Key.Insert
        XKB_KEY_KP_Delete -> Key.Delete

        XKB_KEY_apostrophe -> Key.Apostrophe
        XKB_KEY_comma -> Key.Comma
        XKB_KEY_minus -> Key.Minus
        XKB_KEY_period -> Key.Period
        XKB_KEY_slash -> Key.Slash
        XKB_KEY_plus -> Key.Plus
        XKB_KEY_asterisk -> Key.Multiply
        XKB_KEY_semicolon -> Key.Semicolon
        XKB_KEY_equal -> Key.Equals
        XKB_KEY_bracketleft -> Key.LeftBracket
        XKB_KEY_backslash -> Key.Backslash
        XKB_KEY_bracketright -> Key.RightBracket
        XKB_KEY_grave -> Key.Grave

        XKB_KEY_XF86Back -> Key.Back
        XKB_KEY_XF86Forward -> Key.Forward
        XKB_KEY_XF86Refresh -> Key.Refresh
        XKB_KEY_XF86MonBrightnessDown -> Key.BrightnessDown
        XKB_KEY_XF86MonBrightnessUp -> Key.BrightnessUp
        XKB_KEY_XF86AudioRaiseVolume -> Key.VolumeUp
        XKB_KEY_XF86AudioLowerVolume -> Key.VolumeDown
        XKB_KEY_XF86AudioMute -> Key.VolumeMute
        XKB_KEY_XF86AudioPlay, XKB_KEY_XF86AudioPause -> Key.MediaPlay
        XKB_KEY_XF86AudioStop -> Key.MediaStop
        XKB_KEY_XF86AudioPrev -> Key.MediaPrevious
        XKB_KEY_XF86AudioNext -> Key.MediaNext
        XKB_KEY_XF86ScreenSaver -> Key.Sleep

        else -> Key.Unknown
    }
}
