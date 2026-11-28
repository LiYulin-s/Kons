package uk.yurin.kons.extra.wallpapers

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.serialization.Serializable
import uk.yurin.kons.plugin.KONS_PLUGIN_API_VERSION
import uk.yurin.kons.plugin.KonsPlugin
import uk.yurin.kons.plugin.PluginContext
import uk.yurin.kons.plugin.PluginContributionsBuilder
import uk.yurin.kons.plugin.PluginMetadata
import uk.yurin.kons.wallpaper.WallpaperSpec
import uk.yurin.kons.wallpaper.wallpaper

@Serializable
enum class GradientPreset(
    val label: String,
    val startArgb: Long,
    val midArgb: Long,
    val endArgb: Long,
    val seedArgb: Long,
) {
    Sunset("Sunset", 0xFF1F102E, 0xFF8B2E52, 0xFFF28F3B, 0xFFF28F3B),
    Ocean("Ocean", 0xFF071A2F, 0xFF0E4D64, 0xFF28B5B5, 0xFF28B5B5),
    Midnight("Midnight", 0xFF0B1020, 0xFF1E2A4A, 0xFF4B6CB7, 0xFF5C82D6),
    Matcha("Matcha", 0xFF102016, 0xFF2B593F, 0xFF7BB661, 0xFF7BB661),
    Lavender("Lavender", 0xFF1E1433, 0xFF523A78, 0xFFB388EB, 0xFFB388EB),
    Slate("Slate", 0xFF14181F, 0xFF2C3440, 0xFF5C6B7A, 0xFF6E8196),
}

@Immutable
@Serializable
data class GradientStudioPreferences(
    val preset: GradientPreset = GradientPreset.Ocean,
    val angleDegrees: Float = 135f,
    val showGrid: Boolean = true,
) {
    fun normalized(): GradientStudioPreferences = copy(
        angleDegrees = ((angleDegrees % 360f) + 360f) % 360f,
    )
}

val GradientStudioWallpaperSpec: WallpaperSpec<GradientStudioPreferences> = wallpaper(
    id = "extra.gradient",
    label = "Gradient Studio",
    serializer = GradientStudioPreferences.serializer(),
    defaultPreferences = { GradientStudioPreferences() },
) {
    normalize { it.normalized() }

    content { state, onThemeColor, modifier ->
        val normalized = state.normalized()
        LaunchedEffect(normalized.preset) {
            onThemeColor(Color(normalized.preset.seedArgb))
        }
        Canvas(modifier.fillMaxSize()) {
            val radians = normalized.angleDegrees * (PI / 180.0)
            val dx = cos(radians).toFloat()
            val dy = sin(radians).toFloat()
            val center = Offset(size.width / 2f, size.height / 2f)
            val halfSpan = maxOf(size.width, size.height) * 0.65f
            val start = Offset(center.x - dx * halfSpan, center.y - dy * halfSpan)
            val end = Offset(center.x + dx * halfSpan, center.y + dy * halfSpan)
            drawRect(
                brush = Brush.linearGradient(
                    colors = listOf(
                        Color(normalized.preset.startArgb),
                        Color(normalized.preset.midArgb),
                        Color(normalized.preset.endArgb),
                    ),
                    start = start,
                    end = end,
                ),
            )
            if (normalized.showGrid) {
                val step = 64.dp.toPx().coerceAtLeast(16f)
                val gridColor = Color.White.copy(alpha = 0.045f)
                var x = step
                while (x < size.width) {
                    drawLine(gridColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1f)
                    x += step
                }
                var y = step
                while (y < size.height) {
                    drawLine(gridColor, Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
                    y += step
                }
            }
        }
    }

    configurator { state, onSet, modifier ->
        val current = state.normalized()
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            GradientPreset.entries.chunked(2).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { preset ->
                        val selected = preset == current.preset
                        Surface(
                            onClick = { onSet(current.copy(preset = preset)) },
                            selected = selected,
                            shape = MaterialTheme.shapes.large,
                            color = if (selected) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerLow
                            },
                            border = if (selected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
                            modifier = Modifier.weight(1f),
                        ) {
                            Row(
                                Modifier.padding(10.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    Modifier
                                        .size(24.dp)
                                        .clip(CircleShape)
                                        .background(
                                            Brush.linearGradient(
                                                listOf(Color(preset.startArgb), Color(preset.midArgb), Color(preset.endArgb)),
                                            ),
                                        ),
                                )
                                Text(preset.label, style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Angle", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "${current.angleDegrees.roundToInt()}°",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Slider(
                value = current.angleDegrees,
                onValueChange = { onSet(current.copy(angleDegrees = it).normalized()) },
                valueRange = 0f..359f,
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Subtle grid overlay", style = MaterialTheme.typography.bodyMedium)
                Switch(
                    checked = current.showGrid,
                    onCheckedChange = { onSet(current.copy(showGrid = it)) },
                )
            }
        }
    }
}

class GradientWallpaperPlugin : KonsPlugin {
    override val metadata: PluginMetadata = PluginMetadata(
        id = "uk.yurin.kons.extra.wallpapers",
        name = "Extra Wallpapers",
        version = "1.1.0",
        description = "Adds Gradient Studio procedural wallpapers and local folder Slideshow wallpaper with Monet accent extraction.",
        author = "Kons Extra",
        apiVersion = KONS_PLUGIN_API_VERSION,
    )

    override fun PluginContributionsBuilder.register(context: PluginContext) {
        wallpaper(GradientStudioWallpaperSpec)
        wallpaper(SlideshowWallpaperSpec)
    }
}
