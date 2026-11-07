package uk.yurin.kons.shell

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import com.kmpalette.rememberPaletteState
import com.materialkolor.material3.DynamicMaterialTheme
import com.materialkolor.palette.themeColor

internal val FallbackSeed = Color(0xFF4C6B8A)

internal val LocalMonetSeed = staticCompositionLocalOf { FallbackSeed }

/**
 * Monet-style Material 3 theme seeded from the pluggable [Wallpaper].
 * [Wallpaper.Mesh] bitmaps are quantized off the compositor thread by
 * `kmpalette` and cached per preset; [Wallpaper.Custom] uses its [Wallpaper.Custom.seedHint].
 */
@Composable
internal fun KonsTheme(wallpaper: Wallpaper, settings: SettingsState, content: @Composable () -> Unit) {
    val palette = rememberPaletteState()
    val extracted = when (wallpaper) {
        is Wallpaper.Mesh -> {
            val bitmap = rememberWallpaperBitmap(wallpaper)
            LaunchedEffect(bitmap) { palette.generate(bitmap) }
            palette.themeColor(fallback = Color(wallpaper.blobA))
        }
        is Wallpaper.Custom -> wallpaper.seedHint
    }
    val seed = if (settings.dynamicColor) extracted else FallbackSeed
    CompositionLocalProvider(LocalMonetSeed provides seed) {
        DynamicMaterialTheme(
            seedColor = seed,
            isDark = settings.darkTheme,
            style = settings.paletteStyle,
            animate = true,
        ) {
            // Translucent panels pass `color.copy(alpha)`, which contentColorFor()
            // cannot match to a scheme role; its fallback is LocalContentColor,
            // whose library default is black. Anchor that fallback to the theme.
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface, content = content)
        }
    }
}
