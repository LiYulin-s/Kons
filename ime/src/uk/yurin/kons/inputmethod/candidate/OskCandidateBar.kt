// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.candidate

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import uk.yurin.kons.inputmethod.InputAction
import uk.yurin.kons.inputmethod.InputCandidates
import uk.yurin.kons.inputmethod.InputPreedit
import uk.yurin.kons.inputmethod.ui.ImeUiController
import uk.yurin.kons.inputmethod.ui.imeNoFocus

/**
 * Flat, touch-first candidate strip integrated directly into the OSK top bar
 * without a nested elevated Surface or paging arrows competing with scroll.
 */
@Composable
internal fun OskCandidateBar(
    controller: ImeUiController,
    preedit: InputPreedit?,
    candidates: InputCandidates?,
    statusActions: List<InputAction>,
    trailingAction: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scroll = rememberScrollState()
    val revision = candidates?.candidateRevision ?: -1L
    LaunchedEffect(revision) {
        if (scroll.value != 0) scroll.scrollTo(0)
    }

    val activePreedit = preedit?.takeIf { it.text.isNotEmpty() }
    val auxiliary = candidates?.auxiliary.orEmpty().trim()
    val showAuxiliary = auxiliary.isNotEmpty() && auxiliary != activePreedit?.text?.trim()

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(44.dp)
            .padding(horizontal = 4.dp)
            .imeNoFocus(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (statusActions.isNotEmpty()) {
            StatusActionButton(controller, statusActions)
        }
        if (activePreedit != null) {
            Row(
                modifier = Modifier
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(8.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PreeditDisplay(activePreedit)
            }
        } else if (showAuxiliary) {
            Text(
                auxiliary,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 6.dp),
            )
        }
        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(scroll),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            val items = candidates?.items.orEmpty()
            for (item in items) {
                key(item.index, revision) {
                    CandidateChip(
                        controller = controller,
                        item = item,
                        selected = item.index == candidates!!.cursorIndex,
                        revision = candidates.candidateRevision,
                        mode = candidates.mode,
                        showLabel = false,
                    )
                }
            }
        }
        if (candidates != null && candidates.items.isNotEmpty()) {
            CandidateExpandButton(controller, expanded = false)
        }
        trailingAction()
    }
}
