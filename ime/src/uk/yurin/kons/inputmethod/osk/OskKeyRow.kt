// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.osk

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uk.yurin.kons.inputmethod.KeyStates
import uk.yurin.kons.inputmethod.TargetInputMethodOperation
import uk.yurin.kons.inputmethod.keyboard.AlphabetDigitKey
import uk.yurin.kons.inputmethod.keyboard.AlphabetKey
import uk.yurin.kons.inputmethod.keyboard.BackspaceKey
import uk.yurin.kons.inputmethod.keyboard.CapsKey
import uk.yurin.kons.inputmethod.keyboard.CommaKey
import uk.yurin.kons.inputmethod.keyboard.ImageLayoutSwitchKey
import uk.yurin.kons.inputmethod.keyboard.ImagePickerSwitchKey
import uk.yurin.kons.inputmethod.keyboard.KeyAction
import uk.yurin.kons.inputmethod.keyboard.KeyActionSource
import uk.yurin.kons.inputmethod.keyboard.KeyDef
import uk.yurin.kons.inputmethod.keyboard.LanguageKey
import uk.yurin.kons.inputmethod.keyboard.LayoutSwitchKey
import uk.yurin.kons.inputmethod.keyboard.MiniSpaceKey
import uk.yurin.kons.inputmethod.keyboard.NumPadKey
import uk.yurin.kons.inputmethod.keyboard.QuickPhraseKey
import uk.yurin.kons.inputmethod.keyboard.ReturnKey
import uk.yurin.kons.inputmethod.keyboard.SpaceKey
import uk.yurin.kons.inputmethod.keyboard.SymbolKey
import uk.yurin.kons.inputmethod.keyboard.TextKeyboard
import uk.yurin.kons.inputmethod.keyboard.TextPickerSwitchKey
import uk.yurin.kons.inputmethod.ui.ImeAccentKeyShape
import uk.yurin.kons.inputmethod.ui.ImeGesture
import uk.yurin.kons.inputmethod.ui.ImeIcon
import uk.yurin.kons.inputmethod.ui.ImeKeyShape
import uk.yurin.kons.inputmethod.ui.ImeLongPressMillis
import uk.yurin.kons.inputmethod.ui.ImeTags
import uk.yurin.kons.inputmethod.ui.ImeUiController
import uk.yurin.kons.inputmethod.ui.LeftSym
import uk.yurin.kons.inputmethod.ui.RightSym
import uk.yurin.kons.inputmethod.ui.imeIcon
import uk.yurin.kons.inputmethod.ui.imeNoFocus

internal class KeyVisual(
    val appearance: KeyDef.Appearance,
    val main: String,
    val alt: String?,
    val icon: KeyDef.Icon?,
    val capsActive: Boolean,
    val returnLabel: String?,
)

@Composable
internal fun KeyboardRows(
    controller: ImeUiController,
    layout: List<List<KeyDef>>,
    textKeyboard: TextKeyboard?,
    actionLabel: String,
    inputMethodLabel: String,
    caps: TextKeyboard.CapsState,
    popups: MutableMap<Any, OskPopup>,
    popupsEnabled: Boolean,
    onAction: (KeyAction, KeyActionSource, ImeGesture?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val showLanguage = textKeyboard?.showLanguageSwitchKey ?: true
    val rows = remember(layout, showLanguage) {
        layout.map { row -> row.filter { textKeyboard?.isKeyVisible(it) ?: true } }.filter { it.isNotEmpty() }
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val spacing = 6.dp
        val count = rows.size.coerceAtLeast(1)
        val rowHeight = if (constraints.hasBoundedHeight) {
            ((maxHeight - spacing * (count - 1).coerceAtLeast(0)) / count).coerceAtLeast(32.dp)
        } else 52.dp
        // Never wrap keyboard rows in verticalScroll: parent vertical scrolling
        // steals touchSlop before key downward-swipe alternate characters trigger.
        Column(
            Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(spacing),
        ) {
            for ((rowIndex, row) in rows.withIndex()) {
                KeyRow(row, Modifier.height(rowHeight).fillMaxWidth()) { colIndex, def ->
                    key("r${rowIndex}c$colIndex") {
                        OskKey(
                            controller = controller,
                            def = def,
                            textKeyboard = textKeyboard,
                            visual = visualOf(def, textKeyboard, caps, actionLabel, inputMethodLabel),
                            testTag = tagOf(def),
                            popups = popups,
                            popupsEnabled = popupsEnabled,
                            onAction = onAction,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun KeyRow(
    keys: List<KeyDef>,
    modifier: Modifier = Modifier,
    content: @Composable (Int, KeyDef) -> Unit,
) {
    val proportions = remember(keys) {
        var fixed = 0f
        var flexible = 0
        for (key in keys) {
            val width = key.appearance.percentWidth
            if (width > 0f) fixed += width else flexible++
        }
        val remainder = if (flexible == 0) 0f else (1f - fixed).coerceAtLeast(0f) / flexible
        val widths = FloatArray(keys.size) { keys[it].appearance.percentWidth.takeIf { width -> width > 0f } ?: remainder }
        RowProportions(widths, ((1f - widths.sum()) / 2f).coerceAtLeast(0f))
    }
    Layout(
        content = { keys.forEachIndexed { index, def -> content(index, def) } },
        modifier = modifier,
    ) { measurables, constraints ->
        val rowWidth = constraints.maxWidth
        val rowHeight = if (constraints.hasBoundedHeight) constraints.maxHeight else constraints.minHeight
        val widths = proportions.widths
        val startX = proportions.start
        val placeables = measurables.mapIndexed { index, measurable ->
            val width = (widths[index] * rowWidth).roundToInt()
            measurable.measure(
                constraints.copy(
                    minWidth = width, maxWidth = width,
                    minHeight = rowHeight, maxHeight = rowHeight,
                ),
            )
        }
        layout(rowWidth, rowHeight) {
            var x = startX * rowWidth
            placeables.forEachIndexed { index, placeable ->
                placeable.place(x.roundToInt(), 0)
                x += widths[index] * rowWidth
            }
        }
    }
}

private data class RowProportions(val widths: FloatArray, val start: Float)

internal fun visualOf(
    def: KeyDef,
    textKeyboard: TextKeyboard?,
    caps: TextKeyboard.CapsState,
    actionLabel: String,
    inputMethodLabel: String = "",
): KeyVisual {
    val appearance = def.appearance
    val capsActive = textKeyboard != null && appearance.role == KeyDef.Role.Caps &&
        caps != TextKeyboard.CapsState.None
    var icon = (appearance as? KeyDef.Appearance.Image)?.icon
        ?: (appearance as? KeyDef.Appearance.ImageText)?.icon
    if (textKeyboard != null && appearance.role == KeyDef.Role.Caps) icon = textKeyboard.capsIcon
    val main = if (appearance.role == KeyDef.Role.Space) inputMethodLabel else when (appearance) {
        is KeyDef.Appearance.Text -> textKeyboard?.displayText(appearance) ?: appearance.displayText
        else -> ""
    }
    val alt = (appearance as? KeyDef.Appearance.AltText)?.let {
        textKeyboard?.alternateText(it) ?: it.altText
    }
    val returnLabel = if (appearance.role == KeyDef.Role.Return && actionLabel != "Return") {
        actionLabel
    } else null
    return KeyVisual(appearance, main, alt, icon, capsActive, returnLabel)
}

internal fun tagOf(def: KeyDef): String? = when (def) {
    is AlphabetKey -> ImeTags.letterKey(def.character)
    is AlphabetDigitKey -> ImeTags.letterKey(def.character)
    is NumPadKey -> "ime-keypad-${def.sym}"
    is BackspaceKey -> ImeTags.KeyBackspace
    is CapsKey -> ImeTags.KeyShift
    is ReturnKey -> ImeTags.KeyReturn
    is SpaceKey, is MiniSpaceKey -> ImeTags.KeySpace
    is LanguageKey -> ImeTags.KeyLanguage
    is LayoutSwitchKey, is ImageLayoutSwitchKey -> ImeTags.KeyLayout
    is TextPickerSwitchKey, is ImagePickerSwitchKey ->
        ((def.behaviors.firstOrNull { it is KeyDef.Behavior.Press } as? KeyDef.Behavior.Press)?.action as? KeyAction.PickerSwitchAction)
            ?.key?.let(ImeTags::pickerSwitch)
    is QuickPhraseKey -> "ime-key-quickphrase"
    is CommaKey -> "ime-key-comma"
    is SymbolKey -> "ime-key-${def.symbol}"
    else -> null
}

/** One key cell: preview on down, press/long-press/swipe/repeat on the held gesture. */
@Composable
internal fun OskKey(
    controller: ImeUiController,
    def: KeyDef,
    textKeyboard: TextKeyboard?,
    visual: KeyVisual,
    testTag: String?,
    popups: MutableMap<Any, OskPopup>,
    popupsEnabled: Boolean,
    onAction: (KeyAction, KeyActionSource, ImeGesture?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalViewConfiguration.current
    val density = LocalDensity.current
    val gestureScope = rememberCoroutineScope()
    val maxSwipePx = with(density) { 24.dp.toPx() }
    val selectionSwipePx = with(density) { 10.dp.toPx() }
    var pressed by remember { mutableStateOf(false) }
    var keyBounds by remember { mutableStateOf(Rect.Zero) }
    var lastTapAt by remember { mutableLongStateOf(0L) }
    val appearance = def.appearance

    val press = def.behaviors.filterIsInstance<KeyDef.Behavior.Press>().firstOrNull()?.action
    val longPress = def.behaviors.filterIsInstance<KeyDef.Behavior.LongPress>().firstOrNull()?.action
    val repeat = def.behaviors.filterIsInstance<KeyDef.Behavior.Repeat>().firstOrNull()?.action
    val swipe = def.behaviors.filterIsInstance<KeyDef.Behavior.Swipe>().firstOrNull()?.action
    val doubleTap = def.behaviors.filterIsInstance<KeyDef.Behavior.DoubleTap>().firstOrNull()?.action
    val held = repeat as? KeyAction.SymAction
    val spaceSwipe = def is SpaceKey
    val selectionSwipe = def is BackspaceKey
    val popupDef = def.popup?.firstOrNull {
        it is KeyDef.Popup.Keyboard || it is KeyDef.Popup.Menu
    }
    val previewDef = def.popup?.filterIsInstance<KeyDef.Popup.Preview>()?.firstOrNull()

    val isAccent = appearance.variant == KeyDef.Appearance.Variant.Accent
    val (restingBg, restingFg) = when {
        visual.capsActive -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
        isAccent -> MaterialTheme.colorScheme.primary to MaterialTheme.colorScheme.onPrimary
        appearance.variant == KeyDef.Appearance.Variant.Alternative ->
            MaterialTheme.colorScheme.surfaceContainerHighest to MaterialTheme.colorScheme.onSurface
        else -> MaterialTheme.colorScheme.surfaceContainerHigh to MaterialTheme.colorScheme.onSurface
    }
    val bg = when {
        !pressed -> restingBg
        isAccent -> MaterialTheme.colorScheme.primary.copy(alpha = 0.84f)
        visual.capsActive -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.82f)
        else -> MaterialTheme.colorScheme.secondaryContainer
    }
    val contentColor = when {
        pressed && !isAccent && !visual.capsActive -> MaterialTheme.colorScheme.onSecondaryContainer
        else -> restingFg
    }
    val keyShape = if (isAccent) ImeAccentKeyShape else ImeKeyShape

    Box(
        modifier
            .fillMaxSize()
            .padding(horizontal = if (appearance.margin) 3.dp else 0.dp)
            .background(bg, keyShape)
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
            .imeNoFocus()
            .onGloballyPositioned { keyBounds = it.boundsInRoot() }
            .pointerInput(def, popupsEnabled) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    val gesture = controller.beginGesture()
                    val outsidePress = controller.outsidePressSerial
                    val resetOnSwipe = selectionSwipe &&
                        (controller.uiState.value.preedit?.text?.isNotEmpty() == true ||
                            controller.uiState.value.candidates?.items?.isNotEmpty() == true)
                    val keyId = Any()
                    pressed = true
                    var consumed = false
                    var movedOutside = false
                    var swipeTriggered = false
                    var heldSent = false
                    var unconsumedX = 0f
                    var swipeCountX = 0
                    var unconsumedY = 0f
                    val keyW = size.width.toFloat()
                    val keyH = size.height.toFloat()
                    val inputSwipePx = minOf(maxSwipePx, keyH * 0.55f).coerceAtLeast(10f)
                    var popup: OskPopup? = null
                    var longPressJob: Job? = null
                    val altPreview = previewDef as? KeyDef.Popup.AltPreview
                    try {
                        if (popupsEnabled && previewDef != null) {
                            val transformed = (textKeyboard?.transformPopup(previewDef) as? KeyDef.Popup.Preview) ?: previewDef
                            popup = OskPopup.Preview(keyBounds, transformed.content).also { popups[keyId] = it }
                        }
                        if (held != null && gesture != null) {
                            controller.key(gesture, held.sym.sym, held.states.states, down = true)
                            heldSent = true
                        }
                        if (longPress != null || popupsEnabled && popupDef != null) {
                            longPressJob = gestureScope.launch {
                                delay(ImeLongPressMillis)
                                if (!consumed && !movedOutside && !swipeTriggered &&
                                    controller.outsidePressSerial == outsidePress &&
                                    (gesture == null || controller.isCurrent(gesture))
                                ) {
                                    when {
                                        popupsEnabled && popupDef is KeyDef.Popup.Keyboard -> {
                                            val transformed = (textKeyboard?.transformPopup(popupDef) as? KeyDef.Popup.Keyboard) ?: popupDef
                                            val items = transformed.resolveItems()
                                            if (!items.isNullOrEmpty()) {
                                                consumed = true
                                                val labels = items.map { textKeyboard?.popupDisplayText(transformed, it) ?: it }
                                                val rows = ceil(items.size / 5f).toInt().coerceAtLeast(1)
                                                val cols = ceil(items.size.toFloat() / rows).toInt().coerceAtLeast(1)
                                                popup = OskPopup.Keyboard(
                                                    keyBounds, items.toList(), labels, cols, rows,
                                                    focused = ((cols - 1) / 2).coerceAtMost(items.size - 1),
                                                    origin = gesture,
                                                ).also { popups[keyId] = it }
                                            } else if (longPress != null) {
                                                consumed = true
                                                onAction(longPress, KeyActionSource.Keyboard, gesture)
                                            }
                                        }
                                        popupsEnabled && popupDef is KeyDef.Popup.Menu -> {
                                            consumed = true
                                            popup = OskPopup.Menu(keyBounds, popupDef.items.toList(), -1, gesture)
                                                .also { popups[keyId] = it }
                                        }
                                        longPress != null -> {
                                            consumed = true
                                            onAction(longPress, KeyActionSource.Keyboard, gesture)
                                        }
                                    }
                                }
                            }
                        }
                        while (true) {
                            val change = awaitPointerEvent(PointerEventPass.Main).changes
                                .firstOrNull { it.id == down.id } ?: continue
                            if (change.isConsumed || controller.outsidePressSerial != outsidePress ||
                                gesture != null && !controller.isCurrent(gesture)
                            ) {
                                consumed = true
                                movedOutside = true
                                break
                            }
                            if (!change.pressed) {
                                if (!change.changedToUp()) movedOutside = true
                                else change.consume()
                                break
                            }
                            val active = popup
                            if (active is OskPopup.Keyboard || active is OskPopup.Menu) {
                                change.consume()
                                updatePopupFocus(active, keyBounds.topLeft + change.position)
                                continue
                            }
                            if (swipe != null || altPreview != null) {
                                unconsumedY += change.positionChange().y
                                val nowTriggered = unconsumedY >= inputSwipePx
                                if (nowTriggered != swipeTriggered) {
                                    swipeTriggered = nowTriggered
                                    if (swipeTriggered) longPressJob?.cancel()
                                    if (altPreview != null) {
                                        val transformed = (textKeyboard?.transformPopup(altPreview) as? KeyDef.Popup.AltPreview) ?: altPreview
                                        (popup as? OskPopup.Preview)?.let {
                                            it.text = if (swipeTriggered) transformed.alternative else transformed.content
                                            it.altActive = swipeTriggered
                                        }
                                    }
                                }
                            }
                            val touchSlop = view.touchSlop
                            val maxBottom = if (swipe != null) keyH + maxOf(touchSlop, inputSwipePx * 1.5f) else keyH + touchSlop
                            if ((!spaceSwipe && !selectionSwipe &&
                                    (change.position.x < -touchSlop || change.position.x > keyW + touchSlop)) ||
                                change.position.y < -touchSlop || change.position.y > maxBottom
                            ) {
                                movedOutside = true
                                consumed = true
                                break
                            }
                            if (spaceSwipe || selectionSwipe) {
                                unconsumedX += change.positionChange().x
                                while (abs(unconsumedX) >= selectionSwipePx) {
                                    val unit = sign(unconsumedX).toInt()
                                    unconsumedX -= unit * selectionSwipePx
                                    consumed = true
                                    swipeCountX += unit
                                    if (held != null && heldSent && gesture != null) {
                                        controller.key(gesture, held.sym.sym, held.states.states, down = false)
                                        heldSent = false
                                    }
                                    if (gesture != null) {
                                        if (spaceSwipe) {
                                            controller.tap(
                                                gesture,
                                                if (unit > 0) RightSym.sym else LeftSym.sym,
                                                KeyStates.Virtual.states,
                                            )
                                        } else if (!resetOnSwipe) {
                                            onAction(KeyAction.MoveSelectionAction(unit), KeyActionSource.Keyboard, gesture)
                                        }
                                    }
                                }
                            }
                            if (consumed || swipeTriggered) change.consume()
                            else if (awaitPointerEvent(PointerEventPass.Final).changes
                                    .firstOrNull { it.id == down.id }?.isConsumed == true
                            ) {
                                movedOutside = true
                                break
                            }
                        }
                        longPressJob?.cancel()
                        if (controller.outsidePressSerial != outsidePress ||
                            gesture != null && !controller.isCurrent(gesture)
                        ) return@awaitEachGesture
                        val triggered = popup
                        when {
                            !movedOutside && triggered is OskPopup.Keyboard && !triggered.selectionDispatched -> {
                                val value = triggered.values.getOrNull(triggered.focused)
                                triggered.selectionDispatched = true
                                if (!value.isNullOrEmpty()) onAction(KeyAction.FcitxKeyAction(value), KeyActionSource.Popup, gesture)
                            }
                            !movedOutside && triggered is OskPopup.Menu && !triggered.selectionDispatched -> {
                                triggered.selectionDispatched = true
                                triggered.items.getOrNull(triggered.focused)?.let {
                                    onAction(it.action, KeyActionSource.Popup, gesture)
                                }
                            }
                            !movedOutside && selectionSwipe && swipeCountX != 0 -> {
                                if (resetOnSwipe) {
                                    if (swipeCountX < 0 && gesture != null) {
                                        controller.targetCommand(gesture, TargetInputMethodOperation.Reset)
                                    }
                                } else onAction(KeyAction.DeleteSelectionAction(swipeCountX), KeyActionSource.Keyboard, gesture)
                            }
                            !movedOutside && !consumed -> {
                                val now = System.nanoTime() / 1_000_000
                                if (doubleTap != null && lastTapAt != 0L && now - lastTapAt in 0..ImeLongPressMillis) {
                                    lastTapAt = 0L
                                    onAction(doubleTap, KeyActionSource.Keyboard, gesture)
                                } else {
                                    if (doubleTap != null) lastTapAt = now
                                    if (swipeTriggered && swipe != null) onAction(swipe, KeyActionSource.Keyboard, gesture)
                                    else if (press != null && held == null) onAction(press, KeyActionSource.Keyboard, gesture)
                                }
                            }
                        }
                    } finally {
                        longPressJob?.cancel()
                        if (held != null && heldSent && gesture != null) {
                            controller.key(gesture, held.sym.sym, held.states.states, down = false)
                        }
                        popups.remove(keyId)
                        pressed = false
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        KeyContent(visual, contentColor)
    }
}

@Composable
private fun KeyContent(visual: KeyVisual, contentColor: Color) {
    val appearance = visual.appearance
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when {
            visual.returnLabel != null -> Text(
                visual.returnLabel,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = contentColor,
            )
            appearance is KeyDef.Appearance.Image -> {
                val icon = visual.icon?.let(::imeIcon)
                if (icon != null) {
                    ImeIcon(icon, null, Modifier.size(21.dp), tint = contentColor)
                } else {
                    Text("U+", fontSize = 17.sp, color = contentColor)
                }
            }
            appearance is KeyDef.Appearance.ImageText -> {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    val icon = visual.icon?.let(::imeIcon)
                    if (icon != null) ImeIcon(icon, null, Modifier.size(12.dp), tint = contentColor.copy(alpha = 0.8f))
                    Text(
                        visual.main,
                        fontSize = minOf(appearance.textSize, 20f).sp,
                        color = contentColor,
                    )
                }
            }
            appearance is KeyDef.Appearance.Text -> {
                val sizeSp = when {
                    appearance.role == KeyDef.Role.Space -> 13f
                    appearance is KeyDef.Appearance.AltText -> 20f
                    else -> minOf(appearance.textSize, 22f)
                }
                Text(
                    visual.main,
                    fontSize = sizeSp.sp,
                    fontStyle = if (appearance.textStyle == KeyDef.TextStyle.Italic ||
                        appearance.textStyle == KeyDef.TextStyle.BoldItalic
                    ) FontStyle.Italic else FontStyle.Normal,
                    fontWeight = if (appearance.textStyle == KeyDef.TextStyle.Bold ||
                        appearance.textStyle == KeyDef.TextStyle.BoldItalic
                    ) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (appearance.role == KeyDef.Role.Space) contentColor.copy(alpha = 0.72f) else contentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (appearance is KeyDef.Appearance.AltText && visual.alt != null) {
            Text(
                visual.alt,
                fontSize = 10.sp,
                color = contentColor.copy(alpha = 0.65f),
                modifier = Modifier.align(Alignment.TopEnd).padding(top = 3.dp, end = 6.dp),
            )
        }
    }
}
