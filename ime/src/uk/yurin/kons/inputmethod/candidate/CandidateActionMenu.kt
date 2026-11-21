// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.candidate

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import uk.yurin.kons.ime.resources.Res
import uk.yurin.kons.ime.resources.ic_check
import uk.yurin.kons.ime.resources.ic_chevron_right
import uk.yurin.kons.inputmethod.InputAction
import uk.yurin.kons.inputmethod.TargetInputMethodOperation
import uk.yurin.kons.inputmethod.ui.ImeActionMenuState
import uk.yurin.kons.inputmethod.ui.ImeGesture
import uk.yurin.kons.inputmethod.ui.ImeIcon
import uk.yurin.kons.inputmethod.ui.ImePopupShape
import uk.yurin.kons.inputmethod.ui.ImeTags
import uk.yurin.kons.inputmethod.ui.ImeUiController
import uk.yurin.kons.inputmethod.ui.awaitReleaseOrCancel
import uk.yurin.kons.inputmethod.ui.imeBlockPassthrough
import uk.yurin.kons.inputmethod.ui.imeHitRegion
import uk.yurin.kons.inputmethod.ui.imeHover
import uk.yurin.kons.inputmethod.ui.imeNoFocus

/** Anchored action menu for candidate long-press actions and engine status actions. */
@Composable
fun CandidateActionMenu(
    controller: ImeUiController,
    menu: ImeActionMenuState,
    modifier: Modifier = Modifier,
) {
    val region = remember { Any() }
    fun operation(gesture: ImeGesture, command: TargetInputMethodOperation): Job =
        controller.targetCommand(gesture, command)
    val dismiss = { controller.showActionMenu(null) }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shape = ImePopupShape,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        tonalElevation = 3.dp,
        shadowElevation = 8.dp,
        modifier = modifier
            .widthIn(min = 184.dp, max = 320.dp)
            .imeHitRegion(controller, region)
            .imeBlockPassthrough()
            .imeNoFocus(),
    ) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            for (action in menu.items) {
                if (action.isSeparator) {
                    HorizontalDivider(
                        Modifier.padding(vertical = 3.dp, horizontal = 6.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                    )
                    continue
                }
                val expanded = menu.expandedId == action.id
                ActionMenuRow(controller, menu, action, expanded, dismiss, ::operation)
                if (expanded) {
                    for (child in action.menu) {
                        if (!child.isSeparator) {
                            ActionMenuRow(controller, menu, child, false, dismiss, ::operation, indent = true)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ActionMenuRow(
    controller: ImeUiController,
    menu: ImeActionMenuState,
    action: InputAction,
    expanded: Boolean,
    onDismiss: () -> Unit,
    operation: (ImeGesture, TargetInputMethodOperation) -> Job,
    indent: Boolean = false,
) {
    var hovered by remember { mutableStateOf(false) }
    val bg = when {
        expanded -> MaterialTheme.colorScheme.secondaryContainer
        hovered -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
        else -> Color.Transparent
    }
    Row(
        Modifier
            .fillMaxWidth()
            .height(36.dp)
            .background(bg, RoundedCornerShape(8.dp))
            .testTag(ImeTags.candidateAction(action.id))
            .imeNoFocus()
            .imeHover { hovered = it }
            .pointerInput(action.id) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    val released = awaitReleaseOrCancel(down.id)
                    if (released && controller.isCurrent(menu.gesture)) {
                        if (action.menu.isNotEmpty()) {
                            menu.expandedId = if (menu.expandedId == action.id) -1 else action.id
                        } else {
                            val index = menu.index
                            operation(
                                menu.gesture,
                                if (index == null) TargetInputMethodOperation.ActivateStatusAction(action.id)
                                else TargetInputMethodOperation.CandidateAction(menu.revision, menu.mode, index, action.id),
                            )
                            onDismiss()
                        }
                    }
                }
            }
            .padding(start = if (indent) 24.dp else 10.dp, end = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (action.isCheckable && action.isChecked) {
            ImeIcon(Res.drawable.ic_check, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
        }
        Text(
            action.text,
            style = MaterialTheme.typography.bodyMedium,
            color = if (expanded) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (action.menu.isNotEmpty()) {
            ImeIcon(
                Res.drawable.ic_chevron_right,
                null,
                Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
