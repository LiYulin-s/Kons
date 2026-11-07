package uk.yurin.kons.shell

import androidx.compose.foundation.layout.LayoutScopeMarker
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.remember
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout as ComposeLayout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import uk.yurin.kons.window.WindowId

internal enum class LayoutKind(val label: String) {
    MainSub("Main/Sub"), Bsp("BSP"), Niri("Niri"), Grid("Grid"), Float("Float");

    fun create(): Layout = when (this) {
        MainSub -> Layout.MainSub()
        Bsp -> Layout.Bsp()
        Niri -> Layout.Niri()
        Grid -> Layout.Grid
        Float -> Layout.Float
    }
}

internal enum class SplitAxis { Vertical, Horizontal }

/** Screen axis of a focus migration. */
internal enum class Axis { Horizontal, Vertical }

/**
 * How focus travels between two slots of one layout, as the layout itself
 * describes it. [Directional.direction] is +1 for right/down and -1 for left/up.
 * [Ordered] is a jump the layout cannot express on one axis (e.g. a Grid diagonal).
 */
@Immutable
internal sealed interface FocusTransition {
    data object Instant : FocusTransition
    data class Directional(val axis: Axis, val direction: Int) : FocusTransition
    data class Ordered(val fromIndex: Int, val toIndex: Int) : FocusTransition
}

@Immutable
internal sealed interface Layout {
    val label: String
    val kind: LayoutKind

    /** Tiled layouts animate slot moves; Float positions are user-placed and must track the pointer. */
    val animatesPositions: Boolean get() = this !is Float

    /** Describes the focus migration from [from] to [to] using this layout's own slot topology. */
    fun focusTransition(from: WindowId?, to: WindowId, slots: List<WindowId>): FocusTransition {
        if (from == null || from == to) return FocusTransition.Instant
        val a = slots.indexOf(from)
        val b = slots.indexOf(to)
        if (a < 0 || b < 0) return FocusTransition.Instant
        val sign = if (b > a) 1 else -1
        return when (this) {
            is MainSub -> {
                // Main→stack crosses the split axis; stack→stack walks the stack axis.
                val crossesSplit = a == 0 || b == 0
                val splitAxis = if (horizontal) Axis.Horizontal else Axis.Vertical
                val stackAxis = if (horizontal) Axis.Vertical else Axis.Horizontal
                FocusTransition.Directional(if (crossesSplit) splitAxis else stackAxis, sign)
            }
            is Bsp -> FocusTransition.Directional(bspSeparatingAxis(a, b, slots.size, splitFirst), sign)
            is Niri -> FocusTransition.Directional(Axis.Horizontal, sign)
            Grid -> {
                val columns = gridColumns(slots.size)
                when {
                    a / columns == b / columns -> FocusTransition.Directional(Axis.Horizontal, sign)
                    a % columns == b % columns -> FocusTransition.Directional(Axis.Vertical, sign)
                    else -> FocusTransition.Ordered(a, b)
                }
            }
            Float -> FocusTransition.Instant
        }
    }

    data class MainSub(val mainRatio: kotlin.Float = 0.6f, val horizontal: Boolean = true) : Layout {
        override val label get() = "Main/Sub"
        override val kind get() = LayoutKind.MainSub
    }

    data class Bsp(val splitFirst: SplitAxis = SplitAxis.Vertical) : Layout {
        override val label get() = "BSP"
        override val kind get() = LayoutKind.Bsp
    }

    data class Niri(val columnWidthFraction: kotlin.Float = 0.5f, val firstVisible: Int = 0) : Layout {
        override val label get() = "Niri"
        override val kind get() = LayoutKind.Niri
    }

    data object Grid : Layout {
        override val label get() = "Grid"
        override val kind get() = LayoutKind.Grid
    }

    data object Float : Layout {
        override val label get() = "Float"
        override val kind get() = LayoutKind.Float
    }
}

/**
 * Walks the same split tree as [bspRects] to the node that first separates
 * slots [a] and [b]; a vertical split line means focus travels horizontally.
 */
internal fun bspSeparatingAxis(a: Int, b: Int, count: Int, splitFirst: SplitAxis): Axis {
    var first = 0
    var last = count - 1
    var depth = 0
    while (first < last) {
        val mid = first + (last - first + 1) / 2
        val vertical = (depth % 2 == 0) == (splitFirst == SplitAxis.Vertical)
        val aLow = a < mid
        val bLow = b < mid
        if (aLow != bLow) return if (vertical) Axis.Horizontal else Axis.Vertical
        if (aLow) last = mid - 1 else first = mid
        depth++
    }
    return if (splitFirst == SplitAxis.Vertical) Axis.Horizontal else Axis.Vertical
}

internal fun defaultFloatRect(index: Int, area: DpSize): DpRect {
    val width = (area.width * 0.55f).coerceIn(360.dp, 840.dp).coerceAtMost(area.width.coerceAtLeast(1.dp))
    val height = (area.height * 0.60f).coerceIn(260.dp, 560.dp).coerceAtMost(area.height.coerceAtLeast(1.dp))
    val left = (48.dp + 32.dp * index).coerceAtMost((area.width - width).coerceAtLeast(0.dp))
    val top = (48.dp + 32.dp * index).coerceAtMost((area.height - height).coerceAtLeast(0.dp))
    return DpRect(left, top, left + width, top + height)
}

internal fun clampFloatRect(rect: DpRect, area: DpSize): DpRect {
    // Keep at least 120dp x 48dp reachable so a window cannot be lost off-screen.
    val maxLeft = (area.width - 120.dp).coerceAtLeast(0.dp)
    val maxTop = (area.height - 48.dp).coerceAtLeast(0.dp)
    val left = rect.left.coerceIn(0.dp, maxLeft)
    val top = rect.top.coerceIn(0.dp, maxTop)
    return DpRect(left, top, left + rect.right - rect.left, top + rect.bottom - rect.top)
}

internal fun DpRect.translate(dx: Dp, dy: Dp): DpRect =
    DpRect(left + dx, top + dy, right + dx, bottom + dy)

internal fun gridColumns(count: Int): Int = if (count <= 1) 1 else if (count <= 4) 2 else 3

internal fun gridRows(count: Int): Int {
    if (count == 0) return 0
    val columns = gridColumns(count)
    return (count + columns - 1) / columns
}

// ---- layout composables: scope + trailing lambda, content-neutral ----

/**
 * Typed marker for the slot scope. A layout knows nothing about windows: it
 * arranges whatever `slot { ... }` children the caller emits, in order.
 */
@LayoutScopeMarker
@Immutable
internal interface LayoutScope {
    /** Emits exactly one root layout node; layout functions measure it as one child. */
    @Composable
    fun slot(content: @Composable () -> Unit)
}

private object LayoutScopeImpl : LayoutScope {
    @Composable
    override fun slot(content: @Composable () -> Unit) {
        Box(propagateMinConstraints = true) { content() }
    }
}

/**
 * Renders arbitrary slot content with the selected classic Compose layout.
 * [floatPlacement] is only consulted by [Layout.Float]; it is a caller-owned
 * geometry callback, so the layout never stores or interprets item identity.
 */
@Composable
internal fun WindowLayout(
    layout: Layout,
    gap: Dp,
    modifier: Modifier = Modifier,
    floatPlacement: (index: Int, area: DpSize) -> DpRect = { index, area -> defaultFloatRect(index, area) },
    content: @Composable LayoutScope.() -> Unit,
) {
    when (layout) {
        is Layout.MainSub -> MainSubLayout(layout, gap, modifier, content)
        is Layout.Bsp -> BspLayout(layout, gap, modifier, content)
        is Layout.Niri -> NiriLayout(layout, gap, modifier, content)
        Layout.Grid -> GridLayout(gap, modifier, content)
        Layout.Float -> FloatLayout(floatPlacement, modifier, content)
    }
}

@Composable
internal fun MainSubLayout(
    spec: Layout.MainSub,
    gap: Dp,
    modifier: Modifier = Modifier,
    content: @Composable LayoutScope.() -> Unit,
) {
    PlannedSlotLayout(spec, gap, modifier, content = content)
}

@Composable
internal fun BspLayout(
    spec: Layout.Bsp,
    gap: Dp,
    modifier: Modifier = Modifier,
    content: @Composable LayoutScope.() -> Unit,
) {
    PlannedSlotLayout(spec, gap, modifier, content = content)
}

@Composable
internal fun NiriLayout(
    spec: Layout.Niri,
    gap: Dp,
    modifier: Modifier = Modifier,
    content: @Composable LayoutScope.() -> Unit,
) {
    PlannedSlotLayout(spec, gap, modifier, content = content)
}

@Composable
internal fun GridLayout(
    gap: Dp,
    modifier: Modifier = Modifier,
    content: @Composable LayoutScope.() -> Unit,
) {
    PlannedSlotLayout(Layout.Grid, gap, modifier, content = content)
}

@Composable
internal fun FloatLayout(
    floatPlacement: (index: Int, area: DpSize) -> DpRect,
    modifier: Modifier = Modifier,
    content: @Composable LayoutScope.() -> Unit,
) {
    PlannedSlotLayout(Layout.Float, 0.dp, modifier, floatPlacement, content)
}

/**
 * The layout's own geometry suggestion per slot, before intrinsic expansion.
 * Shared by [planSlots] and keyboard navigation so both see the same topology.
 */
internal fun suggestedSlotRects(
    layout: Layout,
    count: Int,
    area: DpSize,
    gap: Dp,
    floatPlacement: (Int, DpSize) -> DpRect,
): List<DpRect> = when (layout) {
    is Layout.MainSub -> mainSubRects(count, layout, area, gap)
    is Layout.Bsp -> bspRects(count, layout, area, gap)
    is Layout.Niri -> niriRects(count, layout, area, gap)
    Layout.Grid -> gridRects(count, area, gap)
    Layout.Float -> List(count) { floatPlacement(it, area) }
}

internal data class SlotDeficit(val index: Int, val required: IntSize, val available: IntSize)

internal sealed interface SlotPlan {
    data class Ready(val rects: List<IntRect>) : SlotPlan
    data class Rejected(val deficits: List<SlotDeficit>, val reason: String) : SlotPlan
}

internal class LayoutConstraintException(message: String) : IllegalArgumentException(message)

internal fun planSlots(
    layout: Layout,
    children: List<IntrinsicMeasurable>,
    area: DpSize,
    gap: Dp,
    density: Density,
    floatPlacement: (Int, DpSize) -> DpRect,
): SlotPlan = with(density) {
    if (children.isEmpty()) return SlotPlan.Ready(emptyList())
    if (!area.width.value.isFinite() || !area.height.value.isFinite() ||
        area.width <= 0.dp || area.height <= 0.dp || !gap.value.isFinite() || gap < 0.dp
    ) return SlotPlan.Rejected(emptyList(), "Workspace layouts require a finite positive area and nonnegative gap")
    val width = area.width.roundToPx()
    val height = area.height.roundToPx()
    if (width <= 0 || height <= 0) return SlotPlan.Rejected(emptyList(), "Workspace area is empty")
    val suggested = suggestedSlotRects(layout, children.size, area, gap, floatPlacement)
    if (suggested.size != children.size) return SlotPlan.Rejected(emptyList(), "Slot count does not match geometry")
    val rects = ArrayList<IntRect>(children.size)
    val deficits = ArrayList<SlotDeficit>()
    var niriLeft = 0
    for (index in children.indices) {
        val rect = suggested[index]
        if (!rect.left.value.isFinite() || !rect.top.value.isFinite() ||
            !rect.right.value.isFinite() || !rect.bottom.value.isFinite()
        ) return SlotPlan.Rejected(emptyList(), "Slot geometry must be finite")
        var left = rect.left.roundToPx()
        var top = rect.top.roundToPx()
        var w = rect.right.roundToPx() - left
        var h = rect.bottom.roundToPx() - top
        val child = children[index]
        if (w <= 0 || h <= 0) {
            deficits += SlotDeficit(index, IntSize(1, 1), IntSize(w.coerceAtLeast(0), h.coerceAtLeast(0)))
            rects += IntRect(left, top, left, top)
            continue
        }
        if (layout == Layout.Float || layout is Layout.Niri) {
            val originalWidth = w
            val originalHeight = h
            if (layout == Layout.Float) {
                w = w.coerceAtMost(width)
                h = h.coerceAtMost(height)
            }
            w = maxOf(w, child.minIntrinsicWidth(h))
            h = maxOf(h, child.minIntrinsicHeight(w))
            if (layout == Layout.Float && (w != originalWidth || h != originalHeight)) {
                val reachableWidth = minOf(w, width, 120.dp.roundToPx())
                val reachableHeight = minOf(h, height, 48.dp.roundToPx())
                left = left.coerceIn(0, if (w <= width) width - w else width - reachableWidth)
                top = top.coerceIn(0, if (h <= height) height - h else height - reachableHeight)
            }
        }
        if (layout == Layout.Float || layout is Layout.Niri) {
            val required = IntSize(child.minIntrinsicWidth(h), child.minIntrinsicHeight(w))
            if (required.width > w || required.height > h) {
                deficits += SlotDeficit(index, required, IntSize(w, h))
            }
        }
        if (layout is Layout.Niri) {
            left = niriLeft
            niriLeft += w + gap.roundToPx()
        }
        rects += IntRect(left, top, left + w, top + h)
    }
    if (layout is Layout.Niri && rects.isNotEmpty()) {
        val offset = rects[layout.firstVisible.coerceIn(rects.indices)].left
        for (index in rects.indices) {
            val rect = rects[index]
            rects[index] = IntRect(rect.left - offset, rect.top, rect.right - offset, rect.bottom)
        }
    }
    if (deficits.isNotEmpty()) SlotPlan.Rejected(deficits, "Slots do not fit their available area")
    else SlotPlan.Ready(rects)
}

@Composable
private fun PlannedSlotLayout(
    spec: Layout,
    gap: Dp,
    modifier: Modifier,
    floatPlacement: (Int, DpSize) -> DpRect = ::defaultFloatRect,
    content: @Composable LayoutScope.() -> Unit,
) {
    val policy = remember(spec, gap, floatPlacement) { WorkspaceMeasurePolicy(spec, gap, floatPlacement) }
    SlotLayout(modifier, policy, content)
}

internal class WorkspaceMeasurePolicy(
    private val spec: Layout,
    private val gap: Dp,
    private val floatPlacement: (Int, DpSize) -> DpRect = ::defaultFloatRect,
) : MeasurePolicy {
    override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
        if (!constraints.hasBoundedWidth || !constraints.hasBoundedHeight) boundedRequired()
        val area = DpSize(constraints.maxWidth.toDp(), constraints.maxHeight.toDp())
        val plan = planSlots(spec, measurables, area, gap, this, floatPlacement)
        if (plan is SlotPlan.Rejected) throw LayoutConstraintException("${plan.reason}: ${plan.deficits}")
        val rects = (plan as SlotPlan.Ready).rects
        val placeables = measurables.mapIndexed { index, child ->
            val rect = rects[index]
            child.measure(Constraints(maxWidth = rect.width, maxHeight = rect.height))
        }
        return layout(constraints.maxWidth, constraints.maxHeight) {
            placeables.forEachIndexed { index, p -> p.place(rects[index].left, rects[index].top) }
        }
    }
    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int = boundedRequired()
    override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int = boundedRequired()
    override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int = boundedRequired()
    override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int = boundedRequired()
    private fun boundedRequired(): Nothing = throw LayoutConstraintException("Workspace layouts require bounded constraints")
}

@Composable
internal fun SlotLayout(
    modifier: Modifier,
    measurePolicy: MeasurePolicy,
    content: @Composable LayoutScope.() -> Unit,
) {
    ComposeLayout(modifier = modifier, content = { LayoutScopeImpl.content() }, measurePolicy = measurePolicy)
}

// ---- pure geometry helpers used by the composables (also unit-tested) ----

internal fun mainSubRects(count: Int, spec: Layout.MainSub, area: DpSize, gap: Dp): List<DpRect> {
    if (count <= 0) return emptyList()
    if (count == 1) return listOf(DpRect(0.dp, 0.dp, area.width, area.height))
    val ratio = spec.mainRatio
    val stackCount = count - 1
    val rects = ArrayList<DpRect>(count)
    if (spec.horizontal) {
        val mainWidth = (area.width - gap) * ratio
        rects += DpRect(0.dp, 0.dp, mainWidth, area.height)
        val stackLeft = mainWidth + gap
        val stackWidth = area.width - stackLeft
        val each = (area.height - gap * (stackCount - 1)) / stackCount
        repeat(stackCount) { index ->
            val top = (each + gap) * index
            rects += DpRect(stackLeft, top, stackLeft + stackWidth, top + each)
        }
    } else {
        val mainHeight = (area.height - gap) * ratio
        rects += DpRect(0.dp, 0.dp, area.width, mainHeight)
        val stackTop = mainHeight + gap
        val stackHeight = area.height - stackTop
        val each = (area.width - gap * (stackCount - 1)) / stackCount
        repeat(stackCount) { index ->
            val left = (each + gap) * index
            rects += DpRect(left, stackTop, left + each, stackTop + stackHeight)
        }
    }
    return rects
}

internal fun bspRects(count: Int, spec: Layout.Bsp, area: DpSize, gap: Dp): List<DpRect> {
    if (count <= 0) return emptyList()
    val result = arrayOfNulls<DpRect>(count)
    fun fill(firstIndex: Int, lastIndex: Int, rect: DpRect, depth: Int) {
        if (firstIndex == lastIndex) {
            result[firstIndex] = rect
            return
        }
        val size = lastIndex - firstIndex + 1
        val mid = firstIndex + size / 2
        val vertical = (depth % 2 == 0) == (spec.splitFirst == SplitAxis.Vertical)
        if (vertical) {
            val firstWidth = (rect.right - rect.left - gap) / 2
            fill(firstIndex, mid - 1, DpRect(rect.left, rect.top, rect.left + firstWidth, rect.bottom), depth + 1)
            fill(mid, lastIndex, DpRect(rect.left + firstWidth + gap, rect.top, rect.right, rect.bottom), depth + 1)
        } else {
            val firstHeight = (rect.bottom - rect.top - gap) / 2
            fill(firstIndex, mid - 1, DpRect(rect.left, rect.top, rect.right, rect.top + firstHeight), depth + 1)
            fill(mid, lastIndex, DpRect(rect.left, rect.top + firstHeight + gap, rect.right, rect.bottom), depth + 1)
        }
    }
    fill(0, count - 1, DpRect(0.dp, 0.dp, area.width, area.height), 0)
    return result.map { it!! }
}

/**
 * Column width for a Niri strip: N columns of fraction 1/N plus their N-1 gaps
 * fill the viewport exactly, so a 0.5 column pair is fully visible.
 */
internal fun niriColumnWidth(spec: Layout.Niri, viewportWidth: Dp, gap: Dp): Dp =
    ((viewportWidth + gap) * spec.columnWidthFraction - gap).coerceAtLeast(1.dp)

/** Columns that fit fully in the viewport at once (at least one). */
internal fun niriColumnsPerScreen(spec: Layout.Niri, viewportWidth: Dp, gap: Dp): Int {
    val step = niriColumnWidth(spec, viewportWidth, gap) + gap
    // A small epsilon absorbs Dp float error for exact 1/N fractions.
    return ((viewportWidth + gap) / step + 1e-3f).toInt().coerceAtLeast(1)
}

internal fun niriRects(count: Int, spec: Layout.Niri, area: DpSize, gap: Dp): List<DpRect> {
    if (count <= 0) return emptyList()
    val first = spec.firstVisible.coerceIn(0, count - 1)
    val width = niriColumnWidth(spec, area.width, gap)
    return List(count) { index ->
        val left = (width + gap) * (index - first)
        DpRect(left, 0.dp, left + width, area.height)
    }
}

internal fun gridRects(count: Int, area: DpSize, gap: Dp): List<DpRect> {
    if (count <= 0) return emptyList()
    val columns = gridColumns(count)
    val rows = gridRows(count)
    val cellWidth = (area.width - gap * (columns - 1)) / columns
    val cellHeight = (area.height - gap * (rows - 1)) / rows
    return List(count) { index ->
        val row = index / columns
        val column = index % columns
        val left = (cellWidth + gap) * column
        val top = (cellHeight + gap) * row
        DpRect(left, top, left + cellWidth, top + cellHeight)
    }
}
