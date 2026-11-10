package uk.yurin.kons.notification

import com.monkopedia.sdbus.Variant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import uk.yurin.kons.scope.NotificationLevel
import uk.yurin.kons.scope.ShellNotificationAction

class NotificationTest {
    @AfterEach
    fun resetClock() {
        SceneDispatcher.reset()
    }

    @Test
    fun notifyAllocatesReplacesRespectsDoNotDisturbAndEmitsSignals() {
        val scope = CoroutineScope(SceneDispatcher + SupervisorJob())
        try {
            val closed = mutableListOf<Pair<UInt, UInt>>()
            val actions = mutableListOf<Pair<UInt, String>>()
            val host = NotificationHost(scope = scope, defaultTimeoutMs = 1_000L) { 1234L }
            host.onSignalClosed = { id, reason -> closed += id to reason }
            host.onSignalAction = { id, key -> actions += id to key }

            val id1 = host.notify(
                appName = "Chat",
                replacesId = 0u,
                appIcon = "",
                summary = "<b>Alice</b>",
                body = "Hello &amp; welcome<br/>Line 2",
                actions = listOf("default", "Open", "reply", "Reply"),
                hints = mapOf("urgency" to Variant(1.toUByte())),
                expireTimeout = -1,
            )
            assertEquals(1u, id1)
            assertEquals(1, host.notifications.size)
            assertEquals(1, host.activePopups.size)
            assertEquals("Alice", host.notifications.single().summary)
            assertEquals("Hello & welcome\nLine 2", host.notifications.single().body)
            assertEquals(1, host.unreadCount)

            // Replacing the same ID updates in place without duplicating.
            val replaced = host.notify(
                appName = "Chat",
                replacesId = id1,
                appIcon = "",
                summary = "Alice updated",
                body = "Updated message",
                actions = listOf("reply", "Reply"),
            )
            assertEquals(id1, replaced)
            assertEquals(1, host.notifications.size)
            assertEquals("Alice updated", host.notifications.single().summary)

            // Popup expiration removes from activePopups but keeps non-transient notification in history.
            SceneDispatcher.advanceTo(1_500L)
            assertTrue(host.activePopups.isEmpty(), "popup expires after timeout")
            assertEquals(1, host.notifications.size, "non-transient notification remains in history")
            assertTrue(closed.isEmpty())

            // Do Not Disturb suppresses normal popups while critical notifications still pop up.
            host.setDoNotDisturb(true)
            val id2 = host.notify(
                appName = "Mail",
                replacesId = 0u,
                appIcon = "",
                summary = "Newsletter",
                body = "Quiet body",
                actions = emptyList(),
            )
            assertEquals(2u, id2)
            assertTrue(host.activePopups.isEmpty(), "DND suppresses normal popup")
            assertEquals(2, host.notifications.size)

            val id3 = host.notify(
                appName = "Security",
                replacesId = 0u,
                appIcon = "",
                summary = "Critical alert",
                body = "Battery critical",
                actions = listOf("ack", "Acknowledge"),
                hints = mapOf("urgency" to Variant(2.toUByte())),
                expireTimeout = 0,
            )
            assertEquals(3u, id3)
            assertEquals(listOf(id3), host.activePopups.map { it.id }, "critical notification bypasses DND")

            // Invoking an action emits ActionInvoked and dismisses non-resident notification.
            host.invokeAction(id3, "ack")
            assertEquals(listOf(id3 to "ack"), actions)
            assertEquals(listOf(id3 to NotificationCloseReason.Dismissed.code), closed)
            assertFalse(host.notifications.any { it.id == id3 })

            // D-Bus CloseNotification emits ClosedByCall.
            host.closeFromDbus(id2)
            assertEquals(id2 to NotificationCloseReason.ClosedByCall.code, closed.last())
            assertEquals(listOf(id1), host.notifications.map { it.id })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun residentActionsRemainReadAndTransientNotificationsExpireFromHistory() {
        val scope = CoroutineScope(SceneDispatcher + SupervisorJob())
        try {
            val closed = mutableListOf<Pair<UInt, UInt>>()
            val invoked = mutableListOf<Pair<UInt, String>>()
            val host = NotificationHost(scope)
            host.onSignalClosed = { id, reason -> closed += id to reason }
            host.onSignalAction = { id, action -> invoked += id to action }
            val residentId = host.notify(
                appName = "Calendar",
                replacesId = 0u,
                appIcon = "",
                summary = "Meeting",
                body = "",
                actions = listOf("join", "Join call"),
                hints = mapOf("resident" to Variant(true)),
            )
            host.invokeAction(residentId, "join")
            assertEquals(listOf(residentId to "join"), invoked)
            assertEquals(residentId, host.notifications.single().id)
            assertTrue(host.notifications.single().read)
            assertEquals(0, host.unreadCount)
            assertTrue(host.activePopups.isEmpty())
            assertTrue(closed.isEmpty())

            val transientId = host.notify(
                appName = "Transfer",
                replacesId = 0u,
                appIcon = "",
                summary = "Complete",
                body = "",
                actions = emptyList(),
                hints = mapOf("transient" to Variant(true)),
                expireTimeout = 250,
            )
            SceneDispatcher.advanceTo(249L)
            assertTrue(host.activePopups.any { it.id == transientId })
            SceneDispatcher.advanceTo(250L)
            assertEquals(listOf(residentId), host.notifications.map { it.id })
            assertEquals(listOf(transientId to NotificationCloseReason.Expired.code), closed)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun zeroTimeoutUsesFallbackWhileCriticalNotificationsRemainVisible() {
        val scope = CoroutineScope(SceneDispatcher + SupervisorJob())
        try {
            val host = NotificationHost(scope)
            val normalId = host.notify(
                appName = "Mail",
                replacesId = 0u,
                appIcon = "",
                summary = "Message",
                body = "",
                actions = emptyList(),
                expireTimeout = 0,
            )
            val criticalId = host.notify(
                appName = "System",
                replacesId = 0u,
                appIcon = "",
                summary = "Critical",
                body = "",
                actions = emptyList(),
                hints = mapOf("urgency" to Variant(2.toUByte())),
                expireTimeout = 0,
            )
            SceneDispatcher.advanceTo(ZeroTimeoutFallbackMs - 1L)
            assertEquals(setOf(normalId, criticalId), host.activePopups.map { it.id }.toSet())
            SceneDispatcher.advanceTo(ZeroTimeoutFallbackMs)
            assertEquals(listOf(criticalId), host.activePopups.map { it.id })
            assertEquals(2, host.notifications.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun markupIsStrippedWithoutDroppingReadableText() {
        assertEquals("", stripNotificationMarkup(""))
        assertEquals(
            "Bold italic under link\n<quoted> \"double\" 'single' &",
            stripNotificationMarkup(
                "<b>Bold</b> <i>italic</i> <u>under</u> <a href=\"https://example.test\">link</a>" +
                    "<BR />&lt;quoted&gt; &quot;double&quot; &apos;single&apos; &amp;",
            ),
        )
    }

    @Test
    fun sdkAdapterCachesProjectionAndPreservesHostSemantics() {
        val scope = CoroutineScope(SceneDispatcher + SupervisorJob())
        try {
            val host = NotificationHost(scope, clock = { 1234L })
            val notifications = NotificationsAdapter(host)
            val id = notifications.post(
                summary = "<b>Mail</b>",
                body = "Body",
                appName = "Inbox",
                appIcon = "mail-unread",
                urgency = NotificationLevel.Low,
                actions = listOf(ShellNotificationAction("open", "Open")),
                expireTimeoutMs = 100,
            )
            val projection = notifications.items
            assertSame(projection, notifications.items)
            with(projection.single()) {
                assertEquals(id, this.id)
                assertEquals("Mail", summary)
                assertEquals("Body", body)
                assertEquals("Inbox", appName)
                assertEquals("mail-unread", appIcon)
                assertEquals(NotificationLevel.Low, urgency)
                assertEquals(listOf(ShellNotificationAction("open", "Open")), actions)
                assertEquals(1234L, timestampMillis)
                assertFalse(read)
            }
            assertEquals(1, notifications.unreadCount)
            host.markAllRead()
            assertTrue(notifications.items.single().read)
            assertEquals(0, notifications.unreadCount)
            assertSame(notifications.items, notifications.items)

            notifications.setDoNotDisturb(true)
            assertTrue(host.doNotDisturb)
            assertTrue(notifications.doNotDisturb)
            assertTrue(host.activePopups.isEmpty())
            val criticalId = notifications.post("Critical", urgency = NotificationLevel.Critical)
            assertEquals(listOf(criticalId), host.activePopups.map { it.id })
            notifications.dismiss(id)
            assertEquals(listOf(criticalId), notifications.items.map { it.id })
            notifications.clear()
            assertTrue(host.notifications.isEmpty())
            assertTrue(notifications.items.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun dbusServiceHandlesUnavailableSessionBusAndClosesCleanly() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val attempted = CompletableDeferred<Unit>()
        val service = DbusNotificationService(
            host = NotificationHost(scope),
            scope = scope,
            requestBusName = false,
            connectionFactory = {
                attempted.complete(Unit)
                error("No session bus in unit test")
            },
        )
        try {
            service.start()
            withTimeout(5_000L) { attempted.await() }
        } finally {
            service.close()
            scope.cancel()
        }
    }
}
