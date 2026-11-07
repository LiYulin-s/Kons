package uk.yurin.wlroots

/**
 * A width/height pair in compositor logical units.
 *
 * A zero or negative component means "unconstrained" only where the consumer
 * documents it (for example `ToplevelState.maxSize`); the type itself gives the
 * values no protocol meaning.
 */
public data class NativeSize(val width: Int, val height: Int) {
    public val isEmpty: Boolean get() = width <= 0 || height <= 0

    public companion object {
        public val Zero: NativeSize = NativeSize(0, 0)
    }
}

/**
 * A rectangle in compositor coordinates.
 *
 * [right] and [bottom] are exclusive, matching the native `wlr_box` convention:
 * `width == right - left` and `height == bottom - top`. [contains] therefore
 * excludes the right and bottom edges, while [intersects] returns false for
 * rectangles that only touch at an edge.
 */
public data class NativeRect(
    public val left: Int,
    public val top: Int,
    public val right: Int,
    public val bottom: Int,
) {
    public val width: Int get() = right - left
    public val height: Int get() = bottom - top
    public val isEmpty: Boolean get() = width <= 0 || height <= 0

    public fun contains(x: Int, y: Int): Boolean =
        x >= left && x < right && y >= top && y < bottom

    public fun intersects(other: NativeRect): Boolean =
        left < other.right && other.left < right && top < other.bottom && other.top < bottom

    public fun translate(dx: Int, dy: Int): NativeRect =
        NativeRect(left + dx, top + dy, right + dx, bottom + dy)

    public companion object {
        /** An empty rectangle at the layout origin. */
        public val Empty: NativeRect = NativeRect(0, 0, 0, 0)
    }
}
