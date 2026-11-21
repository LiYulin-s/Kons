// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.mpris

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.types.Variant
import org.slf4j.LoggerFactory
import uk.yurin.kons.dbus.DbusCall
import uk.yurin.kons.dbus.DesktopBus
import uk.yurin.kons.scope.MediaControls
import uk.yurin.kons.scope.MediaPlaybackStatus
import uk.yurin.kons.scope.MediaPlayerSummary
import uk.yurin.kons.scope.MediaSessionState
import uk.yurin.kons.scope.MediaTrack

/**
 * Discovers and controls MPRIS2 players (`org.mpris.MediaPlayer2.*`) on the session D-Bus.
 * Playback position is anchored on state/metadata changes and `Seeked` signals without polling.
 */
class MprisHost(
    parentScope: CoroutineScope,
    private val busFactory: () -> DesktopBus = { DesktopBus.connect() },
    private val nanoTime: () -> Long = System::nanoTime,
) : MediaControls, AutoCloseable {
    private val logger = LoggerFactory.getLogger(MprisHost::class.java)
    private val job = SupervisorJob(parentScope.coroutineContext[Job])
    private val hostScope = CoroutineScope(parentScope.coroutineContext.minusKey(Job) + job)
    private val stateMutex = Mutex()
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val stopped = CompletableDeferred<Unit>()

    private val _state = MutableStateFlow(MediaSessionState())
    override val state: StateFlow<MediaSessionState> = _state.asStateFlow()

    @Volatile
    private var bus: DesktopBus? = null
    private val subscriptions = mutableListOf<AutoCloseable>()
    private val playersByBus = LinkedHashMap<String, PlayerRecord>()
    private val ownerToBusNames = ConcurrentHashMap<String, MutableSet<String>>()
    private var pinnedBusName: String? = null

    fun start() {
        if (closed.get() || !started.compareAndSet(false, true)) return
        hostScope.launch(Dispatchers.IO) {
            try {
                val connection = busFactory()
                if (closed.get()) {
                    runCatching { connection.close() }
                    return@launch
                }
                bus = connection
                subscriptions += connection.onDisconnect { cause ->
                    logger.debug("MPRIS session bus disconnected: {}", cause.message)
                    hostScope.launch {
                        stateMutex.withLock {
                            playersByBus.clear()
                            ownerToBusNames.clear()
                            _state.value = MediaSessionState(
                                available = false,
                                errorMessage = cause.message ?: "Session bus disconnected",
                            )
                        }
                    }
                }
                subscriptions += connection.subscribeSignal(
                    interfaceName = DBUS_IFACE,
                    member = "NameOwnerChanged",
                    path = DBUS_PATH,
                    sender = DBUS_IFACE,
                    listener = ::onNameOwnerChanged,
                )
                subscriptions += connection.subscribeSignal(
                    interfaceName = PROPERTIES_IFACE,
                    member = "PropertiesChanged",
                    path = MPRIS_PATH,
                    sender = null,
                    listener = ::onPropertiesChanged,
                )
                subscriptions += connection.subscribeSignal(
                    interfaceName = MPRIS_PLAYER_IFACE,
                    member = "Seeked",
                    path = MPRIS_PATH,
                    sender = null,
                    listener = ::onSeeked,
                )
                val initialNames = connection.listNames().filter { it.startsWith(MPRIS_PREFIX) }
                for (name in initialNames) {
                    refreshPlayer(connection, name)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                logger.debug("MPRIS unavailable: {}", error.message)
                _state.value = MediaSessionState(
                    available = false,
                    errorMessage = error.message ?: "Session D-Bus unavailable",
                )
            }
        }
    }

    override fun selectPlayer(busName: String) {
        hostScope.launch {
            stateMutex.withLock {
                pinnedBusName = busName
                publishLocked()
            }
        }
    }

    override suspend fun playPause(): String? = callPlayer("PlayPause")

    override suspend fun next(): String? = callPlayer("Next")

    override suspend fun previous(): String? = callPlayer("Previous")

    override suspend fun stop(): String? = callPlayer("Stop")

    override suspend fun seekTo(positionMicros: Long): String? {
        val player = _state.value.activePlayer ?: return "No active media player"
        val connection = bus ?: return "MPRIS session bus is unavailable"
        val clamped = player.track?.lengthMicros?.takeIf { it > 0L }
            ?.let { positionMicros.coerceIn(0L, it) }
            ?: positionMicros.coerceAtLeast(0L)
        val trackId = player.track?.trackId?.takeIf { it.startsWith("/") }
        return try {
            if (trackId != null) {
                connection.call(
                    destination = player.busName,
                    path = MPRIS_PATH,
                    interfaceName = MPRIS_PLAYER_IFACE,
                    member = "SetPosition",
                    signature = "ox",
                    values = listOf(DBusPath(trackId), clamped),
                ).close()
            } else {
                val current = player.estimatedPositionMicros(nanoTime())
                val delta = clamped - current
                connection.call(
                    destination = player.busName,
                    path = MPRIS_PATH,
                    interfaceName = MPRIS_PLAYER_IFACE,
                    member = "Seek",
                    signature = "x",
                    values = listOf(delta),
                ).close()
            }
            updateAnchor(player.busName, clamped)
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            error.message ?: "Failed to seek media player"
        }
    }

    override suspend fun seekBy(deltaMicros: Long): String? {
        val player = _state.value.activePlayer ?: return "No active media player"
        val connection = bus ?: return "MPRIS session bus is unavailable"
        return try {
            connection.call(
                destination = player.busName,
                path = MPRIS_PATH,
                interfaceName = MPRIS_PLAYER_IFACE,
                member = "Seek",
                signature = "x",
                values = listOf(deltaMicros),
            ).close()
            val nextPos = (player.estimatedPositionMicros(nanoTime()) + deltaMicros).coerceAtLeast(0L)
            updateAnchor(player.busName, nextPos)
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            error.message ?: "Failed to seek media player"
        }
    }

    override suspend fun raise(): String? {
        val player = _state.value.activePlayer ?: return "No active media player"
        val connection = bus ?: return "MPRIS session bus is unavailable"
        return try {
            connection.call(
                destination = player.busName,
                path = MPRIS_PATH,
                interfaceName = MPRIS_ROOT_IFACE,
                member = "Raise",
            ).close()
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            error.message ?: "Failed to raise media player"
        }
    }

    private suspend fun callPlayer(member: String): String? {
        val player = _state.value.activePlayer ?: return "No active media player"
        val connection = bus ?: return "MPRIS session bus is unavailable"
        return try {
            connection.call(
                destination = player.busName,
                path = MPRIS_PATH,
                interfaceName = MPRIS_PLAYER_IFACE,
                member = member,
            ).close()
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            error.message ?: "MPRIS call $member failed"
        }
    }

    private suspend fun updateAnchor(busName: String, positionMicros: Long) {
        stateMutex.withLock {
            val record = playersByBus[busName] ?: return@withLock
            record.summary = record.summary.copy(
                positionMicros = positionMicros,
                positionUpdatedNanos = nanoTime(),
            )
            publishLocked()
        }
    }

    private fun onNameOwnerChanged(call: DbusCall) {
        if (closed.get()) return
        val name = call.string(0)
        if (!name.startsWith(MPRIS_PREFIX)) return
        val oldOwner = call.string(1)
        val newOwner = call.string(2)
        val connection = bus ?: return
        hostScope.launch(Dispatchers.IO) {
            if (oldOwner.isNotEmpty()) {
                ownerToBusNames[oldOwner]?.remove(name)
            }
            if (newOwner.isEmpty()) {
                stateMutex.withLock {
                    playersByBus.remove(name)
                    if (pinnedBusName == name) pinnedBusName = null
                    publishLocked()
                }
            } else {
                refreshPlayer(connection, name, knownOwner = newOwner)
            }
        }
    }

    private fun onPropertiesChanged(call: DbusCall) {
        if (closed.get()) return
        val iface = call.string(0)
        if (iface != MPRIS_ROOT_IFACE && iface != MPRIS_PLAYER_IFACE) return
        val changed = call.options(1)
        val sender = call.sender
        val connection = bus ?: return
        hostScope.launch(Dispatchers.IO) {
            val matchedNames = stateMutex.withLock {
                val names = ownerToBusNames[sender].orEmpty().toList()
                val now = nanoTime()
                var needPositionRefresh = false
                for (busName in names) {
                    val record = playersByBus[busName] ?: continue
                    val prev = record.summary
                    val updated = applyMprisProperties(prev, iface, changed, now)
                    record.summary = updated
                    if (iface == MPRIS_PLAYER_IFACE &&
                        ("PlaybackStatus" in changed || "Metadata" in changed) &&
                        "Position" !in changed
                    ) {
                        needPositionRefresh = true
                    }
                }
                if (names.isNotEmpty()) publishLocked()
                names to needPositionRefresh
            }
            if (matchedNames.second) {
                for (busName in matchedNames.first) {
                    refreshPosition(connection, busName)
                }
            }
        }
    }

    private fun onSeeked(call: DbusCall) {
        if (closed.get()) return
        val position = (unwrapDbusValue(call.values.firstOrNull()) as? Number)?.toLong() ?: return
        val sender = call.sender
        val now = nanoTime()
        hostScope.launch {
            stateMutex.withLock {
                val names = ownerToBusNames[sender].orEmpty()
                for (busName in names) {
                    val record = playersByBus[busName] ?: continue
                    record.summary = record.summary.copy(
                        positionMicros = position.coerceAtLeast(0L),
                        positionUpdatedNanos = now,
                    )
                }
                if (names.isNotEmpty()) publishLocked()
            }
        }
    }

    private suspend fun refreshPlayer(
        connection: DesktopBus,
        busName: String,
        knownOwner: String? = null,
    ) {
        try {
            val owner = knownOwner ?: withContext(Dispatchers.IO) { connection.getNameOwner(busName) } ?: return
            val rootProps = getAllProperties(connection, busName, MPRIS_ROOT_IFACE)
            val playerProps = getAllProperties(connection, busName, MPRIS_PLAYER_IFACE)
            val now = nanoTime()
            var summary = MediaPlayerSummary(
                busName = busName,
                identity = busName.removePrefix(MPRIS_PREFIX),
            )
            summary = applyMprisProperties(summary, MPRIS_ROOT_IFACE, rootProps, now)
            summary = applyMprisProperties(summary, MPRIS_PLAYER_IFACE, playerProps, now)
            stateMutex.withLock {
                ownerToBusNames.getOrPut(owner) { ConcurrentHashMap.newKeySet() }.add(busName)
                playersByBus[busName] = PlayerRecord(owner, summary)
                publishLocked()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            logger.debug("Ignoring unreadable MPRIS player {}: {}", busName, error.message)
        }
    }

    private suspend fun refreshPosition(connection: DesktopBus, busName: String) {
        try {
            val reply = connection.call(
                destination = busName,
                path = MPRIS_PATH,
                interfaceName = PROPERTIES_IFACE,
                member = "Get",
                signature = "ss",
                values = listOf(MPRIS_PLAYER_IFACE, "Position"),
            )
            val position = reply.use {
                (unwrapDbusValue(it.values.firstOrNull()) as? Number)?.toLong()
            } ?: return
            updateAnchor(busName, position.coerceAtLeast(0L))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // Some players do not implement Position cleanly; keep last known anchor.
        }
    }

    private suspend fun getAllProperties(
        connection: DesktopBus,
        busName: String,
        iface: String,
    ): Map<String, Any?> {
        val reply = connection.call(
            destination = busName,
            path = MPRIS_PATH,
            interfaceName = PROPERTIES_IFACE,
            member = "GetAll",
            signature = "s",
            values = listOf(iface),
        )
        return reply.use {
            val raw = it.values.firstOrNull() as? Map<*, *> ?: return@use emptyMap()
            buildMap {
                for ((k, v) in raw) {
                    if (k is String) put(k, v)
                }
            }
        }
    }

    private fun publishLocked() {
        val list = playersByBus.values.map { it.summary }
        val active = selectActiveBusName(list, pinnedBusName)
        if (pinnedBusName != null && list.none { it.busName == pinnedBusName }) {
            pinnedBusName = null
        }
        _state.value = MediaSessionState(
            players = list,
            activeBusName = active,
            available = true,
            errorMessage = null,
        )
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        for (sub in subscriptions) {
            runCatching { sub.close() }
        }
        subscriptions.clear()
        val currentBus = bus
        bus = null
        hostScope.launch(Dispatchers.IO) {
            try {
                runCatching { currentBus?.close() }
                job.cancelAndJoin()
            } finally {
                stopped.complete(Unit)
            }
        }
    }

    suspend fun awaitClosed() {
        stopped.await()
    }

    private class PlayerRecord(
        val owner: String,
        var summary: MediaPlayerSummary,
    )

    companion object {
        internal const val MPRIS_PREFIX = "org.mpris.MediaPlayer2."
        internal const val MPRIS_PATH = "/org/mpris/MediaPlayer2"
        internal const val MPRIS_ROOT_IFACE = "org.mpris.MediaPlayer2"
        internal const val MPRIS_PLAYER_IFACE = "org.mpris.MediaPlayer2.Player"
        private const val DBUS_IFACE = "org.freedesktop.DBus"
        private const val DBUS_PATH = "/org/freedesktop/DBus"
        private const val PROPERTIES_IFACE = "org.freedesktop.DBus.Properties"
    }
}

internal fun selectActiveBusName(
    players: List<MediaPlayerSummary>,
    pinnedBusName: String?,
): String? {
    if (players.isEmpty()) return null
    if (pinnedBusName != null && players.any { it.busName == pinnedBusName }) return pinnedBusName
    return players.firstOrNull { it.status == MediaPlaybackStatus.Playing }?.busName
        ?: players.firstOrNull { it.status == MediaPlaybackStatus.Paused }?.busName
        ?: players.first().busName
}

internal fun decodePlaybackStatus(raw: String?): MediaPlaybackStatus = when (raw?.trim()?.lowercase()) {
    "playing" -> MediaPlaybackStatus.Playing
    "paused" -> MediaPlaybackStatus.Paused
    else -> MediaPlaybackStatus.Stopped
}

internal fun decodeMprisMetadata(rawMap: Map<*, *>): MediaTrack {
    val trackId = when (val raw = unwrapDbusValue(rawMap["mpris:trackid"])) {
        is DBusPath -> raw.path
        is String -> raw
        else -> null
    }?.takeIf { it.isNotBlank() }

    val title = (unwrapDbusValue(rawMap["xesam:title"]) as? String).orEmpty()
    val artists = when (val rawArtists = unwrapDbusValue(rawMap["xesam:artist"])) {
        is List<*> -> rawArtists.mapNotNull { unwrapDbusValue(it) as? String }.filter { it.isNotBlank() }
        is Array<*> -> rawArtists.mapNotNull { unwrapDbusValue(it) as? String }.filter { it.isNotBlank() }
        is String -> listOf(rawArtists).filter { it.isNotBlank() }
        else -> emptyList()
    }
    val album = (unwrapDbusValue(rawMap["xesam:album"]) as? String)?.takeIf { it.isNotBlank() }
    val lengthMicros = (unwrapDbusValue(rawMap["mpris:length"]) as? Number)?.toLong()?.takeIf { it > 0L }
    val artUrl = (unwrapDbusValue(rawMap["mpris:artUrl"]) as? String)?.takeIf { it.isNotBlank() }

    return MediaTrack(
        trackId = trackId,
        title = title,
        artists = artists,
        album = album,
        lengthMicros = lengthMicros,
        artUrl = artUrl,
    )
}

internal fun applyMprisProperties(
    current: MediaPlayerSummary,
    iface: String,
    props: Map<String, Any?>,
    nowNanos: Long,
): MediaPlayerSummary {
    var result = current
    if (iface == MprisHost.MPRIS_ROOT_IFACE) {
        (unwrapDbusValue(props["Identity"]) as? String)?.takeIf { it.isNotBlank() }?.let {
            result = result.copy(identity = it)
        }
        (unwrapDbusValue(props["DesktopEntry"]) as? String)?.takeIf { it.isNotBlank() }?.let {
            result = result.copy(desktopEntry = it)
        }
        (unwrapDbusValue(props["CanRaise"]) as? Boolean)?.let {
            result = result.copy(canRaise = it)
        }
    } else if (iface == MprisHost.MPRIS_PLAYER_IFACE) {
        var anchorUpdated = false
        var nextStatus = result.status
        var nextTrack = result.track
        var nextPos = result.positionMicros
        var nextRate = result.playbackRate

        if ("PlaybackStatus" in props) {
            nextStatus = decodePlaybackStatus(unwrapDbusValue(props["PlaybackStatus"]) as? String)
            if (nextStatus != result.status && result.positionUpdatedNanos > 0L) {
                nextPos = result.estimatedPositionMicros(nowNanos)
            }
            anchorUpdated = true
        }
        if ("Metadata" in props) {
            val metaMap = unwrapDbusValue(props["Metadata"]) as? Map<*, *>
            nextTrack = if (metaMap != null) decodeMprisMetadata(metaMap) else null
            if (nextTrack?.trackId != result.track?.trackId || nextTrack?.title != result.track?.title) {
                nextPos = 0L
                anchorUpdated = true
            }
        }
        if ("Position" in props) {
            (unwrapDbusValue(props["Position"]) as? Number)?.toLong()?.let { pos ->
                nextPos = pos.coerceAtLeast(0L)
                anchorUpdated = true
            }
        }
        if ("Rate" in props) {
            (unwrapDbusValue(props["Rate"]) as? Number)?.toDouble()?.takeIf { it.isFinite() && it > 0.0 }?.let {
                nextRate = it
                anchorUpdated = true
            }
        }

        result = result.copy(
            status = nextStatus,
            track = nextTrack,
            positionMicros = nextPos,
            positionUpdatedNanos = if (anchorUpdated) nowNanos else result.positionUpdatedNanos,
            playbackRate = nextRate,
            canPlay = (unwrapDbusValue(props["CanPlay"]) as? Boolean) ?: result.canPlay,
            canPause = (unwrapDbusValue(props["CanPause"]) as? Boolean) ?: result.canPause,
            canGoNext = (unwrapDbusValue(props["CanGoNext"]) as? Boolean) ?: result.canGoNext,
            canGoPrevious = (unwrapDbusValue(props["CanGoPrevious"]) as? Boolean) ?: result.canGoPrevious,
            canSeek = (unwrapDbusValue(props["CanSeek"]) as? Boolean) ?: result.canSeek,
        )
    }
    return result
}

internal fun unwrapDbusValue(value: Any?): Any? {
    var current = value
    var guard = 0
    while (current is Variant<*> && guard++ < 8) {
        current = current.value
    }
    return current
}
