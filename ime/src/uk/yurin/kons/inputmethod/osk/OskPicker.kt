// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.osk

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.unit.sp
import uk.yurin.kons.ime.resources.Res
import uk.yurin.kons.ime.resources.ic_history
import uk.yurin.kons.inputmethod.keyboard.BackspaceKey
import uk.yurin.kons.inputmethod.keyboard.ImageLayoutSwitchKey
import uk.yurin.kons.inputmethod.keyboard.ImagePickerSwitchKey
import uk.yurin.kons.inputmethod.keyboard.KeyAction
import uk.yurin.kons.inputmethod.keyboard.KeyActionSource
import uk.yurin.kons.inputmethod.keyboard.KeyDef
import uk.yurin.kons.inputmethod.keyboard.LayoutSwitchKey
import uk.yurin.kons.inputmethod.keyboard.NumberKeyboard
import uk.yurin.kons.inputmethod.keyboard.PickerData
import uk.yurin.kons.inputmethod.keyboard.RecentPickerState
import uk.yurin.kons.inputmethod.keyboard.ReturnKey
import uk.yurin.kons.inputmethod.keyboard.SpaceKey
import uk.yurin.kons.inputmethod.keyboard.TextKeyboard
import uk.yurin.kons.inputmethod.keyboard.TextPickerSwitchKey
import uk.yurin.kons.inputmethod.ui.ImeGesture
import uk.yurin.kons.inputmethod.ui.ImeIcon
import uk.yurin.kons.inputmethod.ui.ImeKeyShape
import uk.yurin.kons.inputmethod.ui.ImeTags
import uk.yurin.kons.inputmethod.ui.ImeUiController
import uk.yurin.kons.inputmethod.ui.awaitReleaseOrCancel
import uk.yurin.kons.inputmethod.ui.imeHover
import uk.yurin.kons.inputmethod.ui.imeNoFocus

/**
 * Symbol / Emoji / Emoticon picker embedded directly in the OSK panel:
 * - Compact top bar integrates category tabs (including in-session Recent) and
 *   the hide button, reclaiming height previously lost to an empty candidate strip.
 * - Bottom action row includes Backspace with held repeat alongside ABC, picker
 *   switch, Space, and Return.
 */
@Composable
internal fun OskPicker(
    controller: ImeUiController,
    kind: PickerData.Kind,
    recentState: RecentPickerState,
    popups: MutableMap<Any, OskPopup>,
    onAction: (KeyAction, KeyActionSource, ImeGesture?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val categories = remember(kind) { PickerData.categories(kind) }
    var category by remember(kind) { mutableIntStateOf(0) }
    var recentSelected by remember(kind) { mutableStateOf(false) }
    val bottomKeys = remember(kind) { pickerBottomKeys(kind) }
    val recentItems = recentState.items(kind)
    val categoryItems = remember(categories, category) { categories[category].second.asList() }
    val displayedItems = if (recentSelected && recentItems.isNotEmpty()) recentItems else categoryItems
    val cellMinWidth = if (kind == PickerData.Kind.Emoticon) 84.dp else 42.dp

    Column(modifier.testTag(ImeTags.picker(kind))) {
        Row(
            modifier = Modifier.fillMaxWidth().height(40.dp).padding(horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (recentItems.isNotEmpty()) {
                    val active = recentSelected
                    Surface(
                        color = if (active) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Box(
                            Modifier
                                .testTag(ImeTags.PickerCategoryRecent)
                                .imeNoFocus()
                                .pointerInput(kind) {
                                    awaitEachGesture {
                                        val down = awaitFirstDown(requireUnconsumed = true)
                                        if (awaitReleaseOrCancel(down.id)) recentSelected = true
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            ImeIcon(
                                Res.drawable.ic_history,
                                "Recently used",
                                Modifier.size(18.dp),
                                tint = if (active) MaterialTheme.colorScheme.onSecondaryContainer
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                categories.forEachIndexed { index, (cat, _) ->
                    val selected = !recentSelected && index == category
                    Surface(
                        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Box(
                            Modifier
                                .testTag(ImeTags.pickerCategory(index))
                                .imeNoFocus()
                                .pointerInput(index) {
                                    awaitEachGesture {
                                        val down = awaitFirstDown(requireUnconsumed = true)
                                        if (awaitReleaseOrCancel(down.id)) {
                                            recentSelected = false
                                            category = index
                                        }
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                        ) {
                            Text(
                                cat.label,
                                fontSize = 15.sp,
                                color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            OskHideButton(controller)
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = cellMinWidth),
            contentPadding = PaddingValues(vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .testTag(ImeTags.PickerViewport),
        ) {
            itemsIndexed(displayedItems) { index, item ->
                PickerCell(
                    controller = controller,
                    item = item,
                    tag = if (recentSelected) "ime-picker-recent-$index" else ImeTags.pickerItem(index),
                    onPicked = { recentState.record(kind, item) },
                )
            }
        }
        Row(
            Modifier.fillMaxWidth().height(46.dp).padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            bottomKeys.forEachIndexed { index, def ->
                key("pick-$kind-$index") {
                    OskKey(
                        controller = controller,
                        def = def,
                        textKeyboard = null,
                        visual = visualOf(def, null, TextKeyboard.CapsState.None, "Return"),
                        testTag = tagOf(def),
                        popups = popups,
                        popupsEnabled = true,
                        onAction = onAction,
                        modifier = Modifier.weight(
                            if (def.appearance.percentWidth > 0f) def.appearance.percentWidth else 0.45f,
                        ),
                    )
                }
            }
        }
    }
}

private fun pickerBottomKeys(kind: PickerData.Kind): List<KeyDef> {
    val switch: KeyDef = when (kind) {
        PickerData.Kind.Symbol -> ImageLayoutSwitchKey(KeyDef.Icon.Number, NumberKeyboard.Name, percentWidth = 0.14f)
        PickerData.Kind.Emoji -> TextPickerSwitchKey(":-)", PickerData.Kind.Emoticon, percentWidth = 0.14f)
        PickerData.Kind.Emoticon -> ImagePickerSwitchKey(KeyDef.Icon.Emoji, PickerData.Kind.Emoji, percentWidth = 0.14f)
    }
    return listOf(
        LayoutSwitchKey("ABC", TextKeyboard.Name, percentWidth = 0.15f),
        switch,
        SpaceKey(),
        BackspaceKey(percentWidth = 0.14f),
        ReturnKey(percentWidth = 0.14f),
    )
}

@Composable
private fun PickerCell(
    controller: ImeUiController,
    item: String,
    tag: String,
    onPicked: () -> Unit,
) {
    var hovered by remember { mutableStateOf(false) }
    Box(
        Modifier
            .testTag(tag)
            .height(42.dp)
            .background(
                if (hovered) MaterialTheme.colorScheme.secondaryContainer
                else MaterialTheme.colorScheme.surfaceContainerHigh,
                ImeKeyShape,
            )
            .imeNoFocus()
            .imeHover { hovered = it }
            .pointerInput(item) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    val gesture = controller.beginGesture()
                    val trigger = awaitReleaseOrCancel(down.id)
                    // Picker items commit the whole literal, never a split scalar.
                    if (trigger && gesture != null && controller.isCurrent(gesture)) {
                        onPicked()
                        controller.commit(gesture, item)
                    }
                }
            }
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            item,
            fontSize = if (item.codePointCount(0, item.length) <= 3) 20.sp else 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = if (hovered) MaterialTheme.colorScheme.onSecondaryContainer
            else MaterialTheme.colorScheme.onSurface,
        )
    }
}
