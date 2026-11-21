// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell.applets.media

import androidx.compose.ui.text.style.TextAlign
import kotlinx.serialization.Serializable
import uk.yurin.kons.lyrics.host.DefaultLyricsWhitelist
import uk.yurin.kons.lyrics.host.LyricsHostConfig
import uk.yurin.kons.lyrics.model.LyricsDisplayConfig
import uk.yurin.kons.lyrics.model.LyricsProvider
import uk.yurin.kons.lyrics.model.LyricsWordAnimationStyle

@Serializable
internal data class MediaPreferences(
    val lyricsEnabled: Boolean = true,
    val showTopbarLyric: Boolean = true,
    val playerWhitelist: Set<String> = DefaultLyricsWhitelist,
    val animationStyle: LyricsWordAnimationStyle = LyricsWordAnimationStyle.Apple,
    val fontSizeSp: Float = 20f,
    val enabledProviders: List<LyricsProvider> = LyricsProvider.userConfigurable,
) {
    fun toHostConfig(): LyricsHostConfig =
        LyricsHostConfig(
            enabled = lyricsEnabled,
            whitelist = playerWhitelist,
            providerOrder = enabledProviders.ifEmpty { LyricsProvider.userConfigurable },
        )

    fun toDisplayConfig(): LyricsDisplayConfig =
        LyricsDisplayConfig(
            animationStyle = animationStyle,
            fontSizeSp = fontSizeSp.coerceIn(14f, 32f),
            textAlign = TextAlign.Start,
        )
}
