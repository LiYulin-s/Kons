// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell.applets.media

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.InputChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.applet.AppletTileSpan
import uk.yurin.kons.applet.LocalAppletTileExpanded
import uk.yurin.kons.applet.applet
import uk.yurin.kons.config.ComponentPreferences
import uk.yurin.kons.keybind.BindingKey
import uk.yurin.kons.keybind.KeyChord
import uk.yurin.kons.lyrics.host.LyricsHost
import uk.yurin.kons.lyrics.host.LyricsLoadStatus
import uk.yurin.kons.lyrics.host.LyricsUiState
import uk.yurin.kons.lyrics.host.normalizePlayerToken
import uk.yurin.kons.lyrics.model.LyricsProvider
import uk.yurin.kons.lyrics.model.LyricsProviderResult
import uk.yurin.kons.lyrics.model.LyricsTimingKind
import uk.yurin.kons.lyrics.model.LyricsWordAnimationStyle
import uk.yurin.kons.lyrics.ui.KonsLyricsView
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_arrow_back
import uk.yurin.kons.resources.ic_close
import uk.yurin.kons.resources.ic_lyrics
import uk.yurin.kons.resources.ic_music_note
import uk.yurin.kons.resources.ic_pause
import uk.yurin.kons.resources.ic_play_arrow
import uk.yurin.kons.resources.ic_refresh
import uk.yurin.kons.resources.ic_search
import uk.yurin.kons.resources.ic_skip_next
import uk.yurin.kons.resources.ic_skip_previous
import uk.yurin.kons.resources.ic_tune
import uk.yurin.kons.scope.MediaControls
import uk.yurin.kons.scope.MediaPlaybackStatus
import uk.yurin.kons.scope.MediaPlayerSummary
import uk.yurin.kons.scope.MediaSessionState
import uk.yurin.kons.shell.ui.SectionTitle
import uk.yurin.kons.shell.ui.SettingSwitch
import uk.yurin.kons.shell.ui.ShellIcon
import uk.yurin.kons.shell.ui.TileExpandButton
import uk.yurin.kons.shell.ui.TooltipIconButton
import uk.yurin.kons.shell.ui.keyboardScrollable

@Composable
internal fun rememberPlaybackPositionMs(player: MediaPlayerSummary?): Long {
    var posMs by remember(player?.busName, player?.track?.trackId, player?.positionMicros, player?.status) {
        mutableLongStateOf((player?.estimatedPositionMicros() ?: 0L) / 1_000L)
    }
    LaunchedEffect(
        player?.busName,
        player?.status,
        player?.positionMicros,
        player?.positionUpdatedNanos,
        player?.playbackRate,
    ) {
        if (player == null) {
            posMs = 0L
            return@LaunchedEffect
        }
        posMs = player.estimatedPositionMicros() / 1_000L
        while (isActive && player.status == MediaPlaybackStatus.Playing) {
            delay(250L)
            posMs = player.estimatedPositionMicros() / 1_000L
        }
    }
    return posMs
}

@Composable
private fun rememberMediaArtwork(artUrl: String?): ImageBitmap? {
    val loader = LocalMediaArtworkLoader.current
    val bitmap by produceState<ImageBitmap?>(initialValue = null, artUrl, loader) {
        value = loader?.load(artUrl)
    }
    return bitmap
}

private fun formatTrackTimeMs(ms: Long): String {
    val totalSecs = (ms / 1_000L).coerceAtLeast(0L)
    val mins = totalSecs / 60L
    val secs = totalSecs % 60L
    return String.format(Locale.US, "%d:%02d", mins, secs)
}

internal val MediaApplet: AppletSpec<MediaPreferences> = applet(
    label = "Media",
    id = "media",
    defaultPreferences = { MediaPreferences() },
) {
    defaultPlacement(inTopbar = true, inDrawer = true)
    popoverSize(width = 360.dp, height = 480.dp, wrapHeight = false)

    compact { _, modifier ->
        ShellIcon(Res.drawable.ic_music_note, null, modifier)
    }

    compactLabel { preferences ->
        val session by media.state.collectAsState()
        val active = session.activePlayer
        val track = active?.track
        if (active == null || track == null || track.title.isBlank()) {
            ""
        } else {
            val prefs = preferences.value
            val lyricsHost = LocalLyricsHost.current
            val lyricsState = lyricsHost?.state?.collectAsState()?.value
            val posMs = rememberPlaybackPositionMs(active)
            val lyricLine = if (prefs.showTopbarLyric &&
                lyricsHost != null &&
                lyricsState?.status == LyricsLoadStatus.Ready
            ) {
                lyricsHost.currentLineAt(posMs)
            } else {
                null
            }
            lyricLine ?: track.title
        }
    }

    grid { _ ->
        item(key = "media", span = AppletTileSpan.Full) { modifier ->
            val session by media.state.collectAsState()
            MediaQuickTile(
                session = session,
                media = media,
                onAction = { block -> coroutineScope.launch { block() } },
                expanded = expanded,
                onExpand = ::toggleExpanded,
                modifier = modifier,
            )
        }
    }

    full { preferences, modifier ->
        val session by media.state.collectAsState()
        MediaFullPanel(
            session = session,
            media = media,
            preferences = preferences,
            onAction = { block -> coroutineScope.launch { block() } },
            modifier = modifier,
        )
    }

    keybinds(group = "Media") {
        action(
            id = "play_pause",
            label = "Play or pause media",
            defaultChords = listOf(KeyChord(BindingKey.MediaPlay)),
        ) {
            media.playPause()
        }
        action(
            id = "next",
            label = "Next media track",
            defaultChords = listOf(KeyChord(BindingKey.MediaNext)),
        ) {
            media.next()
        }
        action(
            id = "previous",
            label = "Previous media track",
            defaultChords = listOf(KeyChord(BindingKey.MediaPrevious)),
        ) {
            media.previous()
        }
        action(
            id = "stop",
            label = "Stop media playback",
            defaultChords = listOf(KeyChord(BindingKey.MediaStop)),
        ) {
            media.stop()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MediaQuickTile(
    session: MediaSessionState,
    media: MediaControls,
    onAction: (suspend () -> String?) -> Unit,
    expanded: Boolean = LocalAppletTileExpanded.current,
    onExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val active = session.activePlayer
    val track = active?.track
    val isPlaying = active?.status == MediaPlaybackStatus.Playing
    val shape = MaterialTheme.shapes.large
    val colors = MaterialTheme.colorScheme
    val containerColor by animateColorAsState(
        targetValue = if (expanded) colors.secondaryContainer else colors.surfaceContainer,
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "mediaQuickContainerColor",
    )
    val contentColor by animateColorAsState(
        targetValue = if (expanded) colors.onSecondaryContainer else colors.onSurface,
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "mediaQuickContentColor",
    )
    val secondaryColor by animateColorAsState(
        targetValue = if (expanded) colors.onSecondaryContainer.copy(alpha = 0.82f) else colors.onSurfaceVariant,
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "mediaQuickSecondaryColor",
    )
    Surface(
        shape = shape,
        color = containerColor,
        contentColor = contentColor,
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onExpand),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            MediaArtworkBox(
                artUrl = track?.artUrl,
                size = 44.dp,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track?.title?.takeIf { it.isNotBlank() } ?: active?.identity ?: "No media playing",
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val subtitle = when {
                    track != null && track.artistText.isNotBlank() -> track.artistText
                    active != null -> active.identity
                    else -> "MPRIS2 idle"
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = secondaryColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (active != null) {
                TooltipIconButton(
                    icon = Res.drawable.ic_skip_previous,
                    label = "Previous",
                    onClick = { onAction { media.previous() } },
                    enabled = active.canGoPrevious,
                    modifier = Modifier.size(36.dp),
                    iconSize = 20.dp,
                )
                val playLabel = if (isPlaying) "Pause" else "Play"
                TooltipBox(
                    positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
                    tooltip = { PlainTooltip { Text(playLabel) } },
                    state = rememberTooltipState(),
                ) {
                    FilledTonalIconButton(
                        onClick = { onAction { media.playPause() } },
                        enabled = if (isPlaying) active.canPause else active.canPlay,
                        modifier = Modifier.size(36.dp),
                    ) {
                        ShellIcon(
                            if (isPlaying) Res.drawable.ic_pause else Res.drawable.ic_play_arrow,
                            playLabel,
                            Modifier.size(20.dp),
                        )
                    }
                }
                TooltipIconButton(
                    icon = Res.drawable.ic_skip_next,
                    label = "Next",
                    onClick = { onAction { media.next() } },
                    enabled = active.canGoNext,
                    modifier = Modifier.size(36.dp),
                    iconSize = 20.dp,
                )
            }
            TileExpandButton(
                expanded = expanded,
                label = "Expand Media",
                onClick = onExpand,
            )
        }
    }
}

@Composable
private fun MediaArtworkBox(
    artUrl: String?,
    size: Dp? = null,
    modifier: Modifier = Modifier,
) {
    val bitmap = rememberMediaArtwork(artUrl)
    val boxModifier = if (size != null) {
        modifier.size(size)
    } else {
        modifier.fillMaxWidth().aspectRatio(1f)
    }
    Box(
        modifier = boxModifier
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            ShellIcon(
                icon = Res.drawable.ic_music_note,
                contentDescription = null,
                modifier = Modifier.size(if (size != null) size * 0.5f else 48.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun MediaFullPanel(
    session: MediaSessionState,
    media: MediaControls,
    preferences: ComponentPreferences<MediaPreferences>,
    onAction: (suspend () -> String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val lyricsHost = LocalLyricsHost.current
    val lyricsState = lyricsHost?.state?.collectAsState()?.value
    val active = session.activePlayer
    val posMs = rememberPlaybackPositionMs(active)
    var showSettings by remember { mutableStateOf(false) }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    when {
                        showSettings -> {
                            showSettings = false
                            true
                        }
                        lyricsHost != null && lyricsState?.searchOpen == true -> {
                            lyricsHost.closeManualSearch()
                            true
                        }
                        else -> false
                    }
                } else {
                    false
                }
            },
    ) {
        val wide = maxWidth >= 560.dp

        when {
            showSettings -> MediaSettingsView(
                preferences = preferences,
                lyricsHost = lyricsHost,
                lyricsState = lyricsState,
                onBack = { showSettings = false },
                modifier = Modifier.fillMaxSize(),
            )

            lyricsHost != null && lyricsState?.searchOpen == true -> LyricsSearchView(
                lyricsHost = lyricsHost,
                lyricsState = lyricsState,
                onBack = { lyricsHost.closeManualSearch() },
                modifier = Modifier.fillMaxSize(),
            )

            active == null -> Box(
                modifier = Modifier.fillMaxSize().padding(20.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (session.available) {
                        "No active MPRIS2 media player"
                    } else {
                        session.errorMessage ?: "Session D-Bus unavailable"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            wide -> WideMediaLayout(
                session = session,
                active = active,
                posMs = posMs,
                media = media,
                lyricsHost = lyricsHost,
                lyricsState = lyricsState,
                preferences = preferences,
                onAction = onAction,
                onOpenSettings = { showSettings = true },
            )

            else -> NarrowMediaLayout(
                session = session,
                active = active,
                posMs = posMs,
                media = media,
                lyricsHost = lyricsHost,
                lyricsState = lyricsState,
                preferences = preferences,
                onAction = onAction,
                onOpenSettings = { showSettings = true },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlayerSwitcherRow(
    session: MediaSessionState,
    active: MediaPlayerSummary,
    media: MediaControls,
) {
    if (session.players.size <= 1) return
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        session.players.forEach { candidate ->
            FilterChip(
                selected = candidate.busName == active.busName,
                onClick = { media.selectPlayer(candidate.busName) },
                label = {
                    Text(
                        candidate.identity.ifBlank { normalizePlayerToken(candidate.busName) },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
            )
        }
    }
}

@Composable
private fun WideMediaLayout(
    session: MediaSessionState,
    active: MediaPlayerSummary,
    posMs: Long,
    media: MediaControls,
    lyricsHost: LyricsHost?,
    lyricsState: LyricsUiState?,
    preferences: ComponentPreferences<MediaPreferences>,
    onAction: (suspend () -> String?) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val track = active.track
    val isPlaying = active.status == MediaPlaybackStatus.Playing
    val durationMs = ((track?.lengthMicros ?: 0L) / 1_000L).coerceAtLeast(0L)
    val leftScroll = rememberScrollState()
    val scope = rememberCoroutineScope()

    Row(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(
            modifier = Modifier
                .weight(0.42f)
                .fillMaxHeight()
                .keyboardScrollable(leftScroll, scope)
                .verticalScroll(leftScroll),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            PlayerSwitcherRow(session, active, media)

            MediaArtworkBox(
                artUrl = track?.artUrl,
                modifier = Modifier.fillMaxWidth(0.8f).align(Alignment.CenterHorizontally),
            )

            Text(
                text = track?.title?.takeIf { it.isNotBlank() } ?: active.identity,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val artistAlbum = listOfNotNull(
                track?.artistText?.takeIf { it.isNotBlank() },
                track?.album?.takeIf { it.isNotBlank() },
            ).joinToString(" · ")
            if (artistAlbum.isNotBlank()) {
                Text(
                    text = artistAlbum,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (durationMs > 0L) {
                TrackProgressBar(
                    posMs = posMs,
                    durationMs = durationMs,
                    canSeek = active.canSeek,
                    onSeekMs = { target -> onAction { media.seekTo(target * 1_000L) } },
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TooltipIconButton(
                    icon = Res.drawable.ic_skip_previous,
                    label = "Previous",
                    enabled = active.canGoPrevious,
                    onClick = { onAction { media.previous() } },
                )
                FilledTonalIconButton(
                    onClick = { onAction { media.playPause() } },
                    enabled = if (isPlaying) active.canPause else active.canPlay,
                ) {
                    ShellIcon(
                        if (isPlaying) Res.drawable.ic_pause else Res.drawable.ic_play_arrow,
                        if (isPlaying) "Pause" else "Play",
                    )
                }
                TooltipIconButton(
                    icon = Res.drawable.ic_skip_next,
                    label = "Next",
                    enabled = active.canGoNext,
                    onClick = { onAction { media.next() } },
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
            ) {
                val canSearch = lyricsState?.status != LyricsLoadStatus.Unwhitelisted &&
                    lyricsState?.status != LyricsLoadStatus.Disabled
                TooltipIconButton(
                    icon = Res.drawable.ic_refresh,
                    label = "Refresh lyrics",
                    enabled = lyricsHost != null && canSearch,
                    onClick = { lyricsHost?.refresh() },
                )
                TooltipIconButton(
                    icon = Res.drawable.ic_search,
                    label = "Search lyrics",
                    enabled = lyricsHost != null && canSearch,
                    onClick = { lyricsHost?.openManualSearch() },
                )
                TooltipIconButton(
                    icon = Res.drawable.ic_tune,
                    label = "Media & lyrics settings",
                    onClick = onOpenSettings,
                )
            }
        }

        Surface(
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.weight(0.58f).fillMaxHeight(),
        ) {
            RenderLyricsPane(
                active = active,
                posMs = posMs,
                media = media,
                lyricsHost = lyricsHost,
                lyricsState = lyricsState,
                preferences = preferences,
                onAction = onAction,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NarrowMediaLayout(
    session: MediaSessionState,
    active: MediaPlayerSummary,
    posMs: Long,
    media: MediaControls,
    lyricsHost: LyricsHost?,
    lyricsState: LyricsUiState?,
    preferences: ComponentPreferences<MediaPreferences>,
    onAction: (suspend () -> String?) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val track = active.track
    val isPlaying = active.status == MediaPlaybackStatus.Playing
    val durationMs = ((track?.lengthMicros ?: 0L) / 1_000L).coerceAtLeast(0L)
    val canSearch = lyricsState?.status != LyricsLoadStatus.Unwhitelisted &&
        lyricsState?.status != LyricsLoadStatus.Disabled

    Column(
        modifier = Modifier.fillMaxSize().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PlayerSwitcherRow(session, active, media)

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            MediaArtworkBox(artUrl = track?.artUrl, size = 48.dp)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track?.title?.takeIf { it.isNotBlank() } ?: active.identity,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val artist = track?.artistText?.takeIf { it.isNotBlank() } ?: active.identity
                Text(
                    text = artist,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TooltipIconButton(
                icon = Res.drawable.ic_skip_previous,
                label = "Previous",
                onClick = { onAction { media.previous() } },
                enabled = active.canGoPrevious,
                modifier = Modifier.size(36.dp),
                iconSize = 18.dp,
            )
            val playLabel = if (isPlaying) "Pause" else "Play"
            TooltipBox(
                positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
                tooltip = { PlainTooltip { Text(playLabel) } },
                state = rememberTooltipState(),
            ) {
                FilledTonalIconButton(
                    onClick = { onAction { media.playPause() } },
                    enabled = if (isPlaying) active.canPause else active.canPlay,
                    modifier = Modifier.size(36.dp),
                ) {
                    ShellIcon(
                        if (isPlaying) Res.drawable.ic_pause else Res.drawable.ic_play_arrow,
                        playLabel,
                        Modifier.size(18.dp),
                    )
                }
            }
            TooltipIconButton(
                icon = Res.drawable.ic_skip_next,
                label = "Next",
                onClick = { onAction { media.next() } },
                enabled = active.canGoNext,
                modifier = Modifier.size(36.dp),
                iconSize = 18.dp,
            )
        }

        if (durationMs > 0L) {
            TrackProgressBar(
                posMs = posMs,
                durationMs = durationMs,
                canSeek = active.canSeek,
                onSeekMs = { target -> onAction { media.seekTo(target * 1_000L) } },
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                ShellIcon(Res.drawable.ic_lyrics, null, Modifier.size(16.dp))
                Text(
                    text = lyricsState?.provider ?: "Lyrics",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row {
                TooltipIconButton(
                    icon = Res.drawable.ic_refresh,
                    label = "Refresh lyrics",
                    enabled = lyricsHost != null && canSearch,
                    onClick = { lyricsHost?.refresh() },
                    iconSize = 18.dp,
                )
                TooltipIconButton(
                    icon = Res.drawable.ic_search,
                    label = "Search lyrics",
                    enabled = lyricsHost != null && canSearch,
                    onClick = { lyricsHost?.openManualSearch() },
                    iconSize = 18.dp,
                )
                TooltipIconButton(
                    icon = Res.drawable.ic_tune,
                    label = "Media & lyrics settings",
                    onClick = onOpenSettings,
                    iconSize = 18.dp,
                )
            }
        }

        HorizontalDivider()

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            RenderLyricsPane(
                active = active,
                posMs = posMs,
                media = media,
                lyricsHost = lyricsHost,
                lyricsState = lyricsState,
                preferences = preferences,
                onAction = onAction,
            )
        }
    }
}

@Composable
private fun TrackProgressBar(
    posMs: Long,
    durationMs: Long,
    canSeek: Boolean,
    onSeekMs: (Long) -> Unit,
) {
    var scrubbing by remember { mutableStateOf(false) }
    var scrubFraction by remember { mutableFloatStateOf(0f) }
    val liveFraction = if (durationMs > 0L) (posMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
    val shownFraction = if (scrubbing) scrubFraction else liveFraction
    val shownPosMs = if (scrubbing) (scrubFraction * durationMs).toLong() else posMs

    Column(modifier = Modifier.fillMaxWidth()) {
        if (canSeek) {
            Slider(
                value = shownFraction,
                onValueChange = {
                    scrubbing = true
                    scrubFraction = it
                },
                onValueChangeFinished = {
                    val targetMs = (scrubFraction * durationMs).toLong()
                    scrubbing = false
                    onSeekMs(targetMs)
                },
                modifier = Modifier.fillMaxWidth().height(24.dp).semantics { contentDescription = "Track progress" },
            )
        } else {
            LinearProgressIndicator(
                progress = { liveFraction },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(formatTrackTimeMs(shownPosMs), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(formatTrackTimeMs(durationMs), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun RenderLyricsPane(
    active: MediaPlayerSummary,
    posMs: Long,
    media: MediaControls,
    lyricsHost: LyricsHost?,
    lyricsState: LyricsUiState?,
    preferences: ComponentPreferences<MediaPreferences>,
    onAction: (suspend () -> String?) -> Unit,
) {
    val prefs = preferences.value
    if (lyricsHost == null || lyricsState == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("Lyrics service unavailable", style = MaterialTheme.typography.bodyMedium)
        }
        return
    }

    when (lyricsState.status) {
        LyricsLoadStatus.Idle -> {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("Play a track to load lyrics", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        LyricsLoadStatus.Disabled -> {
            Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                Text(
                    "Lyrics lookup is disabled in settings.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        LyricsLoadStatus.Unwhitelisted -> {
            val token = lyricsState.playerKey ?: normalizePlayerToken(active.busName)
            Column(
                modifier = Modifier.fillMaxSize().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                ShellIcon(Res.drawable.ic_lyrics, null, Modifier.size(32.dp), MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    text = "Lyrics hidden for ${lyricsState.playerName ?: token}",
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = "Lyrics are only fetched for whitelisted music players so browser and video playback never trigger online lookups.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (token.isNotBlank()) {
                    FilledTonalButton(
                        onClick = {
                            preferences.update { it.copy(playerWhitelist = it.playerWhitelist + token) }
                        },
                    ) {
                        Text("Allow $token for lyrics")
                    }
                }
            }
        }

        LyricsLoadStatus.NotFound -> {
            Column(
                modifier = Modifier.fillMaxSize().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("No lyrics found", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { lyricsHost.refresh() }) { Text("Retry") }
                    FilledTonalButton(onClick = { lyricsHost.openManualSearch() }) { Text("Search") }
                }
            }
        }

        LyricsLoadStatus.Error -> {
            Column(
                modifier = Modifier.fillMaxSize().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = lyricsState.errorMessage ?: "Failed to load lyrics",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { lyricsHost.refresh() }) { Text("Retry") }
                    FilledTonalButton(onClick = { lyricsHost.openManualSearch() }) { Text("Search") }
                }
            }
        }

        LyricsLoadStatus.Loading, LyricsLoadStatus.Ready -> {
            Column(Modifier.fillMaxSize()) {
                if (lyricsState.status == LyricsLoadStatus.Ready) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (lyricsState.offsetMs == 0) {
                                lyricsState.provider.orEmpty()
                            } else {
                                "${lyricsState.provider.orEmpty()} (${if (lyricsState.offsetMs > 0) "+" else ""}${lyricsState.offsetMs}ms)"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            TextButton(onClick = { lyricsHost.setOffsetMs(lyricsState.offsetMs - 250) }) {
                                Text("-250ms")
                            }
                            TextButton(onClick = { lyricsHost.setOffsetMs(lyricsState.offsetMs + 250) }) {
                                Text("+250ms")
                            }
                        }
                    }
                }
                val track = active.track
                KonsLyricsView(
                    lyrics = lyricsState.entries,
                    currentPosition = posMs,
                    isPlaying = active.status == MediaPlaybackStatus.Playing,
                    onSeek = { targetMs ->
                        if (active.canSeek) {
                            onAction { media.seekTo(targetMs * 1_000L) }
                        }
                    },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    displayConfig = prefs.toDisplayConfig(),
                    playbackSpeed = active.playbackRate.toFloat().coerceAtLeast(0.25f),
                    timingOffsetMs = lyricsState.offsetMs,
                    isLoading = lyricsState.status == LyricsLoadStatus.Loading,
                    songId = "${track?.title.orEmpty()}|${track?.artistText.orEmpty()}|${lyricsState.provider.orEmpty()}|${lyricsState.entries.size}",
                    agents = lyricsState.agents,
                    songwriters = lyricsState.songwriters,
                    provider = lyricsState.provider,
                    lyricsMeta = lyricsState.meta,
                    autoScrollIcon = { ShellIcon(Res.drawable.ic_refresh, null, Modifier.size(16.dp)) },
                )
            }
        }
    }
}

@Composable
private fun LyricsSearchView(
    lyricsHost: LyricsHost,
    lyricsState: LyricsUiState,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var titleQuery by remember(lyricsState.searchTitle) { mutableStateOf(lyricsState.searchTitle) }
    var artistQuery by remember(lyricsState.searchArtist) { mutableStateOf(lyricsState.searchArtist) }

    Column(
        modifier = modifier.padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TooltipIconButton(
                icon = Res.drawable.ic_arrow_back,
                label = "Back",
                onClick = onBack,
                modifier = Modifier.size(36.dp),
                iconSize = 20.dp,
            )
            Text("Search lyrics", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            if (lyricsState.isSearching) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            }
        }

        val submitSearch = {
            if (titleQuery.isNotBlank()) lyricsHost.startManualSearch(titleQuery, artistQuery)
        }
        OutlinedTextField(
            value = titleQuery,
            onValueChange = { titleQuery = it },
            label = { Text("Track title") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { submitSearch() }),
            modifier = Modifier
                .fillMaxWidth()
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown &&
                        (event.key == Key.Enter || event.key == Key.NumPadEnter)
                    ) {
                        submitSearch()
                        true
                    } else {
                        false
                    }
                },
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = artistQuery,
                onValueChange = { artistQuery = it },
                label = { Text("Artist") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { submitSearch() }),
                modifier = Modifier
                    .weight(1f)
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown &&
                            (event.key == Key.Enter || event.key == Key.NumPadEnter)
                        ) {
                            submitSearch()
                            true
                        } else {
                            false
                        }
                    },
            )
            Button(
                onClick = submitSearch,
                enabled = titleQuery.isNotBlank(),
            ) {
                Text("Search")
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!lyricsState.isSearching && lyricsState.searchResults.isEmpty()) {
                item(key = "empty") {
                    Text(
                        text = "Enter title/artist and press Search.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(lyricsState.searchResults) { result ->
                SearchResultCard(
                    result = result,
                    onSelect = { lyricsHost.selectSearchResult(result) },
                )
            }
        }
    }
}

@Composable
private fun SearchResultCard(
    result: LyricsProviderResult,
    onSelect: () -> Unit,
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onSelect),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val timingLabel = when (result.timingKind) {
                LyricsTimingKind.WORD_SYNCED -> "Word-synced"
                LyricsTimingKind.LINE_SYNCED -> "Synced"
                LyricsTimingKind.UNSYNCED -> "Plain"
            }
            Text(
                text = "${result.providerName} · $timingLabel",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            if (!result.song.title.isNullOrBlank()) {
                Text(
                    text = listOfNotNull(result.song.title, result.song.artist).joinToString(" — "),
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val snippet = result.preview.lineSequence().take(3).joinToString("\n")
            if (snippet.isNotBlank()) {
                Text(
                    text = snippet,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MediaSettingsView(
    preferences: ComponentPreferences<MediaPreferences>,
    lyricsHost: LyricsHost?,
    lyricsState: LyricsUiState?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val prefs = preferences.value
    var newToken by remember { mutableStateOf("") }
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()

    Column(
        modifier = modifier
            .keyboardScrollable(scrollState, scope)
            .verticalScroll(scrollState)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TooltipIconButton(
                icon = Res.drawable.ic_arrow_back,
                label = "Back",
                onClick = onBack,
                modifier = Modifier.size(36.dp),
                iconSize = 20.dp,
            )
            Text("Media & Lyrics Settings", style = MaterialTheme.typography.titleSmall)
        }

        SettingSwitch(
            label = "Enable whitelist lyrics",
            checked = prefs.lyricsEnabled,
            onChange = { enabled -> preferences.update { it.copy(lyricsEnabled = enabled) } },
        )
        SettingSwitch(
            label = "Show active lyric in top bar",
            checked = prefs.showTopbarLyric,
            onChange = { shown -> preferences.update { it.copy(showTopbarLyric = shown) } },
        )

        SectionTitle("Word animation style")
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            LyricsWordAnimationStyle.entries.forEach { style ->
                FilterChip(
                    selected = prefs.animationStyle == style,
                    onClick = { preferences.update { it.copy(animationStyle = style) } },
                    label = { Text(style.name) },
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("Font size: ${prefs.fontSizeSp.roundToInt()}sp", style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilledTonalButton(
                    onClick = { preferences.update { it.copy(fontSizeSp = (it.fontSizeSp - 2f).coerceIn(14f, 32f)) } },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier.heightIn(min = 36.dp),
                ) { Text("-") }
                FilledTonalButton(
                    onClick = { preferences.update { it.copy(fontSizeSp = (it.fontSizeSp + 2f).coerceIn(14f, 32f)) } },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier.heightIn(min = 36.dp),
                ) { Text("+") }
            }
        }

        if (lyricsHost != null && lyricsState != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("Offset: ${lyricsState.offsetMs}ms", style = MaterialTheme.typography.bodyMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    FilledTonalButton(
                        onClick = { lyricsHost.setOffsetMs(lyricsState.offsetMs - 500) },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier.heightIn(min = 36.dp),
                    ) { Text("-0.5s") }
                    FilledTonalButton(
                        onClick = { lyricsHost.setOffsetMs(0) },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier.heightIn(min = 36.dp),
                    ) { Text("0") }
                    FilledTonalButton(
                        onClick = { lyricsHost.setOffsetMs(lyricsState.offsetMs + 500) },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier.heightIn(min = 36.dp),
                    ) { Text("+0.5s") }
                }
            }
        }

        SectionTitle("Providers")
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            LyricsProvider.userConfigurable.forEach { provider ->
                val enabled = provider in prefs.enabledProviders
                FilterChip(
                    selected = enabled,
                    onClick = {
                        preferences.update { cur ->
                            val next = if (enabled && cur.enabledProviders.size > 1) {
                                cur.enabledProviders - provider
                            } else if (!enabled) {
                                cur.enabledProviders + provider
                            } else {
                                cur.enabledProviders
                            }
                            cur.copy(enabledProviders = next)
                        }
                    },
                    label = { Text(provider.displayName) },
                )
            }
        }

        SectionTitle("Allowed players (whitelist)")
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = newToken,
                onValueChange = { newToken = it },
                label = { Text("Add player token") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = {
                    val token = normalizePlayerToken(newToken)
                    if (token.isNotEmpty()) {
                        preferences.update { it.copy(playerWhitelist = it.playerWhitelist + token) }
                    }
                    newToken = ""
                },
                enabled = normalizePlayerToken(newToken).isNotEmpty(),
            ) {
                Text("Add")
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            prefs.playerWhitelist.sorted().forEach { token ->
                InputChip(
                    selected = true,
                    onClick = {
                        preferences.update { it.copy(playerWhitelist = it.playerWhitelist - token) }
                    },
                    label = { Text(token) },
                    trailingIcon = { ShellIcon(Res.drawable.ic_close, "Remove $token", Modifier.size(14.dp)) },
                )
            }
        }
    }
}
