// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package uk.yurin.kons.inputmethod.candidate

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import uk.yurin.kons.ime.resources.Res
import uk.yurin.kons.ime.resources.ic_chevron_left
import uk.yurin.kons.ime.resources.ic_chevron_right
import uk.yurin.kons.inputmethod.CandidateMode
import uk.yurin.kons.inputmethod.TargetInputMethodOperation
import uk.yurin.kons.inputmethod.ui.ImePopupShape
import uk.yurin.kons.inputmethod.ui.ImeTags
import uk.yurin.kons.inputmethod.ui.ImeUiController
import uk.yurin.kons.inputmethod.ui.imeBlockPassthrough
import uk.yurin.kons.inputmethod.ui.imeHitRegion
import uk.yurin.kons.inputmethod.ui.imeNoFocus

/**
 * Two-tier desktop floating candidate card anchored near the editor caret:
 * - Top tier: preedit text with live caret/selection indicator, non-duplicate
 *   auxiliary hint, and engine status actions.
 * - Bottom tier: current page candidates rendered in horizontal flow or
 *   vertical list per `layoutHint`, with hover feedback, scroll-wheel paging,
 *   and on-demand previous/next controls.
 */
@Composable
fun DesktopCandidatePopup(
    controller: ImeUiController,
    modifier: Modifier = Modifier,
) {
    val state by controller.uiState.collectAsState()
    val protected = state.contentType.protected || state.target == null
    val preedit = if (protected) null else state.preedit?.takeIf { it.text.isNotEmpty() }
    val candidates = if (protected) null else state.candidates
    val items = candidates?.items.orEmpty()
    val auxiliary = candidates?.auxiliary.orEmpty().trim()
    val showAuxiliary = auxiliary.isNotEmpty() && auxiliary != preedit?.text?.trim()
    val statusActions = if (protected) emptyList() else state.statusActions
    val revision = candidates?.candidateRevision ?: -1L
    val mode = candidates?.mode ?: CandidateMode.Paged
    val hasPrev = candidates?.hasPrev == true
    val hasNext = candidates?.hasNext == true
    val showPaging = hasPrev || hasNext
    val vertical = candidates?.layoutHint.equals("vertical", ignoreCase = true)
    val showHeader = preedit != null || showAuxiliary || statusActions.isNotEmpty()
    val region = remember { Any() }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = ImePopupShape,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        tonalElevation = 3.dp,
        shadowElevation = 8.dp,
        modifier = modifier
            .testTag(ImeTags.CandidatePopup)
            .imeHitRegion(controller, region)
            .imeBlockPassthrough()
            .imeNoFocus()
            .pointerInput(revision, mode, hasPrev, hasNext) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        if (event.type == PointerEventType.Scroll) {
                            val deltaY = event.changes.fold(0f) { acc, change -> acc + change.scrollDelta.y }
                            val pageDelta = when {
                                deltaY > 0f && hasNext -> +1
                                deltaY < 0f && hasPrev -> -1
                                else -> 0
                            }
                            if (pageDelta != 0 && revision >= 0L) {
                                val gesture = controller.beginGesture()
                                if (gesture != null && controller.isCurrent(gesture)) {
                                    controller.targetCommand(
                                        gesture,
                                        TargetInputMethodOperation.PageCandidates(revision, mode, pageDelta),
                                    )
                                    event.changes.forEach { it.consume() }
                                }
                            }
                        }
                    }
                }
            },
    ) {
        Column(
            modifier = Modifier
                .width(IntrinsicSize.Max)
                .widthIn(min = if (vertical) 200.dp else 120.dp)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (showHeader) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (preedit != null) {
                            PreeditDisplay(preedit)
                        }
                        if (showAuxiliary) {
                            Text(
                                auxiliary,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (statusActions.isNotEmpty()) {
                        StatusActionButton(controller, statusActions)
                    }
                }
                if (items.isNotEmpty()) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                    )
                }
            }

            if (items.isNotEmpty() && candidates != null) {
                if (vertical) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        for (item in items) {
                            key(item.index, candidates.candidateRevision) {
                                CandidateChip(
                                    controller = controller,
                                    item = item,
                                    selected = item.index == candidates.cursorIndex,
                                    revision = candidates.candidateRevision,
                                    mode = candidates.mode,
                                    showLabel = true,
                                    fillWidth = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                        if (showPaging) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                CandidatePageButton(
                                    controller, ImeTags.CandidatePrev, hasPrev,
                                    Res.drawable.ic_chevron_left, "Previous candidates",
                                    revision, mode, -1,
                                )
                                CandidatePageButton(
                                    controller, ImeTags.CandidateNext, hasNext,
                                    Res.drawable.ic_chevron_right, "Next candidates",
                                    revision, mode, +1,
                                )
                            }
                        }
                    }
                } else {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        FlowRow(
                            modifier = Modifier.weight(1f, fill = false),
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            for (item in items) {
                                key(item.index, candidates.candidateRevision) {
                                    CandidateChip(
                                        controller = controller,
                                        item = item,
                                        selected = item.index == candidates.cursorIndex,
                                        revision = candidates.candidateRevision,
                                        mode = candidates.mode,
                                        showLabel = true,
                                    )
                                }
                            }
                        }
                        if (showPaging) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                CandidatePageButton(
                                    controller, ImeTags.CandidatePrev, hasPrev,
                                    Res.drawable.ic_chevron_left, "Previous candidates",
                                    revision, mode, -1,
                                )
                                CandidatePageButton(
                                    controller, ImeTags.CandidateNext, hasNext,
                                    Res.drawable.ic_chevron_right, "Next candidates",
                                    revision, mode, +1,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
