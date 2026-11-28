package uk.yurin.kons.shell.applets.clipboard

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.applet.AppletTileSpan
import uk.yurin.kons.applet.applet
import uk.yurin.kons.config.ComponentPreferences
import uk.yurin.kons.keybind.BindingKey
import uk.yurin.kons.keybind.modChords
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_clear_all
import uk.yurin.kons.resources.ic_close
import uk.yurin.kons.resources.ic_content_paste
import uk.yurin.kons.resources.ic_keep
import uk.yurin.kons.resources.ic_keep_off
import uk.yurin.kons.resources.ic_pause
import uk.yurin.kons.resources.ic_play_arrow
import uk.yurin.kons.resources.ic_search
import uk.yurin.kons.scope.ClipboardControls
import uk.yurin.kons.scope.ClipboardItem
import uk.yurin.kons.scope.ClipboardItemKind
import uk.yurin.kons.scope.ShellScope
import uk.yurin.kons.shell.ui.QuickControlTile
import uk.yurin.kons.shell.ui.SettingSwitch
import uk.yurin.kons.shell.ui.ShellIcon
import uk.yurin.kons.shell.ui.SingleChoiceSegmentedSelector
import uk.yurin.kons.shell.ui.TooltipIconButton
import uk.yurin.kons.shell.ui.TooltipIconToggleButton

internal const val ClipboardAppletId = "clipboard"

private enum class ClipboardFilter(val label: String) {
    All("All"),
    Pinned("Pinned"),
    Images("Images"),
}

internal val ClipboardApplet: AppletSpec<ClipboardPreferences> = applet(
    label = "Clipboard",
    defaultPreferences = { ClipboardPreferences() },
    id = ClipboardAppletId,
) {
    defaultPlacement(inTopbar = true, inDrawer = true)
    popoverSize(width = 360.dp, height = 460.dp, wrapHeight = false)
    normalize { it.normalized() }

    compact { _, modifier ->
        ShellIcon(Res.drawable.ic_content_paste, null, modifier)
    }

    compactLabel { "" }

    grid { _ ->
        item(key = "clipboard", span = AppletTileSpan.Full) { modifier ->
            val state by clipboard.state.collectAsState()
            val latest = state.items.firstOrNull()
            val subtitle = when {
                state.paused -> "Paused"
                latest == null -> "Empty"
                else -> "${state.items.size} saved · ${latest.textPreview.replace('\n', ' ')}"
            }
            QuickControlTile(
                label = "Clipboard",
                subtitle = subtitle,
                icon = { ShellIcon(Res.drawable.ic_content_paste, null) },
                onClick = ::toggleExpanded,
                modifier = modifier.testTag("clipboard-tile"),
                emphasized = !state.paused && state.items.isNotEmpty(),
                expanded = expanded,
                onExpand = ::toggleExpanded,
                expandLabel = "Expand Clipboard",
            )
        }
    }

    full { _, modifier ->
        ClipboardPanel(
            scope = this,
            modifier = modifier,
        )
    }

    configurator { preferences, modifier ->
        ClipboardPreferenceControls(
            preferences = preferences,
            clipboard = clipboard,
            modifier = modifier,
        )
    }

    keybinds { _ ->
        action(
            id = "open",
            label = "Open clipboard history",
            defaultChords = modChords(BindingKey.V),
        ) {
            chrome.toggleAppletPopover(ClipboardAppletId)
        }
        action(
            id = "clear",
            label = "Clear unpinned clipboard history",
            defaultChords = emptyList(),
        ) {
            clipboard.clearUnpinned()
        }
    }
}

@Composable
internal fun ClipboardPanel(
    scope: ShellScope,
    modifier: Modifier = Modifier,
) {
    val controls = scope.clipboard
    val state by controls.state.collectAsState()
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(ClipboardFilter.All) }
    var highlightedIndex by remember { mutableIntStateOf(0) }

    val filtered = remember(state.items, query, filter) {
        val needle = query.trim().lowercase()
        state.items.filter { item ->
            val passesFilter = when (filter) {
                ClipboardFilter.All -> true
                ClipboardFilter.Pinned -> item.pinned
                ClipboardFilter.Images -> item.kind == ClipboardItemKind.Image
            }
            if (!passesFilter) return@filter false
            if (needle.isEmpty()) return@filter true
            item.textPreview.lowercase().contains(needle) || item.mimeType.lowercase().contains(needle)
        }
    }
    val safeIndex = if (filtered.isEmpty()) -1 else highlightedIndex.coerceIn(0, filtered.lastIndex)

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(12.dp)
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown || filtered.isEmpty()) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.DirectionDown -> {
                        highlightedIndex = (safeIndex + 1).coerceAtMost(filtered.lastIndex)
                        true
                    }
                    Key.DirectionUp -> {
                        highlightedIndex = (safeIndex - 1).coerceAtLeast(0)
                        true
                    }
                    Key.Enter -> {
                        val item = filtered.getOrNull(safeIndex) ?: return@onPreviewKeyEvent false
                        if (controls.select(item.id)) scope.chrome.closePanels()
                        true
                    }
                    else -> false
                }
            },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Header row: title + pause + clear unpinned
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Clipboard", style = MaterialTheme.typography.titleSmall)
                Text(
                    text = if (state.paused) {
                        "Recording paused"
                    } else if (state.items.isEmpty()) {
                        "No entries yet"
                    } else {
                        "${state.items.size} saved"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                TooltipIconToggleButton(
                    icon = if (state.paused) Res.drawable.ic_play_arrow else Res.drawable.ic_pause,
                    label = if (state.paused) "Resume clipboard capture" else "Pause clipboard capture",
                    checked = state.paused,
                    onCheckedChange = controls::setPaused,
                    modifier = Modifier.testTag("clipboard-pause-toggle"),
                    iconSize = 18.dp,
                )
                TooltipIconButton(
                    icon = Res.drawable.ic_clear_all,
                    label = "Clear unpinned",
                    onClick = controls::clearUnpinned,
                    enabled = state.items.any { !it.pinned },
                    modifier = Modifier.testTag("clipboard-clear-button"),
                    iconSize = 18.dp,
                )
            }
        }

        OutlinedTextField(
            value = query,
            onValueChange = {
                query = it
                highlightedIndex = 0
            },
            placeholder = { Text("Search clipboard…", style = MaterialTheme.typography.bodySmall) },
            leadingIcon = { ShellIcon(Res.drawable.ic_search, null, Modifier.size(18.dp)) },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("clipboard-search-field"),
        )

        SingleChoiceSegmentedSelector(
            options = ClipboardFilter.entries,
            selected = filter,
            onSelect = { tab ->
                filter = tab
                highlightedIndex = 0
            },
            label = { it.label },
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
            itemModifier = { tab -> Modifier.testTag("clipboard-filter-${tab.name.lowercase()}") },
            modifier = Modifier.fillMaxWidth(),
        )

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

        if (filtered.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = when {
                        state.items.isEmpty() -> "Copy text or images to build history."
                        query.isNotBlank() -> "No matching entries."
                        filter == ClipboardFilter.Pinned -> "No pinned entries."
                        else -> "No image entries."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .testTag("clipboard-list"),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                itemsIndexed(filtered, key = { _, item -> item.id }) { index, item ->
                    ClipboardEntryRow(
                        item = item,
                        controls = controls,
                        isActive = state.activeItemId == item.id,
                        isHighlighted = index == safeIndex,
                        onSelect = {
                            if (controls.select(item.id)) scope.chrome.closePanels()
                        },
                        onTogglePin = { controls.togglePin(item.id) },
                        onRemove = { controls.remove(item.id) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ClipboardEntryRow(
    item: ClipboardItem,
    controls: ClipboardControls,
    isActive: Boolean,
    isHighlighted: Boolean,
    onSelect: () -> Unit,
    onTogglePin: () -> Unit,
    onRemove: () -> Unit,
) {
    val containerColor = when {
        isActive -> MaterialTheme.colorScheme.secondaryContainer
        isHighlighted -> MaterialTheme.colorScheme.surfaceContainerHighest
        else -> MaterialTheme.colorScheme.surfaceContainer
    }
    val contentColor = if (isActive) {
        MaterialTheme.colorScheme.onSecondaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val secondaryTextColor = if (isActive) {
        MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.78f)
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = containerColor,
        contentColor = contentColor,
        border = if (item.pinned) BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)) else null,
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .clickable(onClick = onSelect)
            .testTag("clipboard-item-${item.id}"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (item.kind == ClipboardItemKind.Image) {
                    val thumb = controls.thumbnail(item.id)
                    if (thumb != null) {
                        Image(
                            bitmap = thumb,
                            contentDescription = item.textPreview,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(84.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerLowest),
                        )
                    }
                    val dims = if (item.imageWidth > 0 && item.imageHeight > 0) {
                        "${item.imageWidth}×${item.imageHeight} · "
                    } else {
                        ""
                    }
                    Text(
                        text = "${item.textPreview} · $dims${formatByteSize(item.byteSize)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = secondaryTextColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Text(
                        text = item.textPreview,
                        style = MaterialTheme.typography.bodySmall,
                        color = contentColor,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = buildString {
                            if (isActive) append("Active · ")
                            if (item.pinned) append("Pinned · ")
                            append(formatByteSize(item.byteSize))
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = secondaryTextColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TooltipIconToggleButton(
                    icon = if (item.pinned) Res.drawable.ic_keep else Res.drawable.ic_keep_off,
                    label = if (item.pinned) "Unpin entry" else "Pin entry",
                    checked = item.pinned,
                    onCheckedChange = { onTogglePin() },
                    modifier = Modifier.testTag("clipboard-pin-${item.id}"),
                    iconSize = 16.dp,
                )
                TooltipIconButton(
                    icon = Res.drawable.ic_close,
                    label = "Remove entry",
                    onClick = onRemove,
                    modifier = Modifier.testTag("clipboard-remove-${item.id}"),
                    iconSize = 16.dp,
                )
            }
        }
    }
}

@Composable
internal fun ClipboardPreferenceControls(
    preferences: ComponentPreferences<ClipboardPreferences>,
    clipboard: ClipboardControls,
    modifier: Modifier = Modifier,
) {
    val current = preferences.value
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("History limit", style = MaterialTheme.typography.bodyMedium)
            Text(
                "${current.maxItems} items",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Slider(
            value = current.maxItems.toFloat(),
            onValueChange = { value ->
                val snapped = ((value / 10f).roundToInt() * 10).coerceIn(10, 200)
                preferences.update { it.copy(maxItems = snapped) }
            },
            valueRange = 10f..200f,
            steps = 18,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "Clipboard history limit" },
        )
        SettingSwitch("Keep clipboard after app closes", current.keepAfterClientExit) { enabled ->
            preferences.update { it.copy(keepAfterClientExit = enabled) }
        }
        SettingSwitch("Ignore passwords & sensitive entries", current.ignoreSensitive) { enabled ->
            preferences.update { it.copy(ignoreSensitive = enabled) }
        }
        SettingSwitch("Persist history across restarts", current.persistToDisk) { enabled ->
            preferences.update { it.copy(persistToDisk = enabled) }
        }
        FilledTonalButton(
            onClick = clipboard::clearAll,
            modifier = Modifier.fillMaxWidth().testTag("clipboard-clear-all-settings"),
        ) {
            Text("Clear all clipboard history")
        }
    }
}

internal fun formatByteSize(bytes: Int): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${(bytes / 1024.0).roundToInt()} KB"
    else -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
}
