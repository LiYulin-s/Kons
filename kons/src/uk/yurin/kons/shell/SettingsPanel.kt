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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.materialkolor.PaletteStyle
import kotlin.math.roundToInt
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_close
import uk.yurin.kons.resources.ic_widgets

private val PaletteStyles = listOf(
    PaletteStyle.TonalSpot,
    PaletteStyle.Vibrant,
    PaletteStyle.Expressive,
    PaletteStyle.Neutral,
    PaletteStyle.Monochrome,
)

/**
 * Settings: theme, wallpaper, palette, window gap, exit — and the enablement of every applet
 * (enable/disable, topbar participation). Applet configuration lives here, not in the applet list.
 */
@Composable
internal fun SettingsPanel(
    settings: SettingsState,
    onSettingsChange: (SettingsState) -> Unit,
    applets: AppletHost,
    onAppletConfig: (AppletKind, AppletConfig) -> Unit,
    windowGap: Dp,
    onWindowGapChange: (Dp) -> Unit,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SectionTitle("Monet active palette")
        MonetSwatchStrip()
        SettingSwitch("Dark theme", settings.darkTheme) { onSettingsChange(settings.copy(darkTheme = it)) }
        SettingSwitch("Wallpaper Monet colors", settings.dynamicColor) {
            onSettingsChange(settings.copy(dynamicColor = it))
        }
        SettingSwitch("Reduce transparency", settings.reduceTransparency) {
            onSettingsChange(settings.copy(reduceTransparency = it))
        }

        SectionTitle("Palette style")
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            PaletteStyles.chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { style ->
                        FilterChip(
                            selected = settings.paletteStyle == style,
                            onClick = { onSettingsChange(settings.copy(paletteStyle = style)) },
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
                            selected = settings.wallpaperKind == preset.kind,
                            onClick = { onSettingsChange(settings.copy(wallpaperKind = preset.kind)) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        SectionTitle("Applets")
        AppletKind.entries.forEach { kind ->
            val config = applets.config(kind)
            SettingSwitch("${kind.label} enabled", config.enabled) { enabled ->
                onAppletConfig(kind, config.copy(enabled = enabled))
            }
            SettingSwitch("${kind.label} in topbar", config.inTopbar) { inTopbar ->
                onAppletConfig(kind, config.copy(inTopbar = inTopbar))
            }
        }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SectionTitle("Window gap")
            Text(
                "${windowGap.value.roundToInt()} dp",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Slider(
            value = windowGap.value,
            onValueChange = { onWindowGapChange(it.dp) },
            valueRange = 0f..24f,
        )

        OutlinedButton(onClick = onExit, modifier = Modifier.fillMaxWidth()) {
            Text("Exit compositor")
        }
    }
}

/** List of the enabled applets with their full view; settings govern enablement. */
@Composable
internal fun AppletsTab(
    applets: AppletHost,
    onAppletChange: (Applet) -> Unit,
    isPlacedInLayout: (AppletKind) -> Boolean,
    onTogglePlacement: (AppletKind) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()),
    ) {
        AppletKind.entries.forEach { kind ->
            val config = applets.config(kind)
            SectionHeader(
                kind = kind,
                enabled = config.enabled,
                placedInLayout = isPlacedInLayout(kind),
                onTogglePlacement = { onTogglePlacement(kind) },
            )
            if (config.enabled) {
                Box(Modifier.fillMaxWidth().height(200.dp)) {
                    applets.get(kind).FullView(onChange = onAppletChange, modifier = Modifier.fillMaxSize())
                }
            } else {
                Text(
                    "Disabled in Settings.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 16.dp),
                )
            }
        }
    }
}

@Composable
private fun SectionHeader(
    kind: AppletKind,
    enabled: Boolean,
    placedInLayout: Boolean,
    onTogglePlacement: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 12.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ShellIcon(
            kind.icon,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(kind.label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        if (enabled) {
            TooltipIconButton(
                icon = if (placedInLayout) Res.drawable.ic_close else Res.drawable.ic_widgets,
                label = if (placedInLayout) "Remove from workspace" else "Place in workspace",
                onClick = onTogglePlacement,
            )
        }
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
