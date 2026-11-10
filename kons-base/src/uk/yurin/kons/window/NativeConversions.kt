package uk.yurin.kons.window

import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import uk.yurin.wlroots.NativeRect
import uk.yurin.wlroots.NativeSize

/**
 * Conversions between the Compose-free wlroots value types and Compose's
 * integer geometry. Both rectangles use exclusive right/bottom edges.
 */
internal fun NativeRect.toIntRect(): IntRect = IntRect(left, top, right, bottom)

internal fun NativeSize.toIntSize(): IntSize = IntSize(width, height)

internal fun IntSize.toNativeSize(): NativeSize = NativeSize(width, height)
