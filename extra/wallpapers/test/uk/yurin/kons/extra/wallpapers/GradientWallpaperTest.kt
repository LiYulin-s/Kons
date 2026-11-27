package uk.yurin.kons.extra.wallpapers

import kotlin.test.assertEquals
import org.junit.jupiter.api.Test

class GradientWallpaperTest {
    @Test
    fun normalizesAngleWithin360Degrees() {
        assertEquals(0f, GradientStudioPreferences(angleDegrees = 360f).normalized().angleDegrees)
        assertEquals(315f, GradientStudioPreferences(angleDegrees = -45f).normalized().angleDegrees)
        assertEquals("extra.gradient", GradientStudioWallpaperSpec.id)
    }
}
