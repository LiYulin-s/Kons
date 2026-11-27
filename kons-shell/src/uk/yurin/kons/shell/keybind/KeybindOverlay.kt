package uk.yurin.kons.shell.keybind

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import uk.yurin.kons.keybind.KeybindHost
import uk.yurin.kons.keybind.label
import uk.yurin.kons.keybind.primaryHintChord
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_close
import uk.yurin.kons.resources.ic_keyboard
import uk.yurin.kons.resources.ic_search
import uk.yurin.kons.resources.ic_settings
import uk.yurin.kons.shell.ui.KbdChord
import uk.yurin.kons.shell.ui.KbdChordAlternatives
import uk.yurin.kons.shell.ui.SectionTitle
import uk.yurin.kons.shell.ui.ShellIcon
import uk.yurin.kons.shell.ui.TooltipIconButton
import uk.yurin.kons.shell.ui.keyboardScrollable
import uk.yurin.kons.shell.ui.shellFocusTrap

/**
 * Full keyboard shortcut cheat sheet modal listing all shell action groups and live bindings.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ShortcutCheatSheetModal(
    open: Boolean,
    keybinds: KeybindHost,
    reduceTransparency: Boolean = false,
    onOpenSettings: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val filterFocusRequester = remember { FocusRequester() }
    val scrimInteraction = remember { MutableInteractionSource() }
    val panelAlpha = if (reduceTransparency) 1f else 0.96f
    var filterQuery by remember { mutableStateOf("") }
    val listScroll = rememberScrollState()
    val scope = rememberCoroutineScope()

    LaunchedEffect(open) {
        if (open) {
            filterQuery = ""
            withFrameNanos { }
            runCatching { filterFocusRequester.requestFocus() }
        }
    }

    AnimatedVisibility(
        visible = open,
        enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()) +
            scaleIn(MaterialTheme.motionScheme.fastSpatialSpec(), initialScale = 0.94f),
        exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) +
            scaleOut(MaterialTheme.motionScheme.fastSpatialSpec(), targetScale = 0.94f),
        modifier = modifier.fillMaxSize(),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f))
                .clickable(
                    interactionSource = scrimInteraction,
                    indication = null,
                    onClickLabel = "Close shortcut help",
                    onClick = onClose,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = panelAlpha),
                contentColor = MaterialTheme.colorScheme.onSurface,
                shadowElevation = 12.dp,
                modifier = Modifier
                    .widthIn(max = 760.dp)
                    .heightIn(max = 640.dp)
                    .padding(24.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .testTag("shortcut-cheat-sheet-modal")
                    .shellFocusTrap(enabled = open)
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (event.key) {
                            Key.Escape -> {
                                if (filterQuery.isNotEmpty()) {
                                    filterQuery = ""
                                } else {
                                    onClose()
                                }
                                true
                            }
                            Key.PageDown -> {
                                scope.launch { listScroll.animateScrollBy(240f) }
                                true
                            }
                            Key.PageUp -> {
                                scope.launch { listScroll.animateScrollBy(-240f) }
                                true
                            }
                            else -> false
                        }
                    }
                    .keyboardScrollable(listScroll, scope, handleArrows = true)
                    .focusable(),
            ) {
                Column(Modifier.fillMaxSize()) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(start = 24.dp, end = 12.dp, top = 16.dp, bottom = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ShellIcon(
                            Res.drawable.ic_keyboard,
                            contentDescription = null,
                            modifier = Modifier.size(22.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            "Keyboard shortcuts",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f),
                        )
                        FilledTonalButton(
                            onClick = onOpenSettings,
                            modifier = Modifier.testTag("edit-shortcuts-in-settings"),
                        ) {
                            ShellIcon(
                                Res.drawable.ic_settings,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                "Customize",
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.padding(start = 6.dp),
                            )
                        }
                        TooltipIconButton(
                            icon = Res.drawable.ic_close,
                            label = "Close shortcut help",
                            onClick = onClose,
                        )
                    }
                    OutlinedTextField(
                        value = filterQuery,
                        onValueChange = { filterQuery = it },
                        placeholder = { Text("Filter shortcuts") },
                        leadingIcon = { ShellIcon(Res.drawable.ic_search, null, Modifier.size(18.dp)) },
                        trailingIcon = if (filterQuery.isNotEmpty()) {
                            {
                                TooltipIconButton(
                                    icon = Res.drawable.ic_close,
                                    label = "Clear filter",
                                    onClick = {
                                        filterQuery = ""
                                        runCatching { filterFocusRequester.requestFocus() }
                                    },
                                    iconSize = 18.dp,
                                    modifier = Modifier.testTag("shortcut-sheet-filter-clear"),
                                )
                            }
                        } else {
                            null
                        },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp)
                            .padding(bottom = 10.dp)
                            .focusRequester(filterFocusRequester)
                            .testTag("shortcut-sheet-filter"),
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                    Column(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(listScroll)
                            .padding(horizontal = 20.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        val query = filterQuery.trim()
                        val filteredEntries = if (query.isEmpty()) {
                            keybinds.entries
                        } else {
                            keybinds.entries.filter { entry ->
                                entry.label.contains(query, ignoreCase = true) ||
                                    entry.group.contains(query, ignoreCase = true) ||
                                    keybinds.chords(entry.id).any { it.label().contains(query, ignoreCase = true) }
                            }
                        }
                        if (filteredEntries.isEmpty()) {
                            Text(
                                text = "No matching shortcuts",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 8.dp),
                            )
                        }
                        val grouped = filteredEntries.groupBy { it.group }
                        grouped.forEach { (groupLabel, actions) ->
                            if (actions.isNotEmpty()) {
                                SectionTitle(groupLabel)
                                Surface(
                                    shape = MaterialTheme.shapes.largeIncreased,
                                    color = MaterialTheme.colorScheme.surfaceContainer,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                        actions.forEachIndexed { index, action ->
                                            val chords = keybinds.chords(action.id)
                                            val primaryChord = keybinds.primaryHintChord(action.id)
                                            Row(
                                                Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Text(
                                                    text = action.label,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    modifier = Modifier.weight(1f),
                                                )
                                                if (chords.isEmpty()) {
                                                    Text(
                                                        "Disabled",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    )
                                                } else if (primaryChord != null && chords.size >= 3) {
                                                    KbdChord(chord = primaryChord)
                                                } else {
                                                    KbdChordAlternatives(chords = chords)
                                                }
                                            }
                                            if (index < actions.lastIndex) {
                                                HorizontalDivider(
                                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f),
                                                    modifier = Modifier.padding(horizontal = 16.dp),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
