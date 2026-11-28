package uk.yurin.kons.extra.layouts

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedToggleButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import uk.yurin.kons.layout.LayoutDirection
import uk.yurin.kons.layout.LayoutSpec
import uk.yurin.kons.layout.ScrollStripProgress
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
data class MonocleState(
    val insetDp: Int = 0,
    val deckPeek: Boolean = false,
    val focusedIndex: Int = 0,
) {
    fun normalized(slotCount: Int = 0): MonocleState = copy(
        insetDp = insetDp.coerceIn(0, 32),
        focusedIndex = if (slotCount > 0) focusedIndex.coerceIn(0, slotCount - 1) else 0,
    )
}

@Serializable
enum class SideBalance(val label: String) {
    Alternating("Alternate"),
    LeftFirst("Left first");

    fun next(): SideBalance = entries[(ordinal + 1) % entries.size]
}

@Immutable
@Serializable
data class CenteredMasterState(
    val centerRatio: Float = 0.5f,
    val centerCount: Int = 1,
    val alwaysCenter: Boolean = false,
    val sideBalance: SideBalance = SideBalance.Alternating,
) {
    fun normalized(): CenteredMasterState = copy(
        centerRatio = centerRatio.coerceIn(0.30f, 0.75f),
        centerCount = centerCount.coerceIn(1, 3),
    )
}

val MonocleLayoutSpec: LayoutSpec<MonocleState> = layout(
    id = "extra.monocle",
    label = "Monocle",
    serializer = MonocleState.serializer(),
    defaultState = { MonocleState() },
) {
    normalize { state -> state.normalized(slotCount) }

    onFocusSlot { state, focusedIndex ->
        state.copy(focusedIndex = focusedIndex).normalized(slotCount)
    }

    focusNeighbor { _, fromIndex, direction, count ->
        if (count <= 1) return@focusNeighbor null
        when (direction) {
            LayoutDirection.Left, LayoutDirection.Up -> (fromIndex - 1).mod(count)
            LayoutDirection.Right, LayoutDirection.Down -> (fromIndex + 1).mod(count)
        }
    }

    scrollProgress { state ->
        if (slotCount <= 1) return@scrollProgress null
        val safeFocus = state.focusedIndex.coerceIn(0, slotCount - 1)
        ScrollStripProgress(
            offsetFraction = safeFocus.toFloat() / slotCount,
            visibleFraction = 1f / slotCount,
        )
    }

    focusTransition { _, fromIndex, toIndex, count ->
        if (fromIndex == null || fromIndex == toIndex || fromIndex !in 0 until count || toIndex !in 0 until count) {
            FocusTransition.Instant
        } else {
            FocusTransition.Ordered(fromIndex, toIndex)
        }
    }

    suggestedSlotRects { state, count, area, _ ->
        monocleRects(count, state.normalized(count), area)
    }

    planSlots { state, children, area, _, density ->
        planFromSuggested(
            label = "Monocle",
            children = children,
            rects = monocleRects(children.size, state.normalized(children.size), area),
            area = area,
            density = density,
        )
    }

    configurator { state, onSet, modifier ->
        val count = wm.activeSlotCount
        val current = state.normalized(count)
        Row(
            modifier,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (count > 1) {
                TextButton(onClick = { wm.focusSlot((current.focusedIndex - 1).mod(count)) }) {
                    Text("Prev")
                }
                Text(
                    "${current.focusedIndex + 1}/$count",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                TextButton(onClick = { wm.focusSlot((current.focusedIndex + 1).mod(count)) }) {
                    Text("Next")
                }
            }
            @OptIn(ExperimentalMaterial3ExpressiveApi::class)
            OutlinedToggleButton(
                checked = current.deckPeek,
                onCheckedChange = { onSet(current.copy(deckPeek = it)) },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                modifier = Modifier.height(36.dp),
            ) {
                Text("Deck peek", style = MaterialTheme.typography.labelSmall)
            }
            Text(
                "${current.insetDp}dp",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Slider(
                value = current.insetDp.toFloat(),
                onValueChange = { onSet(current.copy(insetDp = it.roundToInt()).normalized(count)) },
                valueRange = 0f..32f,
                modifier = Modifier
                    .width(96.dp)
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
            controller.transformState { it.copy(insetDp = it.insetDp - 4).normalized(wm.activeSlotCount) }
        }
        action(
            id = "inset.increase",
            label = "Increase monocle inset",
            defaultChords = modChords(BindingKey.Equals),
        ) {
            controller.transformState { it.copy(insetDp = it.insetDp + 4).normalized(wm.activeSlotCount) }
        }
        action(
            id = "stack.prev",
            label = "Focus previous stacked window",
            defaultChords = modChords(BindingKey.LeftBracket),
        ) {
            val count = wm.activeSlotCount
            val focused = wm.focusedSlotIndex ?: 0
            if (count > 1) wm.focusSlot((focused - 1).mod(count))
        }
        action(
            id = "stack.next",
            label = "Focus next stacked window",
            defaultChords = modChords(BindingKey.RightBracket),
        ) {
            val count = wm.activeSlotCount
            val focused = wm.focusedSlotIndex ?: 0
            if (count > 1) wm.focusSlot((focused + 1).mod(count))
        }
        action(
            id = "deck.toggle",
            label = "Toggle monocle deck peek",
            defaultChords = modChords(BindingKey.Backslash),
        ) {
            controller.transformState { it.copy(deckPeek = !it.deckPeek) }
        }
        action(
            id = "reset",
            label = "Reset monocle layout",
            defaultChords = modChords(BindingKey.Zero),
        ) {
            controller.updateState(MonocleState())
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

    focusTransition { state, fromIndex, toIndex, count ->
        if (fromIndex == null || fromIndex == toIndex || fromIndex !in 0 until count || toIndex !in 0 until count) {
            FocusTransition.Instant
        } else {
            val centerSlots = state.normalized().centerCount.coerceIn(1, count)
            val fromCenter = fromIndex < centerSlots
            val toCenter = toIndex < centerSlots
            when {
                fromCenter && toCenter -> FocusTransition.Directional(Axis.Vertical, if (toIndex > fromIndex) 1 else -1)
                fromCenter || toCenter -> {
                    val other = if (fromCenter) toIndex else fromIndex
                    val otherOnLeft = isCenteredSideLeft(other - centerSlots, count - centerSlots, state.sideBalance)
                    val dir = if (fromCenter) (if (otherOnLeft) -1 else 1) else (if (otherOnLeft) 1 else -1)
                    FocusTransition.Directional(Axis.Horizontal, dir)
                }
                else -> {
                    val fromLeft = isCenteredSideLeft(fromIndex - centerSlots, count - centerSlots, state.sideBalance)
                    val toLeft = isCenteredSideLeft(toIndex - centerSlots, count - centerSlots, state.sideBalance)
                    if (fromLeft == toLeft) {
                        FocusTransition.Directional(Axis.Vertical, if (toIndex > fromIndex) 1 else -1)
                    } else {
                        FocusTransition.Directional(Axis.Horizontal, if (toLeft) -1 else 1)
                    }
                }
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
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "${(current.centerRatio * 100f).roundToInt()}%",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Slider(
                value = current.centerRatio,
                onValueChange = { onSet(current.copy(centerRatio = it).normalized()) },
                valueRange = 0.30f..0.75f,
                modifier = Modifier
                    .width(100.dp)
                    .semantics { contentDescription = "Center column ratio" },
            )
            TextButton(
                onClick = { onSet(current.copy(centerCount = (current.centerCount - 1).coerceIn(1, 3))) },
                enabled = current.centerCount > 1,
            ) { Text("-") }
            Text("${current.centerCount}", style = MaterialTheme.typography.labelMedium)
            TextButton(
                onClick = { onSet(current.copy(centerCount = (current.centerCount + 1).coerceIn(1, 3))) },
                enabled = current.centerCount < 3,
            ) { Text("+") }
            @OptIn(ExperimentalMaterial3ExpressiveApi::class)
            OutlinedToggleButton(
                checked = current.alwaysCenter,
                onCheckedChange = { onSet(current.copy(alwaysCenter = it)) },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                modifier = Modifier.height(36.dp),
            ) {
                Text("Always center", style = MaterialTheme.typography.labelSmall)
            }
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
        action(
            id = "center.dec",
            label = "Decrease center pane count",
            defaultChords = modChords(BindingKey.LeftBracket),
        ) {
            controller.transformState { it.copy(centerCount = it.centerCount - 1).normalized() }
        }
        action(
            id = "center.inc",
            label = "Increase center pane count",
            defaultChords = modChords(BindingKey.RightBracket),
        ) {
            controller.transformState { it.copy(centerCount = it.centerCount + 1).normalized() }
        }
        action(
            id = "always_center.toggle",
            label = "Toggle always-centered master",
            defaultChords = modChords(BindingKey.Backslash),
        ) {
            controller.transformState { it.copy(alwaysCenter = !it.alwaysCenter) }
        }
        action(
            id = "promote",
            label = "Promote focused window to center",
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
            id = "reset",
            label = "Reset centered master defaults",
            defaultChords = modChords(BindingKey.Zero),
        ) {
            controller.updateState(CenteredMasterState())
        }
    }
}

fun monocleRects(count: Int, state: MonocleState, area: DpSize): List<DpRect> {
    if (count <= 0) return emptyList()
    val inset = state.insetDp.dp.coerceAtMost(minOf(area.width, area.height) / 4f)
    if (!state.deckPeek || count == 1) {
        val rect = DpRect(
            inset,
            inset,
            (area.width - inset).coerceAtLeast(inset + 1.dp),
            (area.height - inset).coerceAtLeast(inset + 1.dp),
        )
        return List(count) { rect }
    }
    val peekStep = 6.dp
    val maxSteps = (count - 1).coerceAtMost(4)
    val totalPeek = (peekStep * maxSteps).coerceAtMost(minOf(area.width, area.height) / 6f)
    val focused = state.focusedIndex.coerceIn(0, count - 1)
    return List(count) { index ->
        val depth = if (index == focused) 0 else ((index - focused).mod(count)).coerceAtMost(maxSteps)
        val delta = if (maxSteps > 0) totalPeek * (depth.toFloat() / maxSteps) else 0.dp
        val left = inset + delta
        val top = inset + delta
        val right = (area.width - inset - (totalPeek - delta)).coerceAtLeast(left + 1.dp)
        val bottom = (area.height - inset - (totalPeek - delta)).coerceAtLeast(top + 1.dp)
        DpRect(left, top, right, bottom)
    }
}

private fun isCenteredSideLeft(sideOrder: Int, totalSide: Int, balance: SideBalance): Boolean = when (balance) {
    SideBalance.Alternating -> sideOrder % 2 == 0
    SideBalance.LeftFirst -> sideOrder < (totalSide + 1) / 2
}

fun centeredMasterRects(
    count: Int,
    state: CenteredMasterState,
    area: DpSize,
    gap: Dp,
): List<DpRect> {
    if (count <= 0) return emptyList()
    val normalized = state.normalized()
    val ratio = normalized.centerRatio
    val centerSlots = normalized.centerCount.coerceIn(1, count)
    val sideCount = count - centerSlots

    fun stackColumn(indices: List<Int>, left: Dp, right: Dp, out: Array<DpRect?>) {
        if (indices.isEmpty()) return
        val usableHeight = (area.height - gap * (indices.size - 1)).coerceAtLeast(0.dp)
        val cellHeight = usableHeight / indices.size
        indices.forEachIndexed { row, slotIndex ->
            val top = (cellHeight + gap) * row
            val bottom = if (row == indices.lastIndex) area.height else top + cellHeight
            out[slotIndex] = DpRect(left, top, right, bottom)
        }
    }

    val result = arrayOfNulls<DpRect>(count)
    val centerIndices = (0 until centerSlots).toList()

    if (sideCount == 0) {
        if (normalized.alwaysCenter) {
            val centerWidth = (area.width * ratio).coerceAtLeast(1.dp)
            val left = ((area.width - centerWidth) / 2f).coerceAtLeast(0.dp)
            stackColumn(centerIndices, left, left + centerWidth, result)
        } else {
            stackColumn(centerIndices, 0.dp, area.width, result)
        }
        return result.map { requireNotNull(it) }
    }

    if (sideCount == 1 && !normalized.alwaysCenter) {
        val usable = (area.width - gap).coerceAtLeast(0.dp)
        val masterWidth = usable * ratio
        stackColumn(centerIndices, 0.dp, masterWidth, result)
        result[centerSlots] = DpRect(masterWidth + gap, 0.dp, area.width, area.height)
        return result.map { requireNotNull(it) }
    }

    val usableWidth = (area.width - gap * 2).coerceAtLeast(0.dp)
    val centerWidth = usableWidth * ratio
    val sideWidth = ((usableWidth - centerWidth) / 2f).coerceAtLeast(1.dp)
    val centerLeft = sideWidth + gap
    val rightLeft = centerLeft + centerWidth + gap

    val leftIndices = ArrayList<Int>()
    val rightIndices = ArrayList<Int>()
    for (slotIndex in centerSlots until count) {
        val sideOrder = slotIndex - centerSlots
        if (isCenteredSideLeft(sideOrder, sideCount, normalized.sideBalance)) {
            leftIndices += slotIndex
        } else {
            rightIndices += slotIndex
        }
    }

    stackColumn(centerIndices, centerLeft, centerLeft + centerWidth, result)
    stackColumn(leftIndices, 0.dp, sideWidth, result)
    stackColumn(rightIndices, rightLeft, area.width, result)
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
        version = "1.1.0",
        description = "Adds full-featured Monocle (with deck peek & stack navigation) and Centered Master tiling layouts.",
        author = "Kons Extra",
        apiVersion = KONS_PLUGIN_API_VERSION,
    )

    override fun PluginContributionsBuilder.register(context: PluginContext) {
        layout(MonocleLayoutSpec)
        layout(CenteredMasterLayoutSpec)
    }
}
