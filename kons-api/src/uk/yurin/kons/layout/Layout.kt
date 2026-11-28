package uk.yurin.kons.layout

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer
import uk.yurin.kons.applet.KonsComponentDsl
import uk.yurin.kons.keybind.KeybindActivation
import uk.yurin.kons.keybind.KeybindBindings
import uk.yurin.kons.keybind.KeybindSpec
import uk.yurin.kons.keybind.KeybindsBuilder
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.scope.ShellScope

/** Screen axis of a focus migration. */
enum class Axis { Horizontal, Vertical }

/** Cardinal navigation direction passed to [LayoutSpec.focusNeighbor]. */
enum class LayoutDirection { Left, Right, Up, Down }

/**
 * How focus travels between two slots of one layout, as the layout itself
 * describes it. [Directional.direction] is +1 for right/down and -1 for left/up.
 * [Ordered] is a jump the layout cannot express on one axis (e.g. a Grid diagonal).
 */
@Immutable
sealed interface FocusTransition {
    data object Instant : FocusTransition
    data class Directional(val axis: Axis, val direction: Int) : FocusTransition
    data class Ordered(val fromIndex: Int, val toIndex: Int) : FocusTransition
}

@Immutable
data class LayoutGeometryContext(
    val slotCount: Int,
    val viewport: DpSize,
    val gap: Dp,
)

@Immutable
data class ScrollStripProgress(
    val offsetFraction: Float,
    val visibleFraction: Float,
)

/**
 * One slotted layout defined via [layout]. Geometry is index-based and receives
 * state explicitly, without depending on any window or workspace identity.
 */
@Immutable
class LayoutSpec<S> internal constructor(
    val id: String,
    val label: String,
    val serializer: KSerializer<S>,
    val defaultState: () -> S,
    val normalize: LayoutGeometryContext.(S) -> S,
    val onFocusSlot: LayoutGeometryContext.(state: S, focusedIndex: Int) -> S,
    val insertIncomingIndex: (state: S, slotCount: Int, focusedIndex: Int?) -> Int,
    val scrollProgress: (LayoutGeometryContext.(state: S) -> ScrollStripProgress?)?,
    val respectWindowHintsInTiledSlot: Boolean,
    private val keybindBinding: (LayoutStateController<S>) -> List<KeybindSpec>,
    private val transitionBlock: (state: S, fromIndex: Int?, toIndex: Int, count: Int) -> FocusTransition,
    private val focusNeighborBlock: ((state: S, fromIndex: Int, direction: LayoutDirection, count: Int) -> Int?)?,
    private val suggestedBlock: (state: S, count: Int, area: DpSize, gap: Dp) -> List<DpRect>,
    private val planBlock: (
        state: S,
        children: List<IntrinsicMeasurable>,
        area: DpSize,
        gap: Dp,
        density: Density,
    ) -> SlotPlan,
    private val configuratorRenderer: @Composable ShellScope.(state: S, onSet: (S) -> Unit, modifier: Modifier) -> Unit,
) {
    fun bindKeybinds(controller: LayoutStateController<S>): List<KeybindSpec> = keybindBinding(controller)

    /** Describes the focus migration from [fromIndex] to [toIndex] over [count] slots. */
    fun focusTransition(state: S, fromIndex: Int?, toIndex: Int, count: Int): FocusTransition =
        transitionBlock(state, fromIndex, toIndex, count)

    /**
     * Optional layout-specific neighbor lookup for cardinal focus movement.
     * Returning null delegates to the host's geometric neighbor resolver.
     */
    fun focusNeighbor(state: S, fromIndex: Int, direction: LayoutDirection, count: Int): Int? =
        focusNeighborBlock?.invoke(state, fromIndex, direction, count)

    /** The layout's own geometry suggestion per slot, before intrinsic expansion. */
    fun suggestedSlotRects(
        state: S,
        count: Int,
        area: DpSize,
        gap: Dp,
    ): List<DpRect> = suggestedBlock(state, count, area, gap)

    /** Final placement plan for measured children. */
    fun planSlots(
        state: S,
        children: List<IntrinsicMeasurable>,
        area: DpSize,
        gap: Dp,
        density: Density,
    ): SlotPlan = planBlock(state, children, area, gap, density)

    @Composable
    fun Configurator(
        state: S,
        onSet: (S) -> Unit,
        modifier: Modifier = Modifier,
        scope: ShellScope = LocalShellScope.current,
    ) {
        scope.configuratorRenderer(state, onSet, modifier)
    }
}

@KonsComponentDsl
class LayoutBuilder<S> internal constructor(
    val id: String,
    val label: String,
    val serializer: KSerializer<S>,
    private var defaultState: () -> S,
) {
    private var normalizeBlock: LayoutGeometryContext.(S) -> S = { it }
    private var onFocusSlotBlock: LayoutGeometryContext.(S, Int) -> S = { state, _ -> state }
    private var insertIncomingBlock: (S, Int, Int?) -> Int = { _, slotCount, _ -> slotCount }
    private var scrollProgressBlock: (LayoutGeometryContext.(S) -> ScrollStripProgress?)? = null
    var respectWindowHintsInTiledSlot: Boolean = false
    private var transitionBlock: ((S, Int?, Int, Int) -> FocusTransition)? = null
    private var focusNeighborBlock: ((S, Int, LayoutDirection, Int) -> Int?)? = null
    private var suggestedBlock: ((S, Int, DpSize, Dp) -> List<DpRect>)? = null
    private var planBlock: ((S, List<IntrinsicMeasurable>, DpSize, Dp, Density) -> SlotPlan)? = null
    private var configuratorBlock: @Composable ShellScope.(S, (S) -> Unit, Modifier) -> Unit = { _, _, _ -> }
    private val keybindBindings = KeybindBindings<LayoutStateController<S>>(
        if (id.startsWith("layout.")) id else "layout.$id",
        KeybindActivation.ActiveLayout,
    )

    fun defaultState(provider: () -> S) {
        defaultState = provider
    }

    fun normalize(block: LayoutGeometryContext.(state: S) -> S) {
        normalizeBlock = block
    }

    fun onFocusSlot(block: LayoutGeometryContext.(state: S, focusedIndex: Int) -> S) {
        onFocusSlotBlock = block
    }

    fun insertIncomingIndex(block: (state: S, slotCount: Int, focusedIndex: Int?) -> Int) {
        insertIncomingBlock = block
    }

    fun scrollProgress(block: LayoutGeometryContext.(state: S) -> ScrollStripProgress?) {
        scrollProgressBlock = block
    }

    fun focusTransition(block: (state: S, fromIndex: Int?, toIndex: Int, count: Int) -> FocusTransition) {
        transitionBlock = block
    }

    /** Optional override for cardinal focus navigation (useful for overlapping layouts like Monocle). */
    fun focusNeighbor(block: (state: S, fromIndex: Int, direction: LayoutDirection, count: Int) -> Int?) {
        focusNeighborBlock = block
    }

    fun suggestedSlotRects(block: (state: S, count: Int, area: DpSize, gap: Dp) -> List<DpRect>) {
        suggestedBlock = block
    }

    fun planSlots(
        block: (
            state: S,
            children: List<IntrinsicMeasurable>,
            area: DpSize,
            gap: Dp,
            density: Density,
        ) -> SlotPlan,
    ) {
        planBlock = block
    }

    fun configurator(block: @Composable ShellScope.(state: S, onSet: (S) -> Unit, modifier: Modifier) -> Unit) {
        configuratorBlock = block
    }

    fun keybinds(group: String = "Layouts", block: KeybindsBuilder.(LayoutStateController<S>) -> Unit) {
        keybindBindings.add(group, block)
    }

    internal fun build(): LayoutSpec<S> {
        require(id.isNotBlank()) { "Layout id must not be blank" }
        val transition = requireNotNull(transitionBlock) { "Layout '$id' must declare focusTransition { ... }" }
        val suggested = requireNotNull(suggestedBlock) { "Layout '$id' must declare suggestedSlotRects { ... }" }
        val plan = requireNotNull(planBlock) { "Layout '$id' must declare planSlots { ... }" }
        return LayoutSpec(
            id = id,
            label = label,
            serializer = serializer,
            defaultState = defaultState,
            normalize = normalizeBlock,
            onFocusSlot = onFocusSlotBlock,
            insertIncomingIndex = insertIncomingBlock,
            scrollProgress = scrollProgressBlock,
            respectWindowHintsInTiledSlot = respectWindowHintsInTiledSlot,
            keybindBinding = keybindBindings.build(),
            transitionBlock = transition,
            focusNeighborBlock = focusNeighborBlock,
            suggestedBlock = suggested,
            planBlock = plan,
            configuratorRenderer = configuratorBlock,
        )
    }
}

fun <S> layout(
    id: String,
    label: String,
    serializer: KSerializer<S>,
    defaultState: () -> S,
    block: LayoutBuilder<S>.() -> Unit,
): LayoutSpec<S> = LayoutBuilder(id, label, serializer, defaultState).apply(block).build()

inline fun <reified S> layout(
    id: String,
    label: String,
    noinline defaultState: () -> S,
    noinline block: LayoutBuilder<S>.() -> Unit,
): LayoutSpec<S> = layout(id, label, serializer<S>(), defaultState, block)

data class SlotDeficit(val index: Int, val required: IntSize, val available: IntSize)

sealed interface SlotPlan {
    data class Ready(val rects: List<IntRect>) : SlotPlan
    data class Rejected(val deficits: List<SlotDeficit>, val reason: String) : SlotPlan
}

class LayoutConstraintException(message: String) : IllegalArgumentException(message)
