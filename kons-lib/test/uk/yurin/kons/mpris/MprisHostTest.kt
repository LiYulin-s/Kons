// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.mpris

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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.types.Variant
import uk.yurin.kons.scope.MediaPlaybackStatus
import uk.yurin.kons.scope.MediaPlayerSummary
import uk.yurin.kons.scope.MediaSessionState

class MprisHostTest {
    @Test
    fun monotonicPositionInterpolatesOnlyWhilePlayingAndClampsToLength() {
        val t0 = 1_000_000_000_000L
        val playing = MediaPlayerSummary(
            busName = "org.mpris.MediaPlayer2.spotify",
            identity = "Spotify",
            status = MediaPlaybackStatus.Playing,
            positionMicros = 10_000_000L, // 10s
            positionUpdatedNanos = t0,
            playbackRate = 1.5,
            track = uk.yurin.kons.scope.MediaTrack(
                title = "Track",
                lengthMicros = 30_000_000L, // 30s
            ),
        )
        // +4s wall clock at 1.5x = +6s -> 16s
        assertEquals(16_000_000L, playing.estimatedPositionMicros(t0 + 4_000_000_000L))
        // +20s wall clock -> clamped at 30s
        assertEquals(30_000_000L, playing.estimatedPositionMicros(t0 + 20_000_000_000L))

        val paused = playing.copy(status = MediaPlaybackStatus.Paused)
        assertEquals(10_000_000L, paused.estimatedPositionMicros(t0 + 5_000_000_000L))
    }

    @Test
    fun metadataAndPropertiesDecodeCorrectlyAndReseedPositionAnchor() {
        val rawMetadata = mapOf(
            "mpris:trackid" to Variant(DBusPath("/org/mpris/track/42")),
            "xesam:title" to Variant("Time"),
            "xesam:artist" to Variant(listOf("Hans Zimmer", "Czech Orchestra"), "as"),
            "xesam:album" to Variant("Inception"),
            "mpris:length" to Variant(245_000_000L),
            "mpris:artUrl" to Variant("file:///tmp/cover.jpg"),
        )
        val decoded = decodeMprisMetadata(rawMetadata)
        assertNotNull(decoded)
        assertEquals("/org/mpris/track/42", decoded.trackId)
        assertEquals("Time", decoded.title)
        assertEquals(listOf("Hans Zimmer", "Czech Orchestra"), decoded.artists)
        assertEquals("Hans Zimmer, Czech Orchestra", decoded.artistText)
        assertEquals("Inception", decoded.album)
        assertEquals(245_000_000L, decoded.lengthMicros)
        assertEquals("file:///tmp/cover.jpg", decoded.artUrl)

        var summary = MediaPlayerSummary(
            busName = "org.mpris.MediaPlayer2.spotify",
            identity = "spotify",
        )
        val now1 = 5_000_000_000L
        summary = applyMprisProperties(
            summary,
            MprisHost.MPRIS_ROOT_IFACE,
            mapOf("Identity" to Variant("Spotify"), "DesktopEntry" to Variant("spotify")),
            now1,
        )
        assertEquals("Spotify", summary.identity)
        assertEquals("spotify", summary.desktopEntry)

        summary = applyMprisProperties(
            summary,
            MprisHost.MPRIS_PLAYER_IFACE,
            mapOf(
                "PlaybackStatus" to Variant("Playing"),
                "Metadata" to Variant(rawMetadata, "a{sv}"),
                "Position" to Variant(12_000_000L),
                "CanPlay" to Variant(true),
                "CanPause" to Variant(true),
                "CanSeek" to Variant(true),
            ),
            now1,
        )
        assertEquals(MediaPlaybackStatus.Playing, summary.status)
        assertEquals(12_000_000L, summary.positionMicros)
        assertEquals(now1, summary.positionUpdatedNanos)
        assertTrue(summary.canSeek)

        // Switching to Paused snapshots elapsed time into positionMicros.
        val now2 = now1 + 3_000_000_000L
        summary = applyMprisProperties(
            summary,
            MprisHost.MPRIS_PLAYER_IFACE,
            mapOf("PlaybackStatus" to Variant("Paused")),
            now2,
        )
        assertEquals(MediaPlaybackStatus.Paused, summary.status)
        assertEquals(15_000_000L, summary.positionMicros)
        assertEquals(now2, summary.positionUpdatedNanos)
    }

    @Test
    fun sessionActivePlayerResolvesSelectedOrFirstAndHostDegradesWithoutBus() = runBlocking {
        val p1 = MediaPlayerSummary("org.mpris.MediaPlayer2.spotify", "Spotify")
        val p2 = MediaPlayerSummary("org.mpris.MediaPlayer2.firefox.instance_1", "Firefox")
        val state = MediaSessionState(players = listOf(p1, p2), activeBusName = p2.busName)
        assertEquals(p2, state.activePlayer)
        assertEquals(p1, state.copy(activeBusName = "missing").activePlayer)
        assertNull(MediaSessionState().activePlayer)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val host = MprisHost(scope, busFactory = { error("session dbus unavailable") })
        try {
            host.start()
            withTimeout(5_000L) {
                host.state.first { !it.available }
            }
            val err = host.playPause()
            assertNotNull(err)
            assertFalse(host.state.value.available)
        } finally {
            host.close()
            host.awaitClosed()
            scope.cancel()
        }
    }
}
