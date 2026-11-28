package uk.yurin.kons.shell.workspace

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
import uk.yurin.kons.layout.ActiveLayout
import uk.yurin.kons.layout.FocusTransition
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.layout.LayoutDirection
import uk.yurin.kons.layout.LayoutGeometryContext
import uk.yurin.kons.layout.LayoutRegistry
import uk.yurin.kons.layout.createDefaultActiveLayout
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.shell.layout.Layout
import uk.yurin.kons.shell.layout.LayoutKind
import uk.yurin.kons.shell.layout.builtInLayoutRegistry

@JvmInline
internal value class WorkspaceId(val value: Int)

@JvmInline
internal value class SlotId(val value: Long)

internal sealed interface WorkspaceContent {
    data class Window(val windowId: WindowId) : WorkspaceContent
    data class Applet(val kind: AppletSpec<*>) : WorkspaceContent
    data object Launcher : WorkspaceContent
}

@Immutable
internal data class WorkspaceEntry(val id: SlotId, val content: WorkspaceContent)

@Immutable
internal data class AppletPlacement(
    val workspaceId: WorkspaceId,
    val workspaceName: String,
    val slotId: SlotId,
    val kind: AppletSpec<*>,
    val slotIndex: Int,
    val activeWorkspace: Boolean,
)

@Immutable
internal data class SlotFocusRequest(val slotId: SlotId, val serial: Long)

@Immutable
internal data class WorkspaceSwitchTransition(
    val fromWorkspaceId: WorkspaceId,
    val toWorkspaceId: WorkspaceId,
    val fromNumber: Int,
    val toNumber: Int,
    val toName: String,
    val layoutLabel: String,
    val slotCount: Int,
    val direction: Int,
)

/** Membership and layout belong to a workspace, not its content. */
@Immutable
internal data class Workspace(
    val id: WorkspaceId,
    val name: String,
    val slots: List<WorkspaceEntry>,
    val activeLayout: ActiveLayout<*> = LayoutKind.MainSub.spec.createDefaultActiveLayout(),
) {
    val layout: Layout
        get() = activeLayout.state as? Layout ?: Layout.MainSub()

    val windows: List<WindowId>
        get() = slots.mapNotNull { (it.content as? WorkspaceContent.Window)?.windowId }
}

internal const val MaxWorkspaces = 6

@Immutable
internal data class WorkspaceArrangement(
    val workspaces: List<Workspace>,
    val activeWorkspaceId: WorkspaceId,
    val minimized: Set<WindowId>,
    val maximizedSlot: SlotId?,
    val fullscreenSlot: SlotId?,
    val windowGap: Dp = 8.dp,
)

internal enum class Direction { Left, Right, Up, Down }
/**
 * Picks the slot nearest to [from] in [direction]. Overlap on the orthogonal axis wins,
 * followed by primary distance, orthogonal distance and finally slot order.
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

/** Shell-owned membership, focus and geometry. Native inventory enters only through [sync]. */
@Stable
internal class WindowManagerState(
    initialWorkspaceCount: Int = 4,
    val layoutRegistry: LayoutRegistry = builtInLayoutRegistry(),
) {
    init {
        require(initialWorkspaceCount >= 1) { "At least one workspace is required" }
    }

    private var arrangement by mutableStateOf(
        WorkspaceArrangement(
            workspaces = (1..initialWorkspaceCount).map { index ->
                Workspace(
                    WorkspaceId(index),
                    "Workspace $index",
                    emptyList(),
                    layoutRegistry.defaultLayoutSpec.createDefaultActiveLayout(),
                )
            },
            activeWorkspaceId = WorkspaceId(1),
            minimized = emptySet(),
            maximizedSlot = null,
            fullscreenSlot = null,
        ),
    )

    var presentWindows: Set<WindowId> by mutableStateOf<Set<WindowId>>(emptySet()); private set
    var focusedSlot: SlotId? by mutableStateOf<SlotId?>(null); private set
    var slotFocusRequest: SlotFocusRequest? by mutableStateOf<SlotFocusRequest?>(null); private set
    private var nextSlotId = 1L
    private var nextSlotFocusSerial = 1L

    var animatingFocusTransition: FocusTransition? by mutableStateOf<FocusTransition?>(null); private set
    var focusTransitionToken: Int by mutableStateOf(0); private set
    var animatingWorkspaceSwitch: WorkspaceSwitchTransition? by mutableStateOf<WorkspaceSwitchTransition?>(null); private set
    var workspaceSwitchToken: Int by mutableStateOf(0); private set

    val workspaces: List<Workspace> get() = arrangement.workspaces
    val activeWorkspaceId: WorkspaceId get() = arrangement.activeWorkspaceId
    val activeLayout: ActiveLayout<*> get() = activeWorkspace().activeLayout
    val layout: Layout get() = activeWorkspace().layout
    val minimized: Set<WindowId> get() = arrangement.minimized
    val maximizedSlot: SlotId? get() = arrangement.maximizedSlot
    val fullscreenSlot: SlotId? get() = arrangement.fullscreenSlot
    val windowGap: Dp get() = arrangement.windowGap

    var viewport: DpSize = DpSize(1280.dp, 720.dp); private set

    fun entry(id: SlotId): WorkspaceEntry? =
        arrangement.workspaces.firstNotNullOfOrNull { workspace -> workspace.slots.firstOrNull { it.id == id } }

    fun slotId(windowId: WindowId): SlotId? = arrangement.workspaces.firstNotNullOfOrNull { workspace ->
        workspace.slots.firstOrNull { (it.content as? WorkspaceContent.Window)?.windowId == windowId }?.id
    }

    fun workspaceOf(id: SlotId): WorkspaceId? =
        arrangement.workspaces.firstOrNull { workspace -> workspace.slots.any { it.id == id } }?.id

    /** Unmapped windows retain their assignment and identity, but not exclusive presentation modes. */
    fun sync(present: List<WindowId>) {
        val presentSet = present.toSet()
        presentWindows = presentSet
        val base = arrangement
        val assigned = base.workspaces.flatMapTo(HashSet()) { it.windows }
        val incoming = present.distinct().filter { it !in assigned }
            .map { WorkspaceEntry(SlotId(nextSlotId++), WorkspaceContent.Window(it)) }
        val workspaces = if (incoming.isEmpty()) base.workspaces else base.workspaces.map { workspace ->
            if (workspace.id == base.activeWorkspaceId) {
                workspace.copy(slots = workspace.withIncoming(incoming))
            } else {
                workspace
            }
        }
        fun stillPresent(id: SlotId): Boolean = when (val content = entry(id)?.content) {
            is WorkspaceContent.Window -> content.windowId in presentSet
            is WorkspaceContent.Applet, WorkspaceContent.Launcher -> true
            null -> false
        }
        publishArrangement(base.copy(
            workspaces = workspaces,
            minimized = base.minimized intersect presentSet,
            maximizedSlot = base.maximizedSlot?.takeIf(::stillPresent),
            fullscreenSlot = base.fullscreenSlot?.takeIf(::stillPresent),
        ))
        if (slotFocusRequest?.slotId?.let { !isFocusCandidate(it) } == true) slotFocusRequest = null
        normalizeFocus(activeFocusIndex(), ::isFocusCandidate, ::isFocusCandidate)
        clampNiriScroll()
    }

    fun activeWindows(): List<WindowId> = activeWorkspace().windows.filter { it in presentWindows && it !in minimized }

    /** Content availability is projected here; exclusive modes are applied by the render projection. */
    fun activeSlots(): List<SlotId> = activeWorkspace().slots.mapNotNull { entry ->
        entry.id.takeIf { isAvailable(entry.content) }
    }

    fun moveSlotToWorkspace(id: SlotId, workspace: WorkspaceId): Boolean {
        val base = arrangement
        val source = base.workspaces.firstOrNull { it.slots.any { entry -> entry.id == id } } ?: return false
        if (source.id == workspace || base.workspaces.none { it.id == workspace }) return false
        val moved = source.slots.first { it.id == id }
        publishArrangement(base.copy(workspaces = base.workspaces.map {
            when (it.id) {
                source.id -> it.copy(slots = it.slots.filterNot { entry -> entry.id == id })
                workspace -> it.copy(slots = it.slots + moved)
                else -> it
            }
        }))
        clampNiriScroll()
        return true
    }

    fun activate(workspace: WorkspaceId) {
        if (arrangement.workspaces.none { it.id == workspace } || activeWorkspaceId == workspace) return
        publishArrangement(arrangement.copy(activeWorkspaceId = workspace))
    }

    fun addWorkspace(): Boolean {
        val base = arrangement
        if (base.workspaces.size >= MaxWorkspaces) return false
        val id = WorkspaceId((base.workspaces.maxOfOrNull { it.id.value } ?: 0) + 1)
        publishArrangement(base.copy(workspaces = base.workspaces + Workspace(id, "Workspace ${id.value}", emptyList())))
        return true
    }

    /** Workspace deletion keeps native assignments, while shell-owned content ends with its workspace. */
    fun removeWorkspace(id: WorkspaceId): Boolean {
        val base = arrangement
        if (base.workspaces.size <= 1) return false
        val removed = base.workspaces.firstOrNull { it.id == id } ?: return false
        val receiver = base.workspaces.first { it.id != id }
        val native = removed.slots.filter { it.content is WorkspaceContent.Window }
        val removedIds = removed.slots.mapTo(HashSet()) { it.id }
        val workspaces = base.workspaces.filterNot { it.id == id }.map { workspace ->
            workspace.copy(
                slots = if (workspace.id == receiver.id) workspace.slots + native else workspace.slots,
            )
        }
        publishArrangement(base.copy(
            workspaces = workspaces,
            activeWorkspaceId = if (base.activeWorkspaceId == id) receiver.id else base.activeWorkspaceId,
            maximizedSlot = base.maximizedSlot?.takeIf { it !in removedIds },
            fullscreenSlot = base.fullscreenSlot?.takeIf { it !in removedIds },
        ))
        clampNiriScroll()
        return true
    }

    fun selectLayout(kind: LayoutKind) {
        selectLayout(kind.id)
    }

    fun selectLayout(id: String) {
        val active = activeWorkspace()
        if (active.activeLayout.id == id) return
        val spec = layoutRegistry.find(id) ?: return
        replaceWorkspace(active.copy(activeLayout = spec.createDefaultActiveLayout()))
    }

    fun cycleLayout(step: Int) {
        selectLayout(layoutRegistry.nextId(activeLayout.id, step))
    }

    fun setLayout(next: Layout) {
        setActiveLayout(ActiveLayout(next.spec, next))
    }

    fun setActiveLayout(next: ActiveLayout<*>) {
        val active = activeWorkspace()
        if (active.activeLayout.id != next.id) return
        val normalized = next.normalized(layoutGeometryContext())
        if (normalized != active.activeLayout) replaceWorkspace(active.copy(activeLayout = normalized))
    }

    /** Resets any workspace whose layout belongs to an unloaded plugin back to the default built-in layout. */
    fun reconcileAvailableLayouts() {
        val base = arrangement
        var changed = false
        val updated = base.workspaces.map { workspace ->
            if (layoutRegistry.contains(workspace.activeLayout.id)) {
                workspace
            } else {
                changed = true
                workspace.copy(activeLayout = layoutRegistry.defaultLayoutSpec.createDefaultActiveLayout())
            }
        }
        if (changed) {
            publishArrangement(base.copy(workspaces = updated))
        }
    }

    fun setNiriFirstVisible(index: Int) {
        val spec = activeWorkspace().activeLayout.state as? Layout.Niri ?: return
        setLayout(spec.copy(firstVisible = index))
    }

    private fun layoutGeometryContext(): LayoutGeometryContext =
        LayoutGeometryContext(activeSlots().size, viewport, windowGap)

    private fun Workspace.withIncoming(incoming: List<WorkspaceEntry>): List<WorkspaceEntry> {
        val focusedIndex = focusedSlot?.let { id -> slots.indexOfFirst { it.id == id } }?.takeIf { it >= 0 }
        val insertAt = activeLayout.insertIncomingIndex(slots.size, focusedIndex).coerceIn(0, slots.size)
        return slots.subList(0, insertAt) + incoming + slots.subList(insertAt, slots.size)
    }

    fun moveSlotInOrder(id: SlotId, delta: Int): Boolean {
        val workspace = arrangement.workspaces.firstOrNull { it.slots.any { entry -> entry.id == id } } ?: return false
        val index = workspace.slots.indexOfFirst { it.id == id }
        val target = index + delta
        if (target !in workspace.slots.indices || target == index) return false
        return swapSlots(id, workspace.slots[target].id)
    }

    fun swapSlots(a: SlotId, b: SlotId): Boolean {
        if (a == b) return false
        val workspace = arrangement.workspaces.firstOrNull { it.slots.any { entry -> entry.id == a } } ?: return false
        val i = workspace.slots.indexOfFirst { it.id == a }
        val j = workspace.slots.indexOfFirst { it.id == b }
        if (j < 0) return false
        val reordered = workspace.slots.toMutableList()
        val first = reordered[i]
        reordered[i] = reordered[j]
        reordered[j] = first
        replaceWorkspace(workspace.copy(slots = reordered))
        return true
    }

    /** Removing membership never requests a native client close. */
    fun removeSlot(id: SlotId): Boolean {
        val removed = entry(id) ?: return false
        val base = arrangement
        publishArrangement(base.copy(
            workspaces = base.workspaces.map { workspace -> workspace.copy(
                slots = workspace.slots.filterNot { it.id == id },
            ) },
            minimized = (removed.content as? WorkspaceContent.Window)?.windowId?.let { base.minimized - it } ?: base.minimized,
            maximizedSlot = base.maximizedSlot?.takeIf { it != id },
            fullscreenSlot = base.fullscreenSlot?.takeIf { it != id },
        ))
        clampNiriScroll()
        return true
    }

    /** Only the binding changes. In particular a not-yet-synced launch window keeps focus and modes. */
    fun replaceContent(id: SlotId, content: WorkspaceContent): Boolean {
        val current = entry(id) ?: return false
        if (current.content == content) return false
        if (content is WorkspaceContent.Window && slotId(content.windowId)?.let { it != id } == true) return false
        val workspace = arrangement.workspaces.first { it.slots.any { entry -> entry.id == id } }
        replaceWorkspace(workspace.copy(slots = workspace.slots.map {
            if (it.id == id) it.copy(content = content) else it
        }))
        return true
    }

    fun addApplet(kind: AppletSpec<*>, workspace: WorkspaceId = activeWorkspaceId): SlotId? {
        if (arrangement.workspaces.none { it.id == workspace }) return null
        if (workspace == activeWorkspaceId) clearActiveSpecialModes()
        val id = SlotId(nextSlotId++)
        val target = arrangement.workspaces.first { it.id == workspace }
        replaceWorkspace(target.copy(slots = target.slots + WorkspaceEntry(id, WorkspaceContent.Applet(kind))))
        clampNiriScroll()
        return id
    }

    fun removeApplets(kind: AppletSpec<*>): Boolean {
        val ids = arrangement.workspaces.flatMap { workspace ->
            workspace.slots.filter { (it.content as? WorkspaceContent.Applet)?.kind == kind }.map { it.id }
        }
        for (id in ids) removeSlot(id)
        return ids.isNotEmpty()
    }

    fun appletPlacements(kind: AppletSpec<*>): List<AppletPlacement> = arrangement.workspaces.flatMap { workspace ->
        workspace.slots.mapIndexedNotNull { index, entry ->
            val applet = entry.content as? WorkspaceContent.Applet ?: return@mapIndexedNotNull null
            if (applet.kind != kind) return@mapIndexedNotNull null
            AppletPlacement(workspace.id, workspace.name, entry.id, applet.kind, index, workspace.id == activeWorkspaceId)
        }
    }

    fun appletCount(kind: AppletSpec<*>): Int = arrangement.workspaces.sumOf { workspace ->
        workspace.slots.count { (it.content as? WorkspaceContent.Applet)?.kind == kind }
    }

    fun activeLauncher(): SlotId? = activeWorkspace().slots.firstOrNull { it.content == WorkspaceContent.Launcher }?.id

    private fun clearActiveSpecialModes() {
        val base = arrangement
        val ids = activeWorkspace().slots.mapTo(HashSet()) { it.id }
        publishArrangement(base.copy(
            maximizedSlot = base.maximizedSlot?.takeIf { it !in ids },
            fullscreenSlot = base.fullscreenSlot?.takeIf { it !in ids },
        ))
    }

    fun placeLauncher(): SlotId? {
        if (activeLauncher() != null) return null
        clearActiveSpecialModes()
        val id = SlotId(nextSlotId++)
        val active = activeWorkspace()
        replaceWorkspace(active.copy(slots = active.slots + WorkspaceEntry(id, WorkspaceContent.Launcher)))
        clampNiriScroll()
        return id
    }

    fun focusSlot(id: SlotId, requestFocus: Boolean = true) {
        if (!isFocusCandidate(id)) return
        val active = activeWorkspace()
        val slots = activeSlots()
        if (focusedSlot != id) {
            val from = focusedSlot?.let(slots::indexOf)?.takeIf { it >= 0 }
            publishFocusTransition(active.activeLayout.focusTransition(from, slots.indexOf(id), slots.size))
        }
        focusedSlot = id
        if (requestFocus) {
            slotFocusRequest = SlotFocusRequest(id, nextSlotFocusSerial++)
        } else if (slotFocusRequest?.slotId != id) {
            slotFocusRequest = null
        }
        val focusedIndex = slots.indexOf(id)
        val updatedLayout = active.activeLayout.onFocusSlot(layoutGeometryContext(), focusedIndex)
        if (updatedLayout != active.activeLayout) setActiveLayout(updatedLayout)
    }

    /** Reveals the target without disturbing its own or another workspace's exclusive mode. */
    fun requestActivateSlot(id: SlotId): Boolean {
        val entry = entry(id) ?: return false
        val content = entry.content
        if (content is WorkspaceContent.Window && content.windowId !in presentWindows) return false
        val workspace = workspaceOf(id) ?: return false
        val base = arrangement
        publishArrangement(base.copy(
            activeWorkspaceId = workspace,
            minimized = if (content is WorkspaceContent.Window) base.minimized - content.windowId else base.minimized,
            maximizedSlot = base.maximizedSlot?.takeIf { it == id || workspaceOf(it) != workspace },
            fullscreenSlot = base.fullscreenSlot?.takeIf { it == id || workspaceOf(it) != workspace },
        ))
        focusSlot(id)
        return true
    }

    /** A request survives missing placement, but never an invalid target or another workspace. */
    fun consumeSlotFocusRequest(placedIds: Collection<SlotId>): SlotId? {
        val request = slotFocusRequest ?: return null
        if (!isFocusCandidate(request.slotId)) {
            slotFocusRequest = null
            return null
        }
        if (request.slotId !in placedIds) return null
        slotFocusRequest = null
        return request.slotId
    }

    fun clearSlotFocusRequest() {
        slotFocusRequest = null
    }

    fun focusNeighbor(direction: Direction): Boolean {
        val slots = activeSlots()
        if (slots.isEmpty() || hasSpecialSlot(slots)) return false
        val from = focusedSlot?.let(slots::indexOf)?.takeIf { it >= 0 }
        val target = if (from == null) {
            0
        } else {
            val layoutDir = when (direction) {
                Direction.Left -> LayoutDirection.Left
                Direction.Right -> LayoutDirection.Right
                Direction.Up -> LayoutDirection.Up
                Direction.Down -> LayoutDirection.Down
            }
            activeLayout.focusNeighbor(from, layoutDir, slots.size)?.takeIf { it in slots.indices && it != from }
                ?: directionalNeighborIndex(slotRects(slots), from, direction)
                ?: return false
        }
        focusSlot(slots[target])
        return true
    }

    fun focusSlotAtIndex(index: Int): Boolean {
        val slots = activeSlots()
        val id = slots.getOrNull(index) ?: return false
        focusSlot(id)
        return true
    }

    fun swapSlotsAtIndices(indexA: Int, indexB: Int): Boolean {
        val slots = activeSlots()
        val a = slots.getOrNull(indexA) ?: return false
        val b = slots.getOrNull(indexB) ?: return false
        if (a == b) return false
        val swapped = swapSlots(a, b)
        if (swapped) {
            val focusedIdx = focusedSlot?.let { activeSlots().indexOf(it) }?.takeIf { it >= 0 }
            if (focusedIdx != null) {
                val active = activeWorkspace()
                val updated = active.activeLayout.onFocusSlot(layoutGeometryContext(), focusedIdx)
                if (updated != active.activeLayout) setActiveLayout(updated)
            }
        }
        return swapped
    }

    fun moveSlotAtIndices(fromIndex: Int, toIndex: Int): Boolean {
        val slots = activeSlots()
        val fromId = slots.getOrNull(fromIndex) ?: return false
        val toId = slots.getOrNull(toIndex) ?: return false
        if (fromId == toId) return false
        val workspace = activeWorkspace()
        val rawFrom = workspace.slots.indexOfFirst { it.id == fromId }
        val rawTo = workspace.slots.indexOfFirst { it.id == toId }
        if (rawFrom < 0 || rawTo < 0 || rawFrom == rawTo) return false
        val reordered = workspace.slots.toMutableList()
        val moved = reordered.removeAt(rawFrom)
        reordered.add(rawTo, moved)
        replaceWorkspace(workspace.copy(slots = reordered))
        val focusedIdx = focusedSlot?.let { activeSlots().indexOf(it) }?.takeIf { it >= 0 }
        if (focusedIdx != null) {
            val active = activeWorkspace()
            val updated = active.activeLayout.onFocusSlot(layoutGeometryContext(), focusedIdx)
            if (updated != active.activeLayout) setActiveLayout(updated)
        }
        return true
    }

    fun moveFocusedSlot(direction: Direction): Boolean {
        val slots = activeSlots()
        val id = focusedSlot ?: return false
        val from = slots.indexOf(id)
        if (from < 0 || hasSpecialSlot(slots)) return false
        val target = directionalNeighborIndex(slotRects(slots), from, direction) ?: return false
        return swapSlots(id, slots[target])
    }

    private fun slotRects(slots: List<SlotId>): List<DpRect> =
        activeLayout.suggestedSlotRects(slots.size, viewport, windowGap)

    private fun hasSpecialSlot(slots: Collection<SlotId>): Boolean =
        fullscreenSlot?.let { it in slots } == true || maximizedSlot?.let { it in slots } == true

    fun activateWorkspaceIndex(index: Int) {
        activate(workspaces.getOrNull(index)?.id ?: return)
    }

    fun updateViewport(size: DpSize) {
        if (size.width > 0.dp && size.height > 0.dp) viewport = size
        clampNiriScroll()
    }

    private fun clampNiriScroll() {
        setActiveLayout(activeWorkspace().activeLayout)
    }

    fun minimize(id: WindowId) {
        if (id !in presentWindows) return
        val slot = slotId(id) ?: return
        val base = arrangement
        publishArrangement(base.copy(
            minimized = base.minimized + id,
            maximizedSlot = base.maximizedSlot?.takeIf { it != slot },
            fullscreenSlot = base.fullscreenSlot?.takeIf { it != slot },
        ))
        clampNiriScroll()
    }

    fun restore(id: WindowId) {
        if (id !in presentWindows) return
        publishArrangement(arrangement.copy(minimized = arrangement.minimized - id))
    }

    fun setMaximized(id: SlotId, enabled: Boolean) {
        val content = entry(id)?.content ?: return
        if (enabled && !isAvailable(content)) return
        val base = arrangement
        if (!enabled && base.maximizedSlot != id) return
        publishArrangement(if (enabled) {
            base.copy(maximizedSlot = id, fullscreenSlot = null)
        } else {
            base.copy(maximizedSlot = base.maximizedSlot?.takeIf { it != id })
        })
    }

    fun setFullscreen(id: SlotId, enabled: Boolean) {
        val content = entry(id)?.content ?: return
        if (enabled && !isAvailable(content)) return
        val base = arrangement
        if (!enabled && base.fullscreenSlot != id) return
        publishArrangement(if (enabled) {
            base.copy(fullscreenSlot = id, maximizedSlot = null)
        } else {
            base.copy(fullscreenSlot = base.fullscreenSlot?.takeIf { it != id })
        })
    }

    private fun publishFocusTransition(transition: FocusTransition) {
        if (transition is FocusTransition.Instant) return
        animatingFocusTransition = transition
        focusTransitionToken++
    }

    fun finishFocusTransition(token: Int) {
        if (token == focusTransitionToken) animatingFocusTransition = null
    }

    fun finishWorkspaceSwitch(token: Int) {
        if (token == workspaceSwitchToken) animatingWorkspaceSwitch = null
    }

    fun setWindowGap(gap: Dp) {
        if (!gap.value.isFinite() || gap == arrangement.windowGap) return
        publishArrangement(arrangement.copy(windowGap = gap))
    }

    private fun activeWorkspace(): Workspace = arrangement.workspaces.first { it.id == arrangement.activeWorkspaceId }

    private fun replaceWorkspace(workspace: Workspace) {
        publishArrangement(arrangement.copy(workspaces = arrangement.workspaces.map {
            if (it.id == workspace.id) workspace else it
        }))
    }

    private fun publishArrangement(next: WorkspaceArrangement) {
        val previous = arrangement
        arrangement = next
        if (previous.activeWorkspaceId != next.activeWorkspaceId) {
            val fromIndex = previous.workspaces.indexOfFirst { it.id == previous.activeWorkspaceId }
            val toIndex = next.workspaces.indexOfFirst { it.id == next.activeWorkspaceId }
            val targetWorkspace = next.workspaces.getOrNull(toIndex)
            if (targetWorkspace != null) {
                val direction = when {
                    fromIndex >= 0 && toIndex >= 0 && toIndex != fromIndex -> if (toIndex > fromIndex) 1 else -1
                    next.activeWorkspaceId.value >= previous.activeWorkspaceId.value -> 1
                    else -> -1
                }
                val slotCount = targetWorkspace.slots.count { entry ->
                    when (val content = entry.content) {
                        is WorkspaceContent.Window -> content.windowId in presentWindows && content.windowId !in next.minimized
                        is WorkspaceContent.Applet, WorkspaceContent.Launcher -> true
                    }
                }
                animatingWorkspaceSwitch = WorkspaceSwitchTransition(
                    fromWorkspaceId = previous.activeWorkspaceId,
                    toWorkspaceId = next.activeWorkspaceId,
                    fromNumber = (fromIndex + 1).coerceAtLeast(1),
                    toNumber = toIndex + 1,
                    toName = targetWorkspace.name,
                    layoutLabel = targetWorkspace.activeLayout.label,
                    slotCount = slotCount,
                    direction = direction,
                )
                workspaceSwitchToken++
            }
        }
        // Inventory validation belongs to sync, not content replacement before that inventory commits.
        fun belongsToActive(id: SlotId): Boolean = next.workspaces
            .first { it.id == next.activeWorkspaceId }.slots.any { entry ->
                entry.id == id && ((entry.content as? WorkspaceContent.Window)?.windowId !in next.minimized)
            }
        val previousFocusIndex = if (previous.activeWorkspaceId == next.activeWorkspaceId) {
            focusedSlot?.let { id ->
                previous.workspaces.first { it.id == previous.activeWorkspaceId }.slots
                    .indexOfFirst { it.id == id }.takeIf { it >= 0 }
            }
        } else null
        if (slotFocusRequest?.slotId?.let { !belongsToActive(it) } == true) slotFocusRequest = null
        normalizeFocus(previousFocusIndex, ::belongsToActive, ::isFocusCandidate)
    }

    private fun activeFocusIndex(): Int? = focusedSlot?.let { id ->
        activeWorkspace().slots.indexOfFirst { it.id == id }.takeIf { it >= 0 }
    }

    /**
     * Tiling invariant: an available slot in the active workspace always owns focus. [retained]
     * decides whether the current focus may stay — a content replacement that has not synced its
     * window yet keeps its slot — while [selectable] decides what a fallback may choose, so a
     * retained but unmapped window is never selected. A lost focus falls to the successor of the
     * index it vacated, else to the last selectable slot; only an empty active workspace leaves
     * focus unset.
     */
    private fun normalizeFocus(
        preferredIndex: Int?,
        retained: (SlotId) -> Boolean,
        selectable: (SlotId) -> Boolean,
    ) {
        if (focusedSlot?.let(retained) == true) return
        val slots = activeWorkspace().slots
        val available = slots.withIndex().filter { selectable(it.value.id) }
        if (available.isEmpty()) {
            focusedSlot = null
            return
        }
        focusedSlot = preferredIndex?.let { index ->
            val from = index.coerceIn(0, slots.lastIndex)
            (available.firstOrNull { it.index >= from } ?: available.last()).value.id
        } ?: available.first().value.id
    }

    private fun isAvailable(content: WorkspaceContent): Boolean = when (content) {
        is WorkspaceContent.Window -> content.windowId in presentWindows && content.windowId !in minimized
        is WorkspaceContent.Applet, WorkspaceContent.Launcher -> true
    }

    private fun isFocusCandidate(id: SlotId): Boolean =
        workspaceOf(id) == activeWorkspaceId && entry(id)?.content?.let(::isAvailable) == true
}
