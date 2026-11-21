// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.osk

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.DrawableResource
import uk.yurin.kons.ime.resources.Res
import uk.yurin.kons.ime.resources.ic_emoji_emotions
import uk.yurin.kons.ime.resources.ic_emoji_symbols
import uk.yurin.kons.ime.resources.ic_keyboard_hide
import uk.yurin.kons.ime.resources.ic_language
import uk.yurin.kons.ime.resources.ic_quick_phrases
import uk.yurin.kons.ime.resources.ic_tag_faces
import uk.yurin.kons.inputmethod.InputAction
import uk.yurin.kons.inputmethod.candidate.StatusActionButton
import uk.yurin.kons.inputmethod.keyboard.PickerData
import uk.yurin.kons.inputmethod.ui.ImeIcon
import uk.yurin.kons.inputmethod.ui.ImeTags
import uk.yurin.kons.inputmethod.ui.ImeUiController
import uk.yurin.kons.inputmethod.ui.awaitReleaseOrCancel
import uk.yurin.kons.inputmethod.ui.imeHover
import uk.yurin.kons.inputmethod.ui.imeNoFocus

/**
 * Idle quick toolbar shown in the OSK top bar whenever no active composition
 * or candidate list is present. Gives immediate one-tap access to engine
 * selection, pickers, quick phrase, status actions, and hiding the keyboard.
 */
@Composable
internal fun OskToolbar(
    controller: ImeUiController,
    inputMethodLabel: String,
    statusActions: List<InputAction>,
    hasQuickPhrase: Boolean,
    onOpenPicker: (PickerData.Kind) -> Unit,
    onQuickPhrase: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(44.dp)
            .padding(horizontal = 4.dp)
            .testTag(ImeTags.OskToolbar)
            .imeNoFocus(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ToolbarMethodPill(
            label = inputMethodLabel.ifBlank { "Keyboard" },
            onClick = { controller.openSelector() },
        )
        ToolbarIconButton(
            icon = Res.drawable.ic_emoji_emotions,
            label = "Emoji",
            onClick = { onOpenPicker(PickerData.Kind.Emoji) },
        )
        ToolbarIconButton(
            icon = Res.drawable.ic_emoji_symbols,
            label = "Symbols",
            onClick = { onOpenPicker(PickerData.Kind.Symbol) },
        )
        ToolbarIconButton(
            icon = Res.drawable.ic_tag_faces,
            label = "Emoticons",
            onClick = { onOpenPicker(PickerData.Kind.Emoticon) },
        )
        if (hasQuickPhrase) {
            ToolbarIconButton(
                icon = Res.drawable.ic_quick_phrases,
                label = "Quick phrase",
                onClick = onQuickPhrase,
            )
        }
        Spacer(Modifier.weight(1f))
        if (statusActions.isNotEmpty()) {
            StatusActionButton(controller, statusActions)
        }
        OskHideButton(controller)
    }
}

@Composable
private fun ToolbarMethodPill(
    label: String,
    onClick: () -> Unit,
) {
    var hovered by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .height(32.dp)
            .background(
                if (hovered) MaterialTheme.colorScheme.surfaceContainerHighest
                else MaterialTheme.colorScheme.surfaceContainerHigh,
                RoundedCornerShape(10.dp),
            )
            .imeNoFocus()
            .imeHover { hovered = it }
            .pointerInput(onClick) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    if (awaitReleaseOrCancel(down.id)) onClick()
                }
            }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ImeIcon(
            Res.drawable.ic_language,
            null,
            Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ToolbarIconButton(
    icon: DrawableResource,
    label: String,
    onClick: () -> Unit,
    tag: String? = null,
) {
    var hovered by remember { mutableStateOf(false) }
    Box(
        modifier = Modifier
            .size(34.dp)
            .background(
                if (hovered) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
                else Color.Transparent,
                RoundedCornerShape(10.dp),
            )
            .imeHover { hovered = it }
            .then(if (tag != null) Modifier.testTag(tag) else Modifier)
            .imeNoFocus()
            .pointerInput(onClick) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    if (awaitReleaseOrCancel(down.id)) onClick()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        ImeIcon(icon, label, Modifier.size(19.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun OskHideButton(controller: ImeUiController, modifier: Modifier = Modifier) {
    var hovered by remember { mutableStateOf(false) }
    Box(
        modifier
            .size(34.dp)
            .background(
                if (hovered) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
                else Color.Transparent,
                RoundedCornerShape(10.dp),
            )
            .imeHover { hovered = it }
            .testTag(ImeTags.Hide)
            .imeNoFocus()
            .pointerInput(controller) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    var up = false
                    while (true) {
                        val change = awaitPointerEvent().changes
                            .firstOrNull { it.id == down.id } ?: continue
                        if (change.isConsumed) break
                        if (!change.pressed) {
                            if (change.changedToUp()) up = true
                            break
                        }
                        change.consume()
                    }
                    if (up) controller.hidePanel()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        ImeIcon(
            Res.drawable.ic_keyboard_hide,
            "Hide keyboard",
            Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
