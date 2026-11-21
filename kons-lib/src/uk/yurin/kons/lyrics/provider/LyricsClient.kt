/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Adapted for Kons (trimmed from Metrolist api/lyrics/LyricsClient.kt and repository/LyricsRepository.kt).
 */

package uk.yurin.kons.lyrics.provider

import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout
import uk.yurin.kons.lyrics.model.LyricsEntry
import uk.yurin.kons.lyrics.model.LyricsProvider
import uk.yurin.kons.lyrics.model.LyricsWithProvider

private val PLACEHOLDER_LYRIC =
    Regex("(?:test|sample|placeholder) (?:line|lyrics?)(?: \\d+)?[.!]?", RegexOption.IGNORE_CASE)

internal fun usableProviderLyrics(entries: List<LyricsEntry>): Boolean {
    val text = entries.map { it.text.trim() }.filter(String::isNotBlank)
    return text.isNotEmpty() && !text.all { PLACEHOLDER_LYRIC.matches(it) }
}

interface LyricsFetcher {
    suspend fun getLyrics(
        title: String,
        artist: String,
        duration: Long?,
        album: String? = null,
        provider: LyricsProvider = LyricsProvider.AUTO,
        providerOrder: List<LyricsProvider> = LyricsProvider.userConfigurable,
        enabledProviders: Set<LyricsProvider> = LyricsProvider.userConfigurable.toSet(),
    ): LyricsWithProvider?

    suspend fun getLyricsResults(
        title: String,
        artist: String,
        duration: Long?,
        album: String? = null,
        provider: LyricsProvider = LyricsProvider.AUTO,
    ): List<LyricsWithProvider> =
        listOfNotNull(getLyrics(title, artist, duration, album, provider))
}

class LyricsClient(
    httpClient: HttpClient,
) : LyricsFetcher {
    private val betterLyricsProvider = BetterLyricsProvider(httpClient)
    private val unisonLyricsProvider = UnisonProvider(httpClient)
    private val lrcLibProvider = LrcLibLyricsProvider(httpClient)
    private val lrcredLyricsProvider = LrcredLyricsProvider(httpClient)
    private val kuGouLyricsProvider = KuGouLyricsProvider(httpClient)
    private val paxsenixLyricsProvider = PaxsenixLyricsProvider(httpClient)

    override suspend fun getLyrics(
        title: String,
        artist: String,
        duration: Long?,
        album: String?,
        provider: LyricsProvider,
        providerOrder: List<LyricsProvider>,
        enabledProviders: Set<LyricsProvider>,
    ): LyricsWithProvider? {
        val durationSec = (duration ?: 0L) / 1000L
        return when (provider) {
            LyricsProvider.BETTERLYRICS ->
                result("BetterLyrics") { betterLyricsProvider.getLyrics(title, artist, duration, album) }

            LyricsProvider.LRCRED ->
                result("lrc.red") { lrcredLyricsProvider.getLyrics(title, artist, duration, album, videoId = null) }

            LyricsProvider.UNISON ->
                result("Unison") { unisonLyricsProvider.getLyrics(title, artist, duration, album, videoId = null) }

            LyricsProvider.LRCLIB ->
                result("LrcLib") { lrcLibProvider.getLyrics(title, artist, duration, album) }

            LyricsProvider.KUGOU ->
                result("KuGou") { kuGouLyricsProvider.getLyrics(title, artist, durationSec.toInt(), album) }

            LyricsProvider.PAXSENIX ->
                result("Paxsenix") { paxsenixLyricsProvider.getLyrics(title, artist, duration, album) }

            LyricsProvider.AUTO -> {
                val ordered = providerOrder.filter { it in enabledProviders && it != LyricsProvider.AUTO }
                var failure: Exception? = null
                var lyrics: LyricsWithProvider? = null
                for (candidate in ordered) {
                    try {
                        val candidateResult = withTimeout(PROVIDER_TIMEOUT_MS) {
                            getLyrics(title, artist, duration, album, candidate, providerOrder, enabledProviders)
                        } ?: continue
                        val parsed = LyricsUtils.parseLyrics(candidateResult.lyrics)
                        if (usableProviderLyrics(parsed) && (lyrics == null || LyricsUtils.hasPlaybackTiming(parsed))) {
                            lyrics = candidateResult
                        }
                        if (lyrics?.let { LyricsUtils.hasPlaybackTiming(LyricsUtils.parseLyrics(it.lyrics)) } == true) {
                            break
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        failure = error
                    }
                }
                if (lyrics == null) failure?.let { throw it }
                lyrics
            }
        }
    }

    private suspend fun result(
        provider: String,
        fetch: suspend () -> String?,
    ): LyricsWithProvider? = fetch()?.let { LyricsWithProvider(it, provider) }

    private companion object {
        const val PROVIDER_TIMEOUT_MS = 10_000L
    }
}
