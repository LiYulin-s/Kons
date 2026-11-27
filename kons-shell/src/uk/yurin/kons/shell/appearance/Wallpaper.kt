package uk.yurin.kons.shell.appearance

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.kmpalette.rememberPaletteState
import com.materialkolor.palette.themeColor
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Color4f
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.Gradient
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Shader
import org.jetbrains.skia.Surface
import uk.yurin.kons.wallpaper.WallpaperHost
import uk.yurin.kons.wallpaper.WallpaperSpec
import uk.yurin.kons.wallpaper.wallpaper
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

@kotlinx.serialization.Serializable
internal enum class WallpaperKind(val label: String) {
    Aurora("Aurora"),
    Ember("Ember"),
    Forest("Forest"),
    Dusk("Dusk");

    fun create(): WallpaperMesh = when (this) {
        Aurora -> AuroraMesh
        Ember -> EmberMesh
        Forest -> ForestMesh
        Dusk -> DuskMesh
    }
}

@Immutable
internal data class WallpaperMesh(
    val kind: WallpaperKind,
    val top: Int,
    val bottom: Int,
    val blobA: Int,
    val blobB: Int,
    val accent: Int = 0xFFFFFFFF.toInt(),
) {
    val label: String get() = kind.label
}

internal val AuroraMesh = WallpaperMesh(
    kind = WallpaperKind.Aurora,
    top = 0xFF0B1E3A.toInt(),
    bottom = 0xFF274B6D.toInt(),
    blobA = 0xFF4FC3F7.toInt(),
    blobB = 0xFF7E57C2.toInt(),
)

internal val EmberMesh = WallpaperMesh(
    kind = WallpaperKind.Ember,
    top = 0xFF2B0F12.toInt(),
    bottom = 0xFF6D2E2A.toInt(),
    blobA = 0xFFFF8A65.toInt(),
    blobB = 0xFFFFC107.toInt(),
)

internal val ForestMesh = WallpaperMesh(
    kind = WallpaperKind.Forest,
    top = 0xFF0A2218.toInt(),
    bottom = 0xFF1E4D3B.toInt(),
    blobA = 0xFF66BB6A.toInt(),
    blobB = 0xFF26A69A.toInt(),
)

internal val DuskMesh = WallpaperMesh(
    kind = WallpaperKind.Dusk,
    top = 0xFF1A102B.toInt(),
    bottom = 0xFF4A255A.toInt(),
    blobA = 0xFFEC407A.toInt(),
    blobB = 0xFFAB47BC.toInt(),
)

internal val BuiltInWallpaperPresets: List<WallpaperMesh> = listOf(
    AuroraMesh,
    EmberMesh,
    ForestMesh,
    DuskMesh,
)

internal val WallpaperSpec<WallpaperPreferences>.Aurora: WallpaperMesh get() = AuroraMesh
internal val WallpaperSpec<WallpaperPreferences>.Ember: WallpaperMesh get() = EmberMesh
internal val WallpaperSpec<WallpaperPreferences>.Forest: WallpaperMesh get() = ForestMesh
internal val WallpaperSpec<WallpaperPreferences>.Dusk: WallpaperMesh get() = DuskMesh
internal val WallpaperSpec<WallpaperPreferences>.Presets: List<WallpaperMesh> get() = BuiltInWallpaperPresets

/**
 * Built-in wallpaper component defined via the [wallpaper] DSL: deterministic
 * Skia [WallpaperMesh] presets whose colors `kmpalette` extracts off the
 * compositor thread.
 */
internal val Wallpaper: WallpaperSpec<WallpaperPreferences> = wallpaper(
    id = "mesh",
    label = "Wallpaper",
    serializer = WallpaperPreferencesSerializer,
    defaultPreferences = { WallpaperPreferences() },
) {
    content { state, onThemeColor, modifier ->
        WallpaperPicture(state, onThemeColor, modifier)
    }

    configurator { state, onSet, modifier ->
        Column(
            modifier.selectableGroup(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (state.imagePath != null) {
                Text(state.label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("wallpaper-image-name"))
                TextButton(
                    onClick = { onSet(state.copy(imagePath = null)) },
                    modifier = Modifier.testTag("wallpaper-restore-preset"),
                ) { Text("Restore preset") }
            }
            BuiltInWallpaperPresets.chunked(2).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { preset ->
                        WallpaperPresetCard(
                            preset = preset,
                            selected = state.imagePath == null && state.preset == preset.kind,
                            onClick = { onSet(WallpaperPreferences(preset.kind)) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

/** Only the current generation may publish either an IO result or its extracted palette. */
@Composable
internal fun WallpaperPicture(
    preferences: WallpaperPreferences,
    onThemeColor: (Color) -> Unit,
    modifier: Modifier = Modifier,
    load: suspend (WallpaperPreferences) -> WallpaperFrame = ::loadWallpaperFrame,
) {
    val generation = remember(preferences) { Any() }
    val latestGeneration by rememberUpdatedState(generation)
    var frame by remember(generation) { mutableStateOf<WallpaperFrame?>(null) }
    LaunchedEffect(generation, load) {
        val loaded = load(preferences)
        currentCoroutineContext().ensureActive()
        if (generation === latestGeneration) frame = loaded
    }
    val current = frame
    if (current != null) {
        key(generation) {
            val palette = rememberPaletteState()
            LaunchedEffect(current.bitmap) { palette.generate(current.bitmap) }
            val reported = palette.themeColor(fallback = Color(preferences.preset.create().blobA))
            LaunchedEffect(reported, onThemeColor) {
                if (generation === latestGeneration) onThemeColor(reported)
            }
        }
    }
    Box(modifier.fillMaxSize()) {
        Crossfade(
            targetState = current,
            animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
            modifier = Modifier.fillMaxSize(),
            label = "wallpaperCrossfade",
        ) { target ->
            if (target == null) {
                Box(Modifier.fillMaxSize().background(Color(preferences.preset.create().top)))
            } else {
                Image(target.bitmap, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            }
        }
        current?.error?.let { error ->
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(16.dp)
                    .testTag("wallpaper-image-error"),
            ) {
                Text(
                    error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }
    }
}

internal object WallpaperRenderer {
    private const val Width = 1600
    private const val Height = 1000

    /** Deterministic 1600x1000 collage; no bundled assets. */
    fun render(spec: WallpaperMesh): ImageBitmap {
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

    fun render(kind: WallpaperKind): ImageBitmap = render(kind.create())

    private fun drawBackground(canvas: Canvas, spec: WallpaperMesh) {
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
internal fun rememberWallpaperBitmap(spec: WallpaperMesh): ImageBitmap =
    remember(spec) { WallpaperRenderer.render(spec) }

@Composable
internal fun WallpaperContent(
    wallpaperHost: WallpaperHost<*>,
    darkTheme: Boolean,
    onThemeColor: (Color) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxSize()) {
        wallpaperHost.RenderActiveContent(onThemeColor = onThemeColor, modifier = Modifier.fillMaxSize())
        val scrim by animateFloatAsState(
            targetValue = if (darkTheme) 0.14f else 0.04f,
            animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
            label = "wallpaperScrim",
        )
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = scrim)))
    }
}

@Composable
internal fun <S> WallpaperContent(
    wallpaper: WallpaperSpec<S>,
    state: S,
    darkTheme: Boolean,
    onThemeColor: (Color) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxSize()) {
        wallpaper.Content(state = state, onThemeColor = onThemeColor, modifier = Modifier.fillMaxSize())
        val scrim by animateFloatAsState(
            targetValue = if (darkTheme) 0.14f else 0.04f,
            animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
            label = "wallpaperScrim",
        )
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = scrim)))
    }
}

@Composable
private fun WallpaperPresetCard(
    preset: WallpaperMesh,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val containerColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "presetContainer",
    )
    Surface(
        onClick = onClick,
        selected = selected,
        shape = MaterialTheme.shapes.large,
        color = containerColor,
        border = if (selected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
        modifier = modifier.semantics { role = Role.RadioButton },
    ) {
        Row(
            Modifier.padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.linearGradient(
                            colors = listOf(Color(preset.top), Color(preset.blobA), Color(preset.blobB)),
                        ),
                    ),
            )
            Text(
                preset.label,
                style = MaterialTheme.typography.labelLarge,
                color = if (selected) {
                    MaterialTheme.colorScheme.onSecondaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
            )
        }
    }
}

