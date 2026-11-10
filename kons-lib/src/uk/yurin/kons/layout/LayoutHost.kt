package uk.yurin.kons.layout

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.LayoutScopeMarker
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize

/** Renders arbitrary slot content with this layout and [state]. */
@Composable
fun <S> LayoutSpec<S>.Content(
    state: S,
    gap: Dp,
    modifier: Modifier = Modifier,
    content: @Composable LayoutScope.() -> Unit,
) {
    val policy = remember(this, state, gap) {
        WorkspaceMeasurePolicy(this, state, gap)
    }
    SlotLayout(modifier, policy, content)
}

/**
 * Typed marker for the slot scope. A layout knows nothing about windows: it
 * arranges whatever `slot { ... }` children the caller emits, in order.
 */
@LayoutScopeMarker
@Immutable
interface LayoutScope {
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

@Composable
fun SlotLayout(
    modifier: Modifier,
    measurePolicy: MeasurePolicy,
    content: @Composable LayoutScope.() -> Unit,
) {
    androidx.compose.ui.layout.Layout(
        modifier = modifier,
        content = { LayoutScopeImpl.content() },
        measurePolicy = measurePolicy,
    )
}

internal class WorkspaceMeasurePolicy<S>(
    private val spec: LayoutSpec<S>,
    private val state: S,
    private val gap: Dp,
) : MeasurePolicy {
    override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
        if (!constraints.hasBoundedWidth || !constraints.hasBoundedHeight) boundedRequired()
        val area = DpSize(constraints.maxWidth.toDp(), constraints.maxHeight.toDp())
        val plan = spec.planSlots(state, measurables, area, gap, this)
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

    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int =
        boundedRequired()

    override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int =
        boundedRequired()

    override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int =
        boundedRequired()

    override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int =
        boundedRequired()

    private fun boundedRequired(): Nothing =
        throw LayoutConstraintException("Workspace layouts require bounded constraints")
}
