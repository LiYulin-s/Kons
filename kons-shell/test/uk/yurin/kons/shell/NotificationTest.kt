package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import uk.yurin.kons.notification.NotificationEvent
import uk.yurin.kons.notification.NotificationHost
import uk.yurin.kons.notification.NotificationOrigin
import uk.yurin.kons.notification.NotificationsAdapter
import uk.yurin.kons.scope.ShellNotificationAction
import uk.yurin.kons.shell.notification.NotificationCenterSection
import uk.yurin.kons.shell.notification.NotificationToastOverlay
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.shell.workspace.WorkspaceId
import uk.yurin.kons.shell.workspace.WorkspaceSwitchIndicator

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class NotificationTest {
    private var time = 0L

    @AfterEach
    fun resetClock() {
        SceneDispatcher.reset()
    }

    private fun ImageComposeScene.frame(deltaMs: Long = 16) {
        Snapshot.sendApplyNotifications()
        time += deltaMs
        SceneDispatcher.advanceTo(time)
        render(time * 1_000_000).close()
    }

    private fun ImageComposeScene.click(at: Offset) {
        time += 10
        sendPointerEvent(
            PointerEventType.Press,
            at,
            timeMillis = time,
            buttons = PointerButtons(isPrimaryPressed = true),
            button = PointerButton.Primary,
        )
        frame()
        time += 10
        sendPointerEvent(
            PointerEventType.Release,
            at,
            timeMillis = time,
            buttons = PointerButtons(isPrimaryPressed = false),
            button = PointerButton.Primary,
        )
        frame()
    }

    private fun findText(node: SemanticsNode, text: String): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true) return node
        return node.children.firstNotNullOfOrNull { findText(it, text) }
    }

    private fun findByTag(node: SemanticsNode, tag: String): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.TestTag) == tag) return node
        return node.children.firstNotNullOfOrNull { findByTag(it, tag) }
    }

    @Test
    fun toastOverlayAndNotificationCenterRenderAndInvokeActions() {
        val scope = CoroutineScope(SceneDispatcher + SupervisorJob())
        try {
            val host = NotificationHost(scope = scope, defaultTimeoutMs = 5_000L)
            val invoked = mutableListOf<Pair<UInt, String>>()
            host.subscribe { event ->
                if (event is NotificationEvent.ActionInvoked) invoked += event.item.id to event.actionKey
            }
            val notifications = NotificationsAdapter(host)
            notifications.post(summary = "Later reminder", appName = "Calendar")
            val id = notifications.post(
                appName = "Calendar",
                summary = "Team Sync",
                body = "Starts in 5 minutes",
                actions = listOf(ShellNotificationAction("join", "Join call")),
            )
            val scene = ImageComposeScene(600, 700) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        NotificationCenterSection(host = host)
                        NotificationToastOverlay(host = host)
                    }
                }
            }
            try {
                scene.frame()
                val root = scene.semanticsOwners.single().rootSemanticsNode
                assertNotNull(findText(root, "Team Sync"))
                val toast = requireNotNull(findByTag(root, "notification-toast-overlay"))
                val joinButton = requireNotNull(findText(toast, "Join call"))
                scene.click(joinButton.boundsInRoot.center)
                assertEquals(listOf(id to "join"), invoked)
                assertEquals(1, host.notifications.size)

                val clearAll = requireNotNull(findByTag(scene.semanticsOwners.single().rootSemanticsNode, "clear-notifications-button"))
                scene.click(clearAll.boundsInRoot.center)
                assertTrue(host.notifications.isEmpty())
                assertNotNull(findText(scene.semanticsOwners.single().rootSemanticsNode, "No notifications"))
            } finally {
                scene.close()
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun retainedPortalCardClickCannotActivateAReplacementWithTheSameNumericId() {
        val scope = CoroutineScope(SceneDispatcher + SupervisorJob())
        val host = NotificationHost(scope)
        val origin = NotificationOrigin.Portal("uk.yurin.kons.NotificationTest", "same-id")
        val invoked = mutableListOf<NotificationEvent.ActionInvoked>()
        val subscription = host.subscribe { if (it is NotificationEvent.ActionInvoked) invoked += it }
        val id = host.notify("Portal app", 0u, "", "Old", "", listOf("default", "Open"), origin = origin)
        val scene = ImageComposeScene(600, 400) {
            MaterialTheme { NotificationToastOverlay(host) }
        }
        try {
            scene.frame()
            val oldCard = assertNotNull(findByTag(scene.semanticsOwners.single().rootSemanticsNode, "notification-card-$id"))
            val staleClick = assertNotNull(oldCard.config.getOrNull(SemanticsActions.OnClick)?.action)
            host.notify("Portal app", id, "", "New", "", listOf("default", "Open new"), origin = origin)
            val replacement = host.notifications.single()
            assertTrue(staleClick())
            assertTrue(invoked.isEmpty(), "A remembered default key must not act on the new revision")
            assertEquals(replacement.generation, host.notifications.single().generation)
            scene.frame()
            val currentCard = assertNotNull(findByTag(scene.semanticsOwners.single().rootSemanticsNode, "notification-card-$id"))
            val point = currentCard.boundsInRoot.center
            time += 10
            scene.sendPointerEvent(
                PointerEventType.Press, point, timeMillis = time,
                buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary,
            )
            scene.frame()
            host.notify("Portal app", id, "", "Newest", "", listOf("default", "Open newest"), origin = origin)
            val newest = host.notifications.single()
            scene.frame()
            time += 10
            scene.sendPointerEvent(
                PointerEventType.Release, point, timeMillis = time,
                buttons = PointerButtons(isPrimaryPressed = false), button = PointerButton.Primary,
            )
            scene.frame()
            assertTrue(invoked.isEmpty(), "An old physical press must not activate a replacement")
            val newestCard = assertNotNull(findByTag(scene.semanticsOwners.single().rootSemanticsNode, "notification-card-$id"))
            assertTrue(assertNotNull(newestCard.config.getOrNull(SemanticsActions.OnClick)?.action).invoke())
            assertEquals(newest.generation, invoked.single().item.generation)
        } finally {
            subscription.close()
            scene.close()
            scope.cancel()
        }
    }

    @Test
    fun workspaceSwitchIndicatorRendersAndTearsDownCleanly() {
        val wm = WindowManagerState(3)
        val scene = ImageComposeScene(600, 400) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    WorkspaceSwitchIndicator(wm)
                }
            }
        }
        try {
            scene.frame()
            assertNull(findByTag(scene.semanticsOwners.single().rootSemanticsNode, "workspace-switch-indicator"))
            wm.activate(WorkspaceId(2))
            repeat(5) { scene.frame() }
            assertNotNull(findByTag(scene.semanticsOwners.single().rootSemanticsNode, "workspace-switch-indicator"))
            assertNotNull(findText(scene.semanticsOwners.single().rootSemanticsNode, "Workspace 2"))
            wm.finishWorkspaceSwitch(wm.workspaceSwitchToken)
            repeat(15) { scene.frame() }
            assertNull(wm.animatingWorkspaceSwitch)
            assertNull(findByTag(scene.semanticsOwners.single().rootSemanticsNode, "workspace-switch-indicator"))
        } finally {
            scene.close()
        }
    }
}
