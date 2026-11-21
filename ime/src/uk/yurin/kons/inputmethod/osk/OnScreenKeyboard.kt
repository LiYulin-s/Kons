// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.osk

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt
import uk.yurin.kons.inputmethod.InputPurpose
import uk.yurin.kons.inputmethod.KeyStates
import uk.yurin.kons.inputmethod.candidate.ExpandedCandidatePanel
import uk.yurin.kons.inputmethod.candidate.OskCandidateBar
import uk.yurin.kons.inputmethod.keyboard.KeyAction
import uk.yurin.kons.inputmethod.keyboard.KeyActionSource
import uk.yurin.kons.inputmethod.keyboard.NumberKeyboard
import uk.yurin.kons.inputmethod.keyboard.PickerData
import uk.yurin.kons.inputmethod.keyboard.RecentPickerState
import uk.yurin.kons.inputmethod.keyboard.TextKeyboard
import uk.yurin.kons.inputmethod.ui.BackspaceSym
import uk.yurin.kons.inputmethod.ui.ImeCardShape
import uk.yurin.kons.inputmethod.ui.ImeGesture
import uk.yurin.kons.inputmethod.ui.ImeTags
import uk.yurin.kons.inputmethod.ui.ImeUiController
import uk.yurin.kons.inputmethod.ui.LeftSym
import uk.yurin.kons.inputmethod.ui.RightSym
import uk.yurin.kons.inputmethod.ui.VirtualShiftStates
import uk.yurin.kons.inputmethod.ui.imeBlockPassthrough
import uk.yurin.kons.inputmethod.ui.imeHitRegion
import uk.yurin.kons.inputmethod.ui.imeNoFocus
import uk.yurin.kons.inputmethod.ui.unicodeTextKeysym

/** Upstream switch behavior: an empty target cycles to the last symbol layout. */
private const val DefaultLastSymbolLayout = "Symbol"

private sealed interface OskPage {
    data object Text : OskPage
    data object Number : OskPage
    data class Picker(val kind: PickerData.Kind) : OskPage
}

/**
 * Reusable touch & desktop on-screen keyboard hosted in `:ime`.
 *
 * The full-root Box registers no hit node; only the floating card at
 * [panelBounds] and any active preview / alternate-character / menu popups
 * clamped inside [outputBounds] receive input. No surface ever requests focus.
 */
@Composable
fun OnScreenKeyboard(
    controller: ImeUiController,
    panelBounds: Rect?,
    outputBounds: Rect?,
    modifier: Modifier = Modifier,
) {
    val state by controller.uiState.collectAsState()
    val methods by controller.methods.collectAsState()
    val density = LocalDensity.current
    val textKeyboard = remember(state.target, state.currentInputMethod?.id) {
        TextKeyboard().apply { onInputMethodUpdate(state.currentInputMethod?.name.orEmpty()) }
    }
    val numberKeyboard = remember { NumberKeyboard() }
    val recentPicker = remember { RecentPickerState() }
    var page by remember(state.target, state.contentType.purpose) {
        mutableStateOf<OskPage>(
            when (state.contentType.purpose) {
                InputPurpose.Digits, InputPurpose.Number, InputPurpose.Phone, InputPurpose.Pin -> OskPage.Number
                else -> OskPage.Text
            },
        )
    }
    var lastSymbolLayout by remember { mutableStateOf(DefaultLastSymbolLayout) }
    var lastPicker by remember { mutableStateOf(PickerData.Kind.Emoji) }
    var caps by remember(textKeyboard) { mutableStateOf(textKeyboard.capsState) }
    val popups = remember(textKeyboard, controller.outsidePressSerial) { mutableStateMapOf<Any, OskPopup>() }
    // Upstream shows the language key only when more than one engine is enabled.
    textKeyboard.showLanguageSwitchKey = methods.enabled.size > 1
    // Per-keyboard model flag: NumberKeyboard disables every popup.
    val popupsEnabled = when (page) {
        OskPage.Number -> numberKeyboard.popupsEnabled
        else -> textKeyboard.popupsEnabled
    }

    fun switchLayout(to: String) {
        val target = to.ifEmpty { lastSymbolLayout }
        when (target) {
            TextKeyboard.Name, NumberKeyboard.Name -> {
                if (target != TextKeyboard.Name) lastSymbolLayout = target
                page = if (target == NumberKeyboard.Name) OskPage.Number else OskPage.Text
            }
            else -> {
                lastSymbolLayout = PickerData.Kind.Symbol.name
                page = OskPage.Picker(PickerData.Kind.Symbol)
            }
        }
        if (page == OskPage.Text) {
            textKeyboard.onAttach()
            caps = textKeyboard.capsState
        }
    }

    fun arrows(gesture: ImeGesture, count: Int, states: KeyStates) {
        val sym = if (count > 0) RightSym.sym else LeftSym.sym
        repeat(abs(count)) { controller.tap(gesture, sym, states.states) }
    }

    fun dispatch(action: KeyAction, source: KeyActionSource, gesture: ImeGesture?) {
        val transformed = textKeyboard.onAction(action, source)
        caps = textKeyboard.capsState
        when (transformed) {
            is KeyAction.FcitxKeyAction -> {
                val target = gesture?.takeIf(controller::isCurrent) ?: return
                if (page is OskPage.Picker) {
                    controller.commit(target, transformed.act)
                } else {
                    val keysym = unicodeTextKeysym(transformed.act)
                    if (keysym != null) controller.tap(target, keysym, transformed.states.states)
                    else controller.commit(target, transformed.act)
                }
            }
            is KeyAction.SymAction -> gesture?.takeIf(controller::isCurrent)?.let {
                controller.tap(it, transformed.sym.sym, transformed.states.states)
            }
            is KeyAction.CommitAction -> gesture?.takeIf(controller::isCurrent)?.let {
                controller.commit(it, transformed.text)
            }
            is KeyAction.CapsAction -> {}
            is KeyAction.QuickPhraseAction -> gesture?.takeIf(controller::isCurrent)?.let {
                controller.activateNamedStatus(it, "kons-quickphrase")
            }
            is KeyAction.UnicodeAction -> gesture?.takeIf(controller::isCurrent)?.let {
                controller.activateNamedStatus(it, "kons-unicode")
            }
            is KeyAction.LangSwitchAction -> controller.nextInputMethod()
            is KeyAction.ShowInputMethodPickerAction -> controller.openSelector()
            is KeyAction.LayoutSwitchAction -> switchLayout(transformed.act)
            is KeyAction.MoveSelectionAction -> {
                val target = gesture?.takeIf(controller::isCurrent) ?: return
                arrows(target, transformed.start, VirtualShiftStates)
                arrows(target, transformed.end, VirtualShiftStates)
            }
            is KeyAction.DeleteSelectionAction -> {
                if (transformed.totalCnt != 0 && gesture != null && controller.isCurrent(gesture)) {
                    if (controller.uiState.value.contentType.editable) controller.commit(gesture, "")
                    else controller.tap(gesture, BackspaceSym.sym, KeyStates.Virtual.states)
                }
            }
            is KeyAction.PickerSwitchAction -> {
                val kind = transformed.key ?: lastPicker
                lastPicker = kind
                page = OskPage.Picker(kind)
            }
            is KeyAction.SpaceLongPressAction -> controller.openSelector()
        }
    }

    val protected = state.contentType.protected || state.target == null
    val preedit = if (protected) null else state.preedit
    val candidates = if (protected) null else state.candidates
    val statusActions = if (protected) emptyList() else state.statusActions
    // Idle Pinyin engines may still emit a submode badge in `auxiliary` (e.g. "拼");
    // only enter candidate-bar mode when real preedit or candidate items exist.
    val composing = !protected && (
        preedit?.text?.isNotEmpty() == true ||
            candidates?.items?.isNotEmpty() == true
        )
    val hasQuickPhrase = statusActions.any { it.icon == "kons-quickphrase" && !it.isSeparator }
    val baseMethodLabel = state.currentInputMethod?.name
        ?: methods.available.firstOrNull { it.id == methods.current }?.name
        ?: methods.current
    val idleSubmode = candidates?.auxiliary?.trim()?.takeIf { !composing && it.isNotEmpty() && it != baseMethodLabel }
    val currentMethodLabel = if (idleSubmode != null) "$baseMethodLabel · $idleSubmode" else baseMethodLabel

    Box(modifier.fillMaxSize().imeNoFocus()) {
        if (panelBounds != null && panelBounds.width > 0f && panelBounds.height > 0f) {
            val panelRegion = remember { Any() }
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = ImeCardShape,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
                tonalElevation = 3.dp,
                shadowElevation = 10.dp,
                modifier = Modifier
                    .offset { IntOffset(panelBounds.left.roundToInt(), panelBounds.top.roundToInt()) }
                    .requiredSize(
                        with(density) { panelBounds.width.toDp() },
                        with(density) { panelBounds.height.toDp() },
                    )
                    .imeHitRegion(controller, panelRegion)
                    .imeBlockPassthrough()
                    .testTag(ImeTags.Osk),
            ) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val expanded = controller.expandedCandidates && !protected
                    if (expanded) {
                        ExpandedCandidatePanel(
                            controller = controller,
                            target = state.target,
                            preedit = preedit,
                            candidates = candidates,
                            statusActions = statusActions,
                            trailingAction = { OskHideButton(controller) },
                            modifier = Modifier.fillMaxWidth().weight(1f),
                        )
                    } else if (page is OskPage.Picker) {
                        val currentPicker = page as OskPage.Picker
                        key(textKeyboard, controller.outsidePressSerial) {
                            OskPicker(
                                controller = controller,
                                kind = currentPicker.kind,
                                recentState = recentPicker,
                                popups = popups,
                                onAction = ::dispatch,
                                modifier = Modifier.fillMaxWidth().weight(1f),
                            )
                        }
                    } else {
                        if (composing) {
                            OskCandidateBar(
                                controller = controller,
                                preedit = preedit,
                                candidates = candidates,
                                statusActions = statusActions,
                                trailingAction = { OskHideButton(controller) },
                            )
                        } else {
                            OskToolbar(
                                controller = controller,
                                inputMethodLabel = currentMethodLabel,
                                statusActions = statusActions,
                                hasQuickPhrase = hasQuickPhrase,
                                onOpenPicker = { kind ->
                                    lastPicker = kind
                                    page = OskPage.Picker(kind)
                                },
                                onQuickPhrase = {
                                    controller.beginGesture()?.let {
                                        controller.activateNamedStatus(it, "kons-quickphrase")
                                    }
                                },
                            )
                        }
                        key(textKeyboard, controller.outsidePressSerial) {
                            when (page) {
                                OskPage.Text -> KeyboardRows(
                                    controller = controller,
                                    layout = textKeyboard.layout,
                                    textKeyboard = textKeyboard,
                                    actionLabel = state.contentType.actionLabel,
                                    inputMethodLabel = currentMethodLabel,
                                    caps = caps,
                                    popups = popups,
                                    popupsEnabled = popupsEnabled,
                                    onAction = ::dispatch,
                                    modifier = Modifier.weight(1f),
                                )
                                OskPage.Number -> KeyboardRows(
                                    controller = controller,
                                    layout = numberKeyboard.layout,
                                    textKeyboard = null,
                                    actionLabel = state.contentType.actionLabel,
                                    inputMethodLabel = currentMethodLabel,
                                    caps = caps,
                                    popups = popups,
                                    popupsEnabled = popupsEnabled,
                                    onAction = ::dispatch,
                                    modifier = Modifier.weight(1f),
                                )
                                is OskPage.Picker -> Unit
                            }
                        }
                    }
                }
            }
        }
        for ((id, popup) in popups) {
            key(id) {
                if (outputBounds != null) {
                    when (popup) {
                        is OskPopup.Preview -> PopupPreview(controller, popup, outputBounds)
                        is OskPopup.Keyboard -> PopupKeyboard(controller, popup, outputBounds, ::dispatch)
                        is OskPopup.Menu -> PopupMenu(controller, popup, outputBounds, ::dispatch)
                    }
                }
            }
        }
    }
}
