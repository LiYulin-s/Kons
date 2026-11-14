package uk.yurin.kons.window

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import kotlin.math.ceil
import kotlin.math.floor
import uk.yurin.wlroots.NativeRect

/**
 * Coordinate conversions shared by the seat router and the window registry.
 *
 * Window content always lives in committed xdg window-geometry units and is
 * never scaled to the measured Compose frame. An explicit caller
 * `graphicsLayer` is the only geometric transform; [LayoutCoordinates.windowToLocal]
 * and [LayoutCoordinates.localToWindow] invert or apply it exactly once.
 */

/** Maps a window-content position to a native surface's local position. */
internal fun toSurfaceLocal(positionInWindow: Offset, surfaceX: Int, surfaceY: Int): Offset =
    Offset(positionInWindow.x - surfaceX, positionInWindow.y - surfaceY)

/**
 * Box handed to `wlr_xdg_popup_unconstrain_from_box`, in the parent surface's
 * coordinate space: the desktop rectangle is mapped through the Compose scene
 * transform once and then shifted by the committed client geometry offset.
 */
internal fun popupConstraintBounds(
    coordinates: LayoutCoordinates?,
    presentationSize: IntSize,
    geometry: IntRect,
    desktop: NativeRect,
): IntRect {
    val fallback = IntRect(
        geometry.left,
        geometry.top,
        geometry.left + desktop.width.coerceAtLeast(1),
        geometry.top + desktop.height.coerceAtLeast(1),
    )
    if (coordinates == null || !coordinates.isAttached ||
        presentationSize.width <= 0 || presentationSize.height <= 0
    ) {
        return fallback
    }
    val corners = arrayOf(
        Offset.Zero,
        Offset(desktop.width.toFloat(), 0f),
        Offset(0f, desktop.height.toFloat()),
        Offset(desktop.width.toFloat(), desktop.height.toFloat()),
    )
    val mapped = corners.map { coordinates.windowToLocal(it) }
    if (!mapped.all { it.x.isFinite() && it.y.isFinite() }) return fallback
    return IntRect(
        floor(mapped.minOf { it.x }).toInt() + geometry.left,
        floor(mapped.minOf { it.y }).toInt() + geometry.top,
        ceil(mapped.maxOf { it.x }).toInt() + geometry.left,
        ceil(mapped.maxOf { it.y }).toInt() + geometry.top,
    )
}

/**
 * Union of every live mapped native surface in window-content coordinates.
 *
 * The union always covers the committed content geometry; the root surface
 * already includes the negative geometry offset in its position.
 */
internal fun nativeSurfaceUnion(
    content: IntSize,
    surfaces: List<WindowSurface>,
    previous: IntRect? = null,
): IntRect {
    var left = 0
    var top = 0
    var right = content.width
    var bottom = content.height
    for (surface in surfaces) {
        if (!surface.isAlive || !surface.isMapped) continue
        left = minOf(left, surface.x)
        top = minOf(top, surface.y)
        right = maxOf(right, surface.x + surface.size.width)
        bottom = maxOf(bottom, surface.y + surface.size.height)
    }
    if (previous != null && previous.left == left && previous.top == top &&
        previous.right == right && previous.bottom == bottom
    ) return previous
    return IntRect(left, top, right, bottom)
}

/**
 * Maps a window-content rectangle into compositor coordinates.
 *
 * The four corners go through the Compose scene transform once (covering
 * caller `graphicsLayer` scale/offset), then pick up the desktop origin and
 * round outward so the result is a conservative compositor rectangle.
 */
internal fun frameBounds(
    coordinates: LayoutCoordinates,
    nativeBounds: IntRect,
    desktop: NativeRect,
): NativeRect {
    val topLeft = coordinates.localToWindow(
        Offset(nativeBounds.left.toFloat(), nativeBounds.top.toFloat()),
    )
    val topRight = coordinates.localToWindow(
        Offset(nativeBounds.right.toFloat(), nativeBounds.top.toFloat()),
    )
    val bottomLeft = coordinates.localToWindow(
        Offset(nativeBounds.left.toFloat(), nativeBounds.bottom.toFloat()),
    )
    val bottomRight = coordinates.localToWindow(
        Offset(nativeBounds.right.toFloat(), nativeBounds.bottom.toFloat()),
    )
    val left = minOf(topLeft.x, topRight.x, bottomLeft.x, bottomRight.x) + desktop.left
    val top = minOf(topLeft.y, topRight.y, bottomLeft.y, bottomRight.y) + desktop.top
    val right = maxOf(topLeft.x, topRight.x, bottomLeft.x, bottomRight.x) + desktop.left
    val bottom = maxOf(topLeft.y, topRight.y, bottomLeft.y, bottomRight.y) + desktop.top
    return NativeRect(
        floor(left).toInt(),
        floor(top).toInt(),
        ceil(right).toInt(),
        ceil(bottom).toInt(),
    )
}
