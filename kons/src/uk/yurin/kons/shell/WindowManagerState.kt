package uk.yurin.kons.shell

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import uk.yurin.kons.window.WindowId

@JvmInline
internal value class WorkspaceId(val value: Int)

/** Identity of one applet instance inside a layout slot; 0 is the singleton, launcher launches count up. */
@JvmInline
internal value class AppletInstanceId(val value: Long)

/**
 * What occupies one layout slot: a mapped window or an applet. Slots share one ordered list, so an
 * applet takes part in tiling exactly like a window.
 */
internal sealed interface WorkspaceSlot {
    data class Window(val id: WindowId) : WorkspaceSlot

    data class Applet(
        val kind: AppletKind,
        val instance: AppletInstanceId = AppletInstanceId(0),
    ) : WorkspaceSlot

    /**
     * The launcher is not an applet: it is a fixed shell surface raised by keybinding into a
     * layout slot, replaced in place by the window it starts.
     */
    data class Launcher(val instance: AppletInstanceId = AppletInstanceId(0)) : WorkspaceSlot
}

/**
 * One workspace owns its layout parameters and Float positions. Moving a
 * window between workspaces changes membership only; it never carries the
 * source layout state into the target.
 */
@Immutable
internal data class Workspace(
    val id: WorkspaceId,
    val name: String,
    val slots: List<WorkspaceSlot>,
    val layout: Layout = Layout.MainSub(),
    val floatRects: Map<WindowId, DpRect> = emptyMap(),
) {
    val windows: List<WindowId> get() = slots.mapNotNull { (it as? WorkspaceSlot.Window)?.id }
}

internal const val MaxWorkspaces = 6

@Immutable
internal data class WorkspaceArrangement(
    val workspaces: List<Workspace>,
    val activeWorkspaceId: WorkspaceId,
    val minimized: Set<WindowId>,
    val maximizedWindow: WindowId?,
    val fullscreenWindow: WindowId?,
    val windowGap: Dp = 8.dp,
)

private data class FloatGesture(val id: WindowId, val rect: DpRect)

internal enum class Direction { Left, Right, Up, Down }

/** Keyboard move step for Float windows. */
internal val FloatKeyboardStep = 64.dp

/**
 * Picks the slot nearest to [from] in [direction]. Only slots whose centre lies
 * strictly in that direction qualify; slots that overlap [from] on the
 * orthogonal axis beat those that do not, then the shortest primary distance
 * wins, then the smallest orthogonal centre offset, then the lower index.
 */
internal fun directionalNeighborIndex(rects: List<DpRect>, from: Int, direction: Direction): Int? {
    val origin = rects.getOrNull(from) ?: return null
    val ox = (origin.left.value + origin.right.value) / 2f
    val oy = (origin.top.value + origin.bottom.value) / 2f
    val horizontal = direction == Direction.Left || direction == Direction.Right
    var best: Int? = null
    var bestOverlaps = false
    var bestPrimary = 0f
    var bestOrtho = 0f
    for (index in rects.indices) {
        if (index == from) continue
        val rect = rects[index]
        val cx = (rect.left.value + rect.right.value) / 2f
        val cy = (rect.top.value + rect.bottom.value) / 2f
        val primary = when (direction) {
            Direction.Left -> ox - cx
            Direction.Right -> cx - ox
            Direction.Up -> oy - cy
            Direction.Down -> cy - oy
        }
        if (primary < 0.5f) continue
        val overlaps = if (horizontal) {
            minOf(rect.bottom, origin.bottom) > maxOf(rect.top, origin.top)
        } else {
            minOf(rect.right, origin.right) > maxOf(rect.left, origin.left)
        }
        val ortho = if (horizontal) abs(cy - oy) else abs(cx - ox)
        val better = best == null ||
            (overlaps && !bestOverlaps) ||
            (overlaps == bestOverlaps && (primary < bestPrimary || (primary == bestPrimary && ortho < bestOrtho)))
        if (better) {
            best = index
            bestOverlaps = overlaps
            bestPrimary = primary
            bestOrtho = ortho
        }
    }
    return best
}

/**
 * Shell-owned window-management model: per-workspace layout state, ordering,
 * work-area flags and Float positions. It never talks to native windows; the
 * caller feeds the mapped inventory through [sync]. [layout] and [floatRects]
 * are derived from the active workspace for the existing shell UI.
 */
@Stable
internal class WindowManagerState(initialWorkspaceCount: Int = 4) {
    init {
        require(initialWorkspaceCount >= 1) { "At least one workspace is required" }
    }

    private var arrangement by mutableStateOf(
        WorkspaceArrangement(
            workspaces = (1..initialWorkspaceCount).map { index ->
                Workspace(WorkspaceId(index), "Workspace $index", emptyList())
            },
            activeWorkspaceId = WorkspaceId(1),
            minimized = emptySet(),
            maximizedWindow = null,
            fullscreenWindow = null,
        ),
    )

    var presentWindows: Set<WindowId> by mutableStateOf<Set<WindowId>>(emptySet()); private set

    /** Consumed after the requested window is actually placed on screen. */
    var focusAfterCommit: WindowId? by mutableStateOf<WindowId?>(null); private set

    /** Last window the WM observed as focused; drives directional navigation. */
    var focusedWindow: WindowId? by mutableStateOf<WindowId?>(null); private set

    /**
     * Most recent focus transition, published for the host to render. Cleared by
     * the consumer through [finishFocusTransition] once the animation elapsed;
     * the model never owns a timer or a coroutine scope.
     */
    var animatingFocusTransition: FocusTransition? by mutableStateOf<FocusTransition?>(null); private set

    /** Monotonic token so a stale consumer cannot clear a newer transition. */
    var focusTransitionToken: Int by mutableStateOf(0); private set

    private var floatGesture: FloatGesture? = null

    val workspaces: List<Workspace> get() = arrangement.workspaces
    val activeWorkspaceId: WorkspaceId get() = arrangement.activeWorkspaceId
    val layout: Layout get() = activeWorkspace().layout
    val minimized: Set<WindowId> get() = arrangement.minimized
    val maximizedWindow: WindowId? get() = arrangement.maximizedWindow
    val fullscreenWindow: WindowId? get() = arrangement.fullscreenWindow
    val floatRects: Map<WindowId, DpRect> get() = activeWorkspace().floatRects
    val windowGap: Dp get() = arrangement.windowGap

    /** Last inner viewport reported by the host; only keyboard navigation geometry reads it. */
    var viewport: DpSize = DpSize(1280.dp, 720.dp); private set

    /**
     * Reconciles the model with the mapped windows. New ids join the active
     * workspace; assignments of ids that disappear are retained so a remap
     * returns to the same workspace, whose own layout survives untouched.
     * Presentation flags only survive for ids that are still present.
     */
    fun sync(present: List<WindowId>) {
        val presentSet = present.toSet()
        presentWindows = presentSet
        val base = arrangement
        val assigned = base.workspaces.flatMapTo(HashSet()) { it.windows }
        val incoming = present.filter { it !in assigned }
        val workspaces = if (incoming.isEmpty()) {
            base.workspaces
        } else {
            base.workspaces.map { workspace ->
                if (workspace.id == base.activeWorkspaceId) {
                    workspace.copy(slots = workspace.withIncoming(incoming))
                } else {
                    workspace
                }
            }
        }
        publishArrangement(base.copy(
            workspaces = workspaces,
            minimized = base.minimized intersect presentSet,
            maximizedWindow = base.maximizedWindow?.takeIf { it in presentSet },
            fullscreenWindow = base.fullscreenWindow?.takeIf { it in presentSet },
        ),)
        val gesture = floatGesture
        if (gesture != null && gesture.id !in presentSet) floatGesture = null
        if (focusedWindow?.let { it !in presentSet } == true) focusedWindow = null
    }

    fun activeWindows(): List<WindowId> {
        val active = activeWorkspace()
        val present = presentWindows
        val hidden = minimized
        return active.windows.filter { it in present && it !in hidden }
    }

    /** The active workspace's slots in layout order; windows are filtered to visible ones, applets always stay. */
    fun activeSlots(): List<WorkspaceSlot> {
        val present = presentWindows
        val hidden = minimized
        return activeWorkspace().slots.filter { slot ->
            when (slot) {
                is WorkspaceSlot.Window -> slot.id in present && slot.id !in hidden
                is WorkspaceSlot.Applet, is WorkspaceSlot.Launcher -> true
            }
        }
    }

    fun workspaceOf(id: WindowId): WorkspaceId? =
        arrangement.workspaces.firstOrNull { id in it.windows }?.id

    fun workspaceOf(slot: WorkspaceSlot): WorkspaceId? =
        arrangement.workspaces.firstOrNull { slot in it.slots }?.id

    fun moveToWorkspace(id: WindowId, workspace: WorkspaceId) {
        if (id !in presentWindows) return
        val base = arrangement
        if (base.workspaces.none { it.id == workspace }) return
        val source = base.workspaces.firstOrNull { id in it.windows } ?: return
        if (source.id == workspace) return
        val slot = WorkspaceSlot.Window(id)
        val workspaces = base.workspaces.map { entry ->
            when (entry.id) {
                source.id -> entry.copy(slots = entry.slots - slot)
                workspace -> entry.copy(slots = entry.slots + slot)
                else -> entry
            }
        }
        publishArrangement(base.copy(workspaces = workspaces))
        if (floatGesture?.id == id) floatGesture = null
    }

    fun activate(workspace: WorkspaceId) {
        if (arrangement.workspaces.none { it.id == workspace }) return
        if (arrangement.activeWorkspaceId == workspace) return
        floatGesture = null
        publishArrangement(arrangement.copy(activeWorkspaceId = workspace))
        focusAfterCommit = null
    }

    fun addWorkspace(): Boolean {
        val base = arrangement
        if (base.workspaces.size >= MaxWorkspaces) return false
        val id = WorkspaceId((base.workspaces.maxOfOrNull { it.id.value } ?: 0) + 1)
        publishArrangement(base.copy(
            workspaces = base.workspaces + Workspace(id, "Workspace ${id.value}", emptyList()),
        ),)
        return true
    }

    fun removeWorkspace(id: WorkspaceId): Boolean {
        val base = arrangement
        if (base.workspaces.size <= 1) return false
        val removed = base.workspaces.firstOrNull { it.id == id } ?: return false
        val receiver = base.workspaces.first { it.id != id }
        val moved = removed.windows
        val movedSlots = moved.map(WorkspaceSlot::Window)
        val workspaces = base.workspaces
            .filterNot { it.id == id }
            .map { entry -> if (entry.id == receiver.id) entry.copy(slots = entry.slots + movedSlots) else entry }
        val active = if (base.activeWorkspaceId == id) receiver.id else base.activeWorkspaceId
        publishArrangement(base.copy(
            workspaces = workspaces,
            activeWorkspaceId = active,
            maximizedWindow = base.maximizedWindow?.takeIf { it !in moved },
            fullscreenWindow = base.fullscreenWindow?.takeIf { it !in moved },
        ),)
        if (base.activeWorkspaceId == id) focusAfterCommit = null
        floatGesture = null
        return true
    }

    fun selectLayout(kind: LayoutKind) {
        val active = activeWorkspace()
        if (active.layout.kind == kind) return
        replaceWorkspace(active.copy(layout = kind.create()))
    }

    fun setMainRatio(ratio: Float) {
        val active = activeWorkspace()
        val spec = active.layout as? Layout.MainSub ?: return
        val value = ratio.coerceIn(0.35f, 0.75f)
        if (value == spec.mainRatio) return
        replaceWorkspace(active.copy(layout = spec.copy(mainRatio = value)))
    }

    fun toggleMainOrientation() {
        val active = activeWorkspace()
        val spec = active.layout as? Layout.MainSub ?: return
        replaceWorkspace(active.copy(layout = spec.copy(horizontal = !spec.horizontal)))
    }

    fun toggleBspAxis() {
        val active = activeWorkspace()
        val spec = active.layout as? Layout.Bsp ?: return
        replaceWorkspace(
            active.copy(
                layout = spec.copy(
                    splitFirst = if (spec.splitFirst == SplitAxis.Vertical) SplitAxis.Horizontal else SplitAxis.Vertical,
                ),
            ),
        )
    }

    fun setNiriColumnWidth(fraction: Float) {
        val active = activeWorkspace()
        val spec = active.layout as? Layout.Niri ?: return
        val value = fraction.coerceIn(0.3f, 0.8f)
        if (value == spec.columnWidthFraction) return
        replaceWorkspace(active.copy(layout = spec.copy(columnWidthFraction = value)))
        clampNiriScroll()
    }

    fun scrollNiri(delta: Int) {
        val spec = activeWorkspace().layout as? Layout.Niri ?: return
        setNiriFirstVisible(spec.firstVisible + delta)
    }

    fun setNiriFirstVisible(index: Int) {
        val active = activeWorkspace()
        val spec = active.layout as? Layout.Niri ?: return
        val target = index.coerceIn(0, niriMaxFirstVisible(spec))
        if (target == spec.firstVisible) return
        replaceWorkspace(active.copy(layout = spec.copy(firstVisible = target)))
    }

    /** Niri never scrolls past the end: the last page stays filled with columns. */
    private fun niriMaxFirstVisible(spec: Layout.Niri): Int {
        val count = activeWindows().size
        return (count - niriColumnsPerScreen(spec, viewport.width, windowGap)).coerceAtLeast(0)
    }

    /** Minimal scroll that makes column [index] fully visible; a visible column leaves the view still. */
    private fun scrollNiriIntoView(index: Int) {
        val spec = activeWorkspace().layout as? Layout.Niri ?: return
        if (index < 0) return
        val perScreen = niriColumnsPerScreen(spec, viewport.width, windowGap)
        val first = spec.firstVisible
        val target = when {
            index < first -> index
            index >= first + perScreen -> index - perScreen + 1
            else -> first
        }
        setNiriFirstVisible(target)
    }

    /**
     * New windows join the active workspace at its end, except in Niri, where
     * they open as columns right of the focused one, as niri does.
     */
    private fun Workspace.withIncoming(incoming: List<WindowId>): List<WorkspaceSlot> {
        val added = incoming.map(WorkspaceSlot::Window)
        val anchor = focusedWindow
            ?.let { focused -> slots.indexOfFirst { it == WorkspaceSlot.Window(focused) } }
            ?.takeIf { it >= 0 && layout is Layout.Niri }
            ?: return slots + added
        return slots.subList(0, anchor + 1) + added + slots.subList(anchor + 1, slots.size)
    }

    /** Moves one slot by [delta] positions, swapping with whatever slot is there (applet or window). */
    fun moveSlotInOrder(slot: WorkspaceSlot, delta: Int): Boolean {
        val base = arrangement
        val workspace = base.workspaces.firstOrNull { slot in it.slots } ?: return false
        val index = workspace.slots.indexOf(slot)
        val target = index + delta
        if (target !in workspace.slots.indices || target == index) return false
        val reordered = workspace.slots.toMutableList()
        reordered[index] = reordered[target]
        reordered[target] = slot
        replaceWorkspace(workspace.copy(slots = reordered.toList()))
        return true
    }

    /** Window-relative reorder used by handle drags; the slot step is the same in slot order. */
    fun moveInOrder(id: WindowId, delta: Int): Boolean {
        if (id !in presentWindows) return false
        return moveSlotInOrder(WorkspaceSlot.Window(id), delta)
    }

    /** Swaps two slots of the same workspace; the layout then re-places both. */
    fun swapSlots(a: WorkspaceSlot, b: WorkspaceSlot): Boolean {
        if (a == b) return false
        val base = arrangement
        val workspace = base.workspaces.firstOrNull { a in it.slots } ?: return false
        val i = workspace.slots.indexOf(a)
        val j = workspace.slots.indexOf(b)
        if (j < 0) return false
        val reordered = workspace.slots.toMutableList()
        reordered[i] = b
        reordered[j] = a
        replaceWorkspace(workspace.copy(slots = reordered))
        return true
    }

    fun swapWindows(a: WindowId, b: WindowId): Boolean {
        if (a !in presentWindows || b !in presentWindows) return false
        return swapSlots(WorkspaceSlot.Window(a), WorkspaceSlot.Window(b))
    }

    /** Removes any slot; the caller decides what a window removal means for the client. */
    fun removeSlot(slot: WorkspaceSlot): Boolean {
        val workspace = arrangement.workspaces.firstOrNull { slot in it.slots } ?: return false
        if (slot is WorkspaceSlot.Window && floatGesture?.id == slot.id) floatGesture = null
        replaceWorkspace(workspace.copy(slots = workspace.slots - slot))
        return true
    }

    /**
     * Replaces [slot] with [replacement] at the same index. The replacement window does not have to
     * be present yet: the launcher inserts it before its `sync`, so the window appears where the
     * placeholder was instead of at the end of the workspace. A window already assigned elsewhere
     * is removed there, so no slot can reference it twice.
     */
    fun replaceSlot(slot: WorkspaceSlot, replacement: WorkspaceSlot): Boolean {
        if (slot == replacement) return false
        val base = arrangement
        val workspace = base.workspaces.firstOrNull { slot in it.slots } ?: return false
        val slots = workspace.slots.toMutableList()
        slots[slots.indexOf(slot)] = replacement
        val workspaces = base.workspaces.map { entry ->
            when {
                entry.id == workspace.id -> entry.copy(slots = slots.toList())
                replacement is WorkspaceSlot.Window && replacement in entry.slots ->
                    entry.copy(slots = entry.slots - replacement)
                else -> entry
            }
        }
        publishArrangement(base.copy(workspaces = workspaces))
        return true
    }

    /**
     * Adds an applet to the active workspace. A singleton applet (instance 0) moves instead of
     * duplicating; the launcher uses distinct instance ids so several can coexist.
     */
    fun placeApplet(kind: AppletKind, instance: AppletInstanceId = AppletInstanceId(0)): Boolean {
        val base = arrangement
        val activeId = base.activeWorkspaceId
        val slot = WorkspaceSlot.Applet(kind, instance)
        val workspaces = base.workspaces.map { entry ->
            val slots = entry.slots - slot
            entry.copy(slots = if (entry.id == activeId) slots + slot else slots)
        }
        publishArrangement(base.copy(workspaces = workspaces))
        return true
    }

    /** The active workspace's launcher slot, if the launcher is up. */
    fun activeLauncher(): WorkspaceSlot.Launcher? =
        activeWorkspace().slots.firstOrNull { it is WorkspaceSlot.Launcher } as? WorkspaceSlot.Launcher

    /** Raises the launcher in the active workspace; false when it is already up. */
    fun placeLauncher(instance: AppletInstanceId): Boolean {
        if (activeLauncher() != null) return false
        val base = arrangement
        val slot = WorkspaceSlot.Launcher(instance)
        replaceWorkspace(activeWorkspace().copy(slots = activeWorkspace().slots + slot))
        return true
    }

    fun removeLauncher(slot: WorkspaceSlot.Launcher) = removeSlot(slot)

    /**
     * Nearest visible window of the active workspace in [direction] from
     * [from], judged on the active layout's own slot geometry. With no usable
     * origin the first visible window is returned. A maximized or fullscreen
     * window owns the viewport, so there is no spatial neighbour.
     */
    fun neighborInDirection(from: WindowId?, direction: Direction): WindowId? {
        val visible = activeWindows()
        if (visible.isEmpty() || hasSpecialWindow(visible)) return null
        val origin = from?.let(visible::indexOf)?.takeIf { it >= 0 } ?: return visible.first()
        val index = directionalNeighborIndex(visibleSlotRects(visible), origin, direction) ?: return null
        return visible[index]
    }

    /**
     * Moves [id] within the active workspace: Float shifts its saved rect by
     * [FloatKeyboardStep] (clamped to the viewport); tiled layouts swap it with
     * its directional neighbour so the layout re-places both slots.
     */
    fun moveWindowDirection(id: WindowId, direction: Direction): Boolean {
        val visible = activeWindows()
        if (id !in visible || hasSpecialWindow(visible)) return false
        val active = activeWorkspace()
        if (active.layout is Layout.Float) {
            val current = floatRect(id, visible.indexOf(id), viewport)
            val (dx, dy) = when (direction) {
                Direction.Left -> -FloatKeyboardStep to 0.dp
                Direction.Right -> FloatKeyboardStep to 0.dp
                Direction.Up -> 0.dp to -FloatKeyboardStep
                Direction.Down -> 0.dp to FloatKeyboardStep
            }
            val next = clampFloatRect(current.translate(dx, dy), viewport)
            if (next == active.floatRects[id]) return false
            floatGesture = null
            replaceWorkspace(active.copy(floatRects = active.floatRects + (id to next)))
            return true
        }
        val target = neighborInDirection(id, direction) ?: return false
        return swapWindows(id, target)
    }

    fun activateWorkspaceIndex(index: Int) {
        activate(workspaces.getOrNull(index)?.id ?: return)
    }

    fun moveToWorkspaceIndex(id: WindowId, index: Int) {
        moveToWorkspace(id, workspaces.getOrNull(index)?.id ?: return)
    }

    /**
     * Records the inner workspace viewport the host laid the active group out
     * in. Called after every workspace composition, so it also re-clamps the
     * Niri scroll once windows, width or viewport changed.
     */
    fun updateViewport(size: DpSize) {
        if (size.width > 0.dp && size.height > 0.dp) viewport = size
        clampNiriScroll()
    }

    private fun clampNiriScroll() {
        val spec = activeWorkspace().layout as? Layout.Niri ?: return
        setNiriFirstVisible(spec.firstVisible)
    }

    private fun hasSpecialWindow(visible: List<WindowId>): Boolean =
        fullscreenWindow?.let { it in visible } == true || maximizedWindow?.let { it in visible } == true

    private fun visibleSlotRects(visible: List<WindowId>): List<DpRect> =
        suggestedSlotRects(layout, visible.size, viewport, windowGap) { index, area ->
            floatRect(visible[index], index, area)
        }

    fun minimize(id: WindowId) {
        if (id !in presentWindows) return
        val base = arrangement
        publishArrangement(base.copy(
            minimized = base.minimized + id,
            maximizedWindow = base.maximizedWindow?.takeIf { it != id },
            fullscreenWindow = base.fullscreenWindow?.takeIf { it != id },
        ),)
        if (floatGesture?.id == id) floatGesture = null
    }

    fun restore(id: WindowId) {
        if (id !in presentWindows) return
        publishArrangement(arrangement.copy(minimized = arrangement.minimized - id))
    }

    fun setMaximized(id: WindowId, enabled: Boolean) {
        if (id !in presentWindows) return
        val base = arrangement
        val next = if (enabled) {
            base.copy(maximizedWindow = id, fullscreenWindow = null)
        } else {
            base.copy(maximizedWindow = base.maximizedWindow?.takeIf { it != id })
        }
        publishArrangement(next)
    }

    fun setFullscreen(id: WindowId, enabled: Boolean) {
        if (id !in presentWindows) return
        val base = arrangement
        val next = if (enabled) {
            base.copy(fullscreenWindow = id, maximizedWindow = null)
        } else {
            base.copy(fullscreenWindow = base.fullscreenWindow?.takeIf { it != id })
        }
        publishArrangement(next)
    }

    /**
     * Only the active workspace consumes focus: Float raises the window's
     * z-order without touching its saved rect; Niri scrolls only as far as
     * needed to show the column fully. Other layouts keep their order.
     */
    fun onWindowFocused(id: WindowId) {
        if (id !in presentWindows) return
        val base = arrangement
        val workspace = base.workspaces.firstOrNull { id in it.windows } ?: return
        if (workspace.id != base.activeWorkspaceId || id in base.minimized) return

        val from = focusedWindow
        if (from != id) {
            publishFocusTransition(workspace.layout.focusTransition(from, id, workspace.windows))
        }
        focusedWindow = id

        when (workspace.layout) {
            is Layout.Float -> {
                val window = WorkspaceSlot.Window(id)
                if (workspace.slots.lastOrNull() == window) return
                val order = workspace.slots - window + window
                publishArrangement(base.copy(
                    workspaces = base.workspaces.map { entry ->
                        if (entry.id == workspace.id) entry.copy(slots = order) else entry
                    },
                ),)
            }
            is Layout.Niri -> scrollNiriIntoView(activeWindows().indexOf(id))
            else -> Unit
        }
    }

    private fun publishFocusTransition(transition: FocusTransition) {
        if (transition is FocusTransition.Instant) return
        animatingFocusTransition = transition
        focusTransitionToken++
    }

    /** Clears [animatingFocusTransition] unless a newer transition replaced it. */
    fun finishFocusTransition(token: Int) {
        if (token != focusTransitionToken) return
        animatingFocusTransition = null
    }

    fun floatRect(id: WindowId, index: Int, area: DpSize): DpRect =
        activeWorkspace().floatRects[id] ?: defaultFloatRect(index, area)

    /**
     * Persists final planned Float offers for ids assigned to the workspace,
     * replacing any previous saved position for the supplied ids. Callers must
     * guard concurrent drags/switches (for example by checking the base rects
     * match) because a supplied offer is authoritative. Z-order and index
     * changes themselves never recompute a saved origin.
     */
    fun rememberFloatRects(workspaceId: WorkspaceId, rects: Map<WindowId, DpRect>) {
        val workspace = arrangement.workspaces.firstOrNull { it.id == workspaceId } ?: return
        val updates = rects.filterKeys { it in workspace.windows }
        if (updates.isEmpty()) return
        val merged = workspace.floatRects + updates
        if (merged == workspace.floatRects) return
        replaceWorkspace(workspace.copy(floatRects = merged))
    }

    /** Starts a drag from the window's actually displayed rect, not a suggestion. */
    fun beginFloatMove(id: WindowId, rect: DpRect) {
        if (id !in presentWindows || id in arrangement.minimized) return
        val active = activeWorkspace()
        if (id !in active.windows) return
        floatGesture = FloatGesture(id, rect)
    }

    fun dragFloat(id: WindowId, dx: Dp, dy: Dp, area: DpSize) {
        if (dx == 0.dp && dy == 0.dp) return
        if (id !in presentWindows || id in arrangement.minimized) return
        val active = activeWorkspace()
        if (id !in active.windows) return
        val gesture = floatGesture?.takeIf { it.id == id }
        val foundation = gesture?.rect
            ?: active.floatRects[id]
            ?: defaultFloatRect(activeWindows().indexOf(id).coerceAtLeast(0), area)
        val next = clampFloatRect(foundation.translate(dx, dy), area)
        if (gesture != null) floatGesture = gesture.copy(rect = next)
        if (next == active.floatRects[id]) return
        replaceWorkspace(active.copy(floatRects = active.floatRects + (id to next)))
    }

    fun endFloatMove() {
        floatGesture = null
    }

    fun resetFloat() {
        floatGesture = null
        val active = activeWorkspace()
        if (active.floatRects.isEmpty()) return
        replaceWorkspace(active.copy(floatRects = emptyMap()))
    }

    fun setWindowGap(gap: Dp) {
        if (!gap.value.isFinite() || gap == arrangement.windowGap) return
        publishArrangement(arrangement.copy(windowGap = gap))
    }

    /**
     * Activates the window's workspace and defers focus until the placement
     * effect confirms that the window is actually displayed.
     */
    fun requestActivateWindow(id: WindowId): Boolean {
        if (id !in presentWindows) return false
        val base = arrangement
        val workspace = base.workspaces.firstOrNull { id in it.windows }?.id ?: return false
        if (base.activeWorkspaceId != workspace) floatGesture = null
        publishArrangement(base.copy(
            activeWorkspaceId = workspace,
            minimized = base.minimized - id,
        ),)
        focusAfterCommit = id
        return true
    }

    /**
     * Always clears the pending request. Returns the id only when it is still
     * present, actually placed, active and not minimized.
     */
    fun consumeFocusAfterCommit(placedIds: Collection<WindowId>): WindowId? {
        val requested = focusAfterCommit ?: return null
        focusAfterCommit = null
        if (requested !in presentWindows) return null
        if (requested !in placedIds) return null
        val base = arrangement
        if (requested in base.minimized) return null
        val workspace = base.workspaces.firstOrNull { requested in it.windows }?.id
        return requested.takeIf { workspace == base.activeWorkspaceId }
    }

    fun clearFocusAfterCommit() {
        focusAfterCommit = null
    }

    private fun activeWorkspace(): Workspace =
        arrangement.workspaces.firstOrNull { it.id == arrangement.activeWorkspaceId }
            ?: arrangement.workspaces.first()

    private fun replaceWorkspace(workspace: Workspace) {
        publishArrangement(arrangement.copy(
            workspaces = arrangement.workspaces.map {
                if (it.id == workspace.id) workspace else it
            },
        ),)
    }

    private fun publishArrangement(next: WorkspaceArrangement) { arrangement = next
    val requested = focusAfterCommit ?: return
    if (!isFocusCandidate(requested, next)) focusAfterCommit = null }

    private fun isFocusCandidate(id: WindowId, arrangement: WorkspaceArrangement): Boolean =
        id in presentWindows &&
            id !in arrangement.minimized &&
            arrangement.workspaces.firstOrNull { id in it.windows }?.id == arrangement.activeWorkspaceId
}
