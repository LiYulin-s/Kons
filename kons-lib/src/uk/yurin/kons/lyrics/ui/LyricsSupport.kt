/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Adapted for Kons.
 */

package uk.yurin.kons.lyrics.ui

import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import uk.yurin.kons.lyrics.model.LyricsDisplayConfig
import kotlin.time.Duration
import kotlin.time.TimeSource

internal val LocalLyricsDisplayConfig = compositionLocalOf { LyricsDisplayConfig() }

internal val LocalPlaybackSpeed = compositionLocalOf { 1f }

private val alwaysVisible: StateFlow<Boolean> = MutableStateFlow(true)

internal val LocalVisualWorkActive = compositionLocalOf { alwaysVisible }

internal val playbackAnimationOrigin = TimeSource.Monotonic.markNow()

internal fun playbackAnimationDelayMillis(
    nowMillis: Long,
    intervalMillis: Long,
): Long = if (intervalMillis > 0L) intervalMillis - nowMillis.mod(intervalMillis) else 0L

internal suspend fun withPlaybackAnimationFrame(
    interval: Duration,
    onFrame: (Long) -> Unit,
) {
    if (interval > Duration.ZERO) {
        delay(playbackAnimationDelayMillis(playbackAnimationOrigin.elapsedNow().inWholeMilliseconds, interval.inWholeMilliseconds))
    }
    withFrameMillis(onFrame)
}

internal fun ImageBitmap.markPixelsImmutable() {
    asSkiaBitmap().setImmutable()
}

internal fun Modifier.expressiveEntrance(): Modifier = this

@Suppress("UNUSED_PARAMETER")
internal fun Modifier.expressiveEntrance(index: Int): Modifier = this

@Suppress("UNUSED_PARAMETER")
internal fun Modifier.lyricsTranslationShimmer(
    shimmer: State<Float>?,
    color: Color,
): Modifier = this

@Suppress("UNUSED_PARAMETER")
internal fun Modifier.fadingEdge(
    top: Dp = 0.dp,
    bottom: Dp = 0.dp,
    blendMode: BlendMode = BlendMode.SrcOver,
): Modifier =
    this
        .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
        .drawWithContent {
            drawContent()
            if (size.height <= 0f) return@drawWithContent
            val topPx = top.toPx().coerceIn(0f, size.height * 0.5f)
            val bottomPx = bottom.toPx().coerceIn(0f, size.height * 0.5f)
            if (topPx <= 0f && bottomPx <= 0f) return@drawWithContent
            val topFrac = (topPx / size.height).coerceIn(0f, 0.49f)
            val bottomFrac = (1f - (bottomPx / size.height)).coerceIn(0.51f, 1f)
            val stops = buildList {
                if (topPx > 0f) {
                    add(0f to Color.Transparent)
                    add(topFrac to Color.Black)
                } else {
                    add(0f to Color.Black)
                }
                if (bottomPx > 0f) {
                    add(bottomFrac to Color.Black)
                    add(1f to Color.Transparent)
                } else {
                    add(1f to Color.Black)
                }
            }.toTypedArray()
            drawRect(
                brush = Brush.verticalGradient(colorStops = stops),
                blendMode = BlendMode.DstIn,
            )
        }

internal fun TextAlign.toPositionString(): String =
    when (this) {
        TextAlign.Start, TextAlign.Left -> "LEFT"
        TextAlign.End, TextAlign.Right -> "RIGHT"
        else -> "CENTER"
    }
