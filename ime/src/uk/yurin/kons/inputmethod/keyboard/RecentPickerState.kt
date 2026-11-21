// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.keyboard

import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshots.SnapshotStateList

/**
 * In-session LRU history of recently picked Symbol / Emoji / Emoticon entries.
 * Each [PickerData.Kind] keeps its own bounded list so emoji picks do not crowd
 * symbol or emoticon recents.
 */
@Stable
class RecentPickerState(private val limit: Int = DefaultLimit) {
    private val entries = PickerData.Kind.entries.associateWith { mutableStateListOf<String>() }

    init {
        require(limit > 0) { "Recent picker limit must be positive" }
    }

    fun items(kind: PickerData.Kind): List<String> = entries.getValue(kind)

    fun hasItems(kind: PickerData.Kind): Boolean = entries.getValue(kind).isNotEmpty()

    fun record(kind: PickerData.Kind, item: String) {
        if (item.isEmpty()) return
        val list: SnapshotStateList<String> = entries.getValue(kind)
        val existing = list.indexOf(item)
        if (existing == 0) return
        if (existing > 0) list.removeAt(existing)
        list.add(0, item)
        while (list.size > limit) list.removeAt(list.lastIndex)
    }

    companion object {
        const val DefaultLimit = 24
    }
}
