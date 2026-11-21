package uk.yurin.kons.shell.keybind

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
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
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import uk.yurin.kons.keybind.KeybindHost
import uk.yurin.kons.keybind.label
import uk.yurin.kons.keybind.primaryHint
import uk.yurin.kons.keybind.shortLabel
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_close
import uk.yurin.kons.resources.ic_keyboard
import uk.yurin.kons.resources.ic_search
import uk.yurin.kons.resources.ic_settings
import uk.yurin.kons.shell.ui.MenuShortcutBadge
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
    val focusRequester = remember { FocusRequester() }
    val scrimInteraction = remember { MutableInteractionSource() }
    val panelAlpha = if (reduceTransparency) 1f else 0.96f
    var filterQuery by remember { mutableStateOf("") }
    val listScroll = rememberScrollState()
    val scope = rememberCoroutineScope()

    LaunchedEffect(open) {
        if (open) {
            filterQuery = ""
            withFrameNanos { }
            runCatching { focusRequester.requestFocus() }
        }
    }

    AnimatedVisibility(
        visible = open,
        enter = fadeIn(tween(180)) + scaleIn(tween(200, easing = FastOutSlowInEasing), initialScale = 0.94f),
        exit = fadeOut(tween(140)) + scaleOut(tween(160, easing = FastOutSlowInEasing), targetScale = 0.94f),
        modifier = modifier.fillMaxSize(),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.36f))
                .clickable(
                    interactionSource = scrimInteraction,
                    indication = null,
                    onClickLabel = "Close shortcut help",
                    onClick = onClose,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = panelAlpha),
                contentColor = MaterialTheme.colorScheme.onSurface,
                tonalElevation = 8.dp,
                shadowElevation = 12.dp,
                border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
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
                    .focusRequester(focusRequester)
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                            if (filterQuery.isNotEmpty()) {
                                filterQuery = ""
                            } else {
                                onClose()
                            }
                            true
                        } else {
                            false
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
                            shape = RoundedCornerShape(14.dp),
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
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp)
                            .padding(bottom = 10.dp)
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
                                    shape = RoundedCornerShape(20.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                        actions.forEachIndexed { index, action ->
                                            val chords = keybinds.chords(action.id)
                                            val primary = keybinds.primaryHint(action.id)
                                            Row(
                                                Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Text(
                                                    text = action.label,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    modifier = Modifier.weight(1f),
                                                )
                                                FlowRow(
                                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                                ) {
                                                    if (chords.isEmpty()) {
                                                        Text(
                                                            "Disabled",
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        )
                                                    } else if (primary != null && chords.size >= 3) {
                                                        MenuShortcutBadge(primary)
                                                    } else {
                                                        chords.forEach { chord ->
                                                            MenuShortcutBadge(chord.shortLabel())
                                                        }
                                                    }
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
