package uk.yurin.kons.keybind

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type

/**
 * Immutable key+modifier lookup table. Construction snapshots [bindings], so a
 * later caller-side edit cannot change matching; [match] parses no string and
 * rebuilds no collection, and accepts a key-down whose four modifiers equal the
 * chord exactly.
 */
class KeyBindingTable<A : Any>(bindings: Map<KeyChord, A>) {
    private class Match<A>(val modifiers: Int, val action: A)

    private val byKey: Map<Key, List<Match<A>>> = buildMap<Key, MutableList<Match<A>>> {
        for ((chord, action) in bindings) {
            getOrPut(chord.key.key) { ArrayList() }.add(Match(chord.modifiers, action))
        }
    }

    fun match(event: KeyEvent): A? {
        if (event.type != KeyEventType.KeyDown) return null
        val matches = byKey[event.key] ?: return null
        var modifiers = 0
        if (event.isCtrlPressed) modifiers = modifiers or KeyModifiers.Ctrl
        if (event.isAltPressed) modifiers = modifiers or KeyModifiers.Alt
        if (event.isMetaPressed) modifiers = modifiers or KeyModifiers.Super
        if (event.isShiftPressed) modifiers = modifiers or KeyModifiers.Shift
        for (match in matches) {
            if (match.modifiers == modifiers) return match.action
        }
        return null
    }
}
