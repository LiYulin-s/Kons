package uk.yurin.kons.notification

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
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
            host.subscribe { event ->
                when (event) {
                    is NotificationEvent.Closed -> closed += event.item.id to event.reason.code
                    is NotificationEvent.ActionInvoked -> actions += event.item.id to event.actionKey
                    is NotificationEvent.Discarded -> Unit
                }
            }

            val id1 = host.notify(
                appName = "Chat",
                replacesId = 0u,
                appIcon = "",
                summary = "<b>Alice</b>",
                body = "Hello &amp; welcome<br/>Line 2",
                actions = listOf("default", "Open", "reply", "Reply"),
                hints = mapOf("urgency" to Variant(1.toByte())),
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
                hints = mapOf("urgency" to Variant(2.toByte())),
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
            host.subscribe { event ->
                when (event) {
                    is NotificationEvent.Closed -> closed += event.item.id to event.reason.code
                    is NotificationEvent.ActionInvoked -> invoked += event.item.id to event.actionKey
                    is NotificationEvent.Discarded -> Unit
                }
            }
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
                hints = mapOf("urgency" to Variant(2.toByte())),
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
    fun hintParsingRequiresMatchingDbusSignaturesAndValueTypes() {
        val scope = CoroutineScope(SceneDispatcher + SupervisorJob())
        try {
            val host = NotificationHost(scope)
            fun notify(hints: Map<String, Variant<*>>): NotificationItem {
                val id = host.notify("", 0u, "", "Notice", "", emptyList(), hints)
                return host.notifications.first { it.id == id }
            }
            val item = notify(
                mapOf(
                    "urgency" to Variant(2.toByte()),
                    "desktop-entry" to Variant("org.example.Chat"),
                    "category" to Variant("im.received"),
                    "resident" to Variant(true),
                    "transient" to Variant(1.toByte()),
                ),
            )
            assertEquals(NotificationUrgency.Critical, item.urgency)
            assertEquals("org.example.Chat", item.appName)
            assertEquals("org.example.Chat", item.desktopEntry)
            assertEquals("im.received", item.category)
            assertTrue(item.resident)
            assertTrue(item.transient)
            val numericUrgencies = listOf<Pair<Variant<*>, NotificationUrgency>>(
                Variant(UInt32(2L)) to NotificationUrgency.Critical,
                Variant(2) to NotificationUrgency.Critical,
                Variant(0.toShort()) to NotificationUrgency.Low,
                Variant(UInt32(0xffff_ffffL)) to NotificationUrgency.Normal,
                Variant(0xff.toByte()) to NotificationUrgency.Normal,
            )
            for ((hint, expected) in numericUrgencies) {
                assertEquals(expected, notify(mapOf("urgency" to hint)).urgency)
            }
            val invalid = notify(
                mapOf(
                    "urgency" to Variant(2.toByte(), "u"),
                    "category" to Variant("im.received", "o"),
                    "desktop-entry" to Variant(true, "s"),
                    "resident" to Variant(1, "b"),
                    "transient" to Variant(true, "s"),
                ),
            )
            assertEquals(NotificationUrgency.Normal, invalid.urgency)
            assertEquals("System", invalid.appName)
            assertEquals(null, invalid.category)
            assertEquals(null, invalid.desktopEntry)
            assertFalse(invalid.resident)
            assertFalse(invalid.transient)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun lastPopupReferenceAfterHistoryEvictionAlwaysEndsItsRevision() {
        for (mode in listOf("expire", "dismiss", "dnd", "action", "resident-action")) {
            val scope = CoroutineScope(SceneDispatcher + SupervisorJob())
            try {
                val host = NotificationHost(scope, defaultTimeoutMs = 1_000L)
                val events = mutableListOf<NotificationEvent>()
                host.subscribe { events += it }
                val id = host.notify("App", 0u, "", "Oldest", "", listOf("open", "Open"))
                repeat(MaxNotificationHistory - 1) {
                    host.notify("App", 0u, "", "History $it", "", emptyList())
                }
                host.notify(
                    "App", id, "", "Updated oldest", "", listOf("open", "Open"),
                    hints = mapOf("resident" to Variant(mode == "resident-action")),
                )
                val revision = host.activePopups.first()
                host.notify("App", 0u, "", "History overflow", "", emptyList())
                assertFalse(host.notifications.any { it.id == id })
                assertTrue(host.activePopups.any { it.id == id })
                events.clear()
                when (mode) {
                    "expire" -> SceneDispatcher.advanceTo(1_000L)
                    "dismiss" -> host.dismissPopup(revision)
                    "dnd" -> host.setDoNotDisturb(true)
                    else -> host.invokeAction(revision, "open")
                }
                assertFalse(host.activePopups.any { it.id == id }, mode)
                val terminal = events.filter {
                    it.item.generation == revision.generation && it !is NotificationEvent.ActionInvoked
                }.single()
                if (mode == "action") {
                    assertEquals(NotificationCloseReason.Dismissed, (terminal as NotificationEvent.Closed).reason)
                } else {
                    assertEquals(NotificationDiscardCause.Evicted, (terminal as NotificationEvent.Discarded).cause)
                }
            } finally {
                scope.cancel()
            }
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
    fun dbusServiceRecordsUnavailableBusFailureWithoutRetrying() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val attempts = AtomicInteger()
        val unavailable = IllegalStateException("No session bus in unit test")
        val service = DbusNotificationService(
            host = NotificationHost(scope),
            scope = scope,
            connectionFactory = {
                attempts.incrementAndGet()
                throw unavailable
            },
        )
        try {
            assertTrue(withTimeout(5_000L) { service.start() }.isFailure)
            assertTrue(service.start().isFailure)
            assertEquals(1, attempts.get())
            service.close()
            withTimeout(5_000L) { service.awaitClosed() }
            assertTrue(service.start().isFailure, "a closed service cannot restart")
            assertEquals(1, attempts.get())
        } finally {
            service.close()
            withTimeout(5_000L) { service.awaitClosed() }
            scope.cancel()
        }
    }
}
