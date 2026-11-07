package uk.yurin.kons.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class WallpaperTest {
    @AfterEach
    fun resetClock() {
        SceneDispatcher.reset()
    }

    @Test
    fun rendersAllPresetsAtTheDocumentedSize() {
        for (preset in Wallpaper.Presets) {
            val bitmap = WallpaperRenderer.render(preset)
            assertEquals(1600, bitmap.width, preset.label)
            assertEquals(1000, bitmap.height, preset.label)
        }
        for (kind in WallpaperKind.entries) {
            val bitmap = WallpaperRenderer.render(kind)
            assertEquals(1600, bitmap.width, kind.label)
            assertEquals(1000, bitmap.height, kind.label)
        }
    }

    @Test
    fun presetsProduceDifferentPixels() {
        val aurora = WallpaperRenderer.render(Wallpaper.Aurora).toPixelMap()
        val ember = WallpaperRenderer.render(Wallpaper.Ember).toPixelMap()
        val forest = WallpaperRenderer.render(Wallpaper.Forest).toPixelMap()
        val dusk = WallpaperRenderer.render(Wallpaper.Dusk).toPixelMap()
        assertNotEquals(aurora[800, 500], ember[800, 500])
        assertNotEquals(ember[800, 500], forest[800, 500])
        assertNotEquals(forest[800, 500], dusk[800, 500])
        assertNotEquals(aurora[160, 40], dusk[160, 40])
    }

    @Test
    fun onePresetIsDeterministic() {
        val first = WallpaperRenderer.render(Wallpaper.Aurora).toPixelMap()
        val second = WallpaperRenderer.render(Wallpaper.Aurora).toPixelMap()
        assertTrue(first.buffer.contentEquals(second.buffer))
        assertEquals(first[800, 500], second[800, 500])
    }

    @Test
    fun pluggableCustomComposableWallpaperRendersWithTheme() {
        var composed = false
        val custom = Wallpaper.Custom(
            label = "SolidMint",
            seedHint = Color(0xFF00C853),
        ) { modifier ->
            composed = true
            Box(modifier.background(Color(0xFF00C853)))
        }
        val settings = ShellSettings().apply {
            darkTheme = false
            wallpaper = custom
        }
        val scene = ImageComposeScene(200, 120) {
            KonsTheme(custom, settings) {
                WallpaperContent(custom, settings)
            }
        }
        try {
            val snapshot = scene.render(0)
            try {
                val pixels = snapshot.toComposeImageBitmap().toPixelMap()
                assertTrue(composed)
                assertTrue(pixels[100, 60].green > pixels[100, 60].red)
            } finally {
                snapshot.close()
            }
        } finally {
            scene.close()
        }
    }
}
