// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.candidate

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.jetbrains.compose.resources.DrawableResource
import uk.yurin.kons.ime.resources.Res
import uk.yurin.kons.ime.resources.ic_keyboard_backspace
import uk.yurin.kons.ime.resources.ic_keyboard_return
import uk.yurin.kons.inputmethod.CandidateMode
import uk.yurin.kons.inputmethod.InputAction
import uk.yurin.kons.inputmethod.InputCandidate
import uk.yurin.kons.inputmethod.InputCandidateTab
import uk.yurin.kons.inputmethod.InputCandidates
import uk.yurin.kons.inputmethod.InputMethodCommand
import uk.yurin.kons.inputmethod.InputMethodResult
import uk.yurin.kons.inputmethod.InputMethodValue
import uk.yurin.kons.inputmethod.InputPreedit
import uk.yurin.kons.inputmethod.InputTargetToken
import uk.yurin.kons.inputmethod.KeyStates
import uk.yurin.kons.inputmethod.TargetInputMethodOperation
import uk.yurin.kons.inputmethod.ui.BackspaceSym
import uk.yurin.kons.inputmethod.ui.ImeAccentKeyShape
import uk.yurin.kons.inputmethod.ui.ImeIcon
import uk.yurin.kons.inputmethod.ui.ImeKeyShape
import uk.yurin.kons.inputmethod.ui.ImeTags
import uk.yurin.kons.inputmethod.ui.ImeUiController
import uk.yurin.kons.inputmethod.ui.ReturnSym
import uk.yurin.kons.inputmethod.ui.awaitReleaseOrCancel
import uk.yurin.kons.inputmethod.ui.imeHover
import uk.yurin.kons.inputmethod.ui.imeNoFocus

/**
 * Full-panel bulk candidate view hosted inside the OSK card:
 * - Header: preedit/auxiliary context, status actions, collapse, and hide.
 * - Body: optional filter tab rail (e.g. 单字/笔画), adaptive tonal candidate
 *   grid with demand-driven bulk paging, and a right-hand quick action rail
 *   (Backspace with held repeat + Return) so editing never requires collapsing.
 */
@Composable
internal fun ExpandedCandidatePanel(
    controller: ImeUiController,
    target: InputTargetToken?,
    preedit: InputPreedit?,
    candidates: InputCandidates?,
    statusActions: List<InputAction>,
    trailingAction: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    var accumulator by remember(target) { mutableStateOf(BulkCandidateAccumulator()) }
    var items by remember(target) { mutableStateOf<List<InputCandidate>>(emptyList()) }
    var exhausted by remember(target) { mutableStateOf(true) }
    var fetching by remember(target) { mutableStateOf(false) }
    var revision by remember(target) { mutableLongStateOf(-1L) }
    val gridState = rememberLazyGridState()

    // Merge every bulk event of the current revision; index-keyed chunks cannot
    // duplicate rows when an engine re-emits or a tab switches the list.
    LaunchedEffect(candidates, target) {
        val event = candidates
        if (event == null || event.mode != CandidateMode.Bulk || target == null) {
            if (event == null || event.mode != CandidateMode.Bulk || target == null || event.candidateRevision != revision) {
                accumulator = BulkCandidateAccumulator()
                items = emptyList()
                exhausted = true
                revision = -1L
            }
        } else if (event.candidateRevision != revision) {
            accumulator = BulkCandidateAccumulator()
            revision = event.candidateRevision
            accumulator.merge(event, revision)
            items = accumulator.items
            exhausted = accumulator.exhausted
            fetching = false
            gridState.scrollToItem(0)
        } else if (accumulator.merge(event, revision)) {
            items = accumulator.items
            exhausted = accumulator.exhausted
        }
    }

    suspend fun fetchMore() {
        val token = target ?: return
        val rev = revision
        if (rev < 0 || fetching || exhausted) return
        fetching = true
        try {
            val result = controller.execute(
                InputMethodCommand.Targeted(
                    token,
                    TargetInputMethodOperation.Candidates(
                        rev,
                        CandidateMode.Bulk,
                        accumulator.nextOffset,
                        BulkCandidateAccumulator.BulkPageSize,
                    ),
                ),
            )
            val value = (result as? InputMethodResult.Success)?.value
            val chunk = (value as? InputMethodValue.Candidates)?.candidates
            if (revision != rev || controller.uiState.value.target != token ||
                controller.uiState.value.candidates?.mode != CandidateMode.Bulk
            ) return
            if (chunk != null && chunk.candidateRevision == rev &&
                chunk.mode == CandidateMode.Bulk && accumulator.merge(chunk, rev)
            ) {
                items = accumulator.items
                exhausted = accumulator.exhausted
            } else {
                // The reply itself was stale or empty; stop hammering.
                exhausted = true
            }
        } finally {
            if (revision == rev) fetching = false
        }
    }

    // Demand-driven paging: fetch the next 16-item chunk only near the end.
    LaunchedEffect(exhausted, fetching, revision) {
        snapshotFlow {
            val info = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            info to items.size
        }.collect { (last, size) ->
            if (!exhausted && !fetching && size - last <= 5) fetchMore()
        }
    }

    val activePreedit = preedit?.takeIf { it.text.isNotEmpty() }
    val auxiliary = candidates?.auxiliary.orEmpty().trim()
    val showAuxiliary = auxiliary.isNotEmpty() && auxiliary != activePreedit?.text?.trim()

    Column(modifier.imeNoFocus()) {
        Row(
            modifier = Modifier.fillMaxWidth().height(40.dp).padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (activePreedit != null) {
                    PreeditDisplay(activePreedit)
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
            CandidateExpandButton(controller, expanded = true)
            trailingAction()
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
        val rev = revision
        Row(
            modifier = Modifier.fillMaxWidth().weight(1f).padding(top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val tabs = candidates?.tabs.orEmpty()
            if (tabs.isNotEmpty() && candidates != null) {
                CandidateFilterRail(
                    controller = controller,
                    tabs = tabs,
                    revision = candidates.candidateRevision,
                    mode = candidates.mode,
                    modifier = Modifier.width(76.dp).fillMaxHeight(),
                )
            }
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 84.dp),
                state = gridState,
                contentPadding = PaddingValues(2.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.weight(1f).fillMaxHeight(),
            ) {
                itemsIndexed(items, key = { _, item -> item.index }) { _, item ->
                    CandidateChip(
                        controller = controller,
                        item = item,
                        selected = item.index == candidates?.cursorIndex,
                        revision = rev,
                        mode = CandidateMode.Bulk,
                        showLabel = false,
                        tonalResting = true,
                        fillWidth = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            ExpandedActionRail(
                controller = controller,
                modifier = Modifier.width(56.dp).fillMaxHeight(),
            )
        }
    }
}

@Composable
private fun CandidateFilterRail(
    controller: ImeUiController,
    tabs: List<InputCandidateTab>,
    revision: Long,
    mode: CandidateMode,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (tab in tabs) {
            val selected = tab.selected
            var hovered by remember { mutableStateOf(false) }
            val bg = when {
                selected -> MaterialTheme.colorScheme.secondaryContainer
                hovered -> MaterialTheme.colorScheme.surfaceContainerHighest
                else -> MaterialTheme.colorScheme.surfaceContainerHigh
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 38.dp)
                    .background(bg, RoundedCornerShape(10.dp))
                    .testTag(ImeTags.candidateTab(tab.id))
                    .imeNoFocus()
                    .imeHover { hovered = it }
                    .pointerInput(tab.id, revision, mode) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = true)
                            val gesture = controller.beginGesture()
                            val released = awaitReleaseOrCancel(down.id)
                            if (released && gesture != null && controller.isCurrent(gesture)) {
                                controller.targetCommand(
                                    gesture,
                                    TargetInputMethodOperation.CandidateTab(revision, mode, tab.id),
                                )
                            }
                        }
                    }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    tab.text,
                    fontSize = 13.sp,
                    fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ExpandedActionRail(
    controller: ImeUiController,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ExpandedRailKey(
            controller = controller,
            icon = Res.drawable.ic_keyboard_backspace,
            label = "Backspace",
            tag = ImeTags.ExpandedBackspace,
            keysym = BackspaceSym.sym,
            repeatWhileHeld = true,
            accent = false,
            modifier = Modifier.fillMaxWidth().weight(1f),
        )
        ExpandedRailKey(
            controller = controller,
            icon = Res.drawable.ic_keyboard_return,
            label = "Return",
            tag = ImeTags.ExpandedReturn,
            keysym = ReturnSym.sym,
            repeatWhileHeld = false,
            accent = true,
            modifier = Modifier.fillMaxWidth().weight(1f),
        )
    }
}

@Composable
private fun ExpandedRailKey(
    controller: ImeUiController,
    icon: DrawableResource,
    label: String,
    tag: String,
    keysym: Int,
    repeatWhileHeld: Boolean,
    accent: Boolean,
    modifier: Modifier = Modifier,
) {
    var pressed by remember { mutableStateOf(false) }
    val bg = when {
        accent && pressed -> MaterialTheme.colorScheme.primary.copy(alpha = 0.84f)
        accent -> MaterialTheme.colorScheme.primary
        pressed -> MaterialTheme.colorScheme.secondaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHighest
    }
    val fg = when {
        accent -> MaterialTheme.colorScheme.onPrimary
        pressed -> MaterialTheme.colorScheme.onSecondaryContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    Box(
        modifier = modifier
            .background(bg, if (accent) ImeAccentKeyShape else ImeKeyShape)
            .testTag(tag)
            .imeNoFocus()
            .pointerInput(keysym, repeatWhileHeld) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    val gesture = controller.beginGesture()
                    val outsidePress = controller.outsidePressSerial
                    pressed = true
                    var heldSent = false
                    var releasedInside = false
                    try {
                        if (repeatWhileHeld && gesture != null && controller.isCurrent(gesture)) {
                            controller.key(gesture, keysym, KeyStates.Virtual.states, down = true)
                            heldSent = true
                        }
                        while (true) {
                            val change = awaitPointerEvent(PointerEventPass.Main).changes
                                .firstOrNull { it.id == down.id } ?: continue
                            if (change.isConsumed || controller.outsidePressSerial != outsidePress ||
                                (gesture != null && !controller.isCurrent(gesture))
                            ) break
                            if (!change.pressed) {
                                if (change.changedToUp() &&
                                    change.position.x in 0f..size.width.toFloat() &&
                                    change.position.y in 0f..size.height.toFloat()
                                ) {
                                    change.consume()
                                    releasedInside = true
                                }
                                break
                            }
                            change.consume()
                        }
                        if (!repeatWhileHeld && releasedInside && gesture != null && controller.isCurrent(gesture)) {
                            controller.tap(gesture, keysym, KeyStates.Virtual.states)
                        }
                    } finally {
                        if (heldSent && gesture != null) {
                            controller.key(gesture, keysym, KeyStates.Virtual.states, down = false)
                        }
                        pressed = false
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        ImeIcon(icon, label, Modifier.size(20.dp), tint = fg)
    }
}
