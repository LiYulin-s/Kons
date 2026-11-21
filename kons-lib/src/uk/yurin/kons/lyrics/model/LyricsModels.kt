/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Adapted for Kons (trimmed from Metrolist model/Lyrics.kt and model/Models.kt).
 */

package uk.yurin.kons.lyrics.model

import androidx.compose.runtime.Immutable
import androidx.compose.ui.text.style.TextAlign
import kotlinx.serialization.Serializable

@Serializable
data class WordTimestamp(
    val text: String,
    val startTime: Double,
    val endTime: Double,
    val hasTrailingSpace: Boolean = true,
    val isBackground: Boolean = false,
    val isLineTimed: Boolean = false,
)

@Serializable
data class LyricsEntry(
    val time: Long,
    val text: String,
    val words: List<WordTimestamp>? = null,
    val agent: String? = null,
    val endTime: Long? = null,
    val isBackground: Boolean = false,
    val translatedText: String? = null,
    val romanizedText: String? = null,
    val romanizedWords: List<WordTimestamp>? = null,
    val songPart: String? = null,
    val backgroundText: String? = null,
    val backgroundTranslatedText: String? = null,
    val translationLanguage: String? = null,
    val translationMode: String = "Literal",
) : Comparable<LyricsEntry> {
    override fun compareTo(other: LyricsEntry): Int = (time - other.time).toInt()

    companion object {
        val HEAD_LYRICS_ENTRY = LyricsEntry(0L, "")
    }
}

enum class AgentType {
    PERSON,
    GROUP,
    OTHER,
    ;

    companion object {
        fun fromString(value: String): AgentType =
            when (value.trim().lowercase()) {
                "group" -> GROUP
                "other" -> OTHER
                else -> PERSON
            }
    }
}

@Serializable
data class AgentInfo(
    val id: String,
    val type: AgentType,
    val name: String? = null,
    val color: String? = null,
)

@Serializable
data class MlxMeta(
    val version: String = "1.0",
    val lyricSource: String? = null,
    val lastFetched: String? = null,
    val ignoreRetiming: Boolean = false,
    val provider: String? = null,
    val subprovider: String? = null,
    val sourceFormat: String? = null,
    val syncType: String? = null,
    val sourceId: String? = null,
    val curator: String? = null,
    val lyricsCurator: String? = null,
    val lyricsCuratorId: String? = null,
    val copyright: String? = null,
)

@Serializable
data class MlxSong(
    val title: String? = null,
    val artist: String? = null,
    val youtubeId: String? = null,
    val songwriters: List<String> = emptyList(),
    val album: String? = null,
    val durationMs: Long? = null,
    val isrc: String? = null,
    val platformId: String? = null,
    val language: String? = null,
    val romanizationLanguage: String? = null,
    val translationLanguage: String? = null,
)

@Serializable
data class MlxColors(
    val background: String? = null,
    val text: String? = null,
    val highlight: String? = null,
)

@Serializable
data class MlxSongPart(
    val name: String,
    val startMs: Long,
    val endMs: Long? = null,
)

data class MlxDocument(
    val meta: MlxMeta = MlxMeta(),
    val song: MlxSong = MlxSong(),
    val agents: Map<String, AgentInfo> = emptyMap(),
    val lines: List<LyricsEntry> = emptyList(),
    val songParts: List<MlxSongPart> = emptyList(),
    val colors: MlxColors? = null,
)

enum class LyricsProvider(val displayName: String) {
    AUTO("Auto"),
    BETTERLYRICS("BetterLyrics"),
    LRCRED("lrc.red"),
    UNISON("Unison"),
    LRCLIB("LrcLib"),
    KUGOU("KuGou"),
    PAXSENIX("Paxsenix"),
    ;

    companion object {
        val userConfigurable: List<LyricsProvider> =
            listOf(BETTERLYRICS, LRCRED, UNISON, LRCLIB, KUGOU, PAXSENIX)

        fun parseToken(token: String): LyricsProvider? {
            val t = token.trim()
            if (t.isEmpty()) return null
            entries.find { it.name.equals(t, ignoreCase = true) }?.let { return it }
            return when (t.lowercase()) {
                "betterlyrics" -> BETTERLYRICS
                "lrc.red", "lrcred" -> LRCRED
                "unison" -> UNISON
                "lrclib" -> LRCLIB
                "kugou" -> KUGOU
                "paxsenix" -> PAXSENIX
                "auto" -> AUTO
                else -> null
            }
        }
    }
}

data class LyricsWithProvider(
    val lyrics: String,
    val provider: String,
    val isComplete: Boolean = true,
)

enum class LyricsTimingKind {
    UNSYNCED,
    LINE_SYNCED,
    WORD_SYNCED,
}

data class LyricsProviderResult(
    val provider: LyricsProvider,
    val providerName: String,
    val lyrics: String,
    val timingKind: LyricsTimingKind,
    val song: MlxSong = MlxSong(),
    val preview: String = "",
)

val LyricsProvider.supportedTimingKinds: Set<LyricsTimingKind>
    get() = when (this) {
        LyricsProvider.AUTO -> emptySet()
        LyricsProvider.KUGOU -> setOf(LyricsTimingKind.LINE_SYNCED)
        LyricsProvider.LRCLIB -> setOf(LyricsTimingKind.LINE_SYNCED, LyricsTimingKind.UNSYNCED)
        LyricsProvider.UNISON -> setOf(LyricsTimingKind.LINE_SYNCED, LyricsTimingKind.WORD_SYNCED, LyricsTimingKind.UNSYNCED)
        LyricsProvider.BETTERLYRICS, LyricsProvider.LRCRED, LyricsProvider.PAXSENIX ->
            setOf(LyricsTimingKind.LINE_SYNCED, LyricsTimingKind.WORD_SYNCED)
    }

fun lyricsProviderLabel(provider: String?, document: MlxDocument?): String? =
    document?.meta?.subprovider?.takeIf(String::isNotBlank)?.let { sub ->
        if (provider != null) "$provider/$sub" else sub
    } ?: provider

enum class LyricsWordAnimationStyle {
    Apple,
    Expressive,
    Simple,
    Braccato,
    ;

    companion object {
        fun parse(name: String?): LyricsWordAnimationStyle =
            entries.firstOrNull { it.name.equals(name?.trim(), ignoreCase = true) } ?: Apple
    }
}

@Immutable
data class LyricsDisplayConfig(
    val animationStyle: LyricsWordAnimationStyle = LyricsWordAnimationStyle.Apple,
    val fontSizeSp: Float = 20f,
    val lineSpacing: Float = 1.25f,
    val glowEffect: Boolean = true,
    val respectAgentPositioning: Boolean = true,
    val textAlign: TextAlign = TextAlign.Start,
)
