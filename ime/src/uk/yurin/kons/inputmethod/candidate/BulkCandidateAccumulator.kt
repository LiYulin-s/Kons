// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.candidate

import uk.yurin.kons.inputmethod.CandidateMode
import uk.yurin.kons.inputmethod.InputCandidate
import uk.yurin.kons.inputmethod.InputCandidates

/**
 * Bulk-mode candidate accumulator. Bulk chunks carry absolute indices and an
 * unknown total (-1); chunks merge by index so late revisions cannot duplicate
 * rows and scrolling can fetch the next 16-item page on demand.
 */
class BulkCandidateAccumulator {
    private val byIndex = sortedMapOf<Int, InputCandidate>()
    private var snapshot: List<InputCandidate> = emptyList()
    private var lastFull = true
    var exhausted = false
        private set
    var knownTotal: Int = -1
        private set
    var hasNext: Boolean = false
        private set
    var revision: Long = -1L
        private set

    val items: List<InputCandidate> get() = snapshot
    val nextOffset: Int get() = if (byIndex.isEmpty()) 0 else byIndex.lastKey() + 1

    /** Merge one candidate event. Returns true when the buffer changed. */
    fun merge(candidates: InputCandidates, forRevision: Long): Boolean {
        if (candidates.mode != CandidateMode.Bulk || candidates.candidateRevision != forRevision ||
            revision >= 0 && revision != forRevision
        ) return false
        val oldTotal = knownTotal
        val oldHasNext = hasNext
        val oldExhausted = exhausted
        revision = forRevision
        hasNext = candidates.hasNext
        if (candidates.total >= 0) knownTotal = candidates.total
        var changed = false
        for (item in candidates.items) {
            if (byIndex[item.index] != item) {
                byIndex[item.index] = item
                changed = true
            }
        }
        lastFull = candidates.items.size >= BulkPageSize
        recomputeExhausted()
        if (changed) snapshot = byIndex.values.toList()
        return changed || oldTotal != knownTotal || oldHasNext != hasNext || oldExhausted != exhausted
    }

    private fun recomputeExhausted() {
        exhausted = when {
            knownTotal >= 0 -> nextOffset >= knownTotal
            !hasNext -> true
            !lastFull -> true
            else -> false
        }
    }

    companion object {
        const val BulkPageSize = 16
    }
}
