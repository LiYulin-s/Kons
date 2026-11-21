// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.candidate

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.DrawableResource
import uk.yurin.kons.ime.resources.Res
import uk.yurin.kons.ime.resources.ic_expand_less
import uk.yurin.kons.ime.resources.ic_expand_more
import uk.yurin.kons.ime.resources.ic_more_horiz
import uk.yurin.kons.inputmethod.CandidateMode
import uk.yurin.kons.inputmethod.InputAction
import uk.yurin.kons.inputmethod.InputCandidate
import uk.yurin.kons.inputmethod.InputMethodCommand
import uk.yurin.kons.inputmethod.InputMethodResult
import uk.yurin.kons.inputmethod.InputMethodValue
import uk.yurin.kons.inputmethod.InputPreedit
import uk.yurin.kons.inputmethod.TargetInputMethodOperation
import uk.yurin.kons.inputmethod.ui.ImeActionMenuState
import uk.yurin.kons.inputmethod.ui.ImeIcon
import uk.yurin.kons.inputmethod.ui.ImeLongPressMillis
import uk.yurin.kons.inputmethod.ui.ImeTags
import uk.yurin.kons.inputmethod.ui.ImeUiController
import uk.yurin.kons.inputmethod.ui.awaitReleaseOrCancel
import uk.yurin.kons.inputmethod.ui.formatPreeditSegments
import uk.yurin.kons.inputmethod.ui.imeHover
import uk.yurin.kons.inputmethod.ui.imeNoFocus

@Composable
internal fun PreeditDisplay(
    preedit: InputPreedit,
    modifier: Modifier = Modifier,
) {
    val segments = remember(preedit) { formatPreeditSegments(preedit) }
    Row(
        modifier = modifier.testTag(ImeTags.PreeditText),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (segments.before.isNotEmpty()) {
            Text(
                segments.before,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (segments.selected.isNotEmpty()) {
            Box(
                Modifier
                    .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(4.dp))
                    .padding(horizontal = 2.dp),
            ) {
                Text(
                    segments.selected,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    maxLines = 1,
                )
            }
        } else if (segments.showCaret) {
            Box(
                Modifier
                    .padding(horizontal = 0.5.dp)
                    .width(1.5.dp)
                    .height(14.dp)
                    .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(1.dp)),
            )
        }
        if (segments.after.isNotEmpty()) {
            Text(
                segments.after,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun CandidateChip(
    controller: ImeUiController,
    item: InputCandidate,
    selected: Boolean,
    revision: Long,
    mode: CandidateMode,
    showLabel: Boolean,
    tonalResting: Boolean = false,
    fillWidth: Boolean = false,
    modifier: Modifier = Modifier,
) {
    var bounds by remember { mutableStateOf(Rect.Zero) }
    var hovered by remember { mutableStateOf(false) }
    val menuScope = rememberCoroutineScope()
    val background = when {
        selected -> MaterialTheme.colorScheme.secondaryContainer
        hovered -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
        tonalResting -> MaterialTheme.colorScheme.surfaceContainerHigh
        else -> Color.Transparent
    }
    Row(
        modifier
            .heightIn(min = 36.dp)
            .background(background, RoundedCornerShape(10.dp))
            .testTag(ImeTags.candidate(item.index))
            .imeNoFocus()
            .onGloballyPositioned { bounds = it.boundsInRoot() }
            .imeHover { hovered = it }
            .pointerInput(item.index, revision, mode) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    val gesture = controller.beginGesture()
                    val outsidePress = controller.outsidePressSerial
                    val released = withTimeoutOrNull(ImeLongPressMillis) {
                        awaitReleaseOrCancel(down.id)
                    }
                    when {
                        released == true -> {
                            if (gesture != null && controller.isCurrent(gesture)) {
                                controller.targetCommand(
                                    gesture,
                                    TargetInputMethodOperation.SelectCandidate(revision, mode, item.index),
                                )
                            }
                        }
                        released == null -> {
                            if (gesture != null && controller.isCurrent(gesture)) {
                                menuScope.launch {
                                    val result = controller.execute(
                                        InputMethodCommand.Targeted(
                                            gesture.target,
                                            TargetInputMethodOperation.CandidateActions(revision, mode, item.index),
                                        ),
                                    )
                                    val actions = (result as? InputMethodResult.Success)?.value as? InputMethodValue.Actions
                                    val current = controller.uiState.value.candidates
                                    if (actions != null && actions.items.isNotEmpty() && controller.isCurrent(gesture) &&
                                        current?.candidateRevision == revision && current.mode == mode &&
                                        controller.outsidePressSerial == outsidePress
                                    ) {
                                        controller.showActionMenu(
                                            ImeActionMenuState(gesture, revision, mode, item.index, actions.items, bounds),
                                        )
                                    }
                                }
                                awaitReleaseOrCancel(down.id)
                            }
                        }
                    }
                }
            }
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (fillWidth) Arrangement.spacedBy(8.dp) else Arrangement.spacedBy(6.dp),
    ) {
        val label = item.label.trim()
        if (showLabel && label.isNotEmpty()) {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
            )
        }
        Text(
            item.text,
            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp),
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer
            else MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = if (fillWidth) Modifier.weight(1f, fill = false) else Modifier,
        )
        if (item.comment.isNotEmpty()) {
            if (item.spaceBetweenComment) Spacer(Modifier.width(2.dp))
            Text(
                item.comment,
                style = MaterialTheme.typography.labelSmall,
                color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.78f)
                else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun CandidatePageButton(
    controller: ImeUiController,
    tag: String,
    enabled: Boolean,
    icon: DrawableResource,
    label: String,
    revision: Long,
    mode: CandidateMode,
    delta: Int,
    modifier: Modifier = Modifier,
) {
    var hovered by remember { mutableStateOf(false) }
    Box(
        modifier
            .size(28.dp)
            .background(
                if (hovered && enabled) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
                else Color.Transparent,
                RoundedCornerShape(8.dp),
            )
            .imeHover { hovered = it }
            .testTag(tag)
            .imeNoFocus()
            .pointerInput(enabled, revision, mode) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    val gesture = controller.beginGesture()
                    val released = awaitReleaseOrCancel(down.id)
                    if (released && gesture != null && controller.isCurrent(gesture)) {
                        controller.targetCommand(
                            gesture,
                            TargetInputMethodOperation.PageCandidates(revision, mode, delta),
                        )
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        ImeIcon(
            icon,
            label,
            Modifier.size(18.dp),
            tint = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant
            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.32f),
        )
    }
}

@Composable
internal fun StatusActionButton(
    controller: ImeUiController,
    actions: List<InputAction>,
    modifier: Modifier = Modifier,
) {
    var bounds by remember { mutableStateOf(Rect.Zero) }
    var hovered by remember { mutableStateOf(false) }
    Box(
        modifier
            .size(28.dp)
            .background(
                if (hovered) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
                else Color.Transparent,
                RoundedCornerShape(8.dp),
            )
            .imeHover { hovered = it }
            .testTag(ImeTags.StatusActions)
            .imeNoFocus()
            .onGloballyPositioned { bounds = it.boundsInRoot() }
            .pointerInput(actions) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    val gesture = controller.beginGesture()
                    val snapshot = controller.uiState.value.candidates
                    if (awaitReleaseOrCancel(down.id) && gesture != null && controller.isCurrent(gesture)) {
                        controller.showActionMenu(
                            ImeActionMenuState(
                                gesture,
                                snapshot?.candidateRevision ?: 0,
                                snapshot?.mode ?: CandidateMode.Paged,
                                null,
                                actions,
                                bounds,
                            ),
                        )
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        ImeIcon(
            Res.drawable.ic_more_horiz,
            "Input method actions",
            Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun CandidateExpandButton(
    controller: ImeUiController,
    expanded: Boolean,
    modifier: Modifier = Modifier,
) {
    var hovered by remember { mutableStateOf(false) }
    Box(
        modifier
            .size(32.dp)
            .background(
                if (hovered) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
                else Color.Transparent,
                RoundedCornerShape(8.dp),
            )
            .imeHover { hovered = it }
            .testTag(ImeTags.CandidatesExpand)
            .imeNoFocus()
            .pointerInput(expanded) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    val gesture = controller.beginGesture()
                    val released = awaitReleaseOrCancel(down.id)
                    if (released && gesture != null && controller.isCurrent(gesture)) {
                        controller.setExpandedCandidates(!expanded)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        ImeIcon(
            if (expanded) Res.drawable.ic_expand_less else Res.drawable.ic_expand_more,
            if (expanded) "Collapse candidates" else "Expand candidates",
            Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
