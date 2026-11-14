package uk.yurin.kons.shell

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import com.materialkolor.material3.dynamicColorScheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import uk.yurin.kons.shell.appearance.FallbackSeed
import uk.yurin.kons.shell.appearance.KonsTheme
import uk.yurin.kons.shell.appearance.LocalMonetSeed
import uk.yurin.kons.shell.appearance.Wallpaper
import uk.yurin.kons.shell.appearance.WallpaperContent
import uk.yurin.kons.shell.appearance.WallpaperKind
import uk.yurin.kons.shell.appearance.WallpaperPreferences
import uk.yurin.kons.shell.settings.SettingsState
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class ThemeTest {
    private val scope = CoroutineScope(SceneDispatcher + SupervisorJob())

    @AfterEach
    fun resetClock() {
        scope.cancel()
        SceneDispatcher.reset()
    }

    @Test
    fun differentSeedsProduceDifferentPrimaries() {
        val first = dynamicColorScheme(seedColor = Color(0xFF4C6B8A), isDark = false)
        val second = dynamicColorScheme(seedColor = Color(0xFFB3261E), isDark = false)
        assertNotEquals(first.primary, second.primary)
    }

    @Test
    fun reportedColorDrivesThemeAndHonorsFallback() {
        var theme by mutableStateOf(SettingsState(darkTheme = true, dynamicColor = true))
        var color by mutableStateOf(SolidTestWallpaper.Mint)
        val wallpaper = SolidTestWallpaper()
        var observedPrimary = Color.Unspecified
        var observedSeed = Color.Unspecified
        val scene = testShellScene(100, 100, TestShellScope(scope)) {
            KonsTheme(wallpaper, color, theme) { onThemeColor ->
                WallpaperContent(wallpaper, color, darkTheme = true, onThemeColor = onThemeColor)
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
                check(System.nanoTime() < deadline) { "Timed out waiting for $label (seed=$observedSeed)" }
                Thread.sleep(5)
            }
        }
        try {
            frame()
            awaitCondition("Mint report") { observedSeed == SolidTestWallpaper.Mint }
            val mintPrimary = observedPrimary

            color = SolidTestWallpaper.Rose
            frame()
            awaitCondition("Rose report") { observedSeed == SolidTestWallpaper.Rose }
            // DynamicMaterialTheme animates scheme changes; observe frames until
            // the shown primary leaves the previous scheme.
            awaitCondition("Rose scheme") { observedPrimary != mintPrimary }
            assertNotEquals(mintPrimary, observedPrimary)

            theme = theme.copy(dynamicColor = false)
            frame()
            assertEquals(FallbackSeed, observedSeed)
        } finally {
            scene.close()
        }
    }

    @Test
    fun repeatedReportsUpdateThemeAndAnOldBindingCannotOverwriteIt() {
        var wallpaper by mutableStateOf<uk.yurin.kons.wallpaper.WallpaperSpec<Color>>(
            SolidTestWallpaper(autoReport = true),
        )
        val color = SolidTestWallpaper.Mint
        val theme = SettingsState(darkTheme = true, dynamicColor = true)
        var latestReport: ((Color) -> Unit)? = null
        var observedPrimary = Color.Unspecified
        var observedSeed = Color.Unspecified
        val scene = testShellScene(100, 100, TestShellScope(scope)) {
            KonsTheme(wallpaper, color, theme) { onThemeColor ->
                WallpaperContent(wallpaper, color, darkTheme = true, onThemeColor = onThemeColor)
                latestReport = onThemeColor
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
                check(System.nanoTime() < deadline) { "Timed out waiting for $label (seed=$observedSeed)" }
                Thread.sleep(5)
            }
        }
        try {
            frame()
            awaitCondition("initial report") { observedSeed == SolidTestWallpaper.Mint }
            val oldReport = assertNotNull(latestReport)
            val mintPrimary = observedPrimary

            // The same instance and state may report new colors repeatedly.
            oldReport(SolidTestWallpaper.Rose)
            frame()
            awaitCondition("Rose report") { observedSeed == SolidTestWallpaper.Rose }
            awaitCondition("Rose scheme") { observedPrimary != mintPrimary }
            val rosePrimary = observedPrimary

            oldReport(SolidTestWallpaper.Mint)
            frame()
            awaitCondition("Mint report again") { observedSeed == SolidTestWallpaper.Mint }
            awaitCondition("Mint scheme again") { observedPrimary != rosePrimary }

            // A new binding starts fresh; a late callback from the previous one
            // must not write into the current theme.
            wallpaper = SolidTestWallpaper(autoReport = false)
            frame()
            awaitCondition("fresh binding") { observedSeed == FallbackSeed }
            val newReport = assertNotNull(latestReport)
            newReport(SolidTestWallpaper.Rose)
            frame()
            awaitCondition("new binding report") { observedSeed == SolidTestWallpaper.Rose }

            oldReport(SolidTestWallpaper.Mint)
            frame()
            frame()
            assertEquals(SolidTestWallpaper.Rose, observedSeed)
        } finally {
            scene.close()
        }
    }

    @Test
    fun changingMeshWallpaperUpdatesTheEffectiveSeedAndAnimatedTheme() {
        var theme by mutableStateOf(SettingsState(darkTheme = true, dynamicColor = true))
        var kind by mutableStateOf(WallpaperPreferences())
        var observedPrimary = Color.Unspecified
        var observedSeed = Color.Unspecified
        val scene = testShellScene(100, 100, TestShellScope(scope)) {
            KonsTheme(Wallpaper, kind, theme) { onThemeColor ->
                WallpaperContent(Wallpaper, kind, darkTheme = true, onThemeColor = onThemeColor)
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

            kind = WallpaperPreferences(WallpaperKind.Ember)
            frame()
            awaitCondition("Ember extraction") { observedSeed != auroraSeed }
            assertNotEquals(auroraSeed, observedSeed)
            awaitCondition("Ember animated theme") { observedPrimary != auroraPrimary }
            assertNotEquals(auroraPrimary, observedPrimary)

            theme = theme.copy(dynamicColor = false)
            awaitCondition("fallback seed") { observedSeed == FallbackSeed }
            assertTrue(observedSeed == FallbackSeed)
        } finally {
            scene.close()
        }
    }
}
