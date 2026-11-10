package uk.yurin.kons.shell.layout

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.serialization.Serializable
import uk.yurin.kons.keybind.BindingKey
import uk.yurin.kons.keybind.modChords
import uk.yurin.kons.layout.Axis
import uk.yurin.kons.layout.Content
import uk.yurin.kons.layout.FocusTransition
import uk.yurin.kons.layout.LayoutGeometryContext
import uk.yurin.kons.layout.LayoutScope
import uk.yurin.kons.layout.LayoutSpec
import uk.yurin.kons.layout.ScrollStripProgress
import uk.yurin.kons.layout.SlotDeficit
import uk.yurin.kons.layout.SlotPlan
import uk.yurin.kons.layout.layout
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_chevron_left
import uk.yurin.kons.resources.ic_chevron_right
import uk.yurin.kons.resources.ic_splitscreen_bottom
import uk.yurin.kons.resources.ic_splitscreen_right
import uk.yurin.kons.resources.ic_swap_horiz
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.scope.ShellScope
import uk.yurin.kons.shell.ui.TooltipIconButton
import uk.yurin.kons.shell.ui.TooltipIconToggleButton

internal enum class LayoutKind(val label: String) {
    MainSub("Main/Sub"),
    Bsp("BSP"),
    Niri("Niri"),
    Grid("Grid");

    val id: String
        get() = when (this) {
            MainSub -> "mainsub"
            Bsp -> "bsp"
            Niri -> "niri"
            Grid -> "grid"
        }

    val spec: LayoutSpec<Layout>
        get() = when (this) {
            MainSub -> MainSubLayoutSpec
            Bsp -> BspLayoutSpec
            Niri -> NiriLayoutSpec
            Grid -> GridLayoutSpec
        }

    fun create(): Layout = when (this) {
        MainSub -> Layout.MainSub()
        Bsp -> Layout.Bsp()
        Niri -> Layout.Niri()
        Grid -> Layout.Grid
    }
}

@Serializable
internal enum class SplitAxis { Vertical, Horizontal }

@Immutable
@Serializable
internal sealed interface Layout {
    val label: String
    val kind: LayoutKind
    val spec: LayoutSpec<Layout> get() = kind.spec

    fun focusTransition(state: Layout, fromIndex: Int?, toIndex: Int, count: Int): FocusTransition =
        spec.focusTransition(state, fromIndex, toIndex, count)

    fun suggestedSlotRects(
        state: Layout,
        count: Int,
        area: DpSize,
        gap: Dp,
    ): List<DpRect> = spec.suggestedSlotRects(state, count, area, gap)

    fun planSlots(
        state: Layout,
        children: List<IntrinsicMeasurable>,
        area: DpSize,
        gap: Dp,
        density: Density,
    ): SlotPlan = spec.planSlots(state, children, area, gap, density)

    @Composable
    fun Configurator(
        state: Layout,
        onSet: (Layout) -> Unit,
        modifier: Modifier = Modifier,
        scope: ShellScope = LocalShellScope.current,
    ) {
        spec.Configurator(state, onSet, modifier, scope)
    }

    @Composable
    fun Content(
        state: Layout,
        gap: Dp,
        modifier: Modifier = Modifier,
        content: @Composable LayoutScope.() -> Unit,
    ) {
        spec.Content(state, gap, modifier, content)
    }

    @Serializable
    data class MainSub(val mainRatio: Float = 0.6f, val horizontal: Boolean = true) : Layout {
        override val label get() = "Main/Sub"
        override val kind get() = LayoutKind.MainSub
    }

    @Serializable
    data class Bsp(val splitFirst: SplitAxis = SplitAxis.Vertical) : Layout {
        override val label get() = "BSP"
        override val kind get() = LayoutKind.Bsp
    }

    @Serializable
    data class Niri(val columnWidthFraction: Float = 0.5f, val firstVisible: Int = 0) : Layout {
        override val label get() = "Niri"
        override val kind get() = LayoutKind.Niri
    }

    @Serializable
    data object Grid : Layout {
        override val label get() = "Grid"
        override val kind get() = LayoutKind.Grid
    }
}

// ---- Pure DSL layout definitions ----

internal val MainSubLayoutSpec: LayoutSpec<Layout> = layout(
    id = "mainsub",
    label = "Main/Sub",
    defaultState = { Layout.MainSub() },
) {
    normalize { state ->
        val mainSub = state as? Layout.MainSub ?: return@normalize state
        mainSub.copy(mainRatio = mainSub.mainRatio.coerceIn(0.35f, 0.75f))
    }

    focusTransition { state, fromIndex, toIndex, count ->
        focusTransitionFor(state, fromIndex, toIndex, count)
    }

    suggestedSlotRects { state, count, area, gap ->
        suggestedRectsFor(state, count, area, gap)
    }

    planSlots { state, children, area, gap, density ->
        planSlotsFor(state, children, area, gap, density)
    }

    configurator { state, onSet, modifier ->
        val mainSub = state as? Layout.MainSub ?: return@configurator
        MainSubConfigurator(mainSub, onSet, modifier)
    }

    keybinds { controller ->
        action(
            id = "layout.mainsub.shrink",
            label = "Shrink main pane",
            defaultChords = modChords(BindingKey.Minus),
        ) {
            controller.transformState { state ->
                val mainSub = state as? Layout.MainSub ?: return@transformState state
                mainSub.copy(mainRatio = (mainSub.mainRatio - 0.05f).coerceIn(0.35f, 0.75f))
            }
        }
        action(
            id = "layout.mainsub.grow",
            label = "Grow main pane",
            defaultChords = modChords(BindingKey.Equals),
        ) {
            controller.transformState { state ->
                val mainSub = state as? Layout.MainSub ?: return@transformState state
                mainSub.copy(mainRatio = (mainSub.mainRatio + 0.05f).coerceIn(0.35f, 0.75f))
            }
        }
        action(
            id = "layout.mainsub.axis",
            label = "Toggle main/stack split axis",
            defaultChords = modChords(BindingKey.Backslash),
        ) {
            controller.transformState { state ->
                val mainSub = state as? Layout.MainSub ?: return@transformState state
                mainSub.copy(horizontal = !mainSub.horizontal)
            }
        }
    }
}

internal val BspLayoutSpec: LayoutSpec<Layout> = layout(
    id = "bsp",
    label = "BSP",
    defaultState = { Layout.Bsp() },
) {
    focusTransition { state, fromIndex, toIndex, count ->
        focusTransitionFor(state, fromIndex, toIndex, count)
    }

    suggestedSlotRects { state, count, area, gap ->
        suggestedRectsFor(state, count, area, gap)
    }

    planSlots { state, children, area, gap, density ->
        planSlotsFor(state, children, area, gap, density)
    }

    configurator { state, onSet, modifier ->
        val bsp = state as? Layout.Bsp ?: return@configurator
        BspConfigurator(bsp, onSet, modifier)
    }

    keybinds { controller ->
        action(
            id = "layout.bsp.axis",
            label = "Toggle initial BSP split axis",
            defaultChords = modChords(BindingKey.Backslash),
        ) {
            controller.transformState { state ->
                val bsp = state as? Layout.Bsp ?: return@transformState state
                bsp.copy(
                    splitFirst = if (bsp.splitFirst == SplitAxis.Vertical) {
                        SplitAxis.Horizontal
                    } else {
                        SplitAxis.Vertical
                    },
                )
            }
        }
    }
}

internal val NiriLayoutSpec: LayoutSpec<Layout> = layout(
    id = "niri",
    label = "Niri",
    defaultState = { Layout.Niri() },
) {
    respectWindowHintsInTiledSlot = true

    normalize { state ->
        val niri = state as? Layout.Niri ?: return@normalize state
        val clampedWidth = niri.copy(columnWidthFraction = niri.columnWidthFraction.coerceIn(0.3f, 0.8f))
        val maxFirst = (slotCount - niriColumnsPerScreen(clampedWidth, viewport.width, gap)).coerceAtLeast(0)
        clampedWidth.copy(firstVisible = clampedWidth.firstVisible.coerceIn(0, maxFirst))
    }

    onFocusSlot { state, focusedIndex ->
        val niri = state as? Layout.Niri ?: return@onFocusSlot state
        if (focusedIndex < 0) return@onFocusSlot state
        val perScreen = niriColumnsPerScreen(niri, viewport.width, gap)
        val targetFirst = when {
            focusedIndex < niri.firstVisible -> focusedIndex
            focusedIndex >= niri.firstVisible + perScreen -> focusedIndex - perScreen + 1
            else -> niri.firstVisible
        }
        val maxFirst = (slotCount - perScreen).coerceAtLeast(0)
        niri.copy(firstVisible = targetFirst.coerceIn(0, maxFirst))
    }

    insertIncomingIndex { _, slotCount, focusedIndex ->
        if (focusedIndex != null && focusedIndex in 0 until slotCount) focusedIndex + 1 else slotCount
    }

    scrollProgress { state ->
        val niri = state as? Layout.Niri ?: return@scrollProgress null
        val perScreen = niriColumnsPerScreen(niri, viewport.width, gap)
        if (slotCount <= perScreen || slotCount <= 0) {
            null
        } else {
            ScrollStripProgress(
                offsetFraction = niri.firstVisible.toFloat() / slotCount,
                visibleFraction = perScreen.toFloat() / slotCount,
            )
        }
    }

    focusTransition { state, fromIndex, toIndex, count ->
        focusTransitionFor(state, fromIndex, toIndex, count)
    }

    suggestedSlotRects { state, count, area, gap ->
        suggestedRectsFor(state, count, area, gap)
    }

    planSlots { state, children, area, gap, density ->
        planSlotsFor(state, children, area, gap, density)
    }

    configurator { state, onSet, modifier ->
        val niri = state as? Layout.Niri ?: return@configurator
        NiriConfigurator(niri, onSet, modifier)
    }

    keybinds { controller ->
        action(
            id = "layout.niri.narrow",
            label = "Narrow Niri column",
            defaultChords = modChords(BindingKey.Minus),
        ) {
            controller.transformState { state ->
                val niri = state as? Layout.Niri ?: return@transformState state
                niri.copy(columnWidthFraction = (niri.columnWidthFraction - 0.05f).coerceIn(0.3f, 0.8f))
            }
        }
        action(
            id = "layout.niri.widen",
            label = "Widen Niri column",
            defaultChords = modChords(BindingKey.Equals),
        ) {
            controller.transformState { state ->
                val niri = state as? Layout.Niri ?: return@transformState state
                niri.copy(columnWidthFraction = (niri.columnWidthFraction + 0.05f).coerceIn(0.3f, 0.8f))
            }
        }
        action(
            id = "layout.niri.scroll.left",
            label = "Scroll Niri strip left",
            defaultChords = modChords(BindingKey.LeftBracket),
        ) {
            controller.transformState { state ->
                val niri = state as? Layout.Niri ?: return@transformState state
                niri.copy(firstVisible = niri.firstVisible - 1)
            }
        }
        action(
            id = "layout.niri.scroll.right",
            label = "Scroll Niri strip right",
            defaultChords = modChords(BindingKey.RightBracket),
        ) {
            controller.transformState { state ->
                val niri = state as? Layout.Niri ?: return@transformState state
                niri.copy(firstVisible = niri.firstVisible + 1)
            }
        }
    }
}

internal val GridLayoutSpec: LayoutSpec<Layout> = layout(
    id = "grid",
    label = "Grid",
    defaultState = { Layout.Grid },
) {
    focusTransition { state, fromIndex, toIndex, count ->
        focusTransitionFor(state, fromIndex, toIndex, count)
    }

    suggestedSlotRects { state, count, area, gap ->
        suggestedRectsFor(state, count, area, gap)
    }

    planSlots { state, children, area, gap, density ->
        planSlotsFor(state, children, area, gap, density)
    }
}

/** Index-based focus topology of each built-in layout. */
internal fun focusTransitionFor(
    layout: Layout,
    fromIndex: Int?,
    toIndex: Int,
    count: Int,
): FocusTransition {
    if (fromIndex == null || fromIndex == toIndex) return FocusTransition.Instant
    if (fromIndex !in 0 until count || toIndex !in 0 until count) return FocusTransition.Instant
    val a = fromIndex
    val b = toIndex
    val sign = if (b > a) 1 else -1
    return when (layout) {
        is Layout.MainSub -> {
            // Main→stack crosses the split axis; stack→stack walks the stack axis.
            val crossesSplit = a == 0 || b == 0
            val splitAxis = if (layout.horizontal) Axis.Horizontal else Axis.Vertical
            val stackAxis = if (layout.horizontal) Axis.Vertical else Axis.Horizontal
            FocusTransition.Directional(if (crossesSplit) splitAxis else stackAxis, sign)
        }
        is Layout.Bsp -> FocusTransition.Directional(bspSeparatingAxis(a, b, count, layout.splitFirst), sign)
        is Layout.Niri -> FocusTransition.Directional(Axis.Horizontal, sign)
        Layout.Grid -> {
            val columns = gridColumns(count)
            when {
                a / columns == b / columns -> FocusTransition.Directional(Axis.Horizontal, sign)
                a % columns == b % columns -> FocusTransition.Directional(Axis.Vertical, sign)
                else -> FocusTransition.Ordered(a, b)
            }
        }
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

internal fun gridColumns(count: Int): Int = if (count <= 1) 1 else if (count <= 4) 2 else 3

internal fun gridRows(count: Int): Int {
    if (count == 0) return 0
    val columns = gridColumns(count)
    return (count + columns - 1) / columns
}

// ---- built-in layout configurators ----

@Composable
private fun MainSubConfigurator(state: Layout.MainSub, onSet: (Layout) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Slider(
            value = state.mainRatio,
            onValueChange = { onSet(state.copy(mainRatio = it)) },
            valueRange = 0.35f..0.75f,
            modifier = Modifier
                .width(120.dp)
                .semantics { contentDescription = "Main pane ratio" },
        )
        TooltipIconToggleButton(
            icon = if (state.horizontal) Res.drawable.ic_splitscreen_bottom else Res.drawable.ic_splitscreen_right,
            label = "Stack below",
            checked = state.horizontal,
            onCheckedChange = { onSet(state.copy(horizontal = it)) },
        )
    }
}

@Composable
private fun BspConfigurator(state: Layout.Bsp, onSet: (Layout) -> Unit, modifier: Modifier = Modifier) {
    TooltipIconToggleButton(
        icon = Res.drawable.ic_swap_horiz,
        label = "Horizontal first split",
        checked = state.splitFirst == SplitAxis.Horizontal,
        onCheckedChange = { horizontal ->
            onSet(state.copy(splitFirst = if (horizontal) SplitAxis.Horizontal else SplitAxis.Vertical))
        },
        modifier = modifier,
    )
}

@Composable
private fun NiriConfigurator(state: Layout.Niri, onSet: (Layout) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Slider(
            value = state.columnWidthFraction,
            onValueChange = { onSet(state.copy(columnWidthFraction = it)) },
            valueRange = 0.3f..0.8f,
            modifier = Modifier
                .width(120.dp)
                .semantics { contentDescription = "Column width" },
        )
        TooltipIconButton(
            icon = Res.drawable.ic_chevron_left,
            label = "Scroll left",
            onClick = { onSet(state.copy(firstVisible = state.firstVisible - 1)) },
        )
        TooltipIconButton(
            icon = Res.drawable.ic_chevron_right,
            label = "Scroll right",
            onClick = { onSet(state.copy(firstVisible = state.firstVisible + 1)) },
        )
    }
}

/**
 * The layout's own geometry suggestion per slot, before intrinsic expansion.
 * Shared by [planSlotsFor] and keyboard navigation so both see the same topology.
 */
internal fun suggestedRectsFor(
    layout: Layout,
    count: Int,
    area: DpSize,
    gap: Dp,
): List<DpRect> = when (layout) {
    is Layout.MainSub -> mainSubRects(count, layout, area, gap)
    is Layout.Bsp -> bspRects(count, layout, area, gap)
    is Layout.Niri -> niriRects(count, layout, area, gap)
    Layout.Grid -> gridRects(count, area, gap)
}

internal fun planSlotsFor(
    layout: Layout,
    children: List<IntrinsicMeasurable>,
    area: DpSize,
    gap: Dp,
    density: Density,
): SlotPlan = with(density) {
    if (children.isEmpty()) return SlotPlan.Ready(emptyList())
    val areaPx = IntSize(area.width.roundToPx(), area.height.roundToPx())
    val gapPx = gap.roundToPx()
    if (areaPx.width <= 0 || areaPx.height <= 0) {
        return SlotPlan.Rejected(
            children.indices.map { SlotDeficit(it, IntSize(1, 1), areaPx) },
            "Layout area must be positive",
        )
    }

    val rects = when (layout) {
        is Layout.Niri -> {
            val columnWidth = niriColumnWidth(layout, area.width, gap).roundToPx().coerceAtLeast(1)
            val first = layout.firstVisible.coerceIn(0, (children.size - 1).coerceAtLeast(0))
            val origins = IntArray(children.size)
            val widths = IntArray(children.size) { index ->
                val minWidth = children[index].minIntrinsicWidth(areaPx.height)
                maxOf(columnWidth, minWidth)
            }
            var x = 0
            for (index in first until children.size) {
                origins[index] = x
                x += widths[index] + gapPx
            }
            var leftX = 0
            for (index in (first - 1) downTo 0) {
                leftX -= widths[index] + gapPx
                origins[index] = leftX
            }
            children.indices.map { index ->
                IntRect(origins[index], 0, origins[index] + widths[index], areaPx.height)
            }
        }
        else -> suggestedRectsFor(layout, children.size, area, gap).map { it.toIntRect(this) }
    }

    val deficits = children.mapIndexedNotNull { index, child ->
        val cell = rects[index]
        val available = IntSize(cell.width, cell.height)
        val invalid = when (layout) {
            is Layout.Niri -> available.width <= 0 || available.height <= 0 ||
                child.minIntrinsicHeight(available.width) > available.height
            else -> available.width <= 0 || available.height <= 0 ||
                cell.left < 0 || cell.top < 0 ||
                cell.right > areaPx.width || cell.bottom > areaPx.height
        }
        if (invalid) {
            SlotDeficit(index, IntSize(1, 1), available)
        } else {
            null
        }
    }
    if (deficits.isNotEmpty()) SlotPlan.Rejected(deficits, "${layout.label} slot cannot fit minimum size")
    else SlotPlan.Ready(rects)
}

internal fun mainSubRects(
    count: Int,
    spec: Layout.MainSub,
    area: DpSize,
    gap: Dp,
): List<DpRect> {
    if (count <= 0) return emptyList()
    if (count == 1) return listOf(DpRect(0.dp, 0.dp, area.width, area.height))
    val ratio = spec.mainRatio.coerceIn(0.1f, 0.9f)
    return if (spec.horizontal) {
        val usableWidth = (area.width - gap).coerceAtLeast(0.dp)
        val mainWidth = usableWidth * ratio
        val subLeft = mainWidth + gap
        val subCount = count - 1
        val usableHeight = (area.height - gap * (subCount - 1)).coerceAtLeast(0.dp)
        val cellHeight = usableHeight / subCount
        buildList(count) {
            add(DpRect(0.dp, 0.dp, mainWidth, area.height))
            for (i in 0 until subCount) {
                val top = (cellHeight + gap) * i
                val bottom = if (i == subCount - 1) area.height else top + cellHeight
                add(DpRect(subLeft, top, area.width, bottom))
            }
        }
    } else {
        val usableHeight = (area.height - gap).coerceAtLeast(0.dp)
        val mainHeight = usableHeight * ratio
        val subTop = mainHeight + gap
        val subCount = count - 1
        val usableWidth = (area.width - gap * (subCount - 1)).coerceAtLeast(0.dp)
        val cellWidth = usableWidth / subCount
        buildList(count) {
            add(DpRect(0.dp, 0.dp, area.width, mainHeight))
            for (i in 0 until subCount) {
                val left = (cellWidth + gap) * i
                val right = if (i == subCount - 1) area.width else left + cellWidth
                add(DpRect(left, subTop, right, area.height))
            }
        }
    }
}

internal fun bspRects(
    count: Int,
    spec: Layout.Bsp,
    area: DpSize,
    gap: Dp,
): List<DpRect> {
    if (count <= 0) return emptyList()
    val out = ArrayList<DpRect>(count)
    fun split(remaining: Int, box: DpRect, axis: SplitAxis) {
        if (remaining == 1) {
            out += box
            return
        }
        val firstCount = remaining / 2
        val secondCount = remaining - firstCount
        if (axis == SplitAxis.Vertical) {
            val w = ((box.right - box.left) - gap).coerceAtLeast(0.dp) / 2f
            val mid = box.left + w
            split(firstCount, DpRect(box.left, box.top, mid, box.bottom), SplitAxis.Horizontal)
            split(secondCount, DpRect(mid + gap, box.top, box.right, box.bottom), SplitAxis.Horizontal)
        } else {
            val h = ((box.bottom - box.top) - gap).coerceAtLeast(0.dp) / 2f
            val mid = box.top + h
            split(firstCount, DpRect(box.left, box.top, box.right, mid), SplitAxis.Vertical)
            split(secondCount, DpRect(box.left, mid + gap, box.right, box.bottom), SplitAxis.Vertical)
        }
    }
    split(count, DpRect(0.dp, 0.dp, area.width, area.height), spec.splitFirst)
    return out
}

/** Number of columns of [spec] that fit on one screen, at least one. */
internal fun niriColumnsPerScreen(spec: Layout.Niri, viewportWidth: Dp, gap: Dp): Int {
    val fraction = spec.columnWidthFraction.coerceIn(0.2f, 1f)
    return (1f / fraction).roundToInt().coerceAtLeast(1)
}

/**
 * Column width so that [niriColumnsPerScreen] columns plus their gaps equal
 * [viewportWidth]; a single-column fraction still uses [Layout.Niri.columnWidthFraction].
 */
internal fun niriColumnWidth(spec: Layout.Niri, viewportWidth: Dp, gap: Dp): Dp {
    val fraction = spec.columnWidthFraction.coerceIn(0.2f, 1f)
    val perScreen = niriColumnsPerScreen(spec, viewportWidth, gap)
    return if (perScreen > 1 && kotlin.math.abs(fraction * perScreen - 1f) < 0.02f) {
        ((viewportWidth - gap * (perScreen - 1)) / perScreen).coerceAtLeast(1.dp)
    } else {
        (viewportWidth * fraction - gap * (1f - fraction)).coerceAtLeast(1.dp)
    }
}

internal fun niriRects(
    count: Int,
    spec: Layout.Niri,
    area: DpSize,
    gap: Dp,
): List<DpRect> {
    if (count <= 0) return emptyList()
    val columnWidth = niriColumnWidth(spec, area.width, gap)
    val step = columnWidth + gap
    val first = spec.firstVisible.coerceIn(0, count - 1)
    return List(count) { index ->
        val left = step * (index - first)
        DpRect(left, 0.dp, left + columnWidth, area.height)
    }
}

internal fun gridRects(
    count: Int,
    area: DpSize,
    gap: Dp,
): List<DpRect> {
    if (count <= 0) return emptyList()
    val columns = gridColumns(count)
    val rows = gridRows(count)
    val cellWidth = ((area.width - gap * (columns - 1)) / columns).coerceAtLeast(0.dp)
    val cellHeight = ((area.height - gap * (rows - 1)) / rows).coerceAtLeast(0.dp)
    return List(count) { index ->
        val col = index % columns
        val row = index / columns
        val left = (cellWidth + gap) * col
        val top = (cellHeight + gap) * row
        val right = if (col == columns - 1) area.width else left + cellWidth
        val bottom = if (row == rows - 1) area.height else top + cellHeight
        DpRect(left, top, right, bottom)
    }
}

private fun DpRect.toIntRect(density: Density): IntRect = with(density) {
    IntRect(left.roundToPx(), top.roundToPx(), right.roundToPx(), bottom.roundToPx())
}
