package uk.yurin.kons.shell.layout

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedToggleButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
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
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sqrt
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
import uk.yurin.kons.resources.ic_add
import uk.yurin.kons.resources.ic_chevron_left
import uk.yurin.kons.resources.ic_chevron_right
import uk.yurin.kons.resources.ic_minimize
import uk.yurin.kons.resources.ic_restart_alt
import uk.yurin.kons.resources.ic_splitscreen_bottom
import uk.yurin.kons.resources.ic_splitscreen_right
import uk.yurin.kons.resources.ic_swap_horiz
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.scope.ShellScope
import uk.yurin.kons.shell.ui.SingleChoiceSegmentedSelector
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
        Grid -> Layout.Grid()
    }
}

@Serializable
internal enum class SplitAxis { Vertical, Horizontal }

@Serializable
internal enum class MainOrientation(val label: String) {
    Left("Left"),
    Top("Top"),
    Right("Right"),
    Bottom("Bottom");

    val isHorizontalSplit: Boolean get() = this == Left || this == Right

    fun next(): MainOrientation = entries[(ordinal + 1) % entries.size]

    fun flipped(): MainOrientation = when (this) {
        Left -> Right
        Right -> Left
        Top -> Bottom
        Bottom -> Top
    }
}

@Serializable
internal enum class BspMode(val label: String) {
    Balanced("Balanced"),
    Dwindle("Dwindle"),
    Spiral("Spiral");

    fun next(): BspMode = entries[(ordinal + 1) % entries.size]
    fun previous(): BspMode = entries[(ordinal - 1 + entries.size) % entries.size]
}

@Serializable
internal enum class CenterFocusedColumn(val label: String) {
    Never("Edge"),
    OnOverflow("Overflow"),
    Always("Center");

    fun next(): CenterFocusedColumn = entries[(ordinal + 1) % entries.size]
}

@Serializable
internal enum class GridAspectBias(val label: String) {
    Balanced("Auto"),
    Wide("Wide"),
    Tall("Tall");

    fun next(): GridAspectBias = entries[(ordinal + 1) % entries.size]
}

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
    data class MainSub(
        val mainRatio: Float = 0.6f,
        val horizontal: Boolean = true,
        val mainCount: Int = 1,
        val orientation: MainOrientation = if (horizontal) MainOrientation.Left else MainOrientation.Top,
    ) : Layout {
        override val label get() = "Main/Sub"
        override val kind get() = LayoutKind.MainSub

        fun withOrientation(next: MainOrientation): MainSub = copy(
            orientation = next,
            horizontal = next.isHorizontalSplit,
        )
    }

    @Serializable
    data class Bsp(
        val splitFirst: SplitAxis = SplitAxis.Vertical,
        val mode: BspMode = BspMode.Balanced,
        val defaultRatio: Float = 0.5f,
        val nodeRatios: Map<Int, Float> = emptyMap(),
        val flippedNodes: Set<Int> = emptySet(),
        val mirrored: Boolean = false,
        val focusedIndex: Int = 0,
    ) : Layout {
        override val label get() = "BSP"
        override val kind get() = LayoutKind.Bsp
    }

    @Serializable
    data class Niri(
        val columnWidthFraction: Float = 0.5f,
        val firstVisible: Int = 0,
        val columnSizes: List<Int> = emptyList(),
        val columnWidths: Map<Int, Float> = emptyMap(),
        val centerFocused: CenterFocusedColumn = CenterFocusedColumn.Never,
        val focusedIndex: Int = 0,
    ) : Layout {
        override val label get() = "Niri"
        override val kind get() = LayoutKind.Niri
    }

    @Serializable
    data class Grid(
        val fixedColumns: Int = 0,
        val fillLastRow: Boolean = false,
        val horizontalFlow: Boolean = true,
        val aspectBias: GridAspectBias = GridAspectBias.Balanced,
    ) : Layout {
        override val label get() = "Grid"
        override val kind get() = LayoutKind.Grid
    }
}

private val NiriWidthPresets = listOf(1f / 3f, 0.5f, 2f / 3f, 1.0f)

// ---- Pure DSL layout definitions ----

internal val MainSubLayoutSpec: LayoutSpec<Layout> = layout(
    id = "mainsub",
    label = "Main/Sub",
    defaultState = { Layout.MainSub() },
) {
    normalize { state ->
        val mainSub = state as? Layout.MainSub ?: return@normalize state
        mainSub.copy(
            mainRatio = mainSub.mainRatio.coerceIn(0.25f, 0.85f),
            mainCount = mainSub.mainCount.coerceIn(1, 4),
            horizontal = mainSub.orientation.isHorizontalSplit,
        )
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
                mainSub.copy(mainRatio = (mainSub.mainRatio - 0.05f).coerceIn(0.25f, 0.85f))
            }
        }
        action(
            id = "layout.mainsub.grow",
            label = "Grow main pane",
            defaultChords = modChords(BindingKey.Equals),
        ) {
            controller.transformState { state ->
                val mainSub = state as? Layout.MainSub ?: return@transformState state
                mainSub.copy(mainRatio = (mainSub.mainRatio + 0.05f).coerceIn(0.25f, 0.85f))
            }
        }
        action(
            id = "layout.mainsub.axis",
            label = "Cycle main/stack orientation",
            defaultChords = modChords(BindingKey.Backslash),
        ) {
            controller.transformState { state ->
                val mainSub = state as? Layout.MainSub ?: return@transformState state
                mainSub.withOrientation(mainSub.orientation.next())
            }
        }
        action(
            id = "layout.mainsub.flip",
            label = "Flip main pane side",
            defaultChords = modChords(BindingKey.Backslash, shift = true),
        ) {
            controller.transformState { state ->
                val mainSub = state as? Layout.MainSub ?: return@transformState state
                mainSub.withOrientation(mainSub.orientation.flipped())
            }
        }
        action(
            id = "layout.mainsub.main.dec",
            label = "Decrease main pane count",
            defaultChords = modChords(BindingKey.LeftBracket),
        ) {
            controller.transformState { state ->
                val mainSub = state as? Layout.MainSub ?: return@transformState state
                mainSub.copy(mainCount = (mainSub.mainCount - 1).coerceIn(1, 4))
            }
        }
        action(
            id = "layout.mainsub.main.inc",
            label = "Increase main pane count",
            defaultChords = modChords(BindingKey.RightBracket),
        ) {
            controller.transformState { state ->
                val mainSub = state as? Layout.MainSub ?: return@transformState state
                mainSub.copy(mainCount = (mainSub.mainCount + 1).coerceIn(1, 4))
            }
        }
        action(
            id = "layout.mainsub.promote",
            label = "Promote focused window to main",
            defaultChords = modChords(BindingKey.Enter),
        ) {
            val count = wm.activeSlotCount
            val focused = wm.focusedSlotIndex ?: return@action
            if (count < 2) return@action
            val target = if (focused == 0) 1 else 0
            wm.swapSlots(focused, target)
            wm.focusSlot(target)
        }
        action(
            id = "layout.mainsub.reset",
            label = "Reset main/stack defaults",
            defaultChords = modChords(BindingKey.Zero),
        ) {
            controller.updateState(Layout.MainSub())
        }
    }
}

internal val BspLayoutSpec: LayoutSpec<Layout> = layout(
    id = "bsp",
    label = "BSP",
    defaultState = { Layout.Bsp() },
) {
    normalize { state ->
        val bsp = state as? Layout.Bsp ?: return@normalize state
        val clampedDefault = bsp.defaultRatio.coerceIn(0.2f, 0.8f)
        val clampedNodes = bsp.nodeRatios
            .filterKeys { it >= 1 }
            .mapValues { (_, r) -> r.coerceIn(0.2f, 0.8f) }
        val safeFocus = if (slotCount > 0) bsp.focusedIndex.coerceIn(0, slotCount - 1) else 0
        bsp.copy(
            defaultRatio = clampedDefault,
            nodeRatios = clampedNodes,
            focusedIndex = safeFocus,
        )
    }

    onFocusSlot { state, focusedIndex ->
        val bsp = state as? Layout.Bsp ?: return@onFocusSlot state
        if (focusedIndex < 0) return@onFocusSlot state
        bsp.copy(focusedIndex = focusedIndex)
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
        val bsp = state as? Layout.Bsp ?: return@configurator
        BspConfigurator(bsp, onSet, modifier)
    }

    keybinds { controller ->
        action(
            id = "layout.bsp.shrink",
            label = "Shrink focused split",
            defaultChords = modChords(BindingKey.Minus),
        ) {
            val count = wm.activeSlotCount
            val focused = wm.focusedSlotIndex ?: 0
            controller.transformState { state ->
                val bsp = state as? Layout.Bsp ?: return@transformState state
                adjustBspFocusedSplit(bsp, focused, count, delta = -0.05f)
            }
        }
        action(
            id = "layout.bsp.grow",
            label = "Grow focused split",
            defaultChords = modChords(BindingKey.Equals),
        ) {
            val count = wm.activeSlotCount
            val focused = wm.focusedSlotIndex ?: 0
            controller.transformState { state ->
                val bsp = state as? Layout.Bsp ?: return@transformState state
                adjustBspFocusedSplit(bsp, focused, count, delta = 0.05f)
            }
        }
        action(
            id = "layout.bsp.axis",
            label = "Toggle focused split axis",
            defaultChords = modChords(BindingKey.Backslash),
        ) {
            val count = wm.activeSlotCount
            val focused = wm.focusedSlotIndex ?: 0
            controller.transformState { state ->
                val bsp = state as? Layout.Bsp ?: return@transformState state
                if (count <= 1) {
                    bsp.copy(
                        splitFirst = if (bsp.splitFirst == SplitAxis.Vertical) SplitAxis.Horizontal else SplitAxis.Vertical,
                    )
                } else {
                    val parent = bspParentNode(focused.coerceIn(0, count - 1), count, bsp.mode)?.nodeId ?: 1
                    val nextFlipped = if (parent in bsp.flippedNodes) {
                        bsp.flippedNodes - parent
                    } else {
                        bsp.flippedNodes + parent
                    }
                    bsp.copy(flippedNodes = nextFlipped)
                }
            }
        }
        action(
            id = "layout.bsp.root.axis",
            label = "Toggle initial BSP split axis",
            defaultChords = modChords(BindingKey.Backslash, shift = true),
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
        action(
            id = "layout.bsp.mode.prev",
            label = "Previous BSP mode",
            defaultChords = modChords(BindingKey.LeftBracket),
        ) {
            controller.transformState { state ->
                val bsp = state as? Layout.Bsp ?: return@transformState state
                bsp.copy(mode = bsp.mode.previous())
            }
        }
        action(
            id = "layout.bsp.mode.next",
            label = "Next BSP mode",
            defaultChords = modChords(BindingKey.RightBracket),
        ) {
            controller.transformState { state ->
                val bsp = state as? Layout.Bsp ?: return@transformState state
                bsp.copy(mode = bsp.mode.next())
            }
        }
        action(
            id = "layout.bsp.mirror",
            label = "Mirror BSP tree",
            defaultChords = modChords(BindingKey.R),
        ) {
            controller.transformState { state ->
                val bsp = state as? Layout.Bsp ?: return@transformState state
                bsp.copy(mirrored = !bsp.mirrored)
            }
        }
        action(
            id = "layout.bsp.balance",
            label = "Balance BSP splits",
            defaultChords = modChords(BindingKey.Zero),
        ) {
            controller.transformState { state ->
                val bsp = state as? Layout.Bsp ?: return@transformState state
                bsp.copy(defaultRatio = 0.5f, nodeRatios = emptyMap(), flippedNodes = emptySet(), mirrored = false)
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
        normalizeNiriState(niri, slotCount, viewport.width, gap)
    }

    onFocusSlot { state, focusedIndex ->
        val niri = state as? Layout.Niri ?: return@onFocusSlot state
        if (focusedIndex < 0 || slotCount <= 0) return@onFocusSlot state
        val normalized = normalizeNiriState(niri, slotCount, viewport.width, gap)
        val resolved = resolveNiriColumns(slotCount, normalized)
        val colIndex = niriColumnOfSlot(resolved.sizes, focusedIndex.coerceIn(0, slotCount - 1))
        val colCount = resolved.sizes.size
        val targetFirst = niriScrollFirstVisibleForColumn(
            columnWidths = resolved.widths,
            currentFirst = normalized.firstVisible,
            targetColumn = colIndex,
            viewportWidth = viewport.width,
            gap = gap,
        ).coerceIn(0, (colCount - 1).coerceAtLeast(0))
        normalized.copy(firstVisible = targetFirst, focusedIndex = focusedIndex.coerceIn(0, slotCount - 1))
    }

    insertIncomingIndex { _, slotCount, focusedIndex ->
        if (focusedIndex != null && focusedIndex in 0 until slotCount) focusedIndex + 1 else slotCount
    }

    scrollProgress { state ->
        val niri = state as? Layout.Niri ?: return@scrollProgress null
        if (slotCount <= 0) return@scrollProgress null
        val normalized = normalizeNiriState(niri, slotCount, viewport.width, gap)
        val resolved = resolveNiriColumns(slotCount, normalized)
        val colCount = resolved.sizes.size
        if (colCount <= 1) return@scrollProgress null
        val widths = resolved.widths.map { niriColumnWidthForFraction(it, viewport.width, gap).value }
        val gapValue = gap.value
        val totalSpan = widths.sum() + gapValue * (colCount - 1)
        if (totalSpan <= viewport.width.value + 0.5f) return@scrollProgress null
        val offsetPx = when (normalized.centerFocused) {
            CenterFocusedColumn.Always -> {
                val focusedCol = niriColumnOfSlot(resolved.sizes, normalized.focusedIndex.coerceIn(0, slotCount - 1))
                val colStart = (0 until focusedCol).sumOf { (widths[it] + gapValue).toDouble() }.toFloat()
                val centered = colStart - (viewport.width.value - widths[focusedCol]) / 2f
                centered.coerceIn(0f, (totalSpan - viewport.width.value).coerceAtLeast(0f))
            }
            else -> {
                val first = normalized.firstVisible.coerceIn(0, colCount - 1)
                (0 until first).sumOf { (widths[it] + gapValue).toDouble() }.toFloat()
                    .coerceIn(0f, (totalSpan - viewport.width.value).coerceAtLeast(0f))
            }
        }
        ScrollStripProgress(
            offsetFraction = (offsetPx / totalSpan).coerceIn(0f, 1f),
            visibleFraction = (viewport.width.value / totalSpan).coerceIn(0.05f, 1f),
        )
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
            label = "Narrow focused Niri column",
            defaultChords = modChords(BindingKey.Minus),
        ) {
            val count = wm.activeSlotCount
            val focused = wm.focusedSlotIndex ?: 0
            controller.transformState { state ->
                val niri = state as? Layout.Niri ?: return@transformState state
                adjustNiriFocusedColumnWidth(niri, count, focused, delta = -0.05f)
            }
        }
        action(
            id = "layout.niri.widen",
            label = "Widen focused Niri column",
            defaultChords = modChords(BindingKey.Equals),
        ) {
            val count = wm.activeSlotCount
            val focused = wm.focusedSlotIndex ?: 0
            controller.transformState { state ->
                val niri = state as? Layout.Niri ?: return@transformState state
                adjustNiriFocusedColumnWidth(niri, count, focused, delta = 0.05f)
            }
        }
        action(
            id = "layout.niri.preset",
            label = "Cycle Niri column width preset",
            defaultChords = modChords(BindingKey.R),
        ) {
            val count = wm.activeSlotCount
            val focused = wm.focusedSlotIndex ?: 0
            controller.transformState { state ->
                val niri = state as? Layout.Niri ?: return@transformState state
                cycleNiriFocusedColumnPreset(niri, count, focused)
            }
        }
        action(
            id = "layout.niri.scroll.left",
            label = "Scroll Niri strip left",
            defaultChords = modChords(BindingKey.LeftBracket),
        ) {
            controller.transformState { state ->
                val niri = state as? Layout.Niri ?: return@transformState state
                niri.copy(firstVisible = (niri.firstVisible - 1).coerceAtLeast(0))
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
        action(
            id = "layout.niri.consume",
            label = "Consume window into Niri column",
            defaultChords = modChords(BindingKey.LeftBracket, shift = true),
        ) {
            val count = wm.activeSlotCount
            val focused = wm.focusedSlotIndex ?: return@action
            if (count < 2) return@action
            controller.transformState { state ->
                val niri = state as? Layout.Niri ?: return@transformState state
                niriConsumeIntoColumn(niri, count, focused)
            }
        }
        action(
            id = "layout.niri.expel",
            label = "Expel window from Niri column",
            defaultChords = modChords(BindingKey.RightBracket, shift = true),
        ) {
            val count = wm.activeSlotCount
            val focused = wm.focusedSlotIndex ?: return@action
            if (count < 2) return@action
            val current = controller.state as? Layout.Niri ?: return@action
            val resolved = resolveNiriColumns(count, current)
            val colIdx = niriColumnOfSlot(resolved.sizes, focused)
            if (resolved.sizes[colIdx] <= 1) return@action
            val colEnd = niriColumnEndSlot(resolved.sizes, colIdx)
            if (focused != colEnd) {
                wm.moveSlot(focused, colEnd)
            }
            controller.transformState { state ->
                val niri = state as? Layout.Niri ?: return@transformState state
                niriExpelFromColumn(niri, count, colIdx)
            }
        }
        action(
            id = "layout.niri.center",
            label = "Cycle Niri focus centering mode",
            defaultChords = modChords(BindingKey.Backslash),
        ) {
            controller.transformState { state ->
                val niri = state as? Layout.Niri ?: return@transformState state
                niri.copy(centerFocused = niri.centerFocused.next())
            }
        }
        action(
            id = "layout.niri.reset",
            label = "Reset focused Niri column width",
            defaultChords = modChords(BindingKey.Zero),
        ) {
            val count = wm.activeSlotCount
            val focused = wm.focusedSlotIndex ?: 0
            controller.transformState { state ->
                val niri = state as? Layout.Niri ?: return@transformState state
                val resolved = resolveNiriColumns(count.coerceAtLeast(1), niri)
                val col = if (count > 0) niriColumnOfSlot(resolved.sizes, focused.coerceIn(0, count - 1)) else 0
                niri.copy(columnWidths = niri.columnWidths - col)
            }
        }
    }
}

internal val GridLayoutSpec: LayoutSpec<Layout> = layout(
    id = "grid",
    label = "Grid",
    defaultState = { Layout.Grid() },
) {
    normalize { state ->
        val grid = state as? Layout.Grid ?: return@normalize state
        grid.copy(fixedColumns = grid.fixedColumns.coerceIn(0, 4))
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
        val grid = state as? Layout.Grid ?: return@configurator
        GridConfigurator(grid, onSet, modifier)
    }

    keybinds { controller ->
        action(
            id = "layout.grid.cols.dec",
            label = "Decrease grid columns",
            defaultChords = modChords(BindingKey.Minus),
        ) {
            controller.transformState { state ->
                val grid = state as? Layout.Grid ?: return@transformState state
                val next = when (grid.fixedColumns) {
                    0 -> 2
                    2 -> 0
                    else -> (grid.fixedColumns - 1).coerceAtLeast(0)
                }
                grid.copy(fixedColumns = next)
            }
        }
        action(
            id = "layout.grid.cols.inc",
            label = "Increase grid columns",
            defaultChords = modChords(BindingKey.Equals),
        ) {
            controller.transformState { state ->
                val grid = state as? Layout.Grid ?: return@transformState state
                val next = when (grid.fixedColumns) {
                    0 -> 2
                    else -> (grid.fixedColumns + 1).coerceAtMost(4)
                }
                grid.copy(fixedColumns = next)
            }
        }
        action(
            id = "layout.grid.fill",
            label = "Toggle grid stretch last row",
            defaultChords = modChords(BindingKey.Backslash),
        ) {
            controller.transformState { state ->
                val grid = state as? Layout.Grid ?: return@transformState state
                grid.copy(fillLastRow = !grid.fillLastRow)
            }
        }
        action(
            id = "layout.grid.flow",
            label = "Toggle grid flow direction",
            defaultChords = modChords(BindingKey.Backslash, shift = true),
        ) {
            controller.transformState { state ->
                val grid = state as? Layout.Grid ?: return@transformState state
                grid.copy(horizontalFlow = !grid.horizontalFlow)
            }
        }
        action(
            id = "layout.grid.reset",
            label = "Reset grid layout defaults",
            defaultChords = modChords(BindingKey.Zero),
        ) {
            controller.updateState(Layout.Grid())
        }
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
            val mainSlots = layout.mainCount.coerceIn(1, count)
            val aMain = a < mainSlots
            val bMain = b < mainSlots
            val crossesSplit = aMain != bMain
            val splitAxis = if (layout.orientation.isHorizontalSplit) Axis.Horizontal else Axis.Vertical
            val stackAxis = if (layout.orientation.isHorizontalSplit) Axis.Vertical else Axis.Horizontal
            val dir = if (crossesSplit && (layout.orientation == MainOrientation.Right || layout.orientation == MainOrientation.Bottom)) {
                -sign
            } else {
                sign
            }
            FocusTransition.Directional(if (crossesSplit) splitAxis else stackAxis, dir)
        }
        is Layout.Bsp -> FocusTransition.Directional(bspSeparatingAxis(a, b, count, layout), sign)
        is Layout.Niri -> {
            val resolved = resolveNiriColumns(count, layout)
            val colA = niriColumnOfSlot(resolved.sizes, a)
            val colB = niriColumnOfSlot(resolved.sizes, b)
            if (colA == colB) {
                FocusTransition.Directional(Axis.Vertical, sign)
            } else {
                FocusTransition.Directional(Axis.Horizontal, if (colB > colA) 1 else -1)
            }
        }
        is Layout.Grid -> {
            val columns = gridColumns(count, layout)
            val rows = gridRows(count, layout)
            val colA: Int
            val rowA: Int
            val colB: Int
            val rowB: Int
            if (layout.horizontalFlow) {
                colA = a % columns
                rowA = a / columns
                colB = b % columns
                rowB = b / columns
            } else {
                rowA = a % rows
                colA = a / rows
                rowB = b % rows
                colB = b / rows
            }
            when {
                rowA == rowB -> FocusTransition.Directional(Axis.Horizontal, if (colB > colA) 1 else -1)
                colA == colB -> FocusTransition.Directional(Axis.Vertical, if (rowB > rowA) 1 else -1)
                else -> FocusTransition.Ordered(a, b)
            }
        }
    }
}

/**
 * Walks the same split tree as [bspRects] to the node that first separates
 * slots [a] and [b]; a vertical split line means focus travels horizontally.
 */
internal fun bspSeparatingAxis(a: Int, b: Int, count: Int, spec: Layout.Bsp): Axis {
    var first = 0
    var last = count - 1
    var depth = 0
    var nodeId = 1
    while (first < last) {
        val remaining = last - first + 1
        val firstCount = if (spec.mode == BspMode.Balanced) remaining / 2 else 1
        val mid = first + firstCount
        val baseVertical = (depth % 2 == 0) == (spec.splitFirst == SplitAxis.Vertical)
        val vertical = if (nodeId in spec.flippedNodes) !baseVertical else baseVertical
        val aLow = a < mid
        val bLow = b < mid
        if (aLow != bLow) return if (vertical) Axis.Horizontal else Axis.Vertical
        if (aLow) {
            last = mid - 1
            nodeId = nodeId * 2
        } else {
            first = mid
            nodeId = nodeId * 2 + 1
        }
        depth++
    }
    return if (spec.splitFirst == SplitAxis.Vertical) Axis.Horizontal else Axis.Vertical
}

internal fun bspSeparatingAxis(a: Int, b: Int, count: Int, splitFirst: SplitAxis): Axis =
    bspSeparatingAxis(a, b, count, Layout.Bsp(splitFirst = splitFirst))

internal data class BspParentNode(val nodeId: Int, val isFirstChild: Boolean)

internal fun bspParentNode(targetIndex: Int, count: Int, mode: BspMode): BspParentNode? {
    if (count <= 1 || targetIndex !in 0 until count) return null
    var first = 0
    var last = count - 1
    var nodeId = 1
    var lastParent: BspParentNode? = null
    while (first < last) {
        val remaining = last - first + 1
        val firstCount = if (mode == BspMode.Balanced) remaining / 2 else 1
        val mid = first + firstCount
        val inFirst = targetIndex < mid
        lastParent = BspParentNode(nodeId, inFirst)
        if (inFirst) {
            last = mid - 1
            nodeId = nodeId * 2
        } else {
            first = mid
            nodeId = nodeId * 2 + 1
        }
    }
    return lastParent
}

internal fun adjustBspFocusedSplit(
    spec: Layout.Bsp,
    focusedIndex: Int,
    count: Int,
    delta: Float,
): Layout.Bsp {
    if (count <= 1) {
        return spec.copy(defaultRatio = (spec.defaultRatio + delta).coerceIn(0.2f, 0.8f))
    }
    val parent = bspParentNode(focusedIndex.coerceIn(0, count - 1), count, spec.mode) ?: return spec
    val current = spec.nodeRatios[parent.nodeId] ?: spec.defaultRatio
    val signedDelta = if (parent.isFirstChild) delta else -delta
    val next = (current + signedDelta).coerceIn(0.2f, 0.8f)
    return spec.copy(nodeRatios = spec.nodeRatios + (parent.nodeId to next))
}

internal fun gridColumns(count: Int, spec: Layout.Grid = Layout.Grid()): Int {
    if (count <= 1) return 1
    if (spec.fixedColumns > 0) return spec.fixedColumns.coerceIn(1, count)
    val balanced = when {
        count <= 4 -> 2
        count <= 9 -> 3
        else -> ceil(sqrt(count.toDouble())).toInt()
    }
    return when (spec.aspectBias) {
        GridAspectBias.Balanced -> balanced
        GridAspectBias.Wide -> if (count >= 3) (balanced + 1).coerceAtMost(count) else balanced
        GridAspectBias.Tall -> if (count >= 3) (balanced - 1).coerceAtLeast(1) else balanced
    }
}

internal fun gridRows(count: Int, spec: Layout.Grid = Layout.Grid()): Int {
    if (count == 0) return 0
    val columns = gridColumns(count, spec)
    return (count + columns - 1) / columns
}

// ---- built-in layout configurators ----

@Composable
private fun MainSubConfigurator(state: Layout.MainSub, onSet: (Layout) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "${(state.mainRatio * 100f).roundToInt()}%",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Slider(
            value = state.mainRatio,
            onValueChange = { onSet(state.copy(mainRatio = it)) },
            valueRange = 0.25f..0.85f,
            modifier = Modifier
                .width(104.dp)
                .semantics { contentDescription = "Main pane ratio" },
        )
        TooltipIconButton(
            icon = Res.drawable.ic_minimize,
            label = "Fewer main panes",
            onClick = { onSet(state.copy(mainCount = (state.mainCount - 1).coerceIn(1, 4))) },
            enabled = state.mainCount > 1,
            iconSize = 16.dp,
        )
        Text(
            "${state.mainCount} main",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        TooltipIconButton(
            icon = Res.drawable.ic_add,
            label = "More main panes",
            onClick = { onSet(state.copy(mainCount = (state.mainCount + 1).coerceIn(1, 4))) },
            enabled = state.mainCount < 4,
            iconSize = 16.dp,
        )
        TooltipIconToggleButton(
            icon = if (state.orientation.isHorizontalSplit) Res.drawable.ic_splitscreen_bottom else Res.drawable.ic_splitscreen_right,
            label = "Orientation: ${state.orientation.label}",
            checked = state.orientation.isHorizontalSplit,
            onCheckedChange = { onSet(state.withOrientation(state.orientation.next())) },
        )
        TooltipIconButton(
            icon = Res.drawable.ic_restart_alt,
            label = "Reset Main/Sub",
            onClick = { onSet(Layout.MainSub()) },
            iconSize = 16.dp,
        )
    }
}

@Composable
private fun BspConfigurator(state: Layout.Bsp, onSet: (Layout) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SingleChoiceSegmentedSelector(
            options = BspMode.entries,
            selected = state.mode,
            onSelect = { mode -> onSet(state.copy(mode = mode)) },
            label = { it.label },
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
        )
        Slider(
            value = state.defaultRatio,
            onValueChange = { onSet(state.copy(defaultRatio = it)) },
            valueRange = 0.2f..0.8f,
            modifier = Modifier
                .width(88.dp)
                .semantics { contentDescription = "BSP split ratio" },
        )
        TooltipIconToggleButton(
            icon = Res.drawable.ic_swap_horiz,
            label = "Horizontal first split",
            checked = state.splitFirst == SplitAxis.Horizontal,
            onCheckedChange = { horizontal ->
                onSet(state.copy(splitFirst = if (horizontal) SplitAxis.Horizontal else SplitAxis.Vertical))
            },
        )
        TooltipIconButton(
            icon = Res.drawable.ic_restart_alt,
            label = "Balance BSP tree",
            onClick = {
                onSet(state.copy(defaultRatio = 0.5f, nodeRatios = emptyMap(), flippedNodes = emptySet(), mirrored = false))
            },
            iconSize = 16.dp,
        )
    }
}

@Composable
private fun NiriConfigurator(state: Layout.Niri, onSet: (Layout) -> Unit, modifier: Modifier = Modifier) {
    val activeCol = if (state.columnSizes.isNotEmpty()) {
        niriColumnOfSlot(state.columnSizes, state.focusedIndex.coerceIn(0, (state.columnSizes.sum() - 1).coerceAtLeast(0)))
    } else {
        0
    }
    val activeWidth = state.columnWidths[activeCol] ?: state.columnWidthFraction
    val presets = listOf("⅓" to (1f / 3f), "½" to 0.5f, "⅔" to (2f / 3f), "1" to 1.0f)
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Slider(
            value = activeWidth,
            onValueChange = { next ->
                val clamped = next.coerceIn(0.25f, 1.0f)
                onSet(
                    state.copy(
                        columnWidthFraction = clamped,
                        columnWidths = state.columnWidths + (activeCol to clamped),
                    ),
                )
            },
            valueRange = 0.25f..1.0f,
            modifier = Modifier
                .width(88.dp)
                .semantics { contentDescription = "Column width" },
        )
        SingleChoiceSegmentedButtonRow {
            presets.forEachIndexed { index, (tag, frac) ->
                SegmentedButton(
                    selected = abs(activeWidth - frac) < 0.03f,
                    onClick = {
                        onSet(
                            state.copy(
                                columnWidthFraction = frac,
                                columnWidths = state.columnWidths + (activeCol to frac),
                            ),
                        )
                    },
                    shape = SegmentedButtonDefaults.itemShape(index, presets.size),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    icon = {},
                ) {
                    Text(tag, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        SingleChoiceSegmentedSelector(
            options = CenterFocusedColumn.entries,
            selected = state.centerFocused,
            onSelect = { mode -> onSet(state.copy(centerFocused = mode)) },
            label = { it.label },
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
        )
        TooltipIconButton(
            icon = Res.drawable.ic_chevron_left,
            label = "Scroll left",
            onClick = { onSet(state.copy(firstVisible = (state.firstVisible - 1).coerceAtLeast(0))) },
        )
        TooltipIconButton(
            icon = Res.drawable.ic_chevron_right,
            label = "Scroll right",
            onClick = { onSet(state.copy(firstVisible = state.firstVisible + 1)) },
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun GridConfigurator(state: Layout.Grid, onSet: (Layout) -> Unit, modifier: Modifier = Modifier) {
    val colOptions = listOf(0 to "Auto", 2 to "2", 3 to "3", 4 to "4")
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SingleChoiceSegmentedSelector(
            options = colOptions,
            selected = colOptions.firstOrNull { it.first == state.fixedColumns },
            onSelect = { (cols, _) -> onSet(state.copy(fixedColumns = cols)) },
            label = { it.second },
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
        )
        OutlinedToggleButton(
            checked = state.fillLastRow,
            onCheckedChange = { onSet(state.copy(fillLastRow = it)) },
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
            modifier = Modifier.height(36.dp),
        ) {
            Text("Fill", style = MaterialTheme.typography.labelSmall)
        }
        TooltipIconToggleButton(
            icon = Res.drawable.ic_swap_horiz,
            label = if (state.horizontalFlow) "Row flow" else "Column flow",
            checked = !state.horizontalFlow,
            onCheckedChange = { onSet(state.copy(horizontalFlow = !it)) },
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
    is Layout.Grid -> gridRects(count, area, gap, layout)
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
        is Layout.Niri -> planNiriIntRects(layout, children, area, areaPx, gap, gapPx, this)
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

private fun planNiriIntRects(
    layout: Layout.Niri,
    children: List<IntrinsicMeasurable>,
    area: DpSize,
    areaPx: IntSize,
    gap: Dp,
    gapPx: Int,
    density: Density,
): List<IntRect> = with(density) {
    val resolved = resolveNiriColumns(children.size, layout)
    val colCount = resolved.sizes.size
    val colWidths = IntArray(colCount)
    var slotCursor = 0
    for (c in 0 until colCount) {
        val rows = resolved.sizes[c]
        val usableH = (areaPx.height - gapPx * (rows - 1)).coerceAtLeast(1)
        val rowH = (usableH / rows).coerceAtLeast(1)
        val suggestedW = niriColumnWidthForFraction(resolved.widths[c], area.width, gap).roundToPx().coerceAtLeast(1)
        var maxMinW = suggestedW
        for (r in 0 until rows) {
            val minW = children[slotCursor + r].minIntrinsicWidth(rowH)
            if (minW > maxMinW) maxMinW = minW
        }
        colWidths[c] = maxMinW
        slotCursor += rows
    }

    val origins = IntArray(colCount)
    val focusedCol = niriColumnOfSlot(resolved.sizes, layout.focusedIndex.coerceIn(0, children.lastIndex))
    val shouldCenter = layout.centerFocused == CenterFocusedColumn.Always ||
        (layout.centerFocused == CenterFocusedColumn.OnOverflow && colWidths.sum() + gapPx * (colCount - 1) > areaPx.width)
    if (shouldCenter) {
        val centerOrigin = ((areaPx.width - colWidths[focusedCol]) / 2)
        origins[focusedCol] = centerOrigin
        var x = centerOrigin + colWidths[focusedCol] + gapPx
        for (c in (focusedCol + 1) until colCount) {
            origins[c] = x
            x += colWidths[c] + gapPx
        }
        var leftX = centerOrigin
        for (c in (focusedCol - 1) downTo 0) {
            leftX -= colWidths[c] + gapPx
            origins[c] = leftX
        }
    } else {
        val first = layout.firstVisible.coerceIn(0, (colCount - 1).coerceAtLeast(0))
        var x = 0
        for (c in first until colCount) {
            origins[c] = x
            x += colWidths[c] + gapPx
        }
        var leftX = 0
        for (c in (first - 1) downTo 0) {
            leftX -= colWidths[c] + gapPx
            origins[c] = leftX
        }
    }

    val out = ArrayList<IntRect>(children.size)
    for (c in 0 until colCount) {
        val rows = resolved.sizes[c]
        val colLeft = origins[c]
        val colRight = colLeft + colWidths[c]
        if (rows == 1) {
            out += IntRect(colLeft, 0, colRight, areaPx.height)
        } else {
            val usableH = (areaPx.height - gapPx * (rows - 1)).coerceAtLeast(0)
            val cellH = usableH / rows
            for (r in 0 until rows) {
                val top = (cellH + gapPx) * r
                val bottom = if (r == rows - 1) areaPx.height else top + cellH
                out += IntRect(colLeft, top, colRight, bottom)
            }
        }
    }
    return out
}

internal fun mainSubRects(
    count: Int,
    spec: Layout.MainSub,
    area: DpSize,
    gap: Dp,
): List<DpRect> {
    if (count <= 0) return emptyList()
    if (count == 1) return listOf(DpRect(0.dp, 0.dp, area.width, area.height))
    val mainSlots = spec.mainCount.coerceIn(1, count)
    val subCount = count - mainSlots
    val ratio = spec.mainRatio.coerceIn(0.1f, 0.9f)

    fun stackVertically(n: Int, left: Dp, right: Dp): List<DpRect> {
        val usableH = (area.height - gap * (n - 1)).coerceAtLeast(0.dp)
        val cellH = usableH / n
        return List(n) { i ->
            val top = (cellH + gap) * i
            val bottom = if (i == n - 1) area.height else top + cellH
            DpRect(left, top, right, bottom)
        }
    }

    fun stackHorizontally(n: Int, top: Dp, bottom: Dp): List<DpRect> {
        val usableW = (area.width - gap * (n - 1)).coerceAtLeast(0.dp)
        val cellW = usableW / n
        return List(n) { i ->
            val left = (cellW + gap) * i
            val right = if (i == n - 1) area.width else left + cellW
            DpRect(left, top, right, bottom)
        }
    }

    if (subCount == 0) {
        return if (spec.orientation.isHorizontalSplit) {
            stackVertically(mainSlots, 0.dp, area.width)
        } else {
            stackHorizontally(mainSlots, 0.dp, area.height)
        }
    }

    return when (spec.orientation) {
        MainOrientation.Left -> {
            val usableWidth = (area.width - gap).coerceAtLeast(0.dp)
            val mainWidth = usableWidth * ratio
            stackVertically(mainSlots, 0.dp, mainWidth) +
                stackVertically(subCount, mainWidth + gap, area.width)
        }
        MainOrientation.Right -> {
            val usableWidth = (area.width - gap).coerceAtLeast(0.dp)
            val subWidth = usableWidth * (1f - ratio)
            stackVertically(mainSlots, subWidth + gap, area.width) +
                stackVertically(subCount, 0.dp, subWidth)
        }
        MainOrientation.Top -> {
            val usableHeight = (area.height - gap).coerceAtLeast(0.dp)
            val mainHeight = usableHeight * ratio
            stackHorizontally(mainSlots, 0.dp, mainHeight) +
                stackHorizontally(subCount, mainHeight + gap, area.height)
        }
        MainOrientation.Bottom -> {
            val usableHeight = (area.height - gap).coerceAtLeast(0.dp)
            val subHeight = usableHeight * (1f - ratio)
            stackHorizontally(mainSlots, subHeight + gap, area.height) +
                stackHorizontally(subCount, 0.dp, subHeight)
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
    val defaultRatio = spec.defaultRatio.coerceIn(0.2f, 0.8f)

    fun split(remaining: Int, box: DpRect, depth: Int, nodeId: Int) {
        if (remaining == 1) {
            out += box
            return
        }
        val firstCount = if (spec.mode == BspMode.Balanced) remaining / 2 else 1
        val secondCount = remaining - firstCount
        val baseVertical = (depth % 2 == 0) == (spec.splitFirst == SplitAxis.Vertical)
        val vertical = if (nodeId in spec.flippedNodes) !baseVertical else baseVertical
        val ratio = (spec.nodeRatios[nodeId] ?: defaultRatio).coerceIn(0.2f, 0.8f)
        val reversed = (spec.mode == BspMode.Spiral && (depth / 2) % 2 == 1) xor spec.mirrored

        val firstBox: DpRect
        val secondBox: DpRect
        if (vertical) {
            val usableW = ((box.right - box.left) - gap).coerceAtLeast(0.dp)
            if (!reversed) {
                val w = usableW * ratio
                val mid = box.left + w
                firstBox = DpRect(box.left, box.top, mid, box.bottom)
                secondBox = DpRect(mid + gap, box.top, box.right, box.bottom)
            } else {
                val secondW = usableW * (1f - ratio)
                val mid = box.left + secondW
                secondBox = DpRect(box.left, box.top, mid, box.bottom)
                firstBox = DpRect(mid + gap, box.top, box.right, box.bottom)
            }
        } else {
            val usableH = ((box.bottom - box.top) - gap).coerceAtLeast(0.dp)
            if (!reversed) {
                val h = usableH * ratio
                val mid = box.top + h
                firstBox = DpRect(box.left, box.top, box.right, mid)
                secondBox = DpRect(box.left, mid + gap, box.right, box.bottom)
            } else {
                val secondH = usableH * (1f - ratio)
                val mid = box.top + secondH
                secondBox = DpRect(box.left, box.top, box.right, mid)
                firstBox = DpRect(box.left, mid + gap, box.right, box.bottom)
            }
        }
        split(firstCount, firstBox, depth + 1, nodeId * 2)
        split(secondCount, secondBox, depth + 1, nodeId * 2 + 1)
    }

    split(count, DpRect(0.dp, 0.dp, area.width, area.height), depth = 0, nodeId = 1)
    return out
}

// ---- Niri helpers ----

internal data class ResolvedNiriColumns(
    val sizes: List<Int>,
    val widths: List<Float>,
)

internal fun resolveNiriColumns(count: Int, spec: Layout.Niri): ResolvedNiriColumns {
    if (count <= 0) return ResolvedNiriColumns(emptyList(), emptyList())
    val defaultFrac = spec.columnWidthFraction.coerceIn(0.25f, 1.0f)
    val sizes = ArrayList<Int>()
    var total = 0
    for (raw in spec.columnSizes) {
        if (total >= count) break
        val clamped = raw.coerceAtLeast(1).coerceAtMost(count - total)
        sizes += clamped
        total += clamped
    }
    while (total < count) {
        sizes += 1
        total += 1
    }
    val widths = List(sizes.size) { index ->
        (spec.columnWidths[index] ?: defaultFrac).coerceIn(0.25f, 1.0f)
    }
    return ResolvedNiriColumns(sizes, widths)
}

internal fun niriColumnOfSlot(columnSizes: List<Int>, slotIndex: Int): Int {
    var cursor = 0
    for (c in columnSizes.indices) {
        cursor += columnSizes[c]
        if (slotIndex < cursor) return c
    }
    return (columnSizes.size - 1).coerceAtLeast(0)
}

internal fun niriColumnEndSlot(columnSizes: List<Int>, columnIndex: Int): Int {
    var cursor = 0
    for (c in 0..columnIndex.coerceAtMost(columnSizes.lastIndex)) {
        cursor += columnSizes[c]
    }
    return (cursor - 1).coerceAtLeast(0)
}

internal fun normalizeNiriState(
    spec: Layout.Niri,
    slotCount: Int,
    viewportWidth: Dp,
    gap: Dp,
): Layout.Niri {
    val clampedDefault = spec.columnWidthFraction.coerceIn(0.25f, 1.0f)
    if (slotCount <= 0) {
        return spec.copy(
            columnWidthFraction = clampedDefault,
            firstVisible = 0,
            columnSizes = emptyList(),
            columnWidths = emptyMap(),
            focusedIndex = 0,
        )
    }
    val resolved = resolveNiriColumns(slotCount, spec.copy(columnWidthFraction = clampedDefault))
    val maxFirst = niriMaxFirstVisible(resolved.widths, viewportWidth, gap)
    val validWidths = spec.columnWidths
        .filterKeys { it in resolved.sizes.indices }
        .mapValues { (_, w) -> w.coerceIn(0.25f, 1.0f) }
    val normalizedSizes = if (resolved.sizes.all { it == 1 }) emptyList() else resolved.sizes
    return spec.copy(
        columnWidthFraction = clampedDefault,
        firstVisible = spec.firstVisible.coerceIn(0, maxFirst),
        columnSizes = normalizedSizes,
        columnWidths = validWidths,
        focusedIndex = spec.focusedIndex.coerceIn(0, slotCount - 1),
    )
}

private fun niriMaxFirstVisible(widths: List<Float>, viewportWidth: Dp, gap: Dp): Int {
    if (widths.size <= 1) return 0
    val viewW = viewportWidth.value
    val gapW = gap.value
    var tailSpan = 0f
    var first = widths.lastIndex
    while (first > 0) {
        val nextW = niriColumnWidthForFraction(widths[first], viewportWidth, gap).value
        val candidate = if (tailSpan == 0f) nextW else tailSpan + gapW + nextW
        if (candidate > viewW + 0.5f && tailSpan > 0f) break
        tailSpan = candidate
        val prevW = niriColumnWidthForFraction(widths[first - 1], viewportWidth, gap).value
        if (tailSpan + gapW + prevW > viewW + 0.5f) break
        first--
    }
    return first.coerceIn(0, widths.lastIndex)
}

private fun niriScrollFirstVisibleForColumn(
    columnWidths: List<Float>,
    currentFirst: Int,
    targetColumn: Int,
    viewportWidth: Dp,
    gap: Dp,
): Int {
    if (columnWidths.isEmpty()) return 0
    val safeTarget = targetColumn.coerceIn(0, columnWidths.lastIndex)
    var first = currentFirst.coerceIn(0, columnWidths.lastIndex)
    if (safeTarget < first) return safeTarget
    val viewW = viewportWidth.value
    val gapW = gap.value
    fun span(from: Int, to: Int): Float {
        var sum = 0f
        for (c in from..to) {
            if (c > from) sum += gapW
            sum += niriColumnWidthForFraction(columnWidths[c], viewportWidth, gap).value
        }
        return sum
    }
    while (first < safeTarget && span(first, safeTarget) > viewW + 0.5f) {
        first++
    }
    return first
}

internal fun adjustNiriFocusedColumnWidth(
    spec: Layout.Niri,
    slotCount: Int,
    focusedIndex: Int,
    delta: Float,
): Layout.Niri {
    if (slotCount <= 0) {
        return spec.copy(columnWidthFraction = (spec.columnWidthFraction + delta).coerceIn(0.25f, 1.0f))
    }
    val resolved = resolveNiriColumns(slotCount, spec)
    val col = niriColumnOfSlot(resolved.sizes, focusedIndex.coerceIn(0, slotCount - 1))
    val nextWidth = (resolved.widths[col] + delta).coerceIn(0.25f, 1.0f)
    return spec.copy(
        columnWidthFraction = if (resolved.sizes.size == 1) nextWidth else spec.columnWidthFraction,
        columnWidths = spec.columnWidths + (col to nextWidth),
    )
}

internal fun setNiriFocusedColumnWidth(
    spec: Layout.Niri,
    slotCount: Int,
    focusedIndex: Int,
    fraction: Float,
): Layout.Niri {
    val clamped = fraction.coerceIn(0.25f, 1.0f)
    if (slotCount <= 0) return spec.copy(columnWidthFraction = clamped)
    val resolved = resolveNiriColumns(slotCount, spec)
    val col = niriColumnOfSlot(resolved.sizes, focusedIndex.coerceIn(0, slotCount - 1))
    return spec.copy(columnWidths = spec.columnWidths + (col to clamped))
}

internal fun cycleNiriFocusedColumnPreset(
    spec: Layout.Niri,
    slotCount: Int,
    focusedIndex: Int,
): Layout.Niri {
    val resolved = resolveNiriColumns(slotCount.coerceAtLeast(1), spec)
    val col = if (slotCount > 0) niriColumnOfSlot(resolved.sizes, focusedIndex.coerceIn(0, slotCount - 1)) else 0
    val current = resolved.widths.getOrNull(col) ?: spec.columnWidthFraction
    val nextPreset = NiriWidthPresets.firstOrNull { it > current + 0.02f } ?: NiriWidthPresets.first()
    return setNiriFocusedColumnWidth(spec, slotCount, focusedIndex, nextPreset)
}

internal fun niriConsumeIntoColumn(
    spec: Layout.Niri,
    slotCount: Int,
    focusedIndex: Int,
): Layout.Niri {
    if (slotCount < 2) return spec
    val resolved = resolveNiriColumns(slotCount, spec)
    if (resolved.sizes.size <= 1) return spec
    val col = niriColumnOfSlot(resolved.sizes, focusedIndex.coerceIn(0, slotCount - 1))
    val nextSizes = resolved.sizes.toMutableList()
    val removedCol: Int?
    if (col + 1 < nextSizes.size) {
        nextSizes[col] += 1
        nextSizes[col + 1] -= 1
        if (nextSizes[col + 1] <= 0) {
            nextSizes.removeAt(col + 1)
            removedCol = col + 1
        } else {
            removedCol = null
        }
    } else if (col > 0) {
        nextSizes[col - 1] += 1
        nextSizes[col] -= 1
        if (nextSizes[col] <= 0) {
            nextSizes.removeAt(col)
            removedCol = col
        } else {
            removedCol = null
        }
    } else {
        removedCol = null
    }
    val nextWidths = if (removedCol == null) {
        spec.columnWidths
    } else {
        buildMap {
            spec.columnWidths.forEach { (k, v) ->
                when {
                    k < removedCol -> put(k, v)
                    k > removedCol -> put(k - 1, v)
                }
            }
        }
    }
    return spec.copy(columnSizes = nextSizes, columnWidths = nextWidths)
}

internal fun niriExpelFromColumn(
    spec: Layout.Niri,
    slotCount: Int,
    colIdx: Int,
): Layout.Niri {
    if (slotCount < 2) return spec
    val resolved = resolveNiriColumns(slotCount, spec)
    if (colIdx !in resolved.sizes.indices || resolved.sizes[colIdx] <= 1) return spec
    val nextSizes = resolved.sizes.toMutableList()
    nextSizes[colIdx] -= 1
    nextSizes.add(colIdx + 1, 1)
    val nextWidths = buildMap {
        spec.columnWidths.forEach { (k, v) ->
            if (k <= colIdx) put(k, v) else put(k + 1, v)
        }
    }
    return spec.copy(columnSizes = nextSizes, columnWidths = nextWidths)
}

/** Number of columns of [spec] that fit on one screen, at least one. */
internal fun niriColumnsPerScreen(spec: Layout.Niri, viewportWidth: Dp, gap: Dp): Int {
    val fraction = spec.columnWidthFraction.coerceIn(0.2f, 1f)
    return (1f / fraction).roundToInt().coerceAtLeast(1)
}

internal fun niriColumnWidthForFraction(fraction: Float, viewportWidth: Dp, gap: Dp): Dp {
    val clamped = fraction.coerceIn(0.2f, 1f)
    if (clamped >= 0.99f) return viewportWidth.coerceAtLeast(1.dp)
    val perScreen = (1f / clamped).roundToInt().coerceAtLeast(1)
    return if (perScreen > 1 && abs(clamped * perScreen - 1f) < 0.02f) {
        ((viewportWidth - gap * (perScreen - 1)) / perScreen).coerceAtLeast(1.dp)
    } else {
        (viewportWidth * clamped - gap * (1f - clamped)).coerceAtLeast(1.dp)
    }
}

/**
 * Column width so that [niriColumnsPerScreen] columns plus their gaps equal
 * [viewportWidth]; a single-column fraction still uses [Layout.Niri.columnWidthFraction].
 */
internal fun niriColumnWidth(spec: Layout.Niri, viewportWidth: Dp, gap: Dp): Dp =
    niriColumnWidthForFraction(spec.columnWidthFraction, viewportWidth, gap)

internal fun niriRects(
    count: Int,
    spec: Layout.Niri,
    area: DpSize,
    gap: Dp,
): List<DpRect> {
    if (count <= 0) return emptyList()
    val resolved = resolveNiriColumns(count, spec)
    val colCount = resolved.sizes.size
    val colWidths = resolved.widths.map { niriColumnWidthForFraction(it, area.width, gap) }
    val origins = Array(colCount) { 0.dp }
    val focusedCol = niriColumnOfSlot(resolved.sizes, spec.focusedIndex.coerceIn(0, count - 1))
    val totalStripW = colWidths.fold(0.dp) { acc, w -> acc + w } + gap * (colCount - 1)
    val shouldCenter = spec.centerFocused == CenterFocusedColumn.Always ||
        (spec.centerFocused == CenterFocusedColumn.OnOverflow && totalStripW > area.width)

    if (shouldCenter) {
        val centerOrigin = (area.width - colWidths[focusedCol]) / 2f
        origins[focusedCol] = centerOrigin
        var x = centerOrigin + colWidths[focusedCol] + gap
        for (c in (focusedCol + 1) until colCount) {
            origins[c] = x
            x += colWidths[c] + gap
        }
        var leftX = centerOrigin
        for (c in (focusedCol - 1) downTo 0) {
            leftX -= colWidths[c] + gap
            origins[c] = leftX
        }
    } else {
        val first = spec.firstVisible.coerceIn(0, colCount - 1)
        var x = 0.dp
        for (c in first until colCount) {
            origins[c] = x
            x += colWidths[c] + gap
        }
        var leftX = 0.dp
        for (c in (first - 1) downTo 0) {
            leftX -= colWidths[c] + gap
            origins[c] = leftX
        }
    }

    val out = ArrayList<DpRect>(count)
    for (c in 0 until colCount) {
        val rows = resolved.sizes[c]
        val left = origins[c]
        val right = left + colWidths[c]
        if (rows == 1) {
            out += DpRect(left, 0.dp, right, area.height)
        } else {
            val usableH = (area.height - gap * (rows - 1)).coerceAtLeast(0.dp)
            val cellH = usableH / rows
            for (r in 0 until rows) {
                val top = (cellH + gap) * r
                val bottom = if (r == rows - 1) area.height else top + cellH
                out += DpRect(left, top, right, bottom)
            }
        }
    }
    return out
}

internal fun gridRects(
    count: Int,
    area: DpSize,
    gap: Dp,
    spec: Layout.Grid = Layout.Grid(),
): List<DpRect> {
    if (count <= 0) return emptyList()
    val columns = gridColumns(count, spec)
    val rows = gridRows(count, spec)
    if (spec.horizontalFlow) {
        val cellWidth = ((area.width - gap * (columns - 1)) / columns).coerceAtLeast(0.dp)
        val cellHeight = ((area.height - gap * (rows - 1)) / rows).coerceAtLeast(0.dp)
        val lastRowCount = count - (rows - 1) * columns
        return List(count) { index ->
            val row = index / columns
            val col = index % columns
            val top = (cellHeight + gap) * row
            val bottom = if (row == rows - 1) area.height else top + cellHeight
            val isPartialLastRow = spec.fillLastRow && row == rows - 1 && lastRowCount in 1 until columns
            if (isPartialLastRow) {
                val stretchedW = ((area.width - gap * (lastRowCount - 1)) / lastRowCount).coerceAtLeast(0.dp)
                val left = (stretchedW + gap) * col
                val right = if (col == lastRowCount - 1) area.width else left + stretchedW
                DpRect(left, top, right, bottom)
            } else {
                val left = (cellWidth + gap) * col
                val right = if (col == columns - 1) area.width else left + cellWidth
                DpRect(left, top, right, bottom)
            }
        }
    } else {
        val cellWidth = ((area.width - gap * (columns - 1)) / columns).coerceAtLeast(0.dp)
        val cellHeight = ((area.height - gap * (rows - 1)) / rows).coerceAtLeast(0.dp)
        val lastColCount = count - (columns - 1) * rows
        return List(count) { index ->
            val col = index / rows
            val row = index % rows
            val left = (cellWidth + gap) * col
            val right = if (col == columns - 1) area.width else left + cellWidth
            val isPartialLastCol = spec.fillLastRow && col == columns - 1 && lastColCount in 1 until rows
            if (isPartialLastCol) {
                val stretchedH = ((area.height - gap * (lastColCount - 1)) / lastColCount).coerceAtLeast(0.dp)
                val top = (stretchedH + gap) * row
                val bottom = if (row == lastColCount - 1) area.height else top + stretchedH
                DpRect(left, top, right, bottom)
            } else {
                val top = (cellHeight + gap) * row
                val bottom = if (row == rows - 1) area.height else top + cellHeight
                DpRect(left, top, right, bottom)
            }
        }
    }
}

private fun DpRect.toIntRect(density: Density): IntRect = with(density) {
    IntRect(left.roundToPx(), top.roundToPx(), right.roundToPx(), bottom.roundToPx())
}
