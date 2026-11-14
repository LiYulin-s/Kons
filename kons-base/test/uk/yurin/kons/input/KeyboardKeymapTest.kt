package uk.yurin.kons.input

import androidx.compose.ui.input.key.Key
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import org.junit.jupiter.api.Test
import uk.yurin.kons.runtime.KeyBindings
import uk.yurin.wlroots.ffm.allocateCString
import uk.yurin.wlroots.ffm.isNullAddress
import uk.yurin.wlroots.ffm.generated.WlrootsNative as C
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class KeyboardKeymapTest {
    @Test
    fun absentKeyboardDoesNotResolveOrCompileAFallbackKeymap() {
        assertNull(resolveKeymapKeysym(MemorySegment.NULL, 0, "a"))
        assertNull(KeyBindings().resolveKeysym("a"))
    }

    @Test
    fun publicResolverUsesRealCurrentLayoutLevelZeroInsteadOfPhysicalUsPositions() {
        val context = C.xkb_context_new(0)
        assertFalse(context.isNullAddress(), "xkb_context_new failed")
        try {
            Arena.ofConfined().use { arena ->
                // AC01 is the US A position, deliberately mapped to b/c instead. F12 occupies
                // the final declared keycode so the resolver must include both keymap bounds.
                val source = """
                    xkb_keymap {
                        xkb_keycodes "test" {
                            minimum = 8;
                            maximum = 255;
                            <AC01> = 38;
                            <FK12> = 255;
                        };
                        xkb_types "test" {
                            type "ONE_LEVEL" {
                                modifiers = None;
                                map[None] = Level1;
                            };
                            type "TWO_LEVEL" {
                                modifiers = Shift;
                                map[None] = Level1;
                                map[Shift] = Level2;
                            };
                        };
                        xkb_compatibility "test" {};
                        xkb_symbols "test" {
                            key <AC01> {
                                type[Group1] = "TWO_LEVEL",
                                symbols[Group1] = [ b, B ],
                                type[Group2] = "TWO_LEVEL",
                                symbols[Group2] = [ c, C ]
                            };
                            key <FK12> {
                                type[Group1] = "ONE_LEVEL",
                                symbols[Group1] = [ F12 ],
                                type[Group2] = "ONE_LEVEL",
                                symbols[Group2] = [ F12 ]
                            };
                        };
                    };
                """.trimIndent()
                val keymap = C.xkb_keymap_new_from_string(context, arena.allocateCString(source), 1, 0)
                assertFalse(keymap.isNullAddress(), "native test keymap did not compile")
                try {
                    var layout = 0
                    var available = true
                    val bindings = KeyBindings(
                        assertThread = {},
                        timestampMillis = { 0uL },
                        keysymResolver = { name ->
                            resolveKeymapKeysym(if (available) keymap else MemorySegment.NULL, layout, name)
                        },
                    )
                    try {
                        assertEquals(Key.B, bindings.resolveKeysym("b"))
                        assertNull(bindings.resolveKeysym("a"))
                        assertNull(bindings.resolveKeysym("B"), "shifted levels are not level-zero keys")
                        assertEquals(Key.F12, bindings.resolveKeysym("F12"))
                        assertNull(bindings.resolveKeysym("not_a_keysym"))
                        assertNull(bindings.resolveKeysym("b\u0000c"))
                        layout = 1
                        assertEquals(Key.C, bindings.resolveKeysym("c"))
                        assertNull(bindings.resolveKeysym("b"))
                        assertEquals(Key.F12, bindings.resolveKeysym("F12"))
                        available = false
                        assertNull(bindings.resolveKeysym("c"))
                    } finally {
                        bindings.close()
                    }
                } finally {
                    C.xkb_keymap_unref(keymap)
                }
            }
        } finally {
            C.xkb_context_unref(context)
        }
    }
}
