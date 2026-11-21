/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Adapted for Kons.
 */

package uk.yurin.kons.lyrics.ui.words

import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import uk.yurin.kons.lyrics.model.LyricsWordAnimationStyle
import uk.yurin.kons.lyrics.model.WordTimestamp
import uk.yurin.kons.lyrics.ui.LocalLyricsDisplayConfig

enum class LyricsAnimationStyle(
    val id: String,
    val label: String,
) {
    APPLE("Apple", "Apple"),
    BRACCATO("Braccato", "Braccato"),
    EXPRESSIVE("Expressive", "Expressive"),
    SIMPLE("Simple", "Simple"),
    NONE("None", "None"),
    ;

    companion object {
        fun fromString(value: String?): LyricsAnimationStyle {
            if (value == null) return APPLE
            return when (value.uppercase()) {
                "APPLE" -> APPLE
                "BRACCATO" -> BRACCATO
                "EXPRESSIVE", "GLOW", "SLIDE" -> EXPRESSIVE
                "SIMPLE", "FADE", "KARAOKE" -> SIMPLE
                "NONE" -> NONE
                else -> APPLE
            }
        }
    }
}

internal fun LyricsWordAnimationStyle.toUiStyle(): LyricsAnimationStyle =
    when (this) {
        LyricsWordAnimationStyle.Apple -> LyricsAnimationStyle.APPLE
        LyricsWordAnimationStyle.Expressive -> LyricsAnimationStyle.EXPRESSIVE
        LyricsWordAnimationStyle.Simple -> LyricsAnimationStyle.SIMPLE
        LyricsWordAnimationStyle.Braccato -> LyricsAnimationStyle.BRACCATO
    }

@Composable
fun WordLevelLyrics(
    mainText: String,
    words: List<WordTimestamp>,
    isActiveLine: Boolean,
    positionProvider: () -> Long,
    adjustedEndTimeMs: Long?,
    lyricStyle: TextStyle,
    lineColor: () -> Color,
    expressiveAccent: Color,
    isBackground: Boolean,
    focusedAlpha: () -> Float,
    alignment: TextAlign,
    textMeasurer: TextMeasurer,
    isPlaying: Boolean = true,
    animationStyle: LyricsAnimationStyle = LocalLyricsDisplayConfig.current.animationStyle.toUiStyle(),
    romanizedWords: List<WordTimestamp>? = null,
    romanizedText: String? = null,
    showSyllableRomanization: Boolean = false,
    prewarmMasks: Boolean = isActiveLine,
    useFixedTone: Boolean = true,
) {
    val vocalRange = remember(words) { lyricsWordAnimationRangeMs(words) }
    // Scroll focus can leave a row before its last word finishes.
    val isVocalActive by remember(isActiveLine, vocalRange, positionProvider) {
        derivedStateOf { isActiveLine || vocalRange?.contains(positionProvider()) == true }
    }
    when (animationStyle) {
        LyricsAnimationStyle.APPLE -> {
            AppleWordAnimation(
                mainText = mainText,
                words = words,
                isActiveLine = isActiveLine,
                positionProvider = positionProvider,
                adjustedEndTimeMs = adjustedEndTimeMs,
                lyricStyle = lyricStyle,
                lineColor = lineColor,
                expressiveAccent = expressiveAccent,
                isBackground = isBackground,
                focusedAlpha = focusedAlpha,
                alignment = alignment,
                textMeasurer = textMeasurer,
                isPlaying = isPlaying,
                romanizedWords = romanizedWords,
                romanizedText = romanizedText,
                showSyllableRomanization = showSyllableRomanization,
                prewarmMasks = prewarmMasks,
            )
        }

        LyricsAnimationStyle.BRACCATO -> {
            BraccatoWordAnimation(
                mainText = mainText,
                words = words,
                isActiveLine = isVocalActive,
                positionProvider = positionProvider,
                adjustedEndTimeMs = adjustedEndTimeMs,
                lyricStyle = lyricStyle,
                lineColor = lineColor,
                expressiveAccent = expressiveAccent,
                isBackground = isBackground,
                focusedAlpha = focusedAlpha,
                alignment = alignment,
                textMeasurer = textMeasurer,
                isPlaying = isPlaying,
                romanizedWords = romanizedWords,
                romanizedText = romanizedText,
                showSyllableRomanization = showSyllableRomanization,
                prewarmMasks = prewarmMasks,
            )
        }

        LyricsAnimationStyle.EXPRESSIVE -> {
            ExpressiveWordAnimation(
                useFixedTone = useFixedTone,
                mainText = mainText,
                words = words,
                isActiveLine = isVocalActive,
                positionProvider = positionProvider,
                adjustedEndTimeMs = adjustedEndTimeMs,
                lyricStyle = lyricStyle,
                lineColor = lineColor,
                expressiveAccent = expressiveAccent,
                focusedAlpha = focusedAlpha,
                alignment = alignment,
                textMeasurer = textMeasurer,
                isPlaying = isPlaying,
                romanizedWords = romanizedWords,
                romanizedText = romanizedText,
                showSyllableRomanization = showSyllableRomanization,
                prewarmMasks = prewarmMasks,
            )
        }

        LyricsAnimationStyle.SIMPLE -> {
            SimpleWordAnimation(
                mainText = mainText,
                words = words,
                isActiveLine = isActiveLine,
                positionProvider = positionProvider,
                lyricStyle = lyricStyle,
                lineColor = lineColor,
                expressiveAccent = expressiveAccent,
                focusedAlpha = focusedAlpha,
                alignment = alignment,
                textMeasurer = textMeasurer,
                isPlaying = isPlaying,
                romanizedWords = romanizedWords,
                romanizedText = romanizedText,
                showSyllableRomanization = showSyllableRomanization,
            )
        }

        LyricsAnimationStyle.NONE -> {}
    }
}
