package uk.yurin.kons.window

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import uk.yurin.kons.runtime.LocalGraphics
import uk.yurin.skiko.wlroots.TextureSampling
import uk.yurin.skiko.wlroots.WlrootsGraphics
import uk.yurin.wlroots.SurfaceId

/**
 * Presents one window as an ordinary Compose layout node.
 *
 * Bounded axes fill the intersection of parent constraints and client hints;
 * unbounded axes use committed geometry within that intersection. Incompatible
 * constraints fail explicitly. Native surfaces remain at their original scale
 * and origin while awaiting a client commit, even when extending past the frame.
 *
 * [modifier] is authoritative: a caller `graphicsLayer`, `clip` or `zIndex`
 * transforms or clips the complete surface tree, including popups that extend
 * beyond the window rectangle. The node never positions itself, never raises
 * itself and never interprets protocol configuration or requests. Compose
 * drawing order is the only stacking policy.
 *
 * @param state presentation inputs supplied by the caller's layout; only the
 * sampling preference affects rendering.
 */
@Composable
internal fun PresentWindow(
    window: WindowHandle,
    modifier: Modifier,
    state: WindowState,
) {
    val graphics = if (window.surfaces.isNotEmpty()) {
        checkNotNull(LocalGraphics.current) { "Window rendering requires a ComposeSceneHost" }
    } else {
        null
    }

    Layout(
        modifier = Modifier
            .sharePointerInputWithSiblings()
            .then(modifier),
        content = { WindowSurfaceTree(window, graphics, state.sampling) },
        measurePolicy = remember(window, state.sizing) { WindowMeasurePolicy(window, state.sizing) },
    )
}

internal class WindowMeasurePolicy(
    private val window: WindowHandle,
    private val sizing: WindowSizing = WindowSizing.RespectHints,
) : MeasurePolicy {
    override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
        val min = window.minSize
        val max = window.maxSize
        validateHints(constraints, min, max)
        val size = if (sizing == WindowSizing.RespectHints) {
            resolveWindowSize(constraints, window.contentGeometry.size, min, max)
        } else {
            resolveWindowSize(constraints, window.contentGeometry.size, IntSize.Zero, IntSize.Zero)
        }
        val fixed = try {
            Constraints.fixed(size.width, size.height)
        } catch (cause: IllegalArgumentException) {
            throw WindowMeasureContractException(constraints, min, max, cause)
        }
        if (size.width == 0 || size.height == 0) return layout(size.width, size.height) {}
        val placeable = measurables.single().measure(fixed)
        return layout(size.width, size.height) { placeable.place(0, 0) }
    }

    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int {
        validateHints(null, window.minSize, window.maxSize)
        return if (sizing == WindowSizing.RespectHints) window.minSize.width else 0
    }

    override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int {
        validateHints(null, window.minSize, window.maxSize)
        return if (sizing == WindowSizing.RespectHints) window.minSize.height else 0
    }

    override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int {
        validateHints(null, window.minSize, window.maxSize)
        return if (sizing == WindowSizing.RespectHints) {
            naturalDimension(window.contentGeometry.width, window.minSize.width, window.maxSize.width)
        } else window.contentGeometry.width.coerceAtLeast(1)
    }

    override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int {
        validateHints(null, window.minSize, window.maxSize)
        return if (sizing == WindowSizing.RespectHints) {
            naturalDimension(window.contentGeometry.height, window.minSize.height, window.maxSize.height)
        } else window.contentGeometry.height.coerceAtLeast(1)
    }
}

internal class WindowMeasureContractException(
    constraints: Constraints?,
    minHint: IntSize,
    maxHint: IntSize,
    cause: IllegalArgumentException? = null,
) : IllegalArgumentException("Incompatible Window constraints=$constraints minHint=$minHint maxHint=$maxHint", cause)

private fun validateHints(constraints: Constraints?, min: IntSize, max: IntSize) {
    if (min.width < 0 || min.height < 0 || max.width < 0 || max.height < 0 ||
        (max.width > 0 && min.width > max.width) || (max.height > 0 && min.height > max.height)
    ) throw WindowMeasureContractException(constraints, min, max)
}

private fun naturalDimension(committed: Int, min: Int, max: Int): Int =
    committed.coerceAtLeast(1).coerceIn(min, if (max > 0) max else Int.MAX_VALUE)

/**
 * WM content coordinate space: the committed content geometry.
 *
 * Surfaces are drawn at their WM-provided positions (the root surface already
 * includes the negative geometry offset) and input-region rectangles are
 * placed at the same position inside the surface tree. Nothing here clips, so
 * popups and out-of-geometry subsurfaces remain drawable and hittable unless
 * the caller applies a normal Compose clip.
 *
 * Input rectangles are inert hit-test targets: they extend the window's hit
 * path over the real input regions (including out-of-bounds children) while
 * the surrounding WM modifier owns every pointer decision.
 */
@Composable
private fun WindowSurfaceTree(
    window: WindowHandle,
    graphics: WlrootsGraphics?,
    sampling: TextureSampling,
) {
    val inputs = buildInputRects(window)

    Layout(
        modifier = Modifier.drawBehind {
            if (!window.isAlive || !window.isMapped) return@drawBehind
            val surfaces = window.surfaces
            if (surfaces.isEmpty() || graphics == null) return@drawBehind
            drawIntoCanvas { canvas ->
                val skia = canvas.skiaCanvas
                for (surface in surfaces) {
                    if (!surface.isAlive || !surface.isMapped) continue
                    val generation = surface.generation
                    if (generation <= 0L) continue
                    graphics.drawSurface(
                        canvas = skia,
                        surface = surface.handle,
                        generation = generation,
                        x = surface.x.toFloat(),
                        y = surface.y.toFloat(),
                        sampling = sampling,
                    )
                }
            }
        },
        content = {
            inputs.forEach { input ->
                key(input.surfaceId, input.rect) {
                    Layout(
                        modifier = InputRegionModifier(input.surfaceId, input.rect),
                        content = {},
                    ) { _, constraints ->
                        layout(
                            constraints.constrainWidth(input.rect.width),
                            constraints.constrainHeight(input.rect.height),
                        ) {}
                    }
                }
            }
        },
    ) { measurables, constraints ->
        val placeables = inputs.mapIndexed { index, input ->
            measurables[index].measure(Constraints.fixed(input.rect.width, input.rect.height))
        }
        layout(constraints.maxWidth, constraints.maxHeight) {
            placeables.forEachIndexed { index, placeable ->
                val input = inputs[index]
                placeable.place(input.x, input.y)
            }
        }
    }
}

private data class InputRectPlacement(
    val surfaceId: SurfaceId,
    val rect: IntRect,
    val x: Int,
    val y: Int,
)

private fun buildInputRects(window: WindowHandle): List<InputRectPlacement> {
    if (!window.isAlive || !window.isMapped) return emptyList()
    var result: ArrayList<InputRectPlacement>? = null
    for (surface in window.surfaces) {
        if (!surface.isAlive || !surface.isMapped) continue
        val regions = surface.inputRegions
        if (regions.isEmpty()) continue
        val originX = surface.x
        val originY = surface.y
        for (rect in regions) {
            if (rect.width <= 0 || rect.height <= 0) continue
            if (result == null) result = ArrayList()
            result.add(
                InputRectPlacement(
                    surfaceId = surface.id,
                    rect = rect,
                    x = originX + rect.left,
                    y = originY + rect.top,
                ),
            )
        }
    }
    return result ?: emptyList()
}

private fun resolveWindowSize(
    constraints: Constraints,
    committed: IntSize,
    minHint: IntSize,
    maxHint: IntSize,
): IntSize {
    validateHints(constraints, minHint, maxHint)
    if (maxOf(constraints.minWidth, minHint.width) > minOf(constraints.maxWidth, if (maxHint.width > 0) maxHint.width else Constraints.Infinity) ||
        maxOf(constraints.minHeight, minHint.height) > minOf(constraints.maxHeight, if (maxHint.height > 0) maxHint.height else Constraints.Infinity)
    ) throw WindowMeasureContractException(constraints, minHint, maxHint)
    return IntSize(
        resolveDimension(
            minConstraint = constraints.minWidth,
            maxConstraint = constraints.maxWidth,
            committed = committed.width,
            minHint = minHint.width,
            maxHint = maxHint.width,
        ),
        resolveDimension(
            minConstraint = constraints.minHeight,
            maxConstraint = constraints.maxHeight,
            committed = committed.height,
            minHint = minHint.height,
            maxHint = maxHint.height,
        ),
    )
}

/** Called only after both interval intersections have been validated. */
private fun resolveDimension(
    minConstraint: Int,
    maxConstraint: Int,
    committed: Int,
    minHint: Int,
    maxHint: Int,
): Int {
    val lo = maxOf(minConstraint, minHint)
    val hi = minOf(maxConstraint, if (maxHint > 0) maxHint else Constraints.Infinity)
    return if (maxConstraint != Constraints.Infinity) hi else committed.coerceAtLeast(1).coerceIn(lo, hi)
}
