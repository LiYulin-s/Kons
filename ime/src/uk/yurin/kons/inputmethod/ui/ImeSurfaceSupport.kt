// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.inputmethod.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource
import uk.yurin.kons.ime.resources.Res
import uk.yurin.kons.ime.resources.ic_abc
import uk.yurin.kons.ime.resources.ic_dialpad
import uk.yurin.kons.ime.resources.ic_emoji_emotions
import uk.yurin.kons.ime.resources.ic_emoji_symbols
import uk.yurin.kons.ime.resources.ic_keyboard_backspace
import uk.yurin.kons.ime.resources.ic_keyboard_capslock
import uk.yurin.kons.ime.resources.ic_keyboard_return
import uk.yurin.kons.ime.resources.ic_language
import uk.yurin.kons.ime.resources.ic_quick_phrases
import uk.yurin.kons.ime.resources.ic_shift
import uk.yurin.kons.ime.resources.ic_space_bar
import uk.yurin.kons.ime.resources.ic_tag_faces
import uk.yurin.kons.inputmethod.InputPreedit
import uk.yurin.kons.inputmethod.KeyState
import uk.yurin.kons.inputmethod.KeyStates
import uk.yurin.kons.inputmethod.KeySym
import uk.yurin.kons.inputmethod.keyboard.KeyDef

/** Upstream keyboard long-press and double-tap window (keyboard_long_press_delay). */
const val ImeLongPressMillis = 300L

val ImeKeyShape = RoundedCornerShape(10.dp)
val ImeAccentKeyShape = RoundedCornerShape(14.dp)
val ImePopupShape = RoundedCornerShape(14.dp)
val ImeCardShape = RoundedCornerShape(20.dp)

val VirtualShiftStates = KeyStates(KeyState.Virtual, KeyState.Shift)

val BackspaceSym = KeySym(0xff08)
val LeftSym = KeySym(0xff51)
val RightSym = KeySym(0xff53)
val ReturnSym = KeySym(0xff0d)
val SpaceSym = KeySym(0x0020)

/** XKB/Fcitx keysym for one whole Unicode scalar; never splits surrogate pairs. */
fun unicodeScalarKeysym(codePoint: Int): Int {
    require(codePoint in 0..0x10ffff && codePoint !in 0xd800..0xdfff) { "Key text is not a Unicode scalar" }
    return when {
        codePoint == '\n'.code -> 0xff0d
        codePoint == '\t'.code -> 0xff09
        codePoint <= 0xff -> codePoint
        else -> 0x01000000 or codePoint
    }
}

/** Keysym for [text], or null when it is not exactly one Unicode scalar. */
fun unicodeTextKeysym(text: String): Int? =
    if (text.codePointCount(0, text.length) == 1) unicodeScalarKeysym(text.codePointAt(0)) else null

/** Preedit text split safely on Unicode scalar boundaries for caret/selection rendering. */
data class PreeditSegments(
    val before: String,
    val selected: String,
    val after: String,
    val showCaret: Boolean,
)

/** Converts UTF-8 byte offsets from [InputPreedit] into UTF-16 text slices without splitting surrogates. */
fun formatPreeditSegments(preedit: InputPreedit): PreeditSegments {
    val text = preedit.text
    if (text.isEmpty() || preedit.cursorBeginBytes < 0) {
        return PreeditSegments(before = text, selected = "", after = "", showCaret = false)
    }
    val begin = utf8ByteToUtf16Offset(text, preedit.cursorBeginBytes)
    val endBytes = if (preedit.cursorEndBytes >= preedit.cursorBeginBytes) {
        preedit.cursorEndBytes
    } else {
        preedit.cursorBeginBytes
    }
    val end = utf8ByteToUtf16Offset(text, endBytes).coerceAtLeast(begin)
    return PreeditSegments(
        before = text.substring(0, begin),
        selected = text.substring(begin, end),
        after = text.substring(end),
        showCaret = begin == end,
    )
}

private fun utf8ByteToUtf16Offset(text: String, targetBytes: Int): Int {
    if (targetBytes <= 0) return 0
    var bytes = 0
    var index = 0
    while (index < text.length) {
        val codePoint = text.codePointAt(index)
        val cpBytes = when {
            codePoint <= 0x7F -> 1
            codePoint <= 0x7FF -> 2
            codePoint <= 0xFFFF -> 3
            else -> 4
        }
        if (bytes + cpBytes > targetBytes) return index
        bytes += cpBytes
        index += Character.charCount(codePoint)
        if (bytes == targetBytes) return index
    }
    return text.length
}

/** Material Symbols drawable for a semantic [KeyDef.Icon]. */
fun imeIcon(icon: KeyDef.Icon): DrawableResource? = when (icon) {
    KeyDef.Icon.CapsNone, KeyDef.Icon.CapsOnce -> Res.drawable.ic_shift
    KeyDef.Icon.CapsLock -> Res.drawable.ic_keyboard_capslock
    KeyDef.Icon.Backspace -> Res.drawable.ic_keyboard_backspace
    KeyDef.Icon.QuickPhrase -> Res.drawable.ic_quick_phrases
    KeyDef.Icon.Emoji -> Res.drawable.ic_emoji_emotions
    KeyDef.Icon.Unicode -> null // rendered as a "U+" text glyph
    KeyDef.Icon.Language -> Res.drawable.ic_language
    KeyDef.Icon.Return -> Res.drawable.ic_keyboard_return
    KeyDef.Icon.Space -> Res.drawable.ic_space_bar
    KeyDef.Icon.Text -> Res.drawable.ic_abc
    KeyDef.Icon.Number -> Res.drawable.ic_dialpad
    KeyDef.Icon.Symbol -> Res.drawable.ic_emoji_symbols
    KeyDef.Icon.Emoticon -> Res.drawable.ic_tag_faces
}

@Composable
internal fun ImeIcon(
    resource: DrawableResource,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
) {
    Icon(
        painter = painterResource(resource),
        contentDescription = contentDescription,
        modifier = modifier,
        tint = tint,
    )
}

/**
 * Registers this node's root bounds as an IM hit region while placed; removes it
 * on dispose or when the node leaves composition. [id] must be a stable, unique key.
 */
@Composable
fun Modifier.imeHitRegion(controller: ImeUiController, id: Any): Modifier {
    DisposableEffect(controller, id) {
        onDispose { controller.updateHitRegion(id, null) }
    }
    return onGloballyPositioned { controller.updateHitRegion(id, it.boundsInRoot()) }
}

/** Marks the whole IM surface unfocusable so taps never steal keyboard focus. */
fun Modifier.imeNoFocus(): Modifier = focusProperties { canFocus = false }

/**
 * Consumes press/release after children (Main pass), blocking background taps
 * without bypassing native grabs or preventing parent scrolling from claiming
 * motion events.
 */
fun Modifier.imeBlockPassthrough(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Main)
            if (event.type != PointerEventType.Unknown) {
                event.changes.forEach { if (it.pressed != it.previousPressed) it.consume() }
            }
        }
    }
}

/** Tracks desktop pointer hover without consuming any pointer events. */
internal fun Modifier.imeHover(onHover: (Boolean) -> Unit): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Main)
            when (event.type) {
                PointerEventType.Enter -> onHover(true)
                PointerEventType.Exit -> onHover(false)
            }
        }
    }
}

/** A tap yields to parent scrolling and never follows a different pointer. */
internal suspend fun AwaitPointerEventScope.awaitReleaseOrCancel(id: PointerId): Boolean {
    while (true) {
        val change = awaitPointerEvent(PointerEventPass.Main).changes.firstOrNull { it.id == id } ?: return false
        if (change.isConsumed || change.position.x < 0f || change.position.y < 0f ||
            change.position.x > size.width || change.position.y > size.height
        ) return false
        if (!change.pressed) {
            val released = change.changedToUp()
            if (released) change.consume()
            return released
        }
        if (awaitPointerEvent(PointerEventPass.Final).changes.firstOrNull { it.id == id }?.isConsumed == true) {
            return false
        }
    }
}
