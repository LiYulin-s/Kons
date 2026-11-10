package uk.yurin.kons.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import uk.yurin.kons.wallpaper.wallpaper
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.wallpaper.WallpaperSpec
import uk.yurin.kons.shell.appearance.Aurora
import uk.yurin.kons.shell.appearance.Dusk
import uk.yurin.kons.shell.appearance.Ember
import uk.yurin.kons.shell.appearance.Forest
import uk.yurin.kons.shell.appearance.KonsTheme
import uk.yurin.kons.shell.appearance.LocalMonetSeed
import uk.yurin.kons.shell.appearance.Presets
import uk.yurin.kons.shell.appearance.Wallpaper
import uk.yurin.kons.shell.appearance.WallpaperContent
import uk.yurin.kons.shell.appearance.WallpaperKind
import uk.yurin.kons.shell.appearance.WallpaperRenderer
import uk.yurin.kons.shell.settings.SettingsState

/**
 * Test-only wallpaper: paints its state as a solid color, reports it through the
 * public callback, and provides a real Configurator choosing Mint or Rose.
 */
internal object ColorSerializer : KSerializer<Color> {
    override val descriptor = PrimitiveSerialDescriptor("Color", PrimitiveKind.LONG)
    override fun serialize(encoder: Encoder, value: Color) = encoder.encodeLong(value.value.toLong())
    override fun deserialize(decoder: Decoder): Color = Color(decoder.decodeLong().toULong())
}

internal object SolidTestWallpaper {
    val Mint = Color(0xFF00C853)
    val Rose = Color(0xFFD81B60)

    operator fun invoke(
        label: String = "Solid",
        autoReport: Boolean = true,
    ): WallpaperSpec<Color> = wallpaper(
        id = "solid",
        label = label,
        serializer = ColorSerializer,
        defaultPreferences = { Mint },
    ) {
        content { state, onThemeColor, modifier ->
            Box(modifier.background(state))
            if (autoReport) LaunchedEffect(state, onThemeColor) { onThemeColor(state) }
        }
        configurator { state, onSet, modifier ->
            Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = state == Mint, onClick = { onSet(Mint) }, label = { Text("Mint") })
                FilterChip(selected = state == Rose, onClick = { onSet(Rose) }, label = { Text("Rose") })
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
class WallpaperTest {
    private var time = 0L
    private val scope = CoroutineScope(SceneDispatcher + Job())
    private val shell = TestShellScope(scope)

    @AfterEach
    fun resetClock() {
        scope.cancel()
        SceneDispatcher.reset()
    }

    private fun ImageComposeScene.frame(deltaMs: Long = 16L) {
        time += deltaMs
        SceneDispatcher.advanceTo(time)
        render(time * 1_000_000).close()
    }

    private fun ImageComposeScene.click(at: Offset) {
        time += 10
        sendPointerEvent(
            PointerEventType.Press,
            at,
            timeMillis = time,
            buttons = PointerButtons(isPrimaryPressed = true),
            button = PointerButton.Primary,
        )
        frame()
        sendPointerEvent(
            PointerEventType.Release,
            at,
            timeMillis = time,
            buttons = PointerButtons(),
            button = PointerButton.Primary,
        )
        frame()
    }

    private fun findText(node: SemanticsNode, text: String): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true) return node
        return node.children.firstNotNullOfOrNull { findText(it, text) }
    }

    private fun ImageComposeScene.awaitCondition(label: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (true) {
            frame()
            if (condition()) return
            check(System.nanoTime() < deadline) { "Timed out waiting for $label" }
            Thread.sleep(5)
        }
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
    fun pluggableWallpaperRendersItsStateWithTheme() {
        val wallpaper = SolidTestWallpaper()
        val theme = SettingsState(darkTheme = false)
        val scene = ImageComposeScene(200, 120) {
            CompositionLocalProvider(LocalShellScope provides shell) {
                KonsTheme(wallpaper, SolidTestWallpaper.Mint, theme) { onThemeColor ->
                    WallpaperContent(wallpaper, SolidTestWallpaper.Mint, darkTheme = false, onThemeColor = onThemeColor)
                }
            }
        }
        try {
            val snapshot = scene.render(0)
            try {
                val pixels = snapshot.toComposeImageBitmap().toPixelMap()
                assertTrue(pixels[100, 60].green > pixels[100, 60].red)
            } finally {
                snapshot.close()
            }
        } finally {
            scene.close()
        }
    }

    @Test
    fun configuratorStateChangeRepaintsAndUpdatesTheme() {
        val wallpaper = SolidTestWallpaper()
        var color by mutableStateOf(SolidTestWallpaper.Mint)
        var observedSeed = Color.Unspecified
        val scene = ImageComposeScene(400, 420) {
            CompositionLocalProvider(LocalShellScope provides shell) {
                KonsTheme(wallpaper, color, SettingsState(darkTheme = false, dynamicColor = true)) { onThemeColor ->
                    Column(Modifier.fillMaxSize()) {
                        wallpaper.Configurator(color, onSet = { color = it }, modifier = Modifier.size(330.dp, 64.dp))
                        WallpaperContent(wallpaper, color, darkTheme = false, onThemeColor = onThemeColor, modifier = Modifier.size(330.dp, 330.dp))
                    }
                    observedSeed = LocalMonetSeed.current
                }
            }
        }
        try {
            scene.frame()
            scene.awaitCondition("mint report") { observedSeed == SolidTestWallpaper.Mint }
            val rose = assertNotNull(
                scene.semanticsOwners.firstNotNullOfOrNull { findText(it.rootSemanticsNode, "Rose") },
            )
            scene.click(rose.boundsInRoot.center)
            assertEquals(SolidTestWallpaper.Rose, color)
            scene.awaitCondition("rose report") { observedSeed == SolidTestWallpaper.Rose }
        } finally {
            scene.close()
        }
    }
}
