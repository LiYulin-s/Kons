package uk.yurin.kons.shell.workspace

import androidx.compose.runtime.Stable
import androidx.compose.ui.focus.FocusManager
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.shell.launcher.LaunchReplacement
import uk.yurin.kons.shell.launcher.ShellLaunchCoordinator
import uk.yurin.kons.shell.launcher.ShellLaunchPhase
import uk.yurin.kons.window.WindowSlot

/** Overlay and launcher return routes share the WM's single focus owner and request serial. */
@Stable
internal class ShellFocusController(
    private val wm: WindowManagerState,
    private val coordinator: ShellLaunchCoordinator,
) {
    private val returnSlotByLauncher = mutableMapOf<SlotId, SlotId?>()
    private var overlayReturnOwner: SlotId? = null
    private var lastOverlayOpen = false
    private var lastWorkspaceId = wm.activeWorkspaceId

    fun toggleLauncher(
        windows: List<WindowSlot>,
        focusManager: FocusManager? = null,
        overlayOpen: Boolean = lastOverlayOpen,
        onCloseOverlays: () -> Unit = {},
    ): SlotId? {
        wm.activeLauncher()?.let {
            dismissLauncher(it, windows, focusManager, overlayOpen)
            return null
        }
        val returnSlot = wm.slotFocusRequest?.slotId?.takeIf { isValidActiveSlot(it, windows) }
            ?: wm.focusedSlot?.takeIf { isValidActiveSlot(it, windows) }
            ?: overlayReturnOwner?.takeIf { isValidActiveSlot(it, windows) }
        if (overlayOpen) {
            overlayReturnOwner = null
            lastOverlayOpen = false
            onCloseOverlays()
        }
        val id = coordinator.toggle() ?: return null
        returnSlotByLauncher[id] = returnSlot
        wm.focusSlot(id)
        return id
    }

    fun launchApp(
        app: DesktopApp,
        windows: List<WindowSlot>,
        focusManager: FocusManager? = null,
        overlayOpen: Boolean = lastOverlayOpen,
        onCloseOverlays: () -> Unit = {},
    ): SlotId? {
        val existing = wm.activeLauncher()
        val returnSlot = if (existing != null && existing in returnSlotByLauncher) {
            returnSlotByLauncher[existing]
        } else {
            wm.slotFocusRequest?.slotId?.takeIf { isValidActiveSlot(it, windows) }
                ?: wm.focusedSlot?.takeIf { isValidActiveSlot(it, windows) }
                ?: overlayReturnOwner?.takeIf { isValidActiveSlot(it, windows) }
        }
        if (overlayOpen) {
            overlayReturnOwner = null
            lastOverlayOpen = false
            onCloseOverlays()
        }
        val id = coordinator.launchInActiveWorkspace(app) ?: return null
        returnSlotByLauncher[id] = returnSlot
        wm.focusSlot(id)
        return id
    }

    fun dismissLauncher(
        slotId: SlotId,
        windows: List<WindowSlot>,
        focusManager: FocusManager? = null,
        overlayOpen: Boolean = lastOverlayOpen,
    ) {
        if (wm.entry(slotId)?.content != WorkspaceContent.Launcher) return
        val ownedFocus = wm.focusedSlot == slotId || wm.slotFocusRequest?.slotId == slotId
        val savedReturn = returnSlotByLauncher.remove(slotId)
        if (overlayReturnOwner == slotId) overlayReturnOwner = savedReturn
        coordinator.dismiss(slotId)
        if (ownedFocus) {
            focusManager?.clearFocus(force = true)
            if (!overlayOpen) restoreActiveFocus(savedReturn, windows)
        }
    }

    fun onOverlayStateChanged(
        overlayOpen: Boolean,
        windows: List<WindowSlot>,
        focusManager: FocusManager? = null,
    ) {
        if (overlayOpen == lastOverlayOpen) return
        lastOverlayOpen = overlayOpen
        if (overlayOpen) {
            overlayReturnOwner = wm.slotFocusRequest?.slotId?.takeIf { isValidActiveSlot(it, windows) }
                ?: wm.focusedSlot?.takeIf { isValidActiveSlot(it, windows) }
            wm.clearSlotFocusRequest()
        } else {
            val owner = overlayReturnOwner
            overlayReturnOwner = null
            restoreActiveFocus(owner, windows)
        }
    }

    fun onWorkspaceChanged(
        activeWorkspaceId: WorkspaceId,
        windows: List<WindowSlot>,
        focusManager: FocusManager? = null,
    ) {
        if (activeWorkspaceId == lastWorkspaceId) return
        lastWorkspaceId = activeWorkspaceId
        coordinator.reconcileSlots()
        returnSlotByLauncher.keys.retainAll(coordinator.states.keys)
        if (lastOverlayOpen) return
        if (wm.slotFocusRequest?.slotId?.let { isValidActiveSlot(it, windows) } == true) return
        focusManager?.clearFocus(force = true)
        val launcher = wm.activeLauncher()?.takeIf { it in coordinator.states && isValidActiveSlot(it, windows) }
        val target = launcher ?: focusableIds(windows).firstOrNull()
        if (target != null) wm.requestActivateSlot(target)
    }

    fun onWindowsChanged(
        windows: List<WindowSlot>,
        focusManager: FocusManager? = null,
    ): List<LaunchReplacement> {
        val eligible = wm.slotFocusRequest?.slotId?.takeIf { wm.entry(it)?.content == WorkspaceContent.Launcher }
            ?: wm.focusedSlot?.takeIf { wm.entry(it)?.content == WorkspaceContent.Launcher }
        val ids = windows.filter { it.isAlive && it.isMapped }.map { it.id }
        val replacements = coordinator.onWindows(ids)
        wm.sync(ids)
        coordinator.reconcileSlots()
        for (replacement in replacements) returnSlotByLauncher.remove(replacement.slotId)
        // The overlay return owner needs no conversion: replacement changes content, not ownership.
        if (!lastOverlayOpen && eligible != null && replacements.any { it.slotId == eligible } &&
            isValidActiveSlot(eligible, windows)
        ) {
            focusManager?.clearFocus(force = true)
            if (wm.slotFocusRequest?.slotId != eligible) wm.requestActivateSlot(eligible)
        }
        return replacements
    }

    private fun restoreActiveFocus(preferred: SlotId?, windows: List<WindowSlot>) {
        if (wm.slotFocusRequest?.slotId?.let { isValidActiveSlot(it, windows) } == true) return
        val current = wm.focusedSlot?.takeIf { isValidActiveSlot(it, windows) }
        val target = preferred?.takeIf { isValidActiveSlot(it, windows) }
            ?: current ?: focusableIds(windows).firstOrNull()
        if (target != null) wm.requestActivateSlot(target)
    }

    private fun focusableIds(windows: List<WindowSlot>): List<SlotId> {
        val available = wm.activeSlots().filter { isValidActiveSlot(it, windows) }
        val exclusive = wm.fullscreenSlot?.takeIf { it in available }
            ?: wm.maximizedSlot?.takeIf { it in available }
        return if (exclusive != null) listOf(exclusive) else available
    }

    private fun isValidActiveSlot(id: SlotId, windows: List<WindowSlot>): Boolean {
        if (id !in wm.activeSlots()) return false
        val content = wm.entry(id)?.content ?: return false
        if (content !is WorkspaceContent.Window) return true
        val window = windows.firstOrNull { it.id == content.windowId } ?: return false
        return window.isAlive && window.isMapped && window.hasValidHints()
    }
}
