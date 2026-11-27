package uk.yurin.kons.shell.appearance

import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import com.materialkolor.material3.DynamicMaterialExpressiveTheme
import uk.yurin.kons.wallpaper.WallpaperHost
import uk.yurin.kons.wallpaper.WallpaperSpec
import uk.yurin.kons.shell.settings.SettingsState

internal val FallbackSeed = Color(0xFF4C6B8A)

internal val LocalMonetSeed = staticCompositionLocalOf { FallbackSeed }

/**
 * Monet-style Material 3 theme seeded by the color the pluggable wallpaper reports.
 * The binding owns one reported-color container per wallpaper state, so a late
 * callback from a previous binding cannot overwrite the current wallpaper.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun KonsTheme(
    wallpaperHost: WallpaperHost<*>,
    settings: SettingsState,
    content: @Composable (onThemeColor: (Color) -> Unit) -> Unit,
) {
    KonsThemeForKey(
        bindingKey = wallpaperHost.activeStateKey,
        settings = settings,
        content = content,
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun <S> KonsTheme(
    wallpaper: WallpaperSpec<S>,
    state: S,
    settings: SettingsState,
    content: @Composable (onThemeColor: (Color) -> Unit) -> Unit,
) {
    KonsThemeForKey(
        bindingKey = wallpaper to state,
        settings = settings,
        content = content,
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun KonsThemeForKey(
    bindingKey: Any,
    settings: SettingsState,
    content: @Composable (onThemeColor: (Color) -> Unit) -> Unit,
) {
    val reported = remember(bindingKey) { mutableStateOf(FallbackSeed) }
    val onThemeColor = remember(reported) { { color: Color -> reported.value = color } }
    val seed = if (settings.dynamicColor) reported.value else FallbackSeed
    CompositionLocalProvider(LocalMonetSeed provides seed) {
        DynamicMaterialExpressiveTheme(
            seedColor = seed,
            motionScheme = MotionScheme.expressive(),
            isDark = settings.darkTheme,
            style = settings.paletteStyle,
            animate = true,
        ) {
            // Translucent panels pass `color.copy(alpha)`, which contentColorFor()
            // cannot match to a scheme role; its fallback is LocalContentColor,
            // whose library default is black. Anchor that fallback to the theme.
            CompositionLocalProvider(
                LocalContentColor provides MaterialTheme.colorScheme.onSurface,
                content = { content(onThemeColor) },
            )
        }
    }
}
