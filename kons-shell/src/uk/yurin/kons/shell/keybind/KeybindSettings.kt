package uk.yurin.kons.shell.keybind

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.painterResource
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_add
import uk.yurin.kons.resources.ic_close
import uk.yurin.kons.resources.ic_expand_more
import uk.yurin.kons.resources.ic_search
import kotlinx.coroutines.launch
import uk.yurin.kons.keybind.BindingKey
import uk.yurin.kons.keybind.KeyChord
import uk.yurin.kons.keybind.KeybindHost
import uk.yurin.kons.keybind.toKeycap
import uk.yurin.kons.keybind.SpecialKey
import uk.yurin.kons.keybind.label
import uk.yurin.kons.keybind.KeyModifiers
import uk.yurin.kons.shell.ui.KbdChordAlternatives
import uk.yurin.kons.shell.ui.KbdTone
import uk.yurin.kons.shell.ui.SectionTitle
import uk.yurin.kons.shell.ui.keycapIcon
import uk.yurin.kons.shell.ui.ShellIcon
import uk.yurin.kons.shell.ui.TooltipIconButton

/**
 * Settings editor for shell shortcuts: a plain mouse flow, because every
 * matched chord is consumed before Compose can route it to a text field or a
 * recorder. One action expands at a time; only Apply publishes the draft.
 */
@Composable
internal fun KeybindSettings(
    host: KeybindHost,
    modifier: Modifier = Modifier,
    onOpenShortcuts: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val filterFocusRequester = remember { FocusRequester() }
    var editing by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf<List<KeyChord>>(emptyList()) }
    var filterQuery by remember { mutableStateOf("") }
    val editable = host.ready && !host.saving

    Column(
        modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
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
                        modifier = Modifier.testTag("keybind-settings-filter-clear"),
                    )
                }
            } else {
                null
            },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(filterFocusRequester)
                .testTag("keybind-settings-filter"),
        )
        var confirmingResetAll by remember { mutableStateOf(false) }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onOpenShortcuts != null) {
                OutlinedButton(onClick = onOpenShortcuts) {
                    Text("Cheat sheet")
                }
            }
            Spacer(Modifier.weight(1f))
            if (confirmingResetAll) {
                TextButton(onClick = { confirmingResetAll = false }) {
                    Text("Cancel")
                }
                TextButton(
                    onClick = {
                        confirmingResetAll = false
                        scope.launch { if (host.resetAll()) editing = null }
                    },
                    enabled = editable,
                ) {
                    Text("Reset", color = MaterialTheme.colorScheme.error)
                }
            } else {
                TextButton(
                    onClick = { confirmingResetAll = true },
                    enabled = editable,
                ) {
                    Text("Reset all")
                }
            }
        }
        host.message?.let { message ->
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    message,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }

        val query = filterQuery.trim()
        val filteredEntries = if (query.isEmpty()) {
            host.entries
        } else {
            host.entries.filter { entry ->
                entry.label.contains(query, ignoreCase = true) ||
                    entry.group.contains(query, ignoreCase = true) ||
                    host.chords(entry.id).any { it.label().contains(query, ignoreCase = true) }
            }
        }
        val grouped = filteredEntries.groupBy { it.group }
        if (filteredEntries.isEmpty()) {
            Text(
                text = "No matching shortcuts",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 8.dp),
            )
        }
        grouped.forEach { (groupLabel, entries) ->
            if (entries.isEmpty()) return@forEach
            SectionTitle(groupLabel)
            Surface(
                shape = MaterialTheme.shapes.largeIncreased,
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.fillMaxWidth()) {
                    entries.forEachIndexed { index, entry ->
                        val chords = host.chords(entry.id)
                        val expanded = editing == entry.id
                        val cardColor by animateColorAsState(
                            targetValue = if (expanded) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                Color.Transparent
                            },
                            animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
                            label = "keybindRowColor",
                        )
                        val rowContentColor by animateColorAsState(
                            targetValue = if (expanded) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
                            label = "keybindRowContentColor",
                        )
                        val rowIconColor by animateColorAsState(
                            targetValue = if (expanded) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
                            label = "keybindRowIconColor",
                        )
                        val chevronRotation by animateFloatAsState(
                            targetValue = if (expanded) 180f else 0f,
                            animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
                            label = "keybindChevron",
                        )
                        Column(Modifier.fillMaxWidth()) {
                            Surface(
                                onClick = {
                                    if (expanded) {
                                        editing = null
                                    } else {
                                        editing = entry.id
                                        draft = chords
                                    }
                                },
                                enabled = editable,
                                color = cardColor,
                                contentColor = rowContentColor,
                                shape = MaterialTheme.shapes.large,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 4.dp, vertical = 2.dp)
                                    .semantics {
                                        role = Role.Button
                                        stateDescription = if (expanded) "Expanded" else "Collapsed"
                                    },
                            ) {
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            entry.label,
                                            style = MaterialTheme.typography.titleSmall,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Icon(
                                            painterResource(Res.drawable.ic_expand_more),
                                            contentDescription = null,
                                            tint = rowIconColor,
                                            modifier = Modifier.graphicsLayer { rotationZ = chevronRotation },
                                        )
                                    }
                                    if (chords.isEmpty()) {
                                        Text(
                                            "Disabled",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = rowIconColor,
                                        )
                                    } else {
                                        KbdChordAlternatives(
                                            chords = chords,
                                            tone = if (expanded) KbdTone.Tonal else KbdTone.Neutral,
                                        )
                                    }
                                }
                            }
                            if (expanded) {
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    ChordEditor(
                                        draft = draft,
                                        enabled = editable,
                                        onDraftChange = { draft = it },
                                    )
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
                                    ) {
                                        FilledTonalButton(
                                            onClick = {
                                                scope.launch { if (host.replace(entry.id, draft)) editing = null }
                                            },
                                            enabled = editable,
                                        ) {
                                            Text("Apply")
                                        }
                                        OutlinedButton(onClick = { editing = null }) { Text("Cancel") }
                                        TextButton(
                                            onClick = { scope.launch { if (host.replace(entry.id, emptyList())) editing = null } },
                                            enabled = editable,
                                        ) {
                                            Text("Disable")
                                        }
                                        TextButton(
                                            onClick = { scope.launch { if (host.reset(entry.id)) editing = null } },
                                            enabled = editable,
                                        ) {
                                            Text("Reset")
                                        }
                                    }
                                }
                            }
                        }
                        if (index != entries.lastIndex) {
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f),
                                modifier = Modifier.padding(start = 14.dp, end = 14.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ChordEditor(
    draft: List<KeyChord>,
    enabled: Boolean,
    onDraftChange: (List<KeyChord>) -> Unit,
    emptyMessage: String = "No binding: this action is disabled.",
    inlineKeyPicker: Boolean = false,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        draft.forEachIndexed { index, chord ->
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = MaterialTheme.shapes.large,
            ) {
                ChordRow(
                    chord = chord,
                    enabled = enabled,
                    inlineKeyPicker = inlineKeyPicker,
                    onChange = { next -> onDraftChange(draft.toMutableList().also { it[index] = next }) },
                    onRemove = { onDraftChange(draft.filterIndexed { i, _ -> i != index }) },
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }
        }
        FilledTonalButton(
            onClick = { onDraftChange(draft + KeyChord(BindingKey.A)) },
            enabled = enabled,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ShellIcon(Res.drawable.ic_add, contentDescription = null, modifier = Modifier.size(16.dp))
                Text("Add binding")
            }
        }
        if (draft.isEmpty()) {
            Text(
                emptyMessage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (draft.any { it.modifiers == 0 }) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    "A binding without modifiers overrides plain typing for clients and shell text fields.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChordRow(
    chord: KeyChord,
    enabled: Boolean,
    onChange: (KeyChord) -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
    inlineKeyPicker: Boolean = false,
) {
    FlowRow(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        ModifierChip(SpecialKey.Ctrl, KeyModifiers.Ctrl, chord, enabled, onChange)
        ModifierChip(SpecialKey.Alt, KeyModifiers.Alt, chord, enabled, onChange)
        ModifierChip(SpecialKey.Super, KeyModifiers.Super, chord, enabled, onChange)
        ModifierChip(SpecialKey.Shift, KeyModifiers.Shift, chord, enabled, onChange)
        KeyPicker(chord.key, enabled, inlineKeyPicker) { onChange(chord.copy(key = it)) }
        TooltipIconButton(
            icon = Res.drawable.ic_close,
            label = "Remove binding",
            onClick = onRemove,
            enabled = enabled,
            iconSize = 16.dp,
        )
    }
}

/** Toggleable tactile keycap modifier chip; keeps the Checkbox role and state used by editor tests. */
@Composable
private fun ModifierChip(
    key: SpecialKey,
    bit: Int,
    chord: KeyChord,
    enabled: Boolean,
    onChange: (KeyChord) -> Unit,
) {
    val checked = chord.modifiers and bit != 0
    val shape = MaterialTheme.shapes.extraSmall
    val borderColor = if (checked) {
        MaterialTheme.colorScheme.secondary.copy(alpha = 0.45f)
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }
    val icon = key.keycapIcon()
    Surface(
        shape = shape,
        color = if (checked) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLowest
        },
        contentColor = if (checked) {
            MaterialTheme.colorScheme.onSecondaryContainer
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier
            .clip(shape)
            .semantics(mergeDescendants = true) {}
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Checkbox,
            ) { next ->
                val modifiers = if (next) chord.modifiers or bit else chord.modifiers and bit.inv()
                onChange(chord.copy(modifiers = modifiers))
            },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) {
                Icon(
                    painter = painterResource(icon),
                    contentDescription = null,
                    modifier = Modifier.size(13.dp),
                )
            }
            Text(
                key.shortLabel,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontFamily = FontFamily.Monospace,
                    fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Medium,
                ),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KeyPicker(selected: BindingKey, enabled: Boolean, inline: Boolean, onPick: (BindingKey) -> Unit) {
    var open by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) {
        if (!enabled) open = false
    }
    Column(if (inline && open) Modifier.fillMaxWidth() else Modifier) {
        AssistChip(
            onClick = { open = true },
            enabled = enabled,
            label = { Text(selected.toKeycap().spokenLabel) },
            modifier = Modifier.semantics {
                contentDescription = "Key: ${selected.toKeycap().spokenLabel}"
                stateDescription = if (open) "Expanded" else "Collapsed"
            },
        )
        if (inline) {
            if (open) FlowRow(
                modifier = Modifier.selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                BindingKey.entries.forEach { key ->
                    FilterChip(
                        selected = key == selected,
                        onClick = { onPick(key); open = false },
                        label = { Text(key.toKeycap().spokenLabel) },
                        enabled = enabled,
                        modifier = Modifier.heightIn(min = 48.dp).semantics { role = Role.RadioButton },
                    )
                }
            }
        } else {
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                BindingKey.entries.forEach { key ->
                    DropdownMenuItem(
                        text = { Text(key.name) },
                        onClick = { onPick(key); open = false },
                        enabled = enabled,
                    )
                }
            }
        }
    }
}
