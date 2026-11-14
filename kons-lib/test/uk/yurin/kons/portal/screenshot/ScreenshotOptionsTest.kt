package uk.yurin.kons.portal.screenshot

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.junit.jupiter.api.Test
import uk.yurin.kons.dbus.DbusFailure

class ScreenshotOptionsTest {
    @Test
    fun omittedTargetPreservesDesktopAndAllHintsHaveExplicitDefaults() {
        val defaults = decodeScreenshotOptions(emptyMap())
        assertNull(defaults.target)
        assertFalse(defaults.interactive)
        assertTrue(defaults.modalHint)
        assertFalse(defaults.permissionStoreChecked)
        assertEquals(ScreenshotParameters(interactive = true, modalHint = false, permissionStoreChecked = true),
            decodeScreenshotOptions(mapOf("interactive" to Variant(true), "modal" to Variant(false), "permission_store_checked" to Variant(true))))
    }

    @Test
    fun targetAcceptsIndividualAdvertisedValuesButNeverZeroUnknownOrCombinedBits() {
        for (target in ScreenshotTarget.entries) {
            assertEquals(target, decodeScreenshotOptions(mapOf("target" to Variant(UInt32(target.wireValue.toLong())))).target)
        }
        for (value in listOf(0L, 3L, 5L, 6L, 7L, 9L, 10L, 12L, 15L, 16L, 0xffffffffL)) {
            invalid { decodeScreenshotOptions(mapOf("target" to Variant(UInt32(value)))) }
        }
    }

    @Test
    fun knownOptionsNeverCoerceStringsSignedNumbersOrOtherWireTypes() {
        for (name in listOf("interactive", "modal", "permission_store_checked")) {
            for (wrong in listOf(Variant("true"), Variant(1), Variant(UInt32(1)))) {
                invalid { decodeScreenshotOptions(mapOf(name to wrong)) }
            }
        }
        for (wrong in listOf(Variant("1"), Variant(1), Variant(true), Variant(1L))) {
            invalid { decodeScreenshotOptions(mapOf("target" to wrong)) }
        }
    }

    @Test
    fun extensionsCannotTurnIntoASecondTargetOrGrant() {
        val decoded = decodeScreenshotOptions(mapOf(
            "future-extension" to Variant("application data"),
            "target" to Variant(UInt32(4)),
        ))
        assertEquals(ScreenshotTarget.Area, decoded.target)
        assertFalse(decoded.permissionStoreChecked)
    }

    private fun invalid(operation: () -> Unit) {
        val failure = assertFailsWith<DbusFailure> { operation() }
        assertEquals("org.freedesktop.portal.Error.InvalidArgument", failure.name)
    }
}
