/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Adapted for Kons (trimmed from Metrolist repository/LyricsProviderSearch.kt).
 */

package uk.yurin.kons.lyrics.provider

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import uk.yurin.kons.lyrics.model.LyricsEntry
import uk.yurin.kons.lyrics.model.LyricsProvider
import uk.yurin.kons.lyrics.model.LyricsProviderResult

data class LyricsProviderGroup(
    val provider: LyricsProvider,
    val expanded: Boolean = false,
    val loading: Boolean = false,
    val results: List<LyricsProviderResult>? = null,
    val failed: Boolean = false,
) {
    val hasResults: Boolean get() = !loading && !results.isNullOrEmpty()
}

class LyricsProviderSearch(
    scope: CoroutineScope,
    providers: List<LyricsProvider>,
    private val fetch: suspend (LyricsProvider) -> List<LyricsProviderResult>,
) {
    private var cancelled = false
    private val jobs = mutableMapOf<LyricsProvider, Job>()
    private val _groups = MutableStateFlow(
        providers.filter { it != LyricsProvider.AUTO }.distinct().map { LyricsProviderGroup(it, loading = true) },
    )
    val groups = _groups.asStateFlow()

    init {
        _groups.value.forEach { group ->
            val provider = group.provider
            jobs[provider] =
                scope.launch {
                    try {
                        val results = withTimeout(10_000L) { fetch(provider) }
                        currentCoroutineContext().ensureActive()
                        update(provider) { it.copy(loading = false, results = results) }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        currentCoroutineContext().ensureActive()
                        update(provider) { it.copy(loading = false, failed = true) }
                    }
                }
        }
    }

    fun toggle(provider: LyricsProvider) {
        if (cancelled) return
        update(provider) { if (it.hasResults) it.copy(expanded = !it.expanded) else it }
    }

    fun select(
        result: LyricsProviderResult,
        onSelect: (LyricsProviderResult) -> Unit,
    ) {
        if (cancelled || _groups.value.none { result in it.results.orEmpty() }) return
        cancel()
        onSelect(result)
    }

    fun cancel() {
        cancelled = true
        jobs.values.forEach(Job::cancel)
    }

    private fun update(
        provider: LyricsProvider,
        transform: (LyricsProviderGroup) -> LyricsProviderGroup,
    ) {
        _groups.update { groups -> groups.map { if (it.provider == provider) transform(it) else it } }
    }
}

internal fun lyricsResultPreview(lines: List<LyricsEntry>): String {
    val synced = LyricsUtils.hasPlaybackTiming(lines)
    return lines.joinToString("\n") { line ->
        if (!synced) {
            line.text
        } else {
            val time = line.time.coerceAtLeast(0)
            val minutes = (time / 60_000).toString().padStart(2, '0')
            val seconds = (time / 1_000 % 60).toString().padStart(2, '0')
            val hundredths = (time % 1_000 / 10).toString().padStart(2, '0')
            "[$minutes:$seconds.$hundredths] ${line.text}"
        }
    }
}
