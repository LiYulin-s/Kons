package uk.yurin.kons.shell.launcher

import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.shell.workspace.SlotId
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.shell.workspace.WorkspaceContent
import uk.yurin.kons.window.WindowId

internal sealed interface ShellLaunchPhase {
    data object Browsing : ShellLaunchPhase
    data class Launching(val app: DesktopApp) : ShellLaunchPhase
    data class Failed(val app: DesktopApp, val message: String) : ShellLaunchPhase
}

internal data class LaunchReplacement(val slotId: SlotId, val window: WindowId)

/** Process lifecycle and FIFO native-window matching; slot identity belongs exclusively to the WM. */
@Stable
internal class ShellLaunchCoordinator(
    private val wm: WindowManagerState,
    private val scope: CoroutineScope,
    private val launchApp: suspend (DesktopApp) -> Result<Unit>,
    private val timeoutMillis: Long = 15_000,
) {
    private class Session(
        val slotId: SlotId,
        var requestId: Long = 0L,
        var startOrder: Long = 0L,
        var launchJob: Job? = null,
        var timeoutJob: Job? = null,
    )

    private val statesById = mutableStateMapOf<SlotId, ShellLaunchPhase>()
    private val sessions = LinkedHashMap<SlotId, Session>()
    val states: Map<SlotId, ShellLaunchPhase> get() = statesById

    private var nextRequestId = 1L
    private var nextStartOrder = 1L
    private var seen: Set<WindowId> = emptySet()

    fun toggle(): SlotId? {
        reconcileSlots()
        wm.activeLauncher()?.let {
            dismiss(it)
            return null
        }
        val id = wm.placeLauncher() ?: return null
        sessions[id] = Session(id)
        statesById[id] = ShellLaunchPhase.Browsing
        return id
    }

    /**
     * Starts launching [app] in the active workspace, reusing an existing launcher
     * slot if present or placing and starting a new launcher slot otherwise.
     */
    fun launchInActiveWorkspace(app: DesktopApp): SlotId? {
        reconcileSlots()
        val existing = wm.activeLauncher()
        val id = if (existing != null) {
            if (statesById[existing] != ShellLaunchPhase.Browsing) {
                stopSession(existing)
                sessions[existing] = Session(existing)
                statesById[existing] = ShellLaunchPhase.Browsing
            }
            existing
        } else {
            val placed = wm.placeLauncher() ?: return null
            sessions[placed] = Session(placed)
            statesById[placed] = ShellLaunchPhase.Browsing
            placed
        }
        start(id, app)
        return id
    }

    /** The timeout starts alongside process creation, not after the launcher returns. */
    fun start(slotId: SlotId, app: DesktopApp) {
        reconcileSlots()
        if (wm.entry(slotId)?.content != WorkspaceContent.Launcher) return
        val session = sessions[slotId] ?: return
        if (statesById[slotId] != ShellLaunchPhase.Browsing) return
        val requestId = nextRequestId++
        session.requestId = requestId
        session.startOrder = nextStartOrder++
        statesById[slotId] = ShellLaunchPhase.Launching(app)
        session.timeoutJob = scope.launch {
            delay(timeoutMillis)
            onTimedOut(slotId, requestId, app)
        }
        session.launchJob = scope.launch {
            val result = try {
                launchApp(app)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Result.failure(error)
            }
            result.onFailure { error ->
                if (error is CancellationException) throw error
                onFailed(slotId, requestId, app, error.message?.takeIf { it.isNotBlank() } ?: "Launch failed")
            }
        }
    }

    /** Must run before [WindowManagerState.sync], which otherwise assigns fresh windows normally. */
    fun onWindows(ids: List<WindowId>): List<LaunchReplacement> {
        reconcileSlots()
        val fresh = ids.distinct().filter { it !in seen && wm.slotId(it) == null }
        seen = ids.toSet()
        if (fresh.isEmpty()) return emptyList()
        val pending = sessions.values.filter {
            statesById[it.slotId] is ShellLaunchPhase.Launching &&
                wm.entry(it.slotId)?.content == WorkspaceContent.Launcher
        }.sortedBy { it.startOrder }
        val replacements = ArrayList<LaunchReplacement>(minOf(pending.size, fresh.size))
        for ((session, windowId) in pending.zip(fresh)) {
            if (!wm.replaceContent(session.slotId, WorkspaceContent.Window(windowId))) continue
            stopSession(session.slotId)
            replacements += LaunchReplacement(session.slotId, windowId)
        }
        return replacements
    }

    fun reconcileSlots() {
        val live = wm.workspaces.flatMap { it.slots }
            .filter { it.content == WorkspaceContent.Launcher }.mapTo(HashSet()) { it.id }
        for (id in (sessions.keys + statesById.keys).toList()) {
            if (id !in live) stopSession(id)
        }
    }

    /** Stale phase callbacks cannot remove the native window that replaced their launcher. */
    fun dismiss(slotId: SlotId) {
        if (wm.entry(slotId)?.content != WorkspaceContent.Launcher) {
            stopSession(slotId)
            return
        }
        stopSession(slotId)
        wm.removeSlot(slotId)
    }

    private fun onFailed(slotId: SlotId, requestId: Long, app: DesktopApp, message: String) {
        val session = sessions[slotId] ?: return
        if (session.requestId != requestId) return
        if (wm.entry(slotId)?.content != WorkspaceContent.Launcher) {
            stopSession(slotId)
            return
        }
        if (statesById[slotId] !is ShellLaunchPhase.Launching) return
        session.timeoutJob?.cancel()
        session.timeoutJob = null
        session.launchJob = null
        statesById[slotId] = ShellLaunchPhase.Failed(app, message)
    }

    private fun onTimedOut(slotId: SlotId, requestId: Long, app: DesktopApp) {
        val session = sessions[slotId] ?: return
        if (session.requestId != requestId) return
        if (wm.entry(slotId)?.content != WorkspaceContent.Launcher) {
            stopSession(slotId)
            return
        }
        if (statesById[slotId] !is ShellLaunchPhase.Launching) return
        session.launchJob?.cancel()
        session.launchJob = null
        session.timeoutJob = null
        statesById[slotId] = ShellLaunchPhase.Failed(app, "No window appeared")
    }

    private fun stopSession(slotId: SlotId) {
        val session = sessions.remove(slotId)
        session?.launchJob?.cancel()
        session?.timeoutJob?.cancel()
        statesById.remove(slotId)
    }
}
