package uk.yurin.kons.shell

import androidx.compose.foundation.gestures.snapTo
import androidx.compose.ui.geometry.Offset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import uk.yurin.kons.shell.applets.brightness.BrightnessApplet
import uk.yurin.kons.shell.chrome.ActiveDrawer
import uk.yurin.kons.shell.chrome.ShadeStage
import uk.yurin.kons.shell.chrome.ShellNavigationState
import uk.yurin.kons.shell.interaction.ShellDragState
import uk.yurin.kons.shell.preview.ShellPreview
import uk.yurin.kons.shell.settings.SettingsRoute
import uk.yurin.kons.shell.workspace.WindowManagerState

class NotificationShadeNavigationTest {
    private fun navigation(preview: ShellPreview = ShellPreview.None) =
        ShellNavigationState(preview, WindowManagerState(), ShellDragState())

    @Test
    fun notificationEntryPointsResetSettingsAndStartAtFirstStage() {
        val navigation = navigation()
        navigation.openAppletSettings()
        navigation.closeDrawer(ActiveDrawer.Right)
        navigation.openNotifications()
        assertEquals(ShadeStage.Notifications, navigation.notificationShade.requestedStage)
        assertEquals(ActiveDrawer.Right, navigation.activeDrawer)
        assertEquals(listOf<SettingsRoute>(SettingsRoute.ControlCenter), navigation.settingsBackStack.toList())

        navigation.openShortcutSettings()
        navigation.toggleDrawer(ActiveDrawer.Right)
        assertEquals(ShadeStage.Closed, navigation.notificationShade.requestedStage)
        navigation.toggleDrawer(ActiveDrawer.Right)
        assertEquals(ShadeStage.Notifications, navigation.notificationShade.requestedStage)
        assertEquals(listOf<SettingsRoute>(SettingsRoute.ControlCenter), navigation.settingsBackStack.toList())

        navigation.openAppletSettings()
        navigation.openDrawer(ActiveDrawer.Right)
        assertEquals(ShadeStage.Notifications, navigation.notificationShade.requestedStage)
        assertEquals(listOf<SettingsRoute>(SettingsRoute.ControlCenter), navigation.settingsBackStack.toList())
    }

    @Test
    fun stageCommandsPreserveTheControlCenterRoute() {
        val navigation = navigation()
        navigation.openNotifications()
        val firstRequest = navigation.notificationShade.requestSerial
        navigation.expandNotificationControls()
        assertEquals(ShadeStage.Controls, navigation.notificationShade.requestedStage)
        assertEquals(firstRequest + 1, navigation.notificationShade.requestSerial)
        navigation.collapseNotificationControls()
        assertEquals(ShadeStage.Notifications, navigation.notificationShade.requestedStage)
        assertEquals(ActiveDrawer.Right, navigation.activeDrawer)
        assertEquals(listOf<SettingsRoute>(SettingsRoute.ControlCenter), navigation.settingsBackStack.toList())
    }

    @Test
    fun directSettingsEntriesOpenControlsAndKeepTheirBackstacks() {
        val navigation = navigation()
        navigation.selectTopbarApplet(BrightnessApplet)
        navigation.openAppletSettings()
        assertEquals(ShadeStage.Controls, navigation.notificationShade.requestedStage)
        assertEquals(ActiveDrawer.Right, navigation.activeDrawer)
        assertNull(navigation.selectedTopbarApplet)
        assertEquals(
            listOf(SettingsRoute.ControlCenter, SettingsRoute.Home, SettingsRoute.Applets),
            navigation.settingsBackStack.toList(),
        )

        navigation.openShortcuts()
        navigation.openShortcutSettings()
        assertFalse(navigation.shortcutSheetOpen)
        assertEquals(ShadeStage.Controls, navigation.notificationShade.requestedStage)
        assertEquals(ActiveDrawer.Right, navigation.activeDrawer)
        assertEquals(
            listOf(SettingsRoute.ControlCenter, SettingsRoute.Home, SettingsRoute.Keybinds),
            navigation.settingsBackStack.toList(),
        )
    }

    @Test
    fun closeCommandsSkipTheIntermediateNotificationsStage() {
        val closeCommands = listOf<(ShellNavigationState) -> Unit>(
            { it.closeDrawer(ActiveDrawer.Right) },
            { it.closePanels() },
            { it.toggleDrawer(ActiveDrawer.Right) },
        )
        for (close in closeCommands) {
            val navigation = navigation(ShellPreview.Applets)
            val previousRequest = navigation.notificationShade.requestSerial
            close(navigation)
            assertEquals(ShadeStage.Closed, navigation.notificationShade.requestedStage)
            assertEquals(ActiveDrawer.None, navigation.activeDrawer)
            assertTrue(navigation.notificationShade.requestSerial > previousRequest)
        }
    }

    @Test
    fun dragBeginsWithoutCommandAndResetsClosedSettingsRoute() {
        val navigation = navigation()
        navigation.openAppletSettings()
        navigation.openShortcuts()
        val previousRequest = navigation.notificationShade.requestSerial
        navigation.beginNotificationShadeDrag()
        assertEquals(ActiveDrawer.Right, navigation.activeDrawer)
        assertFalse(navigation.shortcutSheetOpen)
        assertEquals(ShadeStage.Closed, navigation.notificationShade.requestedStage)
        assertEquals(previousRequest, navigation.notificationShade.requestSerial)
        assertEquals(listOf<SettingsRoute>(SettingsRoute.ControlCenter), navigation.settingsBackStack.toList())

        navigation.openShortcutSettings()
        val settingsRoute = navigation.settingsBackStack.toList()
        val settingsRequest = navigation.notificationShade.requestSerial
        navigation.beginNotificationShadeDrag()
        assertEquals(settingsRoute, navigation.settingsBackStack.toList())
        assertEquals(settingsRequest, navigation.notificationShade.requestSerial)
    }

    @Test
    fun dragCompletionChangesSemanticStageWithoutCreatingAnimationRequest() {
        val navigation = navigation()
        val request = navigation.notificationShade.requestSerial
        navigation.beginNotificationShadeDrag()
        navigation.finishNotificationShadeDrag(ShadeStage.Notifications, request)
        assertEquals(ShadeStage.Notifications, navigation.notificationShade.requestedStage)
        assertEquals(ActiveDrawer.Right, navigation.activeDrawer)
        assertEquals(request, navigation.notificationShade.requestSerial)

        navigation.beginNotificationShadeDrag()
        navigation.finishNotificationShadeDrag(ShadeStage.Controls, request)
        assertEquals(ShadeStage.Controls, navigation.notificationShade.requestedStage)
        assertEquals(request, navigation.notificationShade.requestSerial)
        navigation.beginNotificationShadeDrag()
        navigation.finishNotificationShadeDrag(ShadeStage.Closed, request)
        assertEquals(ShadeStage.Closed, navigation.notificationShade.requestedStage)
        assertEquals(ActiveDrawer.None, navigation.activeDrawer)
        assertEquals(request, navigation.notificationShade.requestSerial)

        navigation.finishNotificationShadeDrag(ShadeStage.Controls, request)
        assertEquals(ShadeStage.Closed, navigation.notificationShade.requestedStage)
        assertEquals(ActiveDrawer.None, navigation.activeDrawer)
    }

    @Test
    fun staleDragCompletionCannotReverseAnExternalCommandOrReopening() {
        val navigation = navigation()
        navigation.openNotifications()
        navigation.beginNotificationShadeDrag()
        val staleRequest = navigation.notificationShade.requestSerial
        navigation.expandNotificationControls()
        navigation.finishNotificationShadeDrag(ShadeStage.Notifications, staleRequest)
        assertEquals(ShadeStage.Controls, navigation.notificationShade.requestedStage)

        val openingRequest = navigation.notificationShade.requestSerial
        navigation.closePanels()
        navigation.finishNotificationShadeDrag(ShadeStage.Controls, openingRequest)
        assertEquals(ShadeStage.Closed, navigation.notificationShade.requestedStage)
        assertEquals(ActiveDrawer.None, navigation.activeDrawer)
        navigation.openNotifications()
        val currentRequest = navigation.notificationShade.requestSerial
        navigation.finishNotificationShadeDrag(ShadeStage.Controls, openingRequest)
        assertEquals(ShadeStage.Notifications, navigation.notificationShade.requestedStage)
        assertEquals(ActiveDrawer.Right, navigation.activeDrawer)
        assertEquals(currentRequest, navigation.notificationShade.requestSerial)
    }

    @Test
    fun competingSurfacesCloseShadeAndRejectItsLateDragCompletion() {
        val openCommands = listOf<(ShellNavigationState) -> Unit>(
            { it.openDrawer(ActiveDrawer.Left) },
            { it.openDrawer(ActiveDrawer.Top) },
            { it.selectTopbarApplet(BrightnessApplet) },
            { it.openShortcuts() },
            { it.toggleShortcuts() },
        )
        for (open in openCommands) {
            val navigation = navigation(ShellPreview.Applets)
            navigation.beginNotificationShadeDrag()
            val request = navigation.notificationShade.requestSerial
            open(navigation)
            val drawer = navigation.activeDrawer
            val applet = navigation.selectedTopbarApplet
            val shortcuts = navigation.shortcutSheetOpen
            navigation.finishNotificationShadeDrag(ShadeStage.Controls, request)
            assertEquals(ShadeStage.Closed, navigation.notificationShade.requestedStage)
            assertTrue(navigation.notificationShade.requestSerial > request)
            assertEquals(drawer, navigation.activeDrawer)
            assertEquals(applet, navigation.selectedTopbarApplet)
            assertEquals(shortcuts, navigation.shortcutSheetOpen)
        }
    }

    @Test
    fun openingShadeClosesCompetingPanelsAndShortcutToggleDoesNotReopenIt() {
        val navigation = navigation()
        navigation.openShortcuts()
        navigation.openNotifications()
        assertFalse(navigation.shortcutSheetOpen)
        navigation.selectTopbarApplet(BrightnessApplet)
        navigation.beginNotificationShadeDrag()
        assertNull(navigation.selectedTopbarApplet)
        assertEquals(ActiveDrawer.Right, navigation.activeDrawer)

        navigation.toggleShortcuts()
        assertTrue(navigation.shortcutSheetOpen)
        assertEquals(ShadeStage.Closed, navigation.notificationShade.requestedStage)
        navigation.toggleShortcuts()
        assertFalse(navigation.shortcutSheetOpen)
        assertEquals(ActiveDrawer.None, navigation.activeDrawer)
        assertEquals(ShadeStage.Closed, navigation.notificationShade.requestedStage)
    }

    @Test
    fun exitingShadeKeepsPanelFocusUntilThePhysicalOffsetCloses() = runBlocking {
        val navigation = navigation(ShellPreview.Applets)
        navigation.notificationShade.updateAnchors(320f, 600f, allowNotifications = true)
        navigation.notificationShade.draggableState.snapTo(ShadeStage.Controls)
        navigation.closePanels()
        assertEquals(ActiveDrawer.None, navigation.activeDrawer)
        assertEquals(ShadeStage.Closed, navigation.notificationShade.requestedStage)
        assertTrue(navigation.panelOpen)

        navigation.notificationShade.draggableState.snapTo(ShadeStage.Closed)
        assertFalse(navigation.panelOpen)
    }

    @Test
    fun shadeOpeningExitsFullscreenButSlotDragKeepsWorkspaceSheetException() {
        val wm = WindowManagerState()
        val drag = ShellDragState()
        val slot = assertNotNull(wm.addApplet(BrightnessApplet))
        val navigation = ShellNavigationState(ShellPreview.None, wm, drag)
        wm.setFullscreen(slot, true)
        navigation.openNotifications()
        assertNull(wm.fullscreenSlot)

        wm.setFullscreen(slot, true)
        drag.startSlot(slot, Offset.Zero)
        navigation.openDrawer(ActiveDrawer.Top)
        assertEquals(slot, wm.fullscreenSlot)
        drag.cancel()
        navigation.beginNotificationShadeDrag()
        assertNull(wm.fullscreenSlot)
    }

    @Test
    fun previewsAndEnvironmentAliasesKeepNotificationsAndControlsDistinct() {
        for (preview in listOf(ShellPreview.Settings, ShellPreview.Applets)) {
            val navigation = navigation(preview)
            assertEquals(ActiveDrawer.Right, navigation.activeDrawer)
            assertEquals(ShadeStage.Controls, navigation.notificationShade.requestedStage)
        }
        assertEquals(SettingsRoute.Home, navigation(ShellPreview.Settings).settingsBackStack.last())
        assertEquals(SettingsRoute.ControlCenter, navigation(ShellPreview.Applets).settingsBackStack.last())
        assertEquals(ShadeStage.Notifications, navigation(ShellPreview.Notifications).notificationShade.requestedStage)
        assertEquals(ShellPreview.Notifications, ShellPreview.fromEnvironment("notifications"))
        for (alias in listOf("apps", "launcher", "applets", "brightness")) {
            assertEquals(ShellPreview.Applets, ShellPreview.fromEnvironment(alias))
        }
        assertEquals(ShellPreview.Settings, ShellPreview.fromEnvironment("settings"))
        assertEquals(ShellPreview.Settings, ShellPreview.fromEnvironment("theme"))
        assertEquals(ShellPreview.Windows, ShellPreview.fromEnvironment("windows"))
        assertEquals(ShellPreview.Workspaces, ShellPreview.fromEnvironment("workspaces"))
        assertEquals(ShellPreview.WindowMenu, ShellPreview.fromEnvironment("menu"))
        assertEquals(ShellPreview.None, ShellPreview.fromEnvironment(null))
        assertEquals(ShellPreview.None, ShellPreview.fromEnvironment("unknown"))
        for (preview in listOf(ShellPreview.None, ShellPreview.Windows, ShellPreview.Workspaces, ShellPreview.WindowMenu)) {
            assertEquals(ShadeStage.Closed, navigation(preview).notificationShade.requestedStage)
        }
    }
}
