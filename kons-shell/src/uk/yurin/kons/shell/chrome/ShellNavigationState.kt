package uk.yurin.kons.shell.chrome

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.navigation3.runtime.NavBackStack
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.shell.interaction.ShellDragState
import uk.yurin.kons.shell.preview.ShellPreview
import uk.yurin.kons.shell.settings.SettingsRoute
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.window.WindowId

internal enum class ActiveDrawer { None, Left, Top, Right }

internal class ShellNavigationState(
    preview: ShellPreview,
    private val wm: WindowManagerState,
    private val drag: ShellDragState,
) {
    val notificationShade = NotificationShadeState(preview.shadeStage ?: ShadeStage.Closed)
    var activeDrawer by mutableStateOf(preview.activeDrawer)
    val settingsBackStack = NavBackStack<SettingsRoute>(
        if (preview.openSettings) SettingsRoute.Home else SettingsRoute.ControlCenter,
    )
    var shortcutSheetOpen by mutableStateOf(false)
    var selectedTopbarApplet by mutableStateOf<AppletSpec<*>?>(null)
    var previewMenuWindow by mutableStateOf<WindowId?>(null)
    /** Any visible shell panel: an open drawer, top-bar popover, sheet or shade. */
    val panelOpen: Boolean
        get() = activeDrawer != ActiveDrawer.None || selectedTopbarApplet != null ||
            shortcutSheetOpen || notificationShade.isVisible

    /**
     * Panels that actually own the keyboard focus. A popover of an applet that
     * preserves editor focus is visible chrome but never a focus owner.
     */
    val ownsKeyboardFocus: Boolean
        get() = activeDrawer != ActiveDrawer.None || shortcutSheetOpen || notificationShade.isVisible ||
            selectedTopbarApplet?.let { !it.preservesEditorFocus } == true

    private fun select(drawer: ActiveDrawer, applet: AppletSpec<*>?) {
        if (drawer != ActiveDrawer.Right) notificationShade.request(ShadeStage.Closed)
        activeDrawer = drawer
        selectedTopbarApplet = applet
        if (drawer != ActiveDrawer.None || applet != null) shortcutSheetOpen = false
    }

    fun closePanels() {
        shortcutSheetOpen = false
        select(ActiveDrawer.None, null)
    }

    fun openDrawer(drawer: ActiveDrawer) {
        if (drawer == ActiveDrawer.Right) {
            openNotifications()
        } else {
            exitFullscreenFor(drawer)
            select(drawer, null)
        }
    }

    private fun exitFullscreenFor(drawer: ActiveDrawer) {
        // Only drag-opened workspace sheets may cover an existing fullscreen slot.
        if (drawer != ActiveDrawer.Top || !drag.isActive) {
            wm.fullscreenSlot?.takeIf { wm.workspaceOf(it) == wm.activeWorkspaceId }
                ?.let { wm.setFullscreen(it, false) }
        }
    }

    fun selectTopbarApplet(applet: AppletSpec<*>?) {
        if (applet != null) select(ActiveDrawer.None, applet) else selectedTopbarApplet = null
    }

    private fun resetNotificationRoute() {
        settingsBackStack.clear()
        settingsBackStack.add(SettingsRoute.ControlCenter)
    }

    private fun openNotificationShade(stage: ShadeStage) {
        exitFullscreenFor(ActiveDrawer.Right)
        select(ActiveDrawer.Right, null)
        notificationShade.request(stage)
    }

    fun openNotifications() {
        resetNotificationRoute()
        openNotificationShade(ShadeStage.Notifications)
    }

    fun expandNotificationControls() {
        openNotificationShade(ShadeStage.Controls)
    }

    fun collapseNotificationControls() {
        openNotificationShade(ShadeStage.Notifications)
    }

    fun beginNotificationShadeDrag() {
        if (activeDrawer != ActiveDrawer.Right) resetNotificationRoute()
        exitFullscreenFor(ActiveDrawer.Right)
        select(ActiveDrawer.Right, null)
    }

    fun finishNotificationShadeDrag(stage: ShadeStage, requestSerial: Long) {
        if (activeDrawer != ActiveDrawer.Right || notificationShade.requestSerial != requestSerial) return
        notificationShade.completeDrag(stage)
        if (stage == ShadeStage.Closed) activeDrawer = ActiveDrawer.None
    }

    fun openAppletSettings() {
        resetNotificationRoute()
        settingsBackStack.add(SettingsRoute.Home)
        settingsBackStack.add(SettingsRoute.Applets)
        openNotificationShade(ShadeStage.Controls)
    }

    fun toggleDrawer(drawer: ActiveDrawer) {
        if (activeDrawer == drawer) {
            closePanels()
        } else {
            openDrawer(drawer)
        }
    }

    fun closeDrawer(drawer: ActiveDrawer) {
        if (activeDrawer == drawer) {
            if (drawer == ActiveDrawer.Right) notificationShade.request(ShadeStage.Closed)
            activeDrawer = ActiveDrawer.None
        }
    }

    fun openShortcuts() {
        closePanels()
        shortcutSheetOpen = true
    }

    fun toggleShortcuts() {
        if (shortcutSheetOpen) {
            shortcutSheetOpen = false
        } else {
            openShortcuts()
        }
    }

    fun openShortcutSettings() {
        resetNotificationRoute()
        settingsBackStack.add(SettingsRoute.Home)
        settingsBackStack.add(SettingsRoute.Keybinds)
        openNotificationShade(ShadeStage.Controls)
    }

    fun toggleControlCenter() {
        if (activeDrawer == ActiveDrawer.Right &&
            settingsBackStack.lastOrNull() == SettingsRoute.ControlCenter &&
            notificationShade.requestedStage == ShadeStage.Controls
        ) {
            closeDrawer(ActiveDrawer.Right)
        } else {
            resetNotificationRoute()
            openNotificationShade(ShadeStage.Controls)
        }
    }

    fun toggleSettings() {
        if (activeDrawer == ActiveDrawer.Right &&
            settingsBackStack.lastOrNull() == SettingsRoute.Home
        ) {
            closeDrawer(ActiveDrawer.Right)
        } else {
            resetNotificationRoute()
            settingsBackStack.add(SettingsRoute.Home)
            openNotificationShade(ShadeStage.Controls)
        }
    }
}

@Composable
internal fun rememberShellNavigation(
    preview: ShellPreview,
    wm: WindowManagerState,
    drag: ShellDragState,
): ShellNavigationState = remember(preview, wm, drag) { ShellNavigationState(preview, wm, drag) }
