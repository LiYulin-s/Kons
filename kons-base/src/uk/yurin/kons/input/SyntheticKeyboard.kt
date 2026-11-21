// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.input

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import uk.yurin.kons.inputmethod.KeyState
import uk.yurin.kons.inputmethod.TargetInputMethodOperation
import uk.yurin.wlroots.WlrootsBackend
import uk.yurin.wlroots.ffm.allocateCString
import uk.yurin.wlroots.ffm.isNullAddress
import uk.yurin.wlroots.ffm.generated.WlrootsNative as C
import uk.yurin.wlroots.ffm.generated.wlr_keyboard
import uk.yurin.wlroots.ffm.generated.wlr_keyboard_impl
import uk.yurin.wlroots.ffm.generated.wlr_keyboard_key_event
import uk.yurin.wlroots.ffm.generated.wlr_keyboard_modifiers

/** Private seat device, not a public virtual-keyboard protocol manager. */
internal class SyntheticKeyboard(private val backend: WlrootsBackend, xkbContext: MemorySegment) : AutoCloseable {
    private val arena = Arena.ofShared()
    val handle: MemorySegment = wlr_keyboard.allocate(arena)
    private val impl = wlr_keyboard_impl.allocate(arena)
    private val event = wlr_keyboard_key_event.allocate(arena)
    private val syms = arena.allocate(ValueLayout.ADDRESS)
    private val masks = arena.allocate(ValueLayout.JAVA_INT, 64)
    private val modifierNames = listOf("Shift", "Lock", "Control", "Mod1", "Mod2", "Mod3", "Mod4", "Mod5")
        .map(arena::allocateCString)
    private val mappings = HashMap<Long, Mapping>()
    private val held = HashMap<Long, Mapping>()
    private val heldCodes = HashSet<Int>()
    private var heldFocus: uk.yurin.wlroots.SurfaceId? = null
    private var sourceKeymapAddress = 0L
    private var closed = false

    init {
        val name = arena.allocateCString("Kons on-screen keyboard")
        wlr_keyboard_impl.name(impl, name)
        C.wlr_keyboard_init(handle, impl, name)
        val keymap = C.xkb_keymap_new_from_names(xkbContext, MemorySegment.NULL, 0)
        check(!keymap.isNullAddress()) { "Cannot create OSK keymap" }
        try {
            check(C.wlr_keyboard_set_keymap(handle, keymap)) { "Cannot install OSK keymap" }
            C.wlr_keyboard_set_repeat_info(handle, 25, 600)
        } finally {
            C.xkb_keymap_unref(keymap)
        }
    }

    fun send(key: TargetInputMethodOperation.Key, physicalKeyboard: MemorySegment?): Boolean {
        backend.assertThread()
        if (closed) return false
        if (physicalKeyboard != null && physicalKeyboard.address() != handle.address() && held.isEmpty()) {
            val keymap = wlr_keyboard.keymap(physicalKeyboard)
            if (!keymap.isNullAddress() && keymap.address() != sourceKeymapAddress) {
                check(C.wlr_keyboard_set_keymap(handle, keymap)) { "Cannot update OSK keymap" }
                sourceKeymapAddress = keymap.address()
                mappings.clear()
            }
            val repeat = wlr_keyboard.repeat_info(physicalKeyboard)
            C.wlr_keyboard_set_repeat_info(handle, wlr_keyboard.repeat_info.rate(repeat), wlr_keyboard.repeat_info.delay(repeat))
        }
        val keymap = wlr_keyboard.keymap(handle)
        val layout = physicalKeyboard?.takeUnless { it.address() == handle.address() }?.let {
            val state = wlr_keyboard.xkb_state(it)
            if (state.isNullAddress()) 0 else C.xkb_state_serialize_layout(state, 0x38)
        } ?: 0
        val mapping = if (!key.pressed) held.remove(key.sequenceId)
            else if (key.evdevCode > 0) Mapping(key.evdevCode, 0)
            else mapping(keymap, layout, key.keysym.toInt())
        if (mapping == null || mapping.code < 0) return false
        if (key.pressed) {
            held[key.sequenceId] = mapping
            if (!heldCodes.add(mapping.code) && !key.repeat) return true
            heldFocus = backend.seat.state.value.keyboardFocusedSurfaceId
        } else {
            if (held.values.any { it.code == mapping.code }) return true
            heldCodes.remove(mapping.code)
        }
        var depressed = mapping.modifiers
        for (index in modifierNames.indices) {
            val flag = when (index) {
                0 -> KeyState.Shift.state
                1 -> KeyState.CapsLock.state
                2 -> KeyState.Ctrl.state
                3 -> KeyState.Alt.state
                4 -> KeyState.NumLock.state
                5 -> KeyState.Hyper.state
                6 -> KeyState.Super.state
                else -> KeyState.Mod5.state
            }
            if (key.states.toUInt() and flag != 0u) {
                val nativeIndex = C.xkb_keymap_mod_get_index(keymap, modifierNames[index])
                if (nativeIndex in 0..31) depressed = depressed or (1 shl nativeIndex)
            }
        }
        val state = wlr_keyboard.xkb_state(handle)
        C.xkb_state_update_mask(state, depressed, 0, 0, 0, 0, layout)
        val modifiers = wlr_keyboard.modifiers(handle)
        wlr_keyboard_modifiers.depressed(modifiers, depressed)
        wlr_keyboard_modifiers.latched(modifiers, 0)
        wlr_keyboard_modifiers.locked(modifiers, 0)
        wlr_keyboard_modifiers.group(modifiers, layout)
        C.wlr_seat_set_keyboard(backend.seat.handle, handle)
        C.wlr_seat_keyboard_notify_modifiers(backend.seat.handle, modifiers)
        updateKey(mapping.code, key.pressed, key.timeMillis.toInt())
        C.wlr_seat_keyboard_notify_key(backend.seat.handle, key.timeMillis.toInt(), mapping.code,
            if (key.pressed) C.WL_KEYBOARD_KEY_STATE_PRESSED() else C.WL_KEYBOARD_KEY_STATE_RELEASED())
        if (physicalKeyboard != null && physicalKeyboard.address() != handle.address()) {
            C.wlr_seat_set_keyboard(backend.seat.handle, physicalKeyboard)
            C.wlr_seat_keyboard_notify_modifiers(backend.seat.handle, wlr_keyboard.modifiers(physicalKeyboard))
        }
        return true
    }

    /** Cancel device-held state without leaking a release into a later focus. */
    fun cancel() {
        val sameFocus = heldFocus != null && heldFocus == backend.seat.state.value.keyboardFocusedSurfaceId
        for (code in heldCodes) {
            if (sameFocus) {
                // Bypass a newly installed grab: the original focused client owns this tail.
                C.wlr_seat_keyboard_send_key(backend.seat.handle, 0, code, C.WL_KEYBOARD_KEY_STATE_RELEASED())
            }
            updateKey(code, false, 0)
        }
        held.clear()
        heldCodes.clear()
        heldFocus = null
        C.xkb_state_update_mask(wlr_keyboard.xkb_state(handle), 0, 0, 0, 0, 0, 0)
    }

    private fun updateKey(code: Int, pressed: Boolean, time: Int) {
        wlr_keyboard_key_event.time_msec(event, time)
        wlr_keyboard_key_event.keycode(event, code)
        wlr_keyboard_key_event.update_state(event, false)
        wlr_keyboard_key_event.state(event,
            if (pressed) C.WL_KEYBOARD_KEY_STATE_PRESSED() else C.WL_KEYBOARD_KEY_STATE_RELEASED())
        C.wlr_keyboard_notify_key(handle, event)
    }

    fun repeats(symbol: Int): Boolean {
        val keymap = wlr_keyboard.keymap(handle)
        val mapping = mapping(keymap, 0, symbol)
        return mapping.code >= 0 && C.xkb_keymap_key_repeats(keymap, mapping.code + 8) != 0
    }

    private fun mapping(keymap: MemorySegment, layout: Int, symbol: Int): Mapping {
        val key = (layout.toLong() shl 32) or symbol.toUInt().toLong()
        return mappings.getOrPut(key) { findMapping(keymap, layout, symbol) ?: Missing }
    }

    private fun findMapping(keymap: MemorySegment, layout: Int, symbol: Int): Mapping? {
        for (code in C.xkb_keymap_min_keycode(keymap)..C.xkb_keymap_max_keycode(keymap)) {
            val levels = C.xkb_keymap_num_levels_for_key(keymap, code, layout)
            for (level in 0 until levels) {
                val count = C.xkb_keymap_key_get_syms_by_level(keymap, code, layout, level, syms)
                if (count <= 0) continue
                val values = syms.get(ValueLayout.ADDRESS, 0).reinterpret(count.toLong() * 4)
                for (index in 0 until count) {
                    if (values.getAtIndex(ValueLayout.JAVA_INT, index.toLong()) != symbol) continue
                    val maskCount = C.xkb_keymap_key_get_mods_for_level(keymap, code, layout, level, masks, 64)
                    if (level != 0 && maskCount == 0L) continue
                    return Mapping(code - 8, if (maskCount == 0L) 0 else masks.get(ValueLayout.JAVA_INT, 0))
                }
            }
        }
        return null
    }

    override fun close() {
        if (closed) return
        cancel()
        closed = true
        C.wlr_keyboard_finish(handle)
        arena.close()
    }

    private data class Mapping(val code: Int, val modifiers: Int)
    private companion object { val Missing = Mapping(-1, 0) }
}
