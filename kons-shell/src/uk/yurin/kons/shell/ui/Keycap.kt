package uk.yurin.kons.shell.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource
import uk.yurin.kons.keybind.KeyChord
import uk.yurin.kons.keybind.Keycap
import uk.yurin.kons.keybind.KeycapChord
import uk.yurin.kons.keybind.SpecialKey
import uk.yurin.kons.keybind.toKeycapChord
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_arrow_downward
import uk.yurin.kons.resources.ic_arrow_left
import uk.yurin.kons.resources.ic_arrow_right
import uk.yurin.kons.resources.ic_arrow_upward
import uk.yurin.kons.resources.ic_brightness_6
import uk.yurin.kons.resources.ic_key_alt
import uk.yurin.kons.resources.ic_key_backspace
import uk.yurin.kons.resources.ic_key_ctrl
import uk.yurin.kons.resources.ic_key_mod
import uk.yurin.kons.resources.ic_key_return
import uk.yurin.kons.resources.ic_key_shift
import uk.yurin.kons.resources.ic_key_stop
import uk.yurin.kons.resources.ic_key_super
import uk.yurin.kons.resources.ic_key_tab
import uk.yurin.kons.resources.ic_photo_camera
import uk.yurin.kons.resources.ic_refresh
import uk.yurin.kons.resources.ic_play_arrow
import uk.yurin.kons.resources.ic_skip_next
import uk.yurin.kons.resources.ic_skip_previous
import uk.yurin.kons.resources.ic_space_bar
import uk.yurin.kons.resources.ic_volume_down
import uk.yurin.kons.resources.ic_volume_off
import uk.yurin.kons.resources.ic_volume_up

internal enum class KbdTone {
    /** Default keycap on neutral cards, menus, and cheat sheets. */
    Neutral,

    /** Keycap placed over emphasized tonal surfaces such as `secondaryContainer`. */
    Tonal,

    /** Translucent keycap placed inside a primary-colored action button. */
    OnPrimary,
}

private data class KeycapVisual(
    val icon: DrawableResource? = null,
    val label: String? = null,
    val minWidth: Dp = 22.dp,
    val iconSize: Dp = 13.dp,
)

private fun visualOf(key: SpecialKey): KeycapVisual = when (key) {
    SpecialKey.ArrowLeft -> KeycapVisual(icon = Res.drawable.ic_arrow_left, minWidth = 24.dp, iconSize = 14.dp)
    SpecialKey.ArrowRight -> KeycapVisual(icon = Res.drawable.ic_arrow_right, minWidth = 24.dp, iconSize = 14.dp)
    SpecialKey.ArrowUp -> KeycapVisual(icon = Res.drawable.ic_arrow_upward, minWidth = 24.dp, iconSize = 14.dp)
    SpecialKey.ArrowDown -> KeycapVisual(icon = Res.drawable.ic_arrow_downward, minWidth = 24.dp, iconSize = 14.dp)
    SpecialKey.Space -> KeycapVisual(icon = Res.drawable.ic_space_bar, minWidth = 34.dp, iconSize = 16.dp)
    SpecialKey.Enter -> KeycapVisual(icon = Res.drawable.ic_key_return, minWidth = 28.dp, iconSize = 14.dp)
    SpecialKey.Backspace -> KeycapVisual(icon = Res.drawable.ic_key_backspace, minWidth = 28.dp, iconSize = 14.dp)
    SpecialKey.Tab -> KeycapVisual(icon = Res.drawable.ic_key_tab, minWidth = 28.dp, iconSize = 14.dp)
    SpecialKey.VolumeUp -> KeycapVisual(icon = Res.drawable.ic_volume_up, minWidth = 24.dp, iconSize = 14.dp)
    SpecialKey.VolumeDown -> KeycapVisual(icon = Res.drawable.ic_volume_down, minWidth = 24.dp, iconSize = 14.dp)
    SpecialKey.VolumeMute -> KeycapVisual(icon = Res.drawable.ic_volume_off, minWidth = 24.dp, iconSize = 14.dp)
    SpecialKey.MediaPlay -> KeycapVisual(icon = Res.drawable.ic_play_arrow, minWidth = 24.dp, iconSize = 14.dp)
    SpecialKey.MediaStop -> KeycapVisual(icon = Res.drawable.ic_key_stop, minWidth = 24.dp, iconSize = 14.dp)
    SpecialKey.MediaPrevious -> KeycapVisual(icon = Res.drawable.ic_skip_previous, minWidth = 24.dp, iconSize = 14.dp)
    SpecialKey.MediaNext -> KeycapVisual(icon = Res.drawable.ic_skip_next, minWidth = 24.dp, iconSize = 14.dp)
    SpecialKey.Back -> KeycapVisual(icon = Res.drawable.ic_arrow_left, minWidth = 24.dp, iconSize = 14.dp)
    SpecialKey.Forward -> KeycapVisual(icon = Res.drawable.ic_arrow_right, minWidth = 24.dp, iconSize = 14.dp)
    SpecialKey.Refresh -> KeycapVisual(icon = Res.drawable.ic_refresh, minWidth = 24.dp, iconSize = 14.dp)

    SpecialKey.Mod -> KeycapVisual(icon = Res.drawable.ic_key_mod, label = key.shortLabel, iconSize = 12.dp)
    SpecialKey.Super -> KeycapVisual(icon = Res.drawable.ic_key_super, label = key.shortLabel, iconSize = 12.dp)
    SpecialKey.Alt -> KeycapVisual(icon = Res.drawable.ic_key_alt, label = key.shortLabel, iconSize = 12.dp)
    SpecialKey.Ctrl -> KeycapVisual(icon = Res.drawable.ic_key_ctrl, label = key.shortLabel, iconSize = 12.dp)
    SpecialKey.Shift -> KeycapVisual(icon = Res.drawable.ic_key_shift, label = key.shortLabel, iconSize = 12.dp)
    SpecialKey.PrintScreen -> KeycapVisual(icon = Res.drawable.ic_photo_camera, label = "PrtSc", iconSize = 12.dp)
    SpecialKey.BrightnessUp -> KeycapVisual(icon = Res.drawable.ic_brightness_6, label = "+", iconSize = 12.dp)
    SpecialKey.BrightnessDown -> KeycapVisual(icon = Res.drawable.ic_brightness_6, label = "-", iconSize = 12.dp)

    SpecialKey.Escape,
    SpecialKey.Delete,
    SpecialKey.Insert,
    SpecialKey.Home,
    SpecialKey.End,
    SpecialKey.PageUp,
    SpecialKey.PageDown,
    SpecialKey.Menu,
    SpecialKey.CapsLock,
    SpecialKey.NumLock,
    SpecialKey.ScrollLock,
    SpecialKey.Break,
    SpecialKey.Help,
    -> KeycapVisual(label = key.shortLabel)
}

/** Shared vector glyph associated with a typed [SpecialKey], if any. */
internal fun SpecialKey.keycapIcon(): DrawableResource? = visualOf(this).icon

private fun visualOf(key: Keycap): KeycapVisual = when (key) {
    is Keycap.Special -> visualOf(key.key)
    is Keycap.Literal -> KeycapVisual(label = key.text)
}

private fun Outline.toPath(): Path = Path().apply { addOutline(this@toPath) }

/**
 * Physical keycap component (`<kbd>` metaphor) driven by typed [Keycap] identity, using
 * vector symbols for special keys and monospace typography for key labels, with a subtle
 * perimeter stroke and a 2dp bottom depth bevel.
 */
@Composable
internal fun Kbd(
    key: Keycap,
    modifier: Modifier = Modifier,
    tone: KbdTone = KbdTone.Neutral,
) {
    val scheme = MaterialTheme.colorScheme
    val isLight = scheme.surface.luminance() > 0.5f
    val faceColor: Color
    val ledgeColor: Color
    val borderColor: Color
    val textColor: Color
    when (tone) {
        KbdTone.Neutral -> {
            faceColor = if (isLight) scheme.surfaceContainerLowest else scheme.surfaceContainerHighest
            ledgeColor = if (isLight) scheme.outlineVariant.copy(alpha = 0.72f) else scheme.surfaceContainerLowest
            borderColor = if (isLight) scheme.outlineVariant else scheme.outlineVariant.copy(alpha = 0.85f)
            textColor = scheme.onSurface
        }
        KbdTone.Tonal -> {
            faceColor = if (isLight) scheme.surfaceContainerLowest.copy(alpha = 0.92f) else scheme.surfaceContainerHigh
            ledgeColor = if (isLight) scheme.outline.copy(alpha = 0.45f) else scheme.surfaceContainerLowest
            borderColor = if (isLight) scheme.outline.copy(alpha = 0.36f) else scheme.outlineVariant.copy(alpha = 0.75f)
            textColor = scheme.onSurface
        }
        KbdTone.OnPrimary -> {
            faceColor = scheme.onPrimary.copy(alpha = 0.16f)
            ledgeColor = scheme.onPrimary.copy(alpha = 0.36f)
            borderColor = scheme.onPrimary.copy(alpha = 0.30f)
            textColor = scheme.onPrimary
        }
    }
    val visual = visualOf(key)
    val shape = MaterialTheme.shapes.extraSmall
    val style = MaterialTheme.typography.labelSmall.copy(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.sp,
    )
    Box(
        modifier = modifier
            .semantics(mergeDescendants = true) {
                if (visual.icon != null && visual.label == null) {
                    contentDescription = key.spokenLabel
                }
            }
            .drawWithCache {
                val strokePx = 1.dp.toPx()
                val halfStroke = strokePx / 2f
                val ledgePx = 2.dp.toPx()
                val outerOutline = shape.createOutline(size, layoutDirection, this)
                val borderOutline = shape.createOutline(
                    Size((size.width - strokePx).coerceAtLeast(0f), (size.height - strokePx).coerceAtLeast(0f)),
                    layoutDirection,
                    this,
                )
                val faceSize = Size(size.width, (size.height - ledgePx).coerceAtLeast(0f))
                val faceOutline = shape.createOutline(faceSize, layoutDirection, this)
                val facePath = faceOutline.toPath()
                onDrawBehind {
                    clipPath(facePath, ClipOp.Difference) {
                        drawOutline(outline = outerOutline, color = ledgeColor)
                    }
                    drawOutline(outline = faceOutline, color = faceColor)
                    translate(left = halfStroke, top = halfStroke) {
                        drawOutline(
                            outline = borderOutline,
                            color = borderColor,
                            style = Stroke(width = strokePx),
                        )
                    }
                }
            }
            .padding(bottom = 2.dp)
            .defaultMinSize(minWidth = visual.minWidth, minHeight = 20.dp)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        val icon = visual.icon
        val label = visual.label
        when {
            icon != null && label != null -> Row(
                horizontalArrangement = Arrangement.spacedBy(3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painter = painterResource(icon),
                    contentDescription = null,
                    tint = textColor,
                    modifier = Modifier.size(visual.iconSize),
                )
                Text(
                    text = label,
                    style = style,
                    color = textColor,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            icon != null -> Icon(
                painter = painterResource(icon),
                contentDescription = null,
                tint = textColor,
                modifier = Modifier.size(visual.iconSize),
            )
            else -> Text(
                text = label.orEmpty(),
                style = style,
                color = textColor,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
internal fun Kbd(
    key: SpecialKey,
    modifier: Modifier = Modifier,
    tone: KbdTone = KbdTone.Neutral,
) {
    Kbd(key = Keycap.Special(key), modifier = modifier, tone = tone)
}

@Composable
internal fun Kbd(
    literal: String,
    modifier: Modifier = Modifier,
    tone: KbdTone = KbdTone.Neutral,
) {
    Kbd(key = Keycap.Literal(literal), modifier = modifier, tone = tone)
}

/**
 * Multi-key shortcut chord composed of strongly-typed [Kbd] keycaps separated by `+`.
 *
 * Merges semantics to the joined chord text (e.g. `"Super+F10"`) and spoken description
 * (e.g. `"Super + F10"`) so accessibility tools and tests see the full chord without colliding
 * with separate single-key controls elsewhere on screen.
 */
@Composable
internal fun KbdChord(
    chord: KeycapChord,
    modifier: Modifier = Modifier,
    tone: KbdTone = KbdTone.Neutral,
) {
    if (chord.keys.isEmpty()) return
    val joinedText = chord.shortLabel()
    val spokenText = chord.spokenLabel()
    val scheme = MaterialTheme.colorScheme
    val plusColor = if (tone == KbdTone.OnPrimary) {
        scheme.onPrimary.copy(alpha = 0.75f)
    } else {
        scheme.onSurfaceVariant.copy(alpha = 0.75f)
    }
    val plusStyle = MaterialTheme.typography.labelSmall.copy(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.sp,
    )
    Row(
        modifier = modifier.clearAndSetSemantics {
            text = AnnotatedString(joinedText)
            contentDescription = spokenText
        },
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        chord.keys.forEachIndexed { index, keycap ->
            if (index > 0) {
                Text(
                    text = "+",
                    style = plusStyle,
                    color = plusColor,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            Kbd(key = keycap, tone = tone)
        }
    }
}

@Composable
internal fun KbdChord(
    chord: KeyChord,
    modifier: Modifier = Modifier,
    tone: KbdTone = KbdTone.Neutral,
) {
    KbdChord(chord = chord.toKeycapChord(), modifier = modifier, tone = tone)
}

/**
 * Flow of alternative shortcut chords (e.g. `[Super] + [←] / [Alt] + [←]`) wrapped in a
 * consistent horizontal layout.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun KbdChordAlternatives(
    chords: List<KeyChord>,
    modifier: Modifier = Modifier,
    tone: KbdTone = KbdTone.Neutral,
) {
    if (chords.isEmpty()) return
    val sepStyle = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace)
    val sepColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        chords.forEachIndexed { index, chord ->
            if (index > 0) {
                Text(
                    text = "/",
                    style = sepStyle,
                    color = sepColor,
                    maxLines = 1,
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
            KbdChord(chord = chord, tone = tone)
        }
    }
}
