// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.scope

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import kotlinx.coroutines.flow.StateFlow

/** Playback state reported by an MPRIS2 player. */
enum class MediaPlaybackStatus {
    Playing,
    Paused,
    Stopped,
}

/** Read-only metadata snapshot for the current MPRIS track. */
@Immutable
data class MediaTrack(
    val trackId: String? = null,
    val title: String = "",
    val artists: List<String> = emptyList(),
    val album: String? = null,
    val lengthMicros: Long? = null,
    val artUrl: String? = null,
) {
    val artistText: String
        get() = artists.filter { it.isNotBlank() }.joinToString(", ")
}

/** Read-only snapshot of one discovered MPRIS2 media player. */
@Immutable
data class MediaPlayerSummary(
    val busName: String,
    val identity: String,
    val desktopEntry: String? = null,
    val status: MediaPlaybackStatus = MediaPlaybackStatus.Stopped,
    val track: MediaTrack? = null,
    val positionMicros: Long = 0L,
    val positionUpdatedNanos: Long = 0L,
    val playbackRate: Double = 1.0,
    val canPlay: Boolean = false,
    val canPause: Boolean = false,
    val canGoNext: Boolean = false,
    val canGoPrevious: Boolean = false,
    val canSeek: Boolean = false,
    val canRaise: Boolean = false,
) {
    /** Interpolates the current playback position from the last known anchor. */
    fun estimatedPositionMicros(nowNanos: Long = System.nanoTime()): Long {
        val raw = if (status == MediaPlaybackStatus.Playing && positionUpdatedNanos > 0L) {
            val elapsedNanos = (nowNanos - positionUpdatedNanos).coerceAtLeast(0L)
            val rate = playbackRate.takeIf { it.isFinite() && it > 0.0 } ?: 1.0
            positionMicros + ((elapsedNanos / 1_000.0) * rate).toLong()
        } else {
            positionMicros
        }
        val length = track?.lengthMicros?.takeIf { it > 0L }
        return if (length != null) raw.coerceIn(0L, length) else raw.coerceAtLeast(0L)
    }
}

/** Session-wide MPRIS2 inventory and currently selected active player. */
@Immutable
data class MediaSessionState(
    val players: List<MediaPlayerSummary> = emptyList(),
    val activeBusName: String? = null,
    val available: Boolean = true,
    val errorMessage: String? = null,
) {
    val activePlayer: MediaPlayerSummary?
        get() = players.firstOrNull { it.busName == activeBusName } ?: players.firstOrNull()
}

/**
 * Session media playback controls exposed through [ShellScope].
 *
 * Suspend operations return `null` on success and an error message when the
 * underlying player or D-Bus call fails.
 */
@Stable
interface MediaControls {
    val state: StateFlow<MediaSessionState>
    fun selectPlayer(busName: String)
    suspend fun playPause(): String?
    suspend fun next(): String?
    suspend fun previous(): String?
    suspend fun stop(): String?
    suspend fun seekTo(positionMicros: Long): String?
    suspend fun seekBy(deltaMicros: Long): String?
    suspend fun raise(): String?
}
