package uk.yurin.kons.display

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import uk.yurin.kons.scope.DisplayEffects

class DisplayEffectsHostTest {
    @Test
    fun brightnessIsClampedAndNightLightIsSharedWithinTheSession() {
        val host = DisplayEffectsHost()
        val controls: DisplayEffects = host
        val commands: DisplayEffects = host
        assertEquals(1f, controls.brightness)
        assertFalse(controls.nightLight)

        controls.setBrightness(0.6f)
        assertEquals(0.6f, commands.brightness)
        commands.setBrightness(commands.brightness - 0.05f)
        assertEquals(0.55f, controls.brightness, 0.0001f)
        commands.setNightLight(true)
        assertTrue(controls.nightLight)
        controls.setNightLight(false)
        assertFalse(commands.nightLight)

        controls.setBrightness(-1f)
        assertEquals(0.35f, commands.brightness)
        commands.setBrightness(2f)
        assertEquals(1f, controls.brightness)
    }

    @Test
    fun newSessionDoesNotRestorePreviousDisplayEffects() {
        val previous = DisplayEffectsHost()
        previous.setBrightness(0.4f)
        previous.setNightLight(true)

        val next = DisplayEffectsHost()
        assertEquals(1f, next.brightness)
        assertFalse(next.nightLight)
        assertEquals(0.4f, previous.brightness)
        assertTrue(previous.nightLight)
    }
}
