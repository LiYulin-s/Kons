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

    fun clear() {
        heldByDevice.clear()
        heldCount = 0
    }
}

/**
 * Owns the seat keyboard protocol state: xkb keymap installation, modifier
 * interpretation, held-key tracking and keyboard focus enter/leave.
 *
 * WM key bindings ([CompositorRuntime.keyBindings]) see every press first and
 * own the matching release when they consume it. Compose receives every other
 * physical key next. Only a key Compose does not
 * consume is forwarded to the focused native client. Held keys are tracked per
 * lifecycle so a release never goes to a client that never received the
 * matching press, while a focus transfer between clients keeps the release
 * ownership declared by the new client's enter event.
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

    private val keyboards = LinkedHashMap<Long, KeyboardDevice>()
    private var nextDeviceId = 0L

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
    private val composeHeld = HashSet<Int>()
    private val composeBypassed = HashSet<Int>()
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
    }

    /** True when at least one keyboard is available to the seat. */
    val isAvailable: Boolean get() = keyboards.isNotEmpty()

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
                    // wlroots also clears the seat keyboard from its own destroy
                    // listener; setting NULL here is idempotent.
                    C.wlr_seat_set_keyboard(seat, MemorySegment.NULL)
                }
            }
            if (keyboards.isEmpty()) {
                clientHeld.clear()
                composeHeld.clear()
                composeBypassed.clear()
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

        val previousWasClient = !focusSurface.isNullAddress()
        focusSurface = target

        if (target.isNullAddress()) {
            C.wlr_seat_keyboard_notify_clear_focus(seat)
            // These keys are no longer owned by a native client. Their releases
            // must not leak into a later client enter.
            clientHeld.clear()
            refreshModifiers()
            return
        }

        val keyboard = activeKeyboardOrNull() ?: return
        if (!previousWasClient) {
            // Do not fabricate held state for a client that never received a
            // key-down while it was focused.
            clientHeld.clear()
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
    }

    /** Re-sends the current modifier state to the focused native client. */
    private fun notifyModifiers() {
        if (focusSurface.isNullAddress()) return
        val keyboard = activeKeyboardOrNull() ?: return
        C.wlr_seat_keyboard_notify_modifiers(seat, modifiersPointer(keyboard))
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
        val keyboard = device.keyboard
        if (activeKeyboardAddress() != keyboard.address()) {
            activeKeyboard = keyboard
            C.wlr_seat_set_keyboard(seat, keyboard)
            updateModIndices(keyboard)
        }
        val time = wlr_keyboard_key_event.time_msec(event)
        val xkbState = wlr_keyboard.xkb_state(keyboard)
        val keycode = evdevCode + XKB_KEYCODE_OFFSET
        val keysym = if (!xkbState.isNullAddress()) C.xkb_state_key_get_one_sym(xkbState, keycode) else 0
        val codePoint = if (pressed && !xkbState.isNullAddress()) C.xkb_state_key_get_utf32(xkbState, keycode) else 0

        val key = mapKey(keyboard, keycode, keysym)
        val physical = KeyBindingEvent(device.id, evdevCode, runtime.keyBindings.timestampMillis())
        val composeEvent = KeyEvent(
            key = key,
            type = if (pressed) KeyEventType.KeyDown else KeyEventType.KeyUp,
            codePoint = utf16CodePoint(codePoint),
            isCtrlPressed = modifiers.isCtrlPressed,
            isMetaPressed = modifiers.isMetaPressed,
            isAltPressed = modifiers.isAltPressed,
            isShiftPressed = modifiers.isShiftPressed,
            nativeEvent = physical,
        )
        // Compose receives every physical key first. The window's onKeyEvent
        // claims and consumes every actual client key when this window owns
        // native keyboard focus, so Compose's default focus traversal cannot
        // steal arrows/Tab/Enter; the raw key is then forwarded once. Native
        // grabs bypass Compose entirely. Releases follow held-key ownership,
        // never a fresh claim.
        // Held ownership is checked before even observing a new native grab.
        if (runtime.keyBindings.dispatchHeld(composeEvent, physical)) {
            refreshModifiers()
            return
        }
        val keyboardGrabbed = C.wlr_seat_keyboard_has_grab(seat)
        val releaseBypassesCompose = composeBypassed.contains(evdevCode)
        if (newPress && !keyboardGrabbed && !releaseBypassesCompose &&
            runtime.keyBindings.dispatchPress(composeEvent, physical)
        ) {
            refreshModifiers()
            return
        }
        var consumed = false
        var claimed = false
        var explicit = false
        if (!keyboardGrabbed && !releaseBypassesCompose) {
            pendingClaimWindow = null
            pendingClaimExplicit = false
            dispatching = true
            try {
                consumed = sendToCompose(composeEvent)
            } finally {
                dispatching = false
                claimed = pendingClaimWindow != null
                explicit = pendingClaimExplicit
                pendingClaimWindow = null
                pendingClaimExplicit = false
            }
        }
        // Compose desktop text fields only accept AWT KEY_TYPED events as text.
        // A printable press that no native window claimed is offered as typed
        // text too, the way AWT follows KEY_PRESSED with KEY_TYPED.
        if (pressed && !keyboardGrabbed && !releaseBypassesCompose && !claimed &&
            !modifiers.isCtrlPressed && !modifiers.isMetaPressed && !modifiers.isAltPressed
        ) {
            for (typed in composeTypedEvents(codePoint)) {
                if (sendToCompose(typed)) consumed = true
            }
        }

        if (pressed) {
            if (keyboardGrabbed) {
                // A native grab owns the keyboard; Compose must not see or
                // filter any of its keys.
                C.wlr_seat_keyboard_notify_key(seat, time, evdevCode, C.WL_KEYBOARD_KEY_STATE_PRESSED())
                clientHeld.add(evdevCode)
            } else if (claimed && !focusSurface.isNullAddress() && (!consumed || explicit)) {
                C.wlr_seat_keyboard_notify_key(seat, time, evdevCode, C.WL_KEYBOARD_KEY_STATE_PRESSED())
                clientHeld.add(evdevCode)
                if (explicit) composeBypassed.add(evdevCode)
            } else if (consumed) {
                composeHeld.add(evdevCode)
            }
            // An unclaimed, unconsumed key belongs to no layer and is
            // deliberately dropped instead of falling back to native focus.
        } else {
            composeHeld.remove(evdevCode)
            if (clientHeld.remove(evdevCode)) {
                // The active grab/focus decides where this release goes; the
                // key was announced as held by the current client's enter.
                C.wlr_seat_keyboard_notify_key(seat, time, evdevCode, C.WL_KEYBOARD_KEY_STATE_RELEASED())
            }
            composeBypassed.remove(evdevCode)
        }
        refreshModifiers()
    }

    private fun handleModifiers(keyboard: MemorySegment) {
        backend.assertThread()
        if (closed || keyboard.isNullAddress()) return
        refreshModifiers()
        if (!focusSurface.isNullAddress() && activeKeyboardAddress() == keyboard.address()) {
            notifyModifiers()
        }
    }

    private fun handleKeymap(keyboard: MemorySegment) {
        backend.assertThread()
        if (closed || keyboard.isNullAddress()) return
        updateModIndices(keyboard)
        refreshModifiers()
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

    /** Converts a UTF-32 code point into the single UTF-16 unit Compose stores. */
    private fun utf16CodePoint(codePoint: Int): Int {
        if (codePoint <= 0) return 0
        if (codePoint <= 0xFFFF) return codePoint
        return Character.highSurrogate(codePoint).code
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
            composeHeld.clear()
            composeBypassed.clear()
            dispatching = false
            physicalKeys.clear()
            publishPhysicalKeys()
            pendingClaimWindow = null
            pendingClaimExplicit = false
            focusSurface = MemorySegment.NULL
            activeKeyboard = MemorySegment.NULL
            publishModifiers(PointerKeyboardModifiers())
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

/** Shared AWT event source: `java.awt.event.KeyEvent` requires a non-null component. */
private val TypedEventSource by lazy { java.awt.Canvas() }

/**
 * AWT `KEY_TYPED` events Compose desktop treats as text input for one Unicode
 * code point (two for a supplementary character); none for control characters.
 */
@OptIn(InternalComposeUiApi::class)
internal fun composeTypedEvents(codePoint: Int): List<KeyEvent> {
    if (codePoint <= 0 || !Character.isValidCodePoint(codePoint) || Character.isISOControl(codePoint)) return emptyList()
    return Character.toChars(codePoint).map { char ->
        KeyEvent(
            key = Key.Unknown,
            type = KeyEventType.Unknown,
            codePoint = char.code,
            nativeEvent = java.awt.event.KeyEvent(
                TypedEventSource,
                java.awt.event.KeyEvent.KEY_TYPED,
                0L,
                0,
                java.awt.event.KeyEvent.VK_UNDEFINED,
                char,
            ),
        )
    }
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
private const val XKB_KEY_XF86AudioStop = 0x1008ff15
private const val XKB_KEY_XF86AudioPrev = 0x1008ff16
private const val XKB_KEY_XF86AudioNext = 0x1008ff17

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
        XKB_KEY_XF86AudioPlay -> Key.MediaPlay
        XKB_KEY_XF86AudioStop -> Key.MediaStop
        XKB_KEY_XF86AudioPrev -> Key.MediaPrevious
        XKB_KEY_XF86AudioNext -> Key.MediaNext

        else -> Key.Unknown
    }
}
