package uk.yurin.kons.lyrics.host

import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.yurin.kons.lyrics.model.AgentInfo
import uk.yurin.kons.lyrics.model.LyricsEntry
import uk.yurin.kons.lyrics.model.LyricsProvider
import uk.yurin.kons.lyrics.model.LyricsProviderResult
import uk.yurin.kons.lyrics.model.LyricsTimingKind
import uk.yurin.kons.lyrics.model.MlxMeta
import uk.yurin.kons.lyrics.model.lyricsProviderLabel
import uk.yurin.kons.lyrics.provider.LyricsClient
import uk.yurin.kons.lyrics.provider.LyricsFetcher
import uk.yurin.kons.lyrics.provider.LyricsProviderSearch
import uk.yurin.kons.lyrics.provider.LyricsUtils
import uk.yurin.kons.lyrics.provider.MlxParser
import uk.yurin.kons.lyrics.provider.createLyricsHttpClient
import uk.yurin.kons.lyrics.provider.lyricsResultPreview
import uk.yurin.kons.lyrics.provider.lyricsTimingKind
import uk.yurin.kons.mpris.MediaArtworkLoader
import uk.yurin.kons.scope.MediaControls
import uk.yurin.kons.scope.MediaPlayerSummary
import uk.yurin.kons.scope.MediaTrack
import java.util.concurrent.atomic.AtomicBoolean

enum class LyricsLoadStatus {
    Idle,
    Unwhitelisted,
    Disabled,
    Loading,
    Ready,
    NotFound,
    Error,
}

@androidx.compose.runtime.Immutable
data class LyricsUiState(
    val status: LyricsLoadStatus = LyricsLoadStatus.Idle,
    val playerKey: String? = null,
    val playerName: String? = null,
    val track: MediaTrack? = null,
    val entries: List<LyricsEntry> = emptyList(),
    val meta: MlxMeta? = null,
    val agents: Map<String, AgentInfo> = emptyMap(),
    val songwriters: List<String> = emptyList(),
    val provider: String? = null,
    val offsetMs: Int = 0,
    val errorMessage: String? = null,
    val searchOpen: Boolean = false,
    val searchTitle: String = "",
    val searchArtist: String = "",
    val isSearching: Boolean = false,
    val searchResults: List<LyricsProviderResult> = emptyList(),
)

data class LyricsHostConfig(
    val enabled: Boolean = true,
    val whitelist: Set<String> = DefaultLyricsWhitelist,
    val providerOrder: List<LyricsProvider> = LyricsProvider.userConfigurable,
)

private data class ActivePlayerIdentity(
    val busName: String,
    val identity: String,
    val desktopEntry: String?,
) {
    fun toSummary(): MediaPlayerSummary =
        MediaPlayerSummary(
            busName = busName,
            identity = identity,
            desktopEntry = desktopEntry,
        )
}

private data class TrackIdentity(
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
)

private data class LyricsMediaSnapshot(
    val player: ActivePlayerIdentity?,
    val trackIdentity: TrackIdentity?,
    val mediaTrack: MediaTrack?,
)

private data class LyricsFetchTrigger(
    val player: ActivePlayerIdentity?,
    val track: TrackIdentity?,
    val mediaTrack: MediaTrack?,
    val config: LyricsHostConfig,
    val refreshEpoch: Int,
)

private fun MediaTrack.durationMillis(): Long = ((lengthMicros ?: 0L) / 1_000L).coerceAtLeast(0L)

class LyricsHost(
    parentScope: CoroutineScope,
    private val media: MediaControls,
    private val httpClient: HttpClient = createLyricsHttpClient(),
    private val cacheStore: LyricsCacheStore = LyricsCacheStore.default(),
    private val ownsHttpClient: Boolean = false,
    private val clockMs: () -> Long = System::currentTimeMillis,
    initialConfig: LyricsHostConfig = LyricsHostConfig(),
    private val fetcher: LyricsFetcher = LyricsClient(httpClient),
) : AutoCloseable {
    constructor(
        parentScope: CoroutineScope,
        media: MediaControls,
    ) : this(
        parentScope = parentScope,
        media = media,
        httpClient = createLyricsHttpClient(),
        ownsHttpClient = true,
    )

    private val scopeJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + scopeJob + CoroutineName("kons-lyrics"))

    private val configFlow = MutableStateFlow(initialConfig)
    private val refreshEpochFlow = MutableStateFlow(0)
    private val _state = MutableStateFlow(LyricsUiState())
    val state: StateFlow<LyricsUiState> = _state.asStateFlow()

    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private var observationJob: Job? = null
    private var searchJob: Job? = null
    private var activeSearch: LyricsProviderSearch? = null
    private var lastHandledRefreshEpoch = 0
    private var lastCacheKey: String? = null

    fun start() {
        if (closed.get() || !started.compareAndSet(false, true)) return
        val mediaIdentityFlow =
            media.state
                .map { session ->
                    val active = session.activePlayer
                    val player = active?.let {
                        ActivePlayerIdentity(
                            busName = it.busName,
                            identity = it.identity,
                            desktopEntry = it.desktopEntry,
                        )
                    }
                    val fullTrack = active?.track
                    val trackKey = fullTrack?.let {
                        TrackIdentity(
                            title = it.title,
                            artist = it.artistText,
                            album = it.album.orEmpty(),
                            durationMs = it.durationMillis(),
                        )
                    }
                    LyricsMediaSnapshot(player, trackKey, fullTrack)
                }.distinctUntilChanged { old, new ->
                    old.player == new.player && old.trackIdentity == new.trackIdentity
                }

        observationJob = scope.launch {
            combine(mediaIdentityFlow, configFlow, refreshEpochFlow) { snap, config, epoch ->
                LyricsFetchTrigger(
                    player = snap.player,
                    track = snap.trackIdentity,
                    mediaTrack = snap.mediaTrack,
                    config = config,
                    refreshEpoch = epoch,
                )
            }.collectLatest { trigger ->
                handleTrigger(trigger)
            }
        }
    }

    private suspend fun handleTrigger(trigger: LyricsFetchTrigger) {
        val forceRefresh = trigger.refreshEpoch != lastHandledRefreshEpoch
        lastHandledRefreshEpoch = trigger.refreshEpoch

        val playerSummary = trigger.player?.toSummary()
        val track = trigger.mediaTrack
        if (playerSummary == null || track == null || track.title.isBlank()) {
            cancelActiveSearch()
            lastCacheKey = null
            _state.value = LyricsUiState(
                status = LyricsLoadStatus.Idle,
                playerKey = playerSummary?.let(::extractPlayerWhitelistKey),
                playerName = playerSummary?.identity,
                track = track,
            )
            return
        }

        val playerKey = extractPlayerWhitelistKey(playerSummary)
        val playerName = playerSummary.identity.ifBlank { playerKey }
        if (!trigger.config.enabled) {
            cancelActiveSearch()
            lastCacheKey = null
            _state.value = LyricsUiState(
                status = LyricsLoadStatus.Disabled,
                playerKey = playerKey,
                playerName = playerName,
                track = track,
            )
            return
        }

        // Strict whitelist boundary: unwhitelisted players must never touch cache or HTTP.
        if (!matchesLyricsWhitelist(playerSummary, trigger.config.whitelist)) {
            cancelActiveSearch()
            lastCacheKey = null
            _state.value = LyricsUiState(
                status = LyricsLoadStatus.Unwhitelisted,
                playerKey = playerKey,
                playerName = playerName,
                track = track,
            )
            return
        }

        val durationMs = track.durationMillis()
        val key = cacheStore.cacheKey(track.title, track.artistText, durationMs)
        val trackChanged = key != lastCacheKey
        if (trackChanged) {
            cancelActiveSearch()
        }
        lastCacheKey = key

        val existingRecord = withContext(Dispatchers.IO) {
            cacheStore.read(key, nowEpochMs = clockMs(), allowExpiredNegative = forceRefresh)
        }
        val preservedOffset = existingRecord?.offsetMs ?: if (trackChanged) 0 else _state.value.offsetMs

        if (!forceRefresh && existingRecord != null) {
            if (existingRecord.found && !existingRecord.rawLyrics.isNullOrBlank()) {
                val parsed = MlxParser.parse(existingRecord.rawLyrics)
                _state.update { prev ->
                    prev.copy(
                        status = LyricsLoadStatus.Ready,
                        playerKey = playerKey,
                        playerName = playerName,
                        track = track,
                        entries = parsed.lines,
                        meta = parsed.meta,
                        agents = parsed.agents,
                        songwriters = parsed.song.songwriters,
                        provider = existingRecord.provider ?: lyricsProviderLabel(parsed.meta.provider, parsed),
                        offsetMs = existingRecord.offsetMs,
                        errorMessage = null,
                    )
                }
                return
            } else if (!existingRecord.found) {
                _state.update { prev ->
                    prev.copy(
                        status = LyricsLoadStatus.NotFound,
                        playerKey = playerKey,
                        playerName = playerName,
                        track = track,
                        entries = emptyList(),
                        meta = null,
                        agents = emptyMap(),
                        songwriters = emptyList(),
                        provider = null,
                        offsetMs = existingRecord.offsetMs,
                        errorMessage = null,
                    )
                }
                return
            }
        }

        _state.update { prev ->
            LyricsUiState(
                status = LyricsLoadStatus.Loading,
                playerKey = playerKey,
                playerName = playerName,
                track = track,
                offsetMs = preservedOffset,
                searchOpen = if (trackChanged) false else prev.searchOpen,
                searchTitle = if (trackChanged) "" else prev.searchTitle,
                searchArtist = if (trackChanged) "" else prev.searchArtist,
                isSearching = if (trackChanged) false else prev.isSearching,
                searchResults = if (trackChanged) emptyList() else prev.searchResults,
            )
        }

        val order = trigger.config.providerOrder.ifEmpty { LyricsProvider.userConfigurable }
        val fetchResult = try {
            withContext(Dispatchers.IO) {
                fetcher.getLyrics(
                    title = track.title,
                    artist = track.artistText,
                    duration = durationMs.takeIf { it > 0L },
                    album = track.album?.takeIf { it.isNotBlank() },
                    provider = LyricsProvider.AUTO,
                    providerOrder = order,
                    enabledProviders = order.toSet(),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { prev ->
                prev.copy(
                    status = LyricsLoadStatus.Error,
                    playerKey = playerKey,
                    playerName = playerName,
                    track = track,
                    entries = emptyList(),
                    errorMessage = e.message ?: "Failed to load lyrics",
                )
            }
            return
        }

        val parsedDoc = fetchResult?.lyrics?.let { raw ->
            runCatching { MlxParser.parse(raw) }.getOrNull()
        }
        val parsedEntries = parsedDoc?.lines.orEmpty()

        if (fetchResult != null && parsedDoc != null && parsedEntries.isNotEmpty()) {
            val providerLabel = lyricsProviderLabel(fetchResult.provider, parsedDoc) ?: fetchResult.provider
            withContext(Dispatchers.IO) {
                cacheStore.write(
                    key,
                    CachedLyricsRecord(
                        found = true,
                        rawLyrics = fetchResult.lyrics,
                        provider = providerLabel,
                        offsetMs = preservedOffset,
                        fetchedAtEpochMs = clockMs(),
                    ),
                )
            }
            _state.update { prev ->
                prev.copy(
                    status = LyricsLoadStatus.Ready,
                    playerKey = playerKey,
                    playerName = playerName,
                    track = track,
                    entries = parsedEntries,
                    meta = parsedDoc.meta,
                    agents = parsedDoc.agents,
                    songwriters = parsedDoc.song.songwriters,
                    provider = providerLabel,
                    offsetMs = preservedOffset,
                    errorMessage = null,
                )
            }
        } else {
            withContext(Dispatchers.IO) {
                cacheStore.write(
                    key,
                    CachedLyricsRecord(
                        found = false,
                        rawLyrics = null,
                        provider = null,
                        offsetMs = preservedOffset,
                        fetchedAtEpochMs = clockMs(),
                    ),
                )
            }
            _state.update { prev ->
                prev.copy(
                    status = LyricsLoadStatus.NotFound,
                    playerKey = playerKey,
                    playerName = playerName,
                    track = track,
                    entries = emptyList(),
                    meta = null,
                    agents = emptyMap(),
                    songwriters = emptyList(),
                    provider = null,
                    offsetMs = preservedOffset,
                    errorMessage = null,
                )
            }
        }
    }

    fun updateConfig(config: LyricsHostConfig) {
        configFlow.value = config
    }

    fun refresh() {
        if (closed.get()) return
        val status = _state.value.status
        if (status == LyricsLoadStatus.Unwhitelisted || status == LyricsLoadStatus.Disabled) return
        refreshEpochFlow.update { it + 1 }
    }

    fun setOffsetMs(offsetMs: Int) {
        val clamped = offsetMs.coerceIn(-10_000, 10_000)
        _state.update { it.copy(offsetMs = clamped) }
        val key = lastCacheKey ?: return
        scope.launch(Dispatchers.IO) {
            cacheStore.updateOffset(key, clamped, clockMs())
        }
    }

    fun openManualSearch(
        title: String? = null,
        artist: String? = null,
    ) {
        val current = _state.value
        if (current.status == LyricsLoadStatus.Unwhitelisted || current.status == LyricsLoadStatus.Disabled) return
        _state.update { prev ->
            prev.copy(
                searchOpen = true,
                searchTitle = title ?: prev.track?.title.orEmpty(),
                searchArtist = artist ?: prev.track?.artistText.orEmpty(),
            )
        }
    }

    fun closeManualSearch() {
        cancelActiveSearch()
        _state.update { prev ->
            prev.copy(
                searchOpen = false,
                isSearching = false,
            )
        }
    }

    fun startManualSearch(
        title: String,
        artist: String,
    ) {
        if (closed.get()) return
        val current = _state.value
        val activePlayer = media.state.value.activePlayer ?: return
        val cfg = configFlow.value
        if (!cfg.enabled || !matchesLyricsWhitelist(activePlayer, cfg.whitelist)) return

        val queryTitle = title.trim()
        if (queryTitle.isEmpty()) return
        val queryArtist = artist.trim()
        val track = current.track
        val providers = cfg.providerOrder.filter { it != LyricsProvider.AUTO }.ifEmpty { LyricsProvider.userConfigurable }

        cancelActiveSearch()
        _state.update { prev ->
            prev.copy(
                searchOpen = true,
                searchTitle = queryTitle,
                searchArtist = queryArtist,
                isSearching = true,
                searchResults = emptyList(),
            )
        }

        val searchScope = CoroutineScope(scope.coroutineContext + Dispatchers.IO)
        val search = LyricsProviderSearch(searchScope, providers) { provider ->
            val rawResults = fetcher.getLyricsResults(
                title = queryTitle,
                artist = queryArtist,
                duration = track?.durationMillis()?.takeIf { it > 0L },
                album = track?.album?.takeIf { it.isNotBlank() },
                provider = provider,
            )
            rawResults.mapNotNull { res ->
                val doc = runCatching { MlxParser.parse(res.lyrics) }.getOrNull() ?: return@mapNotNull null
                if (doc.lines.isEmpty()) return@mapNotNull null
                LyricsProviderResult(
                    provider = provider,
                    providerName = lyricsProviderLabel(res.provider, doc) ?: res.provider,
                    lyrics = res.lyrics,
                    timingKind = lyricsTimingKind(doc.lines),
                    song = doc.song,
                    preview = lyricsResultPreview(doc.lines),
                )
            }
        }
        activeSearch = search
        searchJob = scope.launch {
            search.groups.collect { groups ->
                val stillLoading = groups.any { it.loading }
                val flattened = groups.flatMap { it.results.orEmpty() }
                    .sortedBy {
                        when (it.timingKind) {
                            LyricsTimingKind.WORD_SYNCED -> 0
                            LyricsTimingKind.LINE_SYNCED -> 1
                            LyricsTimingKind.UNSYNCED -> 2
                        }
                    }
                _state.update { prev ->
                    prev.copy(
                        isSearching = stillLoading,
                        searchResults = flattened,
                    )
                }
            }
        }
    }

    fun selectSearchResult(result: LyricsProviderResult) {
        val current = _state.value
        val activePlayer = media.state.value.activePlayer
        val cfg = configFlow.value
        if (activePlayer != null && (!cfg.enabled || !matchesLyricsWhitelist(activePlayer, cfg.whitelist))) {
            return
        }
        cancelActiveSearch()
        val parsed = runCatching { MlxParser.parse(result.lyrics) }.getOrNull() ?: return
        val key = lastCacheKey ?: current.track?.let { cacheStore.cacheKey(it.title, it.artistText, it.durationMillis()) }
        val offset = current.offsetMs
        if (key != null) {
            scope.launch(Dispatchers.IO) {
                cacheStore.write(
                    key,
                    CachedLyricsRecord(
                        found = true,
                        rawLyrics = result.lyrics,
                        provider = result.providerName,
                        offsetMs = offset,
                        fetchedAtEpochMs = clockMs(),
                    ),
                )
            }
        }
        _state.update { prev ->
            prev.copy(
                status = LyricsLoadStatus.Ready,
                entries = parsed.lines,
                meta = parsed.meta,
                agents = parsed.agents,
                songwriters = parsed.song.songwriters,
                provider = result.providerName,
                errorMessage = null,
                searchOpen = false,
                isSearching = false,
            )
        }
    }

    fun currentLineAt(positionMs: Long): String? {
        val st = _state.value
        if (st.status != LyricsLoadStatus.Ready || st.entries.isEmpty()) return null
        if (!LyricsUtils.hasPlaybackTiming(st.entries)) return null
        val adjustedPos = LyricsUtils.lyricsPositionForOffset(positionMs.coerceAtLeast(0L), st.offsetMs)
        val idx = LyricsUtils.findCurrentLineIndex(st.entries, adjustedPos)
        if (idx !in st.entries.indices) return null
        return st.entries[idx].text.trim().takeIf { it.isNotEmpty() }
    }

    fun createArtworkLoader(): MediaArtworkLoader = MediaArtworkLoader(httpClient)

    private fun cancelActiveSearch() {
        searchJob?.cancel()
        searchJob = null
        activeSearch?.cancel()
        activeSearch = null
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        if (ownsHttpClient) {
            scopeJob.invokeOnCompletion { runCatching { httpClient.close() } }
        }
        cancelActiveSearch()
        observationJob?.cancel()
        scopeJob.cancel()
    }

    suspend fun awaitClosed() {
        scopeJob.join()
    }
}
