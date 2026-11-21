// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.lyrics

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import uk.yurin.kons.lyrics.host.CachedLyricsRecord
import uk.yurin.kons.lyrics.host.DefaultLyricsWhitelist
import uk.yurin.kons.lyrics.host.LyricsCacheStore
import uk.yurin.kons.lyrics.host.LyricsHost
import uk.yurin.kons.lyrics.host.LyricsHostConfig
import uk.yurin.kons.lyrics.host.LyricsLoadStatus
import uk.yurin.kons.lyrics.host.matchesLyricsWhitelist
import uk.yurin.kons.lyrics.host.normalizePlayerToken
import uk.yurin.kons.lyrics.model.LyricsProvider
import uk.yurin.kons.lyrics.provider.LrcLibLyricsProvider
import uk.yurin.kons.lyrics.provider.LyricsClient
import uk.yurin.kons.lyrics.provider.LyricsProviderSearch
import uk.yurin.kons.lyrics.provider.MlxParser
import uk.yurin.kons.lyrics.provider.lrcToMlx
import uk.yurin.kons.lyrics.provider.parseTtmlToMlx
import uk.yurin.kons.scope.MediaControls
import uk.yurin.kons.scope.MediaPlayerSummary
import uk.yurin.kons.scope.MediaSessionState
import uk.yurin.kons.scope.MediaTrack

private class FakeMediaControls(
    initial: MediaSessionState = MediaSessionState(),
) : MediaControls {
    val flow = MutableStateFlow(initial)
    override val state: StateFlow<MediaSessionState> = flow.asStateFlow()
    override fun selectPlayer(busName: String) { flow.value = flow.value.copy(activeBusName = busName) }
    override suspend fun playPause(): String? = null
    override suspend fun next(): String? = null
    override suspend fun previous(): String? = null
    override suspend fun stop(): String? = null
    override suspend fun seekTo(positionMicros: Long): String? = null
    override suspend fun seekBy(deltaMicros: Long): String? = null
    override suspend fun raise(): String? = null
}

class LyricsEngineTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun parsesTtmlWordTimingsMlxAndLrc() {
        val ttml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
              <head>
                <metadata>
                  <ttm:agent type="person" xml:id="v1"/>
                  <ttm:agent type="person" xml:id="v2"/>
                </metadata>
              </head>
              <body>
                <div>
                  <p begin="00:01.000" end="00:04.000" ttm:agent="v1">
                    <span begin="00:01.000" end="00:02.000">Hello </span>
                    <span begin="00:02.000" end="00:03.500">world</span>
                  </p>
                  <p begin="00:04.500" end="00:07.000" ttm:agent="v2">
                    <span begin="00:04.500" end="00:06.500">Reply line</span>
                  </p>
                </div>
              </body>
            </tt>
        """.trimIndent()
        val mlxFromTtml = parseTtmlToMlx(ttml, title = "Title", artist = "Artist", source = "BetterLyrics")
        val docTtml = MlxParser.parse(mlxFromTtml)
        assertEquals(2, docTtml.lines.size)
        val firstLine = docTtml.lines[0]
        assertEquals(1_000L, firstLine.time)
        assertEquals("Hello world", firstLine.text)
        assertNotNull(firstLine.agent)
        assertNotNull(docTtml.lines[1].agent)
        assertTrue(firstLine.agent != docTtml.lines[1].agent)
        val words = assertNotNull(firstLine.words)
        assertEquals(2, words.size)
        assertEquals("Hello", words[0].text.trim())

        val mlxFromLrc = assertNotNull(lrcToMlx("[00:10.50] First line\n[00:15.00] Second line", "Title", "Artist", source = "LrcLib"))
        val docLrc = MlxParser.parse(mlxFromLrc)
        assertEquals(2, docLrc.lines.size)
        assertEquals(10_500L, docLrc.lines[0].time)
        assertEquals("First line", docLrc.lines[0].text)
        assertEquals(15_000L, docLrc.lines[1].time)
        assertEquals("Second line", docLrc.lines[1].text)
    }

    @Test
    fun whitelistPermitsMusicPlayersAndBlocksBrowsersAndVideoPlayers() {
        assertEquals("spotify", normalizePlayerToken("org.mpris.MediaPlayer2.spotify"))
        assertEquals("firefox", normalizePlayerToken("org.mpris.MediaPlayer2.firefox.instance_1_23"))

        assertTrue(matchesLyricsWhitelist(MediaPlayerSummary("org.mpris.MediaPlayer2.spotify", "Spotify", "spotify"), DefaultLyricsWhitelist))
        assertTrue(matchesLyricsWhitelist(MediaPlayerSummary("org.mpris.MediaPlayer2.amberol.instance_2", "Amberol", "io.bassi.Amberol"), DefaultLyricsWhitelist))
        assertTrue(matchesLyricsWhitelist(MediaPlayerSummary("org.mpris.MediaPlayer2.lollypop", "Lollypop", "org.gnome.Lollypop"), DefaultLyricsWhitelist))
        assertTrue(matchesLyricsWhitelist(MediaPlayerSummary("org.mpris.MediaPlayer2.chromium.instance_1", "YouTube Music", "music.youtube.desktop"), DefaultLyricsWhitelist))

        assertFalse(matchesLyricsWhitelist(MediaPlayerSummary("org.mpris.MediaPlayer2.firefox.instance_1", "Mozilla Firefox", "firefox"), DefaultLyricsWhitelist))
        assertFalse(matchesLyricsWhitelist(MediaPlayerSummary("org.mpris.MediaPlayer2.chromium.instance_9", "Chromium", "chromium"), DefaultLyricsWhitelist))
        assertFalse(matchesLyricsWhitelist(MediaPlayerSummary("org.mpris.MediaPlayer2.mpv", "mpv", "mpv"), DefaultLyricsWhitelist))
        assertFalse(matchesLyricsWhitelist(MediaPlayerSummary("org.mpris.MediaPlayer2.vlc", "VLC media player", "vlc"), DefaultLyricsWhitelist))
    }

    @Test
    fun mockEngineFetchesFromLrcLibAndSupportsConcurrentSearch() = runBlocking {
        val mockEngine = MockEngine { request ->
            when {
                request.url.host == "lrclib.net" -> respond(
                    content = """
                        [
                          {
                            "id": 99,
                            "name": "Starlight",
                            "artistName": "Muse",
                            "albumName": "Black Holes",
                            "duration": 240.0,
                            "instrumental": false,
                            "syncedLyrics": "[00:05.00] Hold you in my arms\n[00:10.00] I just wanted to hold"
                          }
                        ]
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
                else -> respond(
                    content = "{}",
                    status = HttpStatusCode.NotFound,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }
        }
        HttpClient(mockEngine).use { http ->
            val lrcLib = LrcLibLyricsProvider(http)
            val mlx = assertNotNull(lrcLib.getLyrics("Starlight", "Muse", 240_000L, "Black Holes"))
            assertTrue(mlx.contains("Hold you in my arms"))

            val client = LyricsClient(http)
            val auto = assertNotNull(
                client.getLyrics(
                    title = "Starlight",
                    artist = "Muse",
                    duration = 240_000L,
                    providerOrder = listOf(LyricsProvider.BETTERLYRICS, LyricsProvider.LRCLIB),
                    enabledProviders = setOf(LyricsProvider.BETTERLYRICS, LyricsProvider.LRCLIB),
                ),
            )
            assertEquals("LrcLib", auto.provider)

            val search = LyricsProviderSearch(this, listOf(LyricsProvider.BETTERLYRICS, LyricsProvider.LRCLIB)) { p ->
                val raw = client.getLyrics("Starlight", "Muse", 240_000L, provider = p)
                listOfNotNull(raw?.let {
                    val doc = MlxParser.parse(it.lyrics)
                    uk.yurin.kons.lyrics.model.LyricsProviderResult(
                        provider = p,
                        providerName = it.provider,
                        lyrics = it.lyrics,
                        timingKind = uk.yurin.kons.lyrics.model.LyricsTimingKind.LINE_SYNCED,
                        song = doc.song,
                    )
                })
            }
            val settled = withTimeout(5_000L) {
                search.groups.first { groups -> groups.none { it.loading } }
            }
            assertEquals(1, settled.first { it.provider == LyricsProvider.LRCLIB }.results?.size)
            assertTrue(settled.first { it.provider == LyricsProvider.BETTERLYRICS }.results.isNullOrEmpty())
        }
    }

    @Test
    fun lyricsHostEnforcesStrictWhitelistCacheAndNegativeTtl() = runBlocking {
        val httpHits = AtomicInteger(0)
        var returnFoundLyrics = true
        val engine = MockEngine { request ->
            httpHits.incrementAndGet()
            if (request.url.host == "lrclib.net" && returnFoundLyrics) {
                respond(
                    content = """
                        [
                          {
                            "id": 12,
                            "name": "Echoes",
                            "artistName": "Pink Floyd",
                            "duration": 180.0,
                            "instrumental": false,
                            "syncedLyrics": "[00:02.00] Overhead the albatross\n[00:06.00] Hangs motionless upon the air"
                          }
                        ]
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            } else {
                respond("[]", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }

        val http = HttpClient(engine)
        val cache = LyricsCacheStore(tempDir)
        var nowMs = 1_000_000_000L
        val media = FakeMediaControls(
            MediaSessionState(
                players = listOf(
                    MediaPlayerSummary(
                        busName = "org.mpris.MediaPlayer2.firefox.instance_42",
                        identity = "Firefox",
                        desktopEntry = "firefox",
                        track = MediaTrack(title = "Echoes", artists = listOf("Pink Floyd"), lengthMicros = 180_000_000L),
                    ),
                ),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val host = LyricsHost(
            parentScope = scope,
            media = media,
            httpClient = http,
            cacheStore = cache,
            ownsHttpClient = false,
            clockMs = { nowMs },
            initialConfig = LyricsHostConfig(
                enabled = true,
                whitelist = DefaultLyricsWhitelist,
                providerOrder = listOf(LyricsProvider.LRCLIB),
            ),
        )

        try {
            host.start()
            val unwhitelisted = withTimeout(5_000L) {
                host.state.first { it.status == LyricsLoadStatus.Unwhitelisted }
            }
            assertEquals("firefox", unwhitelisted.playerKey)
            // Strict guarantee: unwhitelisted players trigger zero HTTP calls and zero cache writes.
            assertEquals(0, httpHits.get())
            assertTrue(Files.list(tempDir).use { it.count() } == 0L)

            // Switch to whitelisted player -> single HTTP fetch -> Ready & cached.
            media.flow.value = MediaSessionState(
                players = listOf(
                    MediaPlayerSummary(
                        busName = "org.mpris.MediaPlayer2.spotify",
                        identity = "Spotify",
                        desktopEntry = "spotify",
                        track = MediaTrack(title = "Echoes", artists = listOf("Pink Floyd"), lengthMicros = 180_000_000L),
                    ),
                ),
            )
            val ready = withTimeout(5_000L) {
                host.state.first { it.status == LyricsLoadStatus.Ready && it.entries.isNotEmpty() }
            }
            assertEquals(1, httpHits.get())
            assertEquals("LrcLib", ready.provider)
            assertEquals("Overhead the albatross", host.currentLineAt(2_500L))

            // Adjust timing offset and verify currentLineAt shifts & persists in cache.
            host.setOffsetMs(4_000)
            assertEquals("Hangs motionless upon the air", host.currentLineAt(2_500L))
            val key = cache.cacheKey("Echoes", "Pink Floyd", 180_000L)
            withTimeout(5_000L) {
                while (cache.read(key, nowMs)?.offsetMs != 4_000) {
                    kotlinx.coroutines.delay(20L)
                }
            }

            // Re-fetching missing track writes negative cache; next lookup skips HTTP until 7-day TTL expires.
            returnFoundLyrics = false
            media.flow.value = MediaSessionState(
                players = listOf(
                    MediaPlayerSummary(
                        busName = "org.mpris.MediaPlayer2.spotify",
                        identity = "Spotify",
                        desktopEntry = "spotify",
                        track = MediaTrack(title = "Unknown Song", artists = listOf("Nobody"), lengthMicros = 90_000_000L),
                    ),
                ),
            )
            withTimeout(5_000L) {
                host.state.first { it.status == LyricsLoadStatus.NotFound && it.track?.title == "Unknown Song" }
            }
            assertEquals(2, httpHits.get())

            // Re-visit within 7 days -> cache negative hit -> httpHits stays 2!
            media.flow.value = MediaSessionState(
                players = listOf(
                    MediaPlayerSummary(
                        busName = "org.mpris.MediaPlayer2.spotify",
                        identity = "Spotify",
                        track = MediaTrack(title = "Other"),
                    ),
                ),
            )
            withTimeout(5_000L) { host.state.first { it.track?.title == "Other" && it.status == LyricsLoadStatus.NotFound } }
            val hitsBeforeRevisit = httpHits.get()
            media.flow.value = MediaSessionState(
                players = listOf(
                    MediaPlayerSummary(
                        busName = "org.mpris.MediaPlayer2.spotify",
                        identity = "Spotify",
                        desktopEntry = "spotify",
                        track = MediaTrack(title = "Unknown Song", artists = listOf("Nobody"), lengthMicros = 90_000_000L),
                    ),
                ),
            )
            withTimeout(5_000L) { host.state.first { it.track?.title == "Unknown Song" && it.status == LyricsLoadStatus.NotFound } }
            assertEquals(hitsBeforeRevisit, httpHits.get())

            // Explicit refresh() bypasses negative cache, and 7-day TTL expires naturally.
            val negKey = cache.cacheKey("Unknown Song", "Nobody", 90_000L)
            assertNotNull(cache.read(negKey, nowMs))
            assertNull(cache.read(negKey, nowMs + LyricsCacheStore.DEFAULT_NEGATIVE_TTL_MS + 1L))
            returnFoundLyrics = true
            cache.write(
                cache.cacheKey("Unknown Song", "Nobody", 90_000L),
                CachedLyricsRecord(found = false, fetchedAtEpochMs = nowMs),
            )
            host.refresh()
            withTimeout(5_000L) {
                while (httpHits.get() == hitsBeforeRevisit) {
                    kotlinx.coroutines.delay(20L)
                }
            }
            assertEquals(hitsBeforeRevisit + 1, httpHits.get())
        } finally {
            host.close()
            host.awaitClosed()
            http.close()
            scope.cancel()
        }
    }
}
