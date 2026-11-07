package uk.yurin.kons.shell

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import kotlinx.serialization.Serializable
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Color4f
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.Gradient
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Shader
import org.jetbrains.skia.Surface

@Serializable
internal enum class WallpaperKind(val label: String) {
    Aurora("Aurora"),
    Ember("Ember"),
    Forest("Forest"),
    Dusk("Dusk");

    fun create(): Wallpaper = when (this) {
        Aurora -> Wallpaper.Aurora
        Ember -> Wallpaper.Ember
        Forest -> Wallpaper.Forest
        Dusk -> Wallpaper.Dusk
    }
}

/**
 * Pluggable wallpaper specification parallel to [Layout]. Built-in [Mesh]
 * presets render deterministically via Skia so `kmpalette` can extract Monet
 * palettes off-thread; [Custom] accepts arbitrary `@Composable` content with
 * a declared [seedHint].
 */
@Immutable
internal sealed interface Wallpaper {
    val label: String
    val kind: WallpaperKind

    @Composable
    fun Content(modifier: Modifier = Modifier)

    @Immutable
    data class Mesh(
        override val kind: WallpaperKind,
        val top: Int,
        val bottom: Int,
        val blobA: Int,
        val blobB: Int,
        val accent: Int = 0xFFFFFFFF.toInt(),
    ) : Wallpaper {
        override val label: String get() = kind.label

        @Composable
        override fun Content(modifier: Modifier) {
            val bitmap = rememberWallpaperBitmap(this)
            Image(
                bitmap,
                contentDescription = null,
                modifier = modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        }
    }

    @Immutable
    data class Custom(
        override val label: String = "Custom",
        val seedHint: Color = Color(0xFF4C6B8A),
        val content: @Composable (Modifier) -> Unit,
    ) : Wallpaper {
        override val kind: WallpaperKind get() = WallpaperKind.Aurora

        @Composable
        override fun Content(modifier: Modifier) {
            content(modifier)
        }
    }

    companion object {
        val Aurora = Mesh(
            kind = WallpaperKind.Aurora,
            top = 0xFF0B1E3A.toInt(),
            bottom = 0xFF274B6D.toInt(),
            blobA = 0xFF4FC3F7.toInt(),
            blobB = 0xFF7E57C2.toInt(),
        )
        val Ember = Mesh(
            kind = WallpaperKind.Ember,
            top = 0xFF2B0F12.toInt(),
            bottom = 0xFF6D2E2A.toInt(),
            blobA = 0xFFFF8A65.toInt(),
            blobB = 0xFFFFC107.toInt(),
        )
        val Forest = Mesh(
            kind = WallpaperKind.Forest,
            top = 0xFF0A2218.toInt(),
            bottom = 0xFF1E4D3B.toInt(),
            blobA = 0xFF66BB6A.toInt(),
            blobB = 0xFF26A69A.toInt(),
        )
        val Dusk = Mesh(
            kind = WallpaperKind.Dusk,
            top = 0xFF1A102B.toInt(),
            bottom = 0xFF4A255A.toInt(),
            blobA = 0xFFEC407A.toInt(),
            blobB = 0xFFAB47BC.toInt(),
        )
        val Presets: List<Mesh> = listOf(Aurora, Ember, Forest, Dusk)
    }
}

internal object WallpaperRenderer {
    private const val Width = 1600
    private const val Height = 1000

    /** Deterministic 1600x1000 collage; no bundled assets. */
    fun render(spec: Wallpaper.Mesh): ImageBitmap {
        val surface = Surface.makeRasterN32Premul(Width, Height)
        try {
            val canvas = surface.canvas
            drawBackground(canvas, spec)
            drawBlob(canvas, 0.25f * Width, 0.30f * Height, 0.55f * Width, Color4f(spec.blobA), 0.40f)
            drawBlob(canvas, 0.82f * Width, 0.72f * Height, 0.45f * Width, Color4f(spec.blobB), 0.33f)
            drawBlob(canvas, 0.60f * Width, 0.05f * Height, 0.35f * Width, Color4f(spec.accent), 0.13f)
            drawVignette(canvas)
            return surface.makeImageSnapshot().toComposeImageBitmap()
        } finally {
            surface.close()
        }
    }

    fun render(kind: WallpaperKind): ImageBitmap = render(kind.create() as Wallpaper.Mesh)

    private fun drawBackground(canvas: Canvas, spec: Wallpaper.Mesh) {
        val gradient = Gradient(
            Gradient.Colors(
                arrayOf(Color4f(spec.top), Color4f(spec.bottom)),
                tileMode = FilterTileMode.CLAMP,
            ),
        )
        val shader = Shader.makeLinearGradient(0f, 0f, 0f, Height.toFloat(), gradient)
        try {
            Paint().use { paint ->
                paint.shader = shader
                canvas.drawPaint(paint)
            }
        } finally {
            shader.close()
        }
    }

    private fun drawBlob(canvas: Canvas, centerX: Float, centerY: Float, radius: Float, color: Color4f, alpha: Float) {
        val gradient = Gradient(
            Gradient.Colors(
                arrayOf(color.withA(alpha), color.withA(0f)),
                tileMode = FilterTileMode.CLAMP,
            ),
        )
        val shader = Shader.makeRadialGradient(centerX, centerY, radius, gradient)
        try {
            Paint().use { paint ->
                paint.shader = shader
                paint.isAntiAlias = true
                canvas.drawCircle(centerX, centerY, radius, paint)
            }
        } finally {
            shader.close()
        }
    }

    private fun drawVignette(canvas: Canvas) {
        val top = 0.65f * Height
        val gradient = Gradient(
            Gradient.Colors(
                arrayOf(Color4f(0x00000000), Color4f(0x33000000)),
                tileMode = FilterTileMode.CLAMP,
            ),
        )
        val shader = Shader.makeLinearGradient(0f, top, 0f, Height.toFloat(), gradient)
        try {
            Paint().use { paint ->
                paint.shader = shader
                canvas.drawRect(0f, top, Width.toFloat(), Height.toFloat(), paint)
            }
        } finally {
            shader.close()
        }
    }
}

@Composable
internal fun rememberWallpaperBitmap(spec: Wallpaper.Mesh): ImageBitmap =
    remember(spec) { WallpaperRenderer.render(spec) }

@Composable
internal fun WallpaperContent(
    wallpaper: Wallpaper,
    settings: ShellSettings,
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxSize()) {
        wallpaper.Content(Modifier.fillMaxSize())
        val scrim = if (settings.darkTheme) 0.26f else 0.08f
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = scrim)))
    }
}

@Composable
internal fun BrightnessOverlay(settings: ShellSettings) {
    val alpha = (1f - settings.brightness) * 0.55f
    if (alpha > 0f) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = alpha)))
}

@Composable
internal fun NightLightOverlay(settings: ShellSettings) {
    if (settings.nightLight) {
        Box(Modifier.fillMaxSize().background(Color(0xFFFFB74D).copy(alpha = 0.12f)))
    }
}
