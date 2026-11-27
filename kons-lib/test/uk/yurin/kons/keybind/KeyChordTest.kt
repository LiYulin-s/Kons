package uk.yurin.kons.keybind

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.jupiter.api.Test

@OptIn(InternalComposeUiApi::class)
class KeyChordTest {
    private fun event(
        key: Key,
        type: KeyEventType = KeyEventType.KeyDown,
        ctrl: Boolean = false,
        alt: Boolean = false,
        superKey: Boolean = false,
        shift: Boolean = false,
    ) = KeyEvent(
        key = key,
        type = type,
        isCtrlPressed = ctrl,
        isAltPressed = alt,
        isMetaPressed = superKey,
        isShiftPressed = shift,
    )

    @Test
    fun modifiersMustMatchExactly() {
        val table = KeyBindingTable(
            mapOf(KeyChord(BindingKey.F11, KeyModifiers.Super or KeyModifiers.Shift) to "toggle"),
        )
        assertEquals("toggle", table.match(event(Key.F11, superKey = true, shift = true)))
        assertNull(table.match(event(Key.F11, superKey = true)))
        assertNull(table.match(event(Key.F11, ctrl = true, superKey = true, shift = true)))
        assertNull(table.match(event(Key.F11, alt = true, shift = true)))
        assertNull(table.match(event(Key.F11, superKey = true, shift = true, type = KeyEventType.KeyUp)))
    }

    @Test
    fun ctrlAndPlainKeysAreValidCustomBindings() {
        val table = KeyBindingTable(
            mapOf(
                KeyChord(BindingKey.R, KeyModifiers.Ctrl) to "reload",
                KeyChord(BindingKey.F12) to "bare",
            ),
        )
        assertEquals("reload", table.match(event(Key.R, ctrl = true)))
        assertNull(table.match(event(Key.R)))
        assertEquals("bare", table.match(event(Key.F12)))
        assertNull(table.match(event(Key.F12, shift = true)))
    }

    @Test
    fun unknownAndUnboundKeysDoNotMatch() {
        val table = KeyBindingTable(mapOf(KeyChord(BindingKey.A) to "a"))
        assertNull(table.match(event(Key.B)))
        assertNull(table.match(event(Key.Unknown)))
    }

    @Test
    fun invalidModifierBitsAreRejected() {
        val failures = runCatching { KeyChord(BindingKey.A, 16) }.isFailure
        assertEquals(true, failures)
    }

    @Test
    fun typedKeycapChordsMapModifiersAndSpecialKeysExhaustively() {
        val chord = KeyChord(
            BindingKey.DirectionLeft,
            KeyModifiers.Ctrl or KeyModifiers.Super or KeyModifiers.Alt or KeyModifiers.Shift,
        ).toKeycapChord()
        assertEquals(
            KeycapChord(
                listOf(
                    Keycap.Special(SpecialKey.Ctrl),
                    Keycap.Special(SpecialKey.Super),
                    Keycap.Special(SpecialKey.Alt),
                    Keycap.Special(SpecialKey.Shift),
                    Keycap.Special(SpecialKey.ArrowLeft),
                ),
            ),
            chord,
        )
        assertEquals("Ctrl+Super+Alt+Shift+←", chord.shortLabel())
        assertEquals("Ctrl + Super + Alt + Shift + Left arrow", chord.spokenLabel())
        assertEquals(Keycap.Special(SpecialKey.Escape), BindingKey.Escape.toKeycap())
        assertEquals(Keycap.Special(SpecialKey.Space), BindingKey.Spacebar.toKeycap())
        assertEquals(Keycap.Literal("F10"), BindingKey.F10.toKeycap())
        assertEquals("Super+F10", KeyChord(BindingKey.F10, KeyModifiers.Super).shortLabel())
    }
}
