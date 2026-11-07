package uk.yurin.kons.shell

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.Color
import com.materialkolor.material3.dynamicColorScheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class ThemeTest {
    @AfterEach
    fun resetClock() {
        SceneDispatcher.reset()
    }

    @Test
    fun differentSeedsProduceDifferentPrimaries() {
        val first = dynamicColorScheme(seedColor = Color(0xFF4C6B8A), isDark = false)
        val second = dynamicColorScheme(seedColor = Color(0xFFB3261E), isDark = false)
        assertNotEquals(first.primary, second.primary)
    }

    @Test
    fun customWallpaperSeedHintDrivesThemeAndHonorsFallback() {
        val settings = ShellSettings().apply {
            darkTheme = true
            dynamicColor = true
        }
        val mint = Wallpaper.Custom("Mint", seedHint = Color(0xFF00C853)) {}
        var wallpaper by mutableStateOf<Wallpaper>(mint)
        var observedPrimary = Color.Unspecified
        var observedSeed = Color.Unspecified
        val scene = ImageComposeScene(100, 100) {
            KonsTheme(wallpaper, settings) {
                observedPrimary = MaterialTheme.colorScheme.primary
                observedSeed = LocalMonetSeed.current
            }
        }
        var clock = 0L
        fun frame() {
            scene.render(clock).close()
            clock += 16_000_000
        }
        fun awaitCondition(label: String, condition: () -> Boolean) {
            val deadline = System.nanoTime() + 10_000_000_000L
            while (true) {
                frame()
                if (condition()) return
                check(System.nanoTime() < deadline) { "Timed out waiting for $label (primary=$observedPrimary)" }
            }
        }
        try {
            frame()
            assertEquals(Color(0xFF00C853), observedSeed)
            val mintPrimary = observedPrimary

            wallpaper = Wallpaper.Custom("Rose", seedHint = Color(0xFFD81B60)) {}
            frame()
            assertEquals(Color(0xFFD81B60), observedSeed)
            // DynamicMaterialTheme animates scheme changes; observe frames until
            // the shown primary leaves the previous scheme.
            awaitCondition("Rose scheme") { observedPrimary != mintPrimary }
            assertNotEquals(mintPrimary, observedPrimary)

            settings.dynamicColor = false
            frame()
            assertEquals(FallbackSeed, observedSeed)
        } finally {
            scene.close()
        }
    }

    @Test
    fun meshWallpapersProduceDistinctExtractedMonetSeeds() {
        val settings = ShellSettings().apply {
            darkTheme = true
            dynamicColor = true
        }
        var wallpaper by mutableStateOf<Wallpaper>(Wallpaper.Aurora)
        var observedPrimary = Color.Unspecified
        var observedSeed = Color.Unspecified
        val scene = ImageComposeScene(100, 100) {
            KonsTheme(wallpaper, settings) {
                observedPrimary = MaterialTheme.colorScheme.primary
                observedSeed = LocalMonetSeed.current
            }
        }
        var clock = 0L
        fun frame() {
            scene.render(clock).close()
            clock += 16_000_000
        }
        // Quantization runs off the compositor dispatcher, so observe frames
        // until the extracted palette replaces the loading placeholder.
        fun awaitCondition(label: String, condition: () -> Boolean) {
            val deadline = System.nanoTime() + 10_000_000_000L
            while (true) {
                frame()
                if (condition()) return
                check(System.nanoTime() < deadline) { "Timed out waiting for $label (seed=$observedSeed)" }
                Thread.sleep(5)
            }
        }
        try {
            frame()
            val auroraPlaceholder = observedSeed
            awaitCondition("Aurora extraction") { observedSeed != auroraPlaceholder }
            val auroraSeed = observedSeed
            val auroraPrimary = observedPrimary

            wallpaper = Wallpaper.Ember
            frame()
            awaitCondition("Ember extraction") { observedSeed != auroraSeed }
            assertNotEquals(auroraSeed, observedSeed)
            assertNotEquals(auroraPrimary, observedPrimary)

            settings.dynamicColor = false
            awaitCondition("fallback seed") { observedSeed == FallbackSeed }
            assertTrue(observedSeed == FallbackSeed)
        } finally {
            scene.close()
        }
    }
}
