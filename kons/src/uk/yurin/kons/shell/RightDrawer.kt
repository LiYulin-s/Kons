package uk.yurin.kons.shell

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.materialkolor.PaletteStyle
import kotlin.math.roundToInt
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_close

private val RightDrawerWidth = 360.dp

/**
 * Right control center: Monet theme & wallpaper engine (Settings tab) and
 * visual applets (Applets tab). Closed, a right-edge gesture strip and a 5dp
 * pill handle open it; open, a scrim and the close button dismiss it.
 */
@Composable
internal fun RightDrawer(
    open: Boolean,
    tab: Int,
    settings: ShellSettings,
    windowGap: Dp,
    onWindowGapChange: (Dp) -> Unit,
    onTab: (Int) -> Unit,
    onClose: () -> Unit,
    onOpen: () -> Unit,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var dragTotal by remember { mutableFloatStateOf(0f) }
    val openThreshold = with(LocalDensity.current) { 32.dp.toPx() }
    val scrimInteraction = remember { MutableInteractionSource() }
    val panelAlpha = if (settings.reduceTransparency) 1f else 0.94f

    BoxWithConstraints(modifier.fillMaxSize().clipToBounds()) {
        val panelWidth = RightDrawerWidth.coerceAtMost((maxWidth - 24.dp).coerceAtLeast(0.dp))
        val offset by animateDpAsState(
            targetValue = if (open) (-12).dp else panelWidth + 24.dp,
            animationSpec = tween(220),
            label = "rightDrawerOffset",
        )
        if (open) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.32f))
                    .clickable(interactionSource = scrimInteraction, indication = null, onClick = onClose),
            )
        }
        if (!open) {
            Box(
                Modifier
                    .align(Alignment.CenterEnd)
                    .width(12.dp)
                    .fillMaxHeight()
                    .onPressDragOrClick(
                        onDragStart = { dragTotal = 0f },
                        onDrag = { _, delta ->
                            dragTotal += delta.x
                            if (dragTotal < -openThreshold) {
                                dragTotal = 0f
                                onOpen()
                            }
                        },
                        onDragEnd = { dragTotal = 0f },
                        onDragCancel = { dragTotal = 0f },
                        onClick = onOpen,
                    ),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Box(
                    Modifier
                        .size(width = 5.dp, height = 64.dp)
                        .background(
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.65f),
                            shape = RoundedCornerShape(topStart = 4.dp, bottomStart = 4.dp),
                        ),
                )
            }
        }
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = panelAlpha),
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = 4.dp,
            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .padding(vertical = 12.dp)
                .offset(x = offset)
                .width(panelWidth),
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 20.dp, end = 8.dp, top = 12.dp, bottom = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Control center", style = MaterialTheme.typography.titleMedium)
                    IconButton(onClick = onClose) { ShellIcon(Res.drawable.ic_close, "Close") }
                }
                TabRow(selectedTabIndex = tab.coerceIn(0, 1)) {
                    Tab(selected = tab == 0, onClick = { onTab(0) }, text = { Text("Settings") })
                    Tab(selected = tab == 1, onClick = { onTab(1) }, text = { Text("Applets") })
                }
                when (tab) {
                    1 -> AppletsTab(settings)
                    else -> SettingsTab(settings, windowGap, onWindowGapChange, onExit)
                }
            }
        }
    }
}

@Composable
private fun SettingsTab(
    settings: ShellSettings,
    windowGap: Dp,
    onWindowGapChange: (Dp) -> Unit,
    onExit: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SectionTitle("Monet active palette")
        MonetSwatchStrip()
        SettingSwitch("Dark theme", settings.darkTheme) { settings.darkTheme = it }
        SettingSwitch("Wallpaper Monet colors", settings.dynamicColor) { settings.dynamicColor = it }
        SectionTitle("Palette style")
        val styles = listOf(
            PaletteStyle.TonalSpot,
            PaletteStyle.Vibrant,
            PaletteStyle.Expressive,
            PaletteStyle.Neutral,
            PaletteStyle.Monochrome,
        )
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            styles.chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { style ->
                        FilterChip(
                            selected = settings.paletteStyle == style,
                            onClick = { settings.paletteStyle = style },
                            label = { Text(style.name) },
                        )
                    }
                }
            }
        }
        SectionTitle("Wallpaper")
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Wallpaper.Presets.chunked(2).forEach { row ->
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    row.forEach { preset ->
                        WallpaperPresetCard(
                            preset = preset,
                            selected = settings.wallpaper.kind == preset.kind,
                            onClick = { settings.wallpaper = preset },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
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
        HorizontalDivider(Modifier.padding(vertical = 4.dp))
        OutlinedButton(onClick = onExit, modifier = Modifier.fillMaxWidth()) {
            Text("Exit compositor")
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
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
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
                    Text(
                        label,
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant,
                    )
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
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.linearGradient(
                            listOf(
                                Color(preset.blobA),
                                Color(preset.blobB),
                                Color(preset.bottom),
                            ),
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
private fun AppletsTab(settings: ShellSettings) {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppletSwitch("Night light", "▣", settings.nightLight) { settings.nightLight = it }
        AppletSwitch("Reduce transparency", "◐", settings.reduceTransparency) { settings.reduceTransparency = it }
        SectionTitle("Brightness")
        Slider(
            value = settings.brightness,
            onValueChange = { settings.brightness = it },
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

@Composable
private fun AppletSwitch(label: String, glyph: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(32.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.secondaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Text(glyph, style = MaterialTheme.typography.labelLarge)
            }
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(start = 10.dp))
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
