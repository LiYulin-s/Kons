package uk.yurin.kons.layout

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import kotlinx.coroutines.CancellationException
import uk.yurin.kons.keybind.KeybindSpec
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.scope.ShellScope

/**
 * Type-safe binding of any [LayoutSpec] (built-in or plugin-provided) to its current state [S].
 */
@Immutable
data class ActiveLayout<S>(
    val spec: LayoutSpec<S>,
    val state: S,
) {
    val id: String get() = spec.id
    val label: String get() = spec.label
    val respectWindowHintsInTiledSlot: Boolean get() = spec.respectWindowHintsInTiledSlot

    fun normalized(context: LayoutGeometryContext): ActiveLayout<S> {
        val next = spec.normalize(context, state)
        return if (next == state) this else ActiveLayout(spec, next)
    }

    fun onFocusSlot(context: LayoutGeometryContext, focusedIndex: Int): ActiveLayout<S> {
        val next = spec.onFocusSlot(context, state, focusedIndex)
        return if (next == state) this else ActiveLayout(spec, next)
    }

    fun insertIncomingIndex(slotCount: Int, focusedIndex: Int?): Int =
        spec.insertIncomingIndex(state, slotCount, focusedIndex)

    fun scrollProgress(context: LayoutGeometryContext): ScrollStripProgress? =
        spec.scrollProgress?.invoke(context, state)

    fun focusTransition(fromIndex: Int?, toIndex: Int, count: Int): FocusTransition =
        spec.focusTransition(state, fromIndex, toIndex, count)

    fun focusNeighbor(fromIndex: Int, direction: LayoutDirection, count: Int): Int? =
        spec.focusNeighbor(state, fromIndex, direction, count)

    fun suggestedSlotRects(count: Int, area: DpSize, gap: Dp): List<DpRect> =
        spec.suggestedSlotRects(state, count, area, gap)

    fun planSlots(
        children: List<IntrinsicMeasurable>,
        area: DpSize,
        gap: Dp,
        density: Density,
    ): SlotPlan = spec.planSlots(state, children, area, gap, density)

    @Composable
    fun Configurator(
        onSet: (ActiveLayout<*>) -> Unit,
        modifier: Modifier = Modifier,
        scope: ShellScope = LocalShellScope.current,
    ) {
        spec.Configurator(
            state = state,
            onSet = { next -> onSet(ActiveLayout(spec, next)) },
            modifier = modifier,
            scope = scope,
        )
    }

    @Composable
    fun Content(
        gap: Dp,
        modifier: Modifier = Modifier,
        content: @Composable LayoutScope.() -> Unit,
    ) {
        spec.Content(state, gap, modifier, content)
    }
}

/** Creates a default [ActiveLayout] instance for any [LayoutSpec]. */
fun <S> LayoutSpec<S>.createDefaultActiveLayout(): ActiveLayout<S> =
    ActiveLayout(this, defaultState())

/**
 * Binds [LayoutSpec.bindKeybinds] to a generic active-layout accessor, throwing
 * [CancellationException] if the target workspace or layout changes before mutation.
 */
@Suppress("UNCHECKED_CAST")
fun <S> LayoutSpec<S>.bindActiveLayoutKeybinds(
    readTarget: () -> ActiveLayout<*>,
    writeTarget: (ActiveLayout<*>) -> Unit,
): List<KeybindSpec> {
    val controller = object : LayoutStateController<S> {
        override val state: S
            get() {
                val active = readTarget()
                if (active.id != id) throw CancellationException("Layout command target is no longer active")
                return active.state as S
            }

        override fun updateState(next: S) {
            val active = readTarget()
            if (active.id != id) throw CancellationException("Layout command target is no longer active")
            writeTarget(ActiveLayout(this@bindActiveLayoutKeybinds, next))
        }
    }
    return bindKeybinds(controller)
}

/**
 * Reactive registry of built-in and dynamic plugin [LayoutSpec] definitions.
 */
@Stable
class LayoutRegistry(builtIn: List<LayoutSpec<*>>) {
    init {
        require(builtIn.isNotEmpty()) { "At least one built-in layout is required" }
        val ids = HashSet<String>()
        builtIn.forEach { spec ->
            require(ids.add(spec.id)) { "Duplicate layout id '${spec.id}'" }
        }
    }

    val builtInLayouts: List<LayoutSpec<*>> = builtIn.toList()
    private val builtInIds: Set<String> = builtInLayouts.mapTo(HashSet()) { it.id }

    private var dynamicSpecs by mutableStateOf<List<LayoutSpec<*>>>(emptyList())

    private val allLayouts = derivedStateOf(structuralEqualityPolicy()) {
        builtInLayouts + dynamicSpecs
    }

    val layouts: List<LayoutSpec<*>> get() = allLayouts.value
    val defaultLayoutSpec: LayoutSpec<*> get() = builtInLayouts.first()

    fun setDynamicLayouts(specs: List<LayoutSpec<*>>) {
        val seen = HashSet<String>(builtInIds)
        val accepted = ArrayList<LayoutSpec<*>>(specs.size)
        for (spec in specs) {
            require(seen.add(spec.id)) { "Duplicate layout id '${spec.id}'" }
            accepted += spec
        }
        dynamicSpecs = accepted
    }

    fun find(id: String): LayoutSpec<*>? = layouts.firstOrNull { it.id == id }

    fun contains(id: String): Boolean = find(id) != null

    fun createDefault(id: String): ActiveLayout<*> =
        (find(id) ?: defaultLayoutSpec).createDefaultActiveLayout()

    fun nextId(currentId: String, step: Int): String {
        val list = layouts
        val index = list.indexOfFirst { it.id == currentId }.takeIf { it >= 0 } ?: 0
        return list[(index + step).mod(list.size)].id
    }
}
