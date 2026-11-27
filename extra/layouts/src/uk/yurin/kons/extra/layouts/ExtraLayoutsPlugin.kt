package uk.yurin.kons.extra.layouts

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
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
import uk.yurin.kons.layout.FocusTransition
import uk.yurin.kons.layout.LayoutSpec
import uk.yurin.kons.layout.SlotDeficit
import uk.yurin.kons.layout.SlotPlan
import uk.yurin.kons.layout.layout
import uk.yurin.kons.plugin.KONS_PLUGIN_API_VERSION
import uk.yurin.kons.plugin.KonsPlugin
import uk.yurin.kons.plugin.PluginContext
import uk.yurin.kons.plugin.PluginContributionsBuilder
import uk.yurin.kons.plugin.PluginMetadata

@Immutable
@Serializable
data class MonocleState(val insetDp: Int = 0) {
    fun normalized(): MonocleState = copy(insetDp = insetDp.coerceIn(0, 32))
}

@Immutable
@Serializable
data class CenteredMasterState(val centerRatio: Float = 0.5f) {
    fun normalized(): CenteredMasterState = copy(centerRatio = centerRatio.coerceIn(0.35f, 0.70f))
}

val MonocleLayoutSpec: LayoutSpec<MonocleState> = layout(
    id = "extra.monocle",
    label = "Monocle",
    serializer = MonocleState.serializer(),
    defaultState = { MonocleState() },
) {
    normalize { state -> state.normalized() }

    focusTransition { _, fromIndex, toIndex, count ->
        if (fromIndex == null || fromIndex == toIndex || fromIndex !in 0 until count || toIndex !in 0 until count) {
            FocusTransition.Instant
        } else {
            FocusTransition.Ordered(fromIndex, toIndex)
        }
    }

    suggestedSlotRects { state, count, area, _ ->
        monocleRects(count, state.normalized(), area)
    }

    planSlots { state, children, area, _, density ->
        planFromSuggested(
            label = "Monocle",
            children = children,
            rects = monocleRects(children.size, state.normalized(), area),
            area = area,
            density = density,
        )
    }

    configurator { state, onSet, modifier ->
        val current = state.normalized()
        Row(
            modifier,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Inset ${current.insetDp}dp",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Slider(
                value = current.insetDp.toFloat(),
                onValueChange = { onSet(MonocleState(it.roundToInt()).normalized()) },
                valueRange = 0f..32f,
                modifier = Modifier
                    .width(110.dp)
                    .semantics { contentDescription = "Monocle inset" },
            )
        }
    }

    keybinds { controller ->
        action(
            id = "inset.decrease",
            label = "Decrease monocle inset",
            defaultChords = modChords(BindingKey.Minus),
        ) {
            controller.transformState { it.copy(insetDp = it.insetDp - 4).normalized() }
        }
        action(
            id = "inset.increase",
            label = "Increase monocle inset",
            defaultChords = modChords(BindingKey.Equals),
        ) {
            controller.transformState { it.copy(insetDp = it.insetDp + 4).normalized() }
        }
    }
}

val CenteredMasterLayoutSpec: LayoutSpec<CenteredMasterState> = layout(
    id = "extra.centered-master",
    label = "Centered",
    serializer = CenteredMasterState.serializer(),
    defaultState = { CenteredMasterState() },
) {
    normalize { state -> state.normalized() }

    focusTransition { _, fromIndex, toIndex, count ->
        if (fromIndex == null || fromIndex == toIndex || fromIndex !in 0 until count || toIndex !in 0 until count) {
            FocusTransition.Instant
        } else if (fromIndex == 0 || toIndex == 0) {
            FocusTransition.Directional(Axis.Horizontal, if (toIndex == 0) -1 else 1)
        } else {
            val fromLeft = fromIndex % 2 == 1
            val toLeft = toIndex % 2 == 1
            if (fromLeft == toLeft) {
                FocusTransition.Directional(Axis.Vertical, if (toIndex > fromIndex) 1 else -1)
            } else {
                FocusTransition.Directional(Axis.Horizontal, if (toLeft) -1 else 1)
            }
        }
    }

    suggestedSlotRects { state, count, area, gap ->
        centeredMasterRects(count, state.normalized(), area, gap)
    }

    planSlots { state, children, area, gap, density ->
        planFromSuggested(
            label = "Centered",
            children = children,
            rects = centeredMasterRects(children.size, state.normalized(), area, gap),
            area = area,
            density = density,
        )
    }

    configurator { state, onSet, modifier ->
        val current = state.normalized()
        Row(
            modifier,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "${(current.centerRatio * 100f).roundToInt()}%",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Slider(
                value = current.centerRatio,
                onValueChange = { onSet(CenteredMasterState(it).normalized()) },
                valueRange = 0.35f..0.70f,
                modifier = Modifier
                    .width(120.dp)
                    .semantics { contentDescription = "Center column ratio" },
            )
        }
    }

    keybinds { controller ->
        action(
            id = "shrink",
            label = "Shrink center pane",
            defaultChords = modChords(BindingKey.Minus),
        ) {
            controller.transformState { it.copy(centerRatio = it.centerRatio - 0.05f).normalized() }
        }
        action(
            id = "grow",
            label = "Grow center pane",
            defaultChords = modChords(BindingKey.Equals),
        ) {
            controller.transformState { it.copy(centerRatio = it.centerRatio + 0.05f).normalized() }
        }
    }
}

fun monocleRects(count: Int, state: MonocleState, area: DpSize): List<DpRect> {
    if (count <= 0) return emptyList()
    val inset = state.insetDp.dp.coerceAtMost(minOf(area.width, area.height) / 4f)
    val rect = DpRect(inset, inset, (area.width - inset).coerceAtLeast(inset + 1.dp), (area.height - inset).coerceAtLeast(inset + 1.dp))
    return List(count) { rect }
}

fun centeredMasterRects(
    count: Int,
    state: CenteredMasterState,
    area: DpSize,
    gap: Dp,
): List<DpRect> {
    if (count <= 0) return emptyList()
    if (count == 1) return listOf(DpRect(0.dp, 0.dp, area.width, area.height))
    val ratio = state.centerRatio.coerceIn(0.35f, 0.70f)
    if (count == 2) {
        val usable = (area.width - gap).coerceAtLeast(0.dp)
        val masterWidth = usable * ratio
        return listOf(
            DpRect(0.dp, 0.dp, masterWidth, area.height),
            DpRect(masterWidth + gap, 0.dp, area.width, area.height),
        )
    }

    val usableWidth = (area.width - gap * 2).coerceAtLeast(0.dp)
    val centerWidth = usableWidth * ratio
    val sideWidth = ((usableWidth - centerWidth) / 2f).coerceAtLeast(1.dp)
    val centerLeft = sideWidth + gap
    val rightLeft = centerLeft + centerWidth + gap

    val leftIndices = (1 until count).filter { it % 2 == 1 }
    val rightIndices = (1 until count).filter { it % 2 == 0 }

    val result = arrayOfNulls<DpRect>(count)
    result[0] = DpRect(centerLeft, 0.dp, centerLeft + centerWidth, area.height)

    fun placeColumn(indices: List<Int>, left: Dp, right: Dp) {
        if (indices.isEmpty()) return
        val usableHeight = (area.height - gap * (indices.size - 1)).coerceAtLeast(0.dp)
        val cellHeight = usableHeight / indices.size
        indices.forEachIndexed { row, slotIndex ->
            val top = (cellHeight + gap) * row
            val bottom = if (row == indices.lastIndex) area.height else top + cellHeight
            result[slotIndex] = DpRect(left, top, right, bottom)
        }
    }

    placeColumn(leftIndices, 0.dp, sideWidth)
    placeColumn(rightIndices, rightLeft, area.width)
    return result.map { requireNotNull(it) }
}

private fun planFromSuggested(
    label: String,
    children: List<IntrinsicMeasurable>,
    rects: List<DpRect>,
    area: DpSize,
    density: Density,
): SlotPlan = with(density) {
    if (children.isEmpty()) return SlotPlan.Ready(emptyList())
    val areaPx = IntSize(area.width.roundToPx(), area.height.roundToPx())
    if (areaPx.width <= 0 || areaPx.height <= 0) {
        return SlotPlan.Rejected(
            children.indices.map { SlotDeficit(it, IntSize(1, 1), areaPx) },
            "Layout area must be positive",
        )
    }
    val intRects = rects.map {
        IntRect(it.left.roundToPx(), it.top.roundToPx(), it.right.roundToPx(), it.bottom.roundToPx())
    }
    val deficits = intRects.mapIndexedNotNull { index, cell ->
        val available = IntSize(cell.width, cell.height)
        val invalid = available.width <= 0 || available.height <= 0 ||
            cell.left < 0 || cell.top < 0 || cell.right > areaPx.width || cell.bottom > areaPx.height
        if (invalid) SlotDeficit(index, IntSize(1, 1), available) else null
    }
    if (deficits.isNotEmpty()) SlotPlan.Rejected(deficits, "$label slot cannot fit viewport")
    else SlotPlan.Ready(intRects)
}

class ExtraLayoutsPlugin : KonsPlugin {
    override val metadata: PluginMetadata = PluginMetadata(
        id = "uk.yurin.kons.extra.layouts",
        name = "Extra Layouts",
        version = "1.0.0",
        description = "Adds Monocle and Centered Master tiling layouts.",
        author = "Kons Extra",
        apiVersion = KONS_PLUGIN_API_VERSION,
    )

    override fun PluginContributionsBuilder.register(context: PluginContext) {
        layout(MonocleLayoutSpec)
        layout(CenteredMasterLayoutSpec)
    }
}
