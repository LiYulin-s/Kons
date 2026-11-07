package uk.yurin.kons.shell

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.materialkolor.PaletteStyle
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_apps
import uk.yurin.kons.resources.ic_brightness_6
import uk.yurin.kons.resources.ic_palette

/** Palette styles offered in the theme panel, in display order. */
private val PaletteStyles = listOf(
    PaletteStyle.TonalSpot,
    PaletteStyle.Vibrant,
    PaletteStyle.Expressive,
    PaletteStyle.Neutral,
    PaletteStyle.Monochrome,
)

/** Compact rendering for the topbar: one icon per kind, no labels (the chip supplies the label). */
@Composable
internal fun Applet.CompactView(modifier: Modifier = Modifier) {
    when (this) {
        is Applet.Theme -> ShellIcon(Res.drawable.ic_palette, null, modifier)
        is Applet.Brightness -> ShellIcon(Res.drawable.ic_brightness_6, null, modifier)
        Applet.Apps -> ShellIcon(Res.drawable.ic_apps, null, modifier)
        is Applet.Launcher -> ShellIcon(Res.drawable.ic_apps, null, modifier)
    }
}

/**
 * The single dispatch point for full applet content, mirroring `WindowLayout(...)` for layouts.
 * Dependencies that only some applets need are parameters here, not state on the applet.
 */
@Composable
internal fun Applet.FullView(
    onChange: (Applet) -> Unit,
    catalog: AppCatalog,
    iconLoader: AppIconLoader?,
    onLaunch: (DesktopApp) -> Unit,
    onDismissLauncher: () -> Unit,
    modifier: Modifier = Modifier,
) {
    when (this) {
        is Applet.Theme -> ThemePanel(this, { onChange(it) }, modifier)
        is Applet.Brightness -> BrightnessPanel(this, { onChange(it) }, modifier)
        Applet.Apps -> AppBrowser(catalog, iconLoader, onLaunch, modifier)
        is Applet.Launcher -> LauncherAppletBody(this, catalog, iconLoader, onDismissLauncher, modifier)
    }
}

@Composable
internal fun ThemePanel(state: Applet.Theme, onChange: (Applet.Theme) -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SectionTitle("Monet active palette")
        MonetSwatchStrip()
        SettingSwitch("Dark theme", state.darkTheme) { onChange(state.copy(darkTheme = it)) }
        SettingSwitch("Wallpaper Monet colors", state.dynamicColor) { onChange(state.copy(dynamicColor = it)) }
        SettingSwitch("Reduce transparency", state.reduceTransparency) {
            onChange(state.copy(reduceTransparency = it))
        }
        SectionTitle("Palette style")
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            PaletteStyles.chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { style ->
                        FilterChip(
                            selected = state.paletteStyle == style,
                            onClick = { onChange(state.copy(paletteStyle = style)) },
                            label = { Text(style.name) },
                        )
                    }
                }
            }
        }
        SectionTitle("Wallpaper")
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Wallpaper.Presets.chunked(2).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { preset ->
                        WallpaperPresetCard(
                            preset = preset,
                            selected = state.wallpaperKind == preset.kind,
                            onClick = { onChange(state.copy(wallpaperKind = preset.kind)) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun BrightnessPanel(
    state: Applet.Brightness,
    onChange: (Applet.Brightness) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SettingSwitch("Night light", state.nightLight) { onChange(state.copy(nightLight = it)) }
        SectionTitle("Brightness")
        Slider(
            value = state.level,
            onValueChange = { onChange(state.copy(level = it.coerceIn(0.35f, 1f))) },
            valueRange = 0.35f..1f,
        )
        Text(
            "Applets apply local visual effects; they do not fake hardware switches.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun MonetSwatchStrip() {
    val seed = LocalMonetSeed.current
    val scheme = MaterialTheme.colorScheme
    val swatches = listOf(
        "Seed" to seed,
        "Primary" to scheme.primary,
        "Secondary" to scheme.secondary,
        "Tertiary" to scheme.tertiary,
        "Surface" to scheme.surfaceContainerHighest,
    )
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = scheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            swatches.forEach { (label, color) ->
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(
                        Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(color)
                            .border(1.dp, scheme.outlineVariant, CircleShape),
                    )
                    Text(label, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun WallpaperPresetCard(
    preset: Wallpaper.Mesh,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        border = if (selected) {
            BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
        } else {
            BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant)
        },
        modifier = modifier.clip(RoundedCornerShape(16.dp)).clickable(onClick = onClick),
    ) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(26.dp).clip(CircleShape).background(
                    Brush.linearGradient(
                        listOf(Color(preset.blobA), Color(preset.blobB), Color(preset.bottom)),
                    ),
                ),
            )
            Text(
                preset.label,
                style = MaterialTheme.typography.labelLarge,
                color = if (selected) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
            )
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun SettingSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
