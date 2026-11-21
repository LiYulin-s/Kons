// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.ui

import uk.yurin.kons.inputmethod.keyboard.PickerData

/** Stable test tags shared across `:ime` UI components and acceptance suites. */
object ImeTags {
    const val Osk = "ime-osk"
    const val OskToolbar = "ime-osk-toolbar"
    const val Hide = "ime-hide"
    const val KeyBackspace = "ime-key-backspace"
    const val KeyShift = "ime-key-shift"
    const val KeyReturn = "ime-key-return"
    const val KeySpace = "ime-key-space"
    const val KeyLayout = "ime-key-layout"
    const val KeyLanguage = "ime-key-language"
    const val PickerEmoji = "ime-picker-emoji"
    const val PickerSymbol = "ime-picker-symbol"
    const val PickerEmoticon = "ime-picker-emoticon"
    const val PickerViewport = "ime-picker"
    const val PickerCategoryRecent = "ime-picker-category-recent"
    const val Popup = "ime-popup"
    const val PopupMenu = "ime-popup-menu"
    const val PopupPreview = "ime-popup-preview"
    const val Panel = "ime-applet-panel"
    const val OskToggle = "ime-osk-toggle"
    const val PreeditText = "ime-preedit-text"
    const val CandidatePopup = "ime-candidate-popup"
    const val StatusActions = "ime-status-actions"
    const val CandidatePrev = "ime-candidate-prev"
    const val CandidateNext = "ime-candidate-next"
    const val CandidatesExpand = "ime-candidates-expand"
    const val ExpandedBackspace = "ime-expanded-backspace"
    const val ExpandedReturn = "ime-expanded-return"

    fun letterKey(text: String) = "ime-key-${text.lowercase()}"
    fun candidate(index: Int) = "ime-candidate-$index"
    fun candidateTab(id: Int) = "ime-candidate-tab-$id"
    fun candidateAction(id: Int) = "ime-candidate-action-$id"
    fun selector(id: String) = "ime-selector-$id"
    fun pickerCategory(index: Int) = "ime-picker-category-$index"
    fun pickerItem(index: Int) = "ime-picker-item-$index"
    fun pickerSwitch(kind: PickerData.Kind) = "ime-picker-to-${kind.name.lowercase()}"
    fun popupItem(index: Int) = "ime-popup-item-$index"
    fun popupMenuItem(index: Int) = "ime-popup-menu-item-$index"
    fun picker(kind: PickerData.Kind) = when (kind) {
        PickerData.Kind.Symbol -> PickerSymbol
        PickerData.Kind.Emoji -> PickerEmoji
        PickerData.Kind.Emoticon -> PickerEmoticon
    }
}
