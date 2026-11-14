package uk.yurin.kons.portal.notification

import androidx.compose.ui.graphics.toPixelMap
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.freedesktop.dbus.FileDescriptor
import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.junit.jupiter.api.Test
import uk.yurin.kons.dbus.DbusCall
import uk.yurin.kons.dbus.DbusFailure
import uk.yurin.kons.dbus.DbusInterface
import uk.yurin.kons.dbus.DbusMethod
import uk.yurin.kons.dbus.DbusReply
import uk.yurin.kons.dbus.DesktopBus
import uk.yurin.kons.notification.DbusNotificationService
import uk.yurin.kons.notification.NotificationDiscardCause
import uk.yurin.kons.notification.NotificationEvent
import uk.yurin.kons.notification.NotificationHost
import uk.yurin.kons.notification.NotificationItem
import uk.yurin.kons.notification.NotificationOrigin
import uk.yurin.kons.notification.NotificationUrgency
import uk.yurin.kons.portal.appchooser.PortalApplicationChoice
import uk.yurin.kons.portal.backend.PortalBackendService
import uk.yurin.kons.portal.dialog.PortalDialogHost
import uk.yurin.kons.portal.support.PrivatePortalBus
import uk.yurin.kons.portal.wire.wireArray
import uk.yurin.kons.portal.wire.wireStruct

class PortalNotificationTest {
    @Test
    fun applicationIdsReplacementAndLegacySubscriptionsStayIsolated() = notificationTest {
        val portalSignals = Channel<DbusCall>(Channel.UNLIMITED)
        val legacySignals = Channel<DbusCall>(Channel.UNLIMITED)
        val legacyClosed = Channel<DbusCall>(Channel.UNLIMITED)
        frontend.subscribeSignal(NotificationPortal.INTERFACE, "ActionInvoked", PortalBackendService.OBJECT_PATH) {
            portalSignals.trySend(it).getOrThrow()
        }.use {
            legacy.start().getOrThrow()
            val observer = bus.connect()
            bus.own(observer.subscribeSignal(DbusNotificationService.INTERFACE_NAME, "NotificationClosed") {
                legacyClosed.trySend(it).getOrThrow()
            })
            observer.subscribeSignal(DbusNotificationService.INTERFACE_NAME, "ActionInvoked") {
                legacySignals.trySend(it).getOrThrow()
            }.use {
                val events = mutableListOf<NotificationEvent>()
                val subscription = onOwner { host.subscribe { events += it } }
                try {
                    val options = mapOf(
                        "title" to Variant("<b>Notice</b>"),
                        "body" to Variant("ignored plain body"),
                        "markup-body" to Variant("<b>Ready</b> &amp; waiting"),
                        "priority" to Variant("high"),
                        "default-action" to Variant("ordinary"),
                        "default-action-target" to Variant("old target"),
                        "buttons" to buttons(
                            mapOf("label" to Variant("Open"), "action" to Variant("ordinary-button"), "target" to Variant(UInt32(7))),
                            mapOf("purpose" to Variant("unknown.purpose"), "action" to Variant("ignored")),
                        ),
                    )
                    add(AppA, "shared", options)
                    add(AppB, "shared", mapOf("title" to Variant("Other app"), "display-hint" to Variant(listOf("tray"), "as")))
                    val old = item(AppA, "shared")
                    val other = item(AppB, "shared")
                    assertNotEquals(old.id, other.id)
                    assertEquals("Notice", old.summary)
                    assertEquals("Ready & waiting", old.body)
                    assertEquals(NotificationUrgency.Normal, old.urgency)
                    assertEquals(1, old.buttonActions.size, "Unknown purposes need a label to become ordinary buttons")
                    onOwner { assertFalse(host.activePopups.any { it.id == other.id }) }

                    // Neither legacy replacement nor CloseNotification may reach portal items.
                    val legacyId = frontend.call(
                        DbusNotificationService.SERVICE_NAME, DbusNotificationService.OBJECT_PATH,
                        DbusNotificationService.INTERFACE_NAME, "Notify", "susssasa{sv}i",
                        listOf("Legacy", UInt32(old.id.toLong()), "", "Desktop", "", listOf("open", "Open"), emptyMap<String, Variant<*>>(), 0),
                    ).use { (it.values.single() as UInt32).toLong().toUInt() }
                    assertNotEquals(old.id, legacyId)
                    frontend.call(
                        DbusNotificationService.SERVICE_NAME, DbusNotificationService.OBJECT_PATH,
                        DbusNotificationService.INTERFACE_NAME, "CloseNotification", "u", listOf(UInt32(old.id.toLong())),
                    ).close()
                    assertEquals(old.generation, item(AppA, "shared").generation)

                    add(AppA, "shared", options + ("default-action-target" to Variant("new target")))
                    val replacement = item(AppA, "shared")
                    assertEquals(old.id, replacement.id)
                    assertNotEquals(old.generation, replacement.generation)
                    assertNotEquals(old.buttonActions.single().key, replacement.buttonActions.single().key)
                    onOwner {
                        val discarded = events.filterIsInstance<NotificationEvent.Discarded>().single()
                        assertSame(old, discarded.item)
                        assertEquals(NotificationDiscardCause.Replaced, discarded.cause)
                        assertTrue(events.none { it is NotificationEvent.Closed })
                        host.invokeAction(old, "default")
                        host.invokeAction(old, old.buttonActions.single().key)
                        // Numeric IDs are not a revision-capable portal UI API.
                        host.invokeAction(replacement.id, "default")
                        assertTrue(events.none { it is NotificationEvent.ActionInvoked })
                        host.invokeAction(replacement, "default")
                        host.invokeAction(legacyId, "open")
                    }
                    val signal = withTimeout(30_000L) { portalSignals.receive() }
                    assertEquals("sssav", signal.signature)
                    assertEquals(listOf(AppA, "shared", "ordinary"), signal.values.take(3))
                    val parameters = wireArray(signal.values[3]).map { assertIs<Variant<*>>(it) }
                    assertEquals("new target", parameters[0].value)
                    assertEquals("s", parameters[0].sig)
                    assertToken(parameters[1])
                    val legacySignal = withTimeout(30_000L) { legacySignals.receive() }
                    assertEquals(listOf(UInt32(legacyId.toLong()), "open"), legacySignal.values)
                    val closedSignal = withTimeout(30_000L) { legacyClosed.receive() }
                    assertEquals(listOf(UInt32(legacyId.toLong()), UInt32(2)), closedSignal.values)
                    assertTrue(legacyClosed.tryReceive().isFailure, "Portal replacement/removal is not a legacy protocol close")
                    assertTrue(portalSignals.tryReceive().isFailure)
                    assertTrue(legacySignals.tryReceive().isFailure, "Portal events are not legacy wire actions")
                    assertEquals(other.generation, item(AppB, "shared").generation)
                    remove(AppB, "shared")
                    onOwner {
                        assertTrue(host.notifications.isEmpty())
                        assertEquals(2, events.filterIsInstance<NotificationEvent.ActionInvoked>().size)
                    }
                } finally {
                    onOwner { subscription.close() }
                }
            }
        }
    }

    @Test
    fun buttonTokensPreserveWireActionAndVariantParametersWithoutCollidingWithDefault() = notificationTest {
        val signals = Channel<DbusCall>(Channel.UNLIMITED)
        frontend.subscribeSignal(NotificationPortal.INTERFACE, "ActionInvoked", PortalBackendService.OBJECT_PATH) {
            signals.trySend(it).getOrThrow()
        }.use {
            val options = mapOf(
                "default-action" to Variant("default"),
                "default-action-target" to Variant("card target"),
                "buttons" to buttons(mapOf(
                    "label" to Variant("Button"), "purpose" to Variant("unknown.purpose"),
                    "action" to Variant("default"), "target" to Variant(UInt32(9)),
                )),
            )
            add(AppA, "button", options)
            val notification = item(AppA, "button")
            val button = notification.buttonActions.single()
            assertNotEquals("default", button.key)
            onOwner { host.invokeAction(notification, button.key) }
            val signal = withTimeout(30_000L) { signals.receive() }
            assertEquals("default", signal.string(2))
            val parameters = wireArray(signal.values[3])
            val target = assertIs<Variant<*>>(parameters[0])
            assertEquals("u", target.sig)
            assertEquals(UInt32(9), target.value)
            assertToken(assertIs<Variant<*>>(parameters[1]))
            add(AppA, "button", mapOf("default-action" to Variant("no-target")))
            onOwner { host.invokeAction(itemOnOwner(AppA, "button"), "default") }
            val noTarget = withTimeout(30_000L) { signals.receive() }
            assertEquals("no-target", noTarget.string(2))
            assertToken(assertIs<Variant<*>>(wireArray(noTarget.values[3]).single()))
        }
    }

    @Test
    fun exportedApplicationActionsKeepTypedTargetsAndCardWithoutActionActivatesApplication() = notificationTest {
        val application = bus.connect()
        val calls = Channel<DbusCall>(Channel.UNLIMITED)
        val applicationPath = "/" + AppA.replace('.', '/').replace('-', '_')
        val export = application.export(
            applicationPath, scope.coroutineContext,
            listOf(DbusInterface("org.freedesktop.Application", methods = listOf(
                DbusMethod("ActivateAction", "sava{sv}", "") { call -> calls.send(call); DbusReply() },
                DbusMethod("Activate", "a{sv}", "") { call -> calls.send(call); DbusReply() },
            ))),
        )
        try {
            assertEquals(1u, application.requestName(AppA))
            val target = Variant(NotificationTargetWire("document", UInt32(42)), "(su)")
            add(AppA, "exported", mapOf(
                "default-action" to Variant("app.open"),
                "default-action-target" to target,
            ))
            // The posting application's lifetime is independent from notification history.
            application.releaseName(AppA)
            assertEquals("exported", (item(AppA, "exported").origin as NotificationOrigin.Portal).id)
            application.requestName(AppA)
            onOwner { host.invokeAction(itemOnOwner(AppA, "exported"), "default") }
            val actionCall = withTimeout(30_000L) { calls.receive() }
            assertEquals("ActivateAction", actionCall.member)
            assertEquals("sava{sv}", actionCall.signature)
            assertEquals("open", actionCall.string(0))
            val parameter = assertIs<Variant<*>>(wireArray(actionCall.values[1]).single())
            assertEquals("(su)", parameter.sig)
            val fields = wireStruct(parameter.value, 2)
            assertEquals("document", fields[0])
            assertEquals(UInt32(42), fields[1])
            assertToken(Variant(actionCall.options(2), "a{sv}"))

            add(AppA, "default", mapOf("title" to Variant("Activate application")))
            val notification = item(AppA, "default")
            assertNotNull(notification.defaultAction)
            assertEquals("default", notification.defaultAction?.key)
            onOwner { host.invokeAction(notification, "default") }
            val activate = withTimeout(30_000L) { calls.receive() }
            assertEquals("Activate", activate.member)
            assertEquals("a{sv}", activate.signature)
            assertToken(Variant(activate.options(0), "a{sv}"))
        } finally {
            export.close()
        }
    }

    @Test
    fun memfdIconDecodesAfterOriginalDescriptorClosesAndSurvivesReplacement() = runBlocking {
        val lookupEntered = CompletableDeferred<Unit>()
        val lookupReleased = CompletableDeferred<Unit>()
        notificationTest(lookup = { ids ->
            lookupEntered.complete(Unit)
            lookupReleased.await()
            ids.associateWith { PortalApplicationChoice(it, "Test application", null) }
        }) {
            val descriptor = NativeNotificationMemfd.create(
                """<svg xmlns="http://www.w3.org/2000/svg" width="16" height="16"><rect width="16" height="16" fill="#ff0000"/></svg>""".toByteArray(),
            )
            var originalOpen = true
            try {
                val reply = async {
                    add(AppA, "image", mapOf("icon" to Variant(
                        PortalNotificationIconWire("file-descriptor", Variant(FileDescriptor(descriptor), "h")), "(sv)",
                    )))
                }
                withTimeout(30_000L) { lookupEntered.await() }
                NativeNotificationMemfd.close(descriptor)
                originalOpen = false
                lookupReleased.complete(Unit)
                withTimeout(30_000L) { reply.await() }
                val icon = assertNotNull(item(AppA, "image").iconImage)
                val color = icon.toPixelMap()[32, 32]
                assertTrue(color.red > 0.95f && color.green < 0.05f && color.blue < 0.05f)
                // A separate notification has no access to the consumed descriptor and does not
                // accidentally inherit the previous image on a corrupt-icon fallback.
                add(AppA, "image", mapOf("icon" to Variant("(invalid theme name)")))
                assertNull(item(AppA, "image").iconImage)
                assertTrue(icon.toPixelMap()[32, 32].red > 0.95f)
                val corrupt = NativeNotificationMemfd.create("not a raster or SVG image".toByteArray())
                try {
                    add(AppA, "corrupt", mapOf(
                        "title" to Variant("Still useful"),
                        "icon" to Variant(PortalNotificationIconWire("file-descriptor", Variant(FileDescriptor(corrupt), "h")), "(sv)"),
                    ))
                    assertEquals("Still useful", item(AppA, "corrupt").summary)
                    assertNull(item(AppA, "corrupt").iconImage)
                } finally {
                    NativeNotificationMemfd.close(corrupt)
                }
            } finally {
                lookupReleased.complete(Unit)
                if (originalOpen) NativeNotificationMemfd.close(descriptor)
            }
        }
    }

    @Test
    fun handleValuedTargetOutlivesAddAndTheNotificationDismissal() = notificationTest {
        val contents = "retained action target"
        val descriptor = NativeNotificationMemfd.create(contents.toByteArray())
        var originalOpen = true
        val application = bus.connect()
        val received = CompletableDeferred<String>()
        val export = application.export(
            "/" + AppA.replace('.', '/').replace('-', '_'), scope.coroutineContext,
            listOf(DbusInterface("org.freedesktop.Application", methods = listOf(
                DbusMethod("ActivateAction", "sava{sv}", "") { call ->
                    val target = assertIs<Variant<*>>(wireArray(call.values[1]).single())
                    assertEquals("h", target.sig)
                    val handle = assertIs<FileDescriptor>(target.value)
                    received.complete(withContext(Dispatchers.IO) { Files.readString(Path.of("/proc/self/fd/${handle.intFileDescriptor}")) })
                    DbusReply()
                },
            ))),
        )
        try {
            application.requestName(AppA)
            add(AppA, "handle", mapOf(
                "default-action" to Variant("app.open"),
                "default-action-target" to Variant(FileDescriptor(descriptor), "h"),
            ))
            NativeNotificationMemfd.close(descriptor)
            originalOpen = false
            val notification = item(AppA, "handle")
            onOwner {
                host.invokeAction(notification, "default")
                assertTrue(host.notifications.isEmpty(), "The asynchronous dispatch must own its own target handles")
            }
            assertEquals(contents, withTimeout(30_000L) { received.await() })
        } finally {
            if (originalOpen) NativeNotificationMemfd.close(descriptor)
            export.close()
        }
    }

    @Test
    fun themedListsLegacyStringsPriorityAndTransientPolicyUseExistingRendering() = notificationTest {
        val icon = Files.createTempFile("portal-notification-icon-", ".svg")
        try {
            Files.writeString(icon, """<svg xmlns="http://www.w3.org/2000/svg" width="16" height="16"><rect width="16" height="16" fill="#00ff00"/></svg>""")
            add(AppA, "theme", mapOf("icon" to Variant(
                PortalNotificationIconWire("themed", Variant(listOf("missing-kons-portal-test-icon", icon.toString()), "as")), "(sv)",
            )))
            assertEquals(icon.toString(), item(AppA, "theme").appIcon)
            assertTrue(assertNotNull(item(AppA, "theme").iconImage).toPixelMap()[32, 32].green > 0.95f)
            add(AppA, "theme", mapOf("icon" to Variant(icon.toString())))
            assertTrue(assertNotNull(item(AppA, "theme").iconImage).toPixelMap()[32, 32].green > 0.95f)
            for ((priority, urgency) in listOf(
                "low" to NotificationUrgency.Low, "normal" to NotificationUrgency.Normal,
                "high" to NotificationUrgency.Normal, "urgent" to NotificationUrgency.Critical,
            )) {
                add(AppA, "priority", mapOf("priority" to Variant(priority)))
                assertEquals(urgency, item(AppA, "priority").urgency)
            }
            add(AppA, "transient", mapOf("display-hint" to Variant(listOf("transient"), "as")))
            val transient = item(AppA, "transient")
            assertTrue(transient.transient)
            onOwner {
                host.dismissPopup(transient.id)
                assertTrue(host.notifications.none { it.id == transient.id })
            }
        } finally {
            Files.deleteIfExists(icon)
        }
    }

    @Test
    fun slowLookupCannotOverwriteNewerRevisionOrResurrectRemovedNotification() = runBlocking {
        val lookups = Channel<Pair<List<String>, CompletableDeferred<Map<String, PortalApplicationChoice>>>>(Channel.UNLIMITED)
        notificationTest(lookup = { ids ->
            val result = CompletableDeferred<Map<String, PortalApplicationChoice>>()
            lookups.send(ids to result)
            result.await()
        }) {
            val first = async { add(AppA, "race", mapOf("title" to Variant("Old"))) }
            val firstLookup = withTimeout(30_000L) { lookups.receive() }
            val second = async { add(AppA, "race", mapOf("title" to Variant("New"))) }
            val secondLookup = withTimeout(30_000L) { lookups.receive() }
            secondLookup.second.complete(metadata(secondLookup.first))
            withTimeout(30_000L) { second.await() }
            firstLookup.second.complete(metadata(firstLookup.first))
            withTimeout(30_000L) { first.await() }
            assertEquals("New", item(AppA, "race").summary)

            val removed = async { add(AppA, "race", mapOf("title" to Variant("Removed"))) }
            val removedLookup = withTimeout(30_000L) { lookups.receive() }
            remove(AppA, "race")
            removedLookup.second.complete(metadata(removedLookup.first))
            withTimeout(30_000L) { removed.await() }
            onOwner { assertTrue(host.notifications.isEmpty()) }
        }
    }

    @Test
    fun frontendHandoverRejectsPendingPreparationButPreservesCommittedNotifications() = runBlocking {
        val lookups = AtomicInteger()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        notificationTest(lookup = { ids ->
            if (lookups.incrementAndGet() == 2) {
                entered.complete(Unit)
                release.await()
            }
            metadata(ids)
        }) {
            add(AppA, "durable", mapOf(
                "default-action" to Variant("ordinary"), "default-action-target" to Variant("original"),
            ))
            val original = item(AppA, "durable")
            val pending = async { runCatching {
                add(AppA, "durable", mapOf(
                    "default-action" to Variant("ordinary"), "default-action-target" to Variant("not committed"),
                ))
            } }
            try {
                withTimeout(30_000L) { entered.await() }
                frontend.releaseName(PortalBackendService.FRONTEND_NAME)
                val replacement = bus.connect()
                assertEquals(1u, replacement.requestName(PortalBackendService.FRONTEND_NAME))
                // The new owner's successfully dispatched method is a real transport barrier
                // for the backend's NameOwnerChanged processing, not a timed sleep.
                replacement.call(
                    PortalBackendService.SERVICE_NAME, PortalBackendService.OBJECT_PATH, NotificationPortal.INTERFACE,
                    "RemoveNotification", "ss", listOf(AppB, "not-present"),
                ).close()
                release.complete(Unit)
                val error = assertIs<DbusFailure>(withTimeout(30_000L) { pending.await() }.exceptionOrNull())
                assertEquals("org.freedesktop.DBus.Error.AccessDenied", error.name)
                frontend.close()
                assertEquals(original.generation, item(AppA, "durable").generation)
                val signals = Channel<DbusCall>(Channel.UNLIMITED)
                replacement.subscribeSignal(NotificationPortal.INTERFACE, "ActionInvoked", PortalBackendService.OBJECT_PATH) {
                    signals.trySend(it).getOrThrow()
                }.use {
                    onOwner { host.invokeAction(original, "default") }
                    val signal = withTimeout(30_000L) { signals.receive() }
                    assertEquals("original", assertIs<Variant<*>>(wireArray(signal.values[3])[0]).value)
                }
            } finally {
                release.complete(Unit)
            }
        }
    }

    @Test
    fun subscriptionsAreIndependentAndEvictionIsNotAProtocolClose() = notificationTest {
        val first = mutableListOf<NotificationEvent>()
        val second = mutableListOf<NotificationEvent>()
        val one = onOwner { host.subscribe { first += it } }
        val two = onOwner { host.subscribe { second += it } }
        try {
            val origin = NotificationOrigin.Portal(AppA, "evicted")
            val id = onOwner { host.notify("Test", 0u, "", "First", "", emptyList(), origin = origin) }
            val original = onOwner { host.notifications.single() }
            onOwner {
                repeat(104) { index -> host.notify("Desktop", 0u, "", "Message $index", "", emptyList()) }
                val discarded = first.filterIsInstance<NotificationEvent.Discarded>().single { it.item.id == id }
                assertSame(original, discarded.item)
                assertEquals(origin, discarded.item.origin)
                assertEquals(NotificationDiscardCause.Evicted, discarded.cause)
                assertTrue(first.none { it is NotificationEvent.Closed })
                assertEquals(first, second)
                one.close()
                val remaining = host.notifications.first()
                host.dismissNotification(remaining.id)
                assertTrue(first.none { it is NotificationEvent.Closed })
                assertEquals(remaining.generation, second.filterIsInstance<NotificationEvent.Closed>().single().item.generation)
            }
        } finally {
            onOwner { one.close(); two.close() }
        }
    }

    @Test
    fun versionOptionsAndFrontendAuthorizationMatchInstalledProtocol() = notificationTest {
        frontend.call(
            PortalBackendService.SERVICE_NAME, PortalBackendService.OBJECT_PATH,
            "org.freedesktop.DBus.Properties", "GetAll", "s", listOf(NotificationPortal.INTERFACE),
        ).use { reply ->
            assertEquals("a{sv}", reply.signature)
            @Suppress("UNCHECKED_CAST")
            val properties = reply.values.single() as Map<String, Variant<*>>
            assertEquals(UInt32(2), properties.getValue("version").value)
            assertEquals("a{sv}", properties.getValue("SupportedOptions").sig)
            assertTrue((properties.getValue("SupportedOptions").value as Map<*, *>).isEmpty())
        }
        val stranger = bus.connect()
        val error = try {
            stranger.call(
                PortalBackendService.SERVICE_NAME, PortalBackendService.OBJECT_PATH, NotificationPortal.INTERFACE,
                "AddNotification", "ssa{sv}", listOf(AppA, "forged", emptyMap<String, Variant<*>>()),
            ).close()
            error("Unauthenticated notification was accepted")
        } catch (error: DbusFailure) {
            error
        }
        assertEquals("org.freedesktop.DBus.Error.AccessDenied", error.name)
        add("", "anonymous", mapOf("title" to Variant("Anonymous")))
        assertEquals("Unidentified application", item("", "anonymous").appName)
    }

    private fun assertToken(value: Variant<*>) {
        assertEquals("a{sv}", value.sig)
        val platform = value.value as Map<*, *>
        val token = assertIs<Variant<*>>(platform["activation-token"])
        assertEquals("s", token.sig)
        assertEquals("notification-user-activation", token.value)
    }

    private fun buttons(vararg values: Map<String, Variant<*>>): Variant<List<Map<String, Variant<*>>>> =
        Variant(values.toList(), "aa{sv}")

    private fun metadata(ids: List<String>): Map<String, PortalApplicationChoice> =
        ids.filter { it.isNotEmpty() }.associateWith { PortalApplicationChoice(it, "Test application", null) }

    private fun notificationTest(
        lookup: suspend (List<String>) -> Map<String, PortalApplicationChoice> = ::metadata,
        block: suspend Fixture.() -> Unit,
    ) = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { owner ->
            val scope = CoroutineScope(owner + SupervisorJob())
            try {
                PrivatePortalBus.start().use { bus ->
                    val frontend = bus.connect()
                    assertEquals(1u, frontend.requestName(PortalBackendService.FRONTEND_NAME))
                    val host = NotificationHost(scope)
                    val backend = PortalBackendService(
                        scope, PortalDialogHost(scope), applicationLookup = lookup,
                        notificationHost = host, createActivationToken = { "notification-user-activation" },
                        connectionFactory = { DesktopBus.connect(bus.address) },
                    )
                    val legacy = DbusNotificationService(host, scope) { DesktopBus.connect(bus.address) }
                    try {
                        backend.start().getOrThrow()
                        Fixture(bus, frontend, scope, host, legacy, owner).block()
                    } finally {
                        onContext(owner) { backend.close(); legacy.close() }
                        withTimeout(30_000L) { backend.awaitClosed(); legacy.awaitClosed() }
                    }
                }
            } finally {
                scope.cancel()
            }
        }
    }

    private class Fixture(
        val bus: PrivatePortalBus,
        val frontend: DesktopBus,
        val scope: CoroutineScope,
        val host: NotificationHost,
        val legacy: DbusNotificationService,
        private val owner: kotlinx.coroutines.CoroutineDispatcher,
    ) : CoroutineScope by scope {
        suspend fun <T> onOwner(block: () -> T): T = withContext(owner) { block() }
        suspend fun add(appId: String, id: String, notification: Map<String, Variant<*>>) {
            frontend.call(
                PortalBackendService.SERVICE_NAME, PortalBackendService.OBJECT_PATH,
                NotificationPortal.INTERFACE, "AddNotification", "ssa{sv}", listOf(appId, id, notification),
            ).use { assertEquals("", it.signature) }
        }
        suspend fun remove(appId: String, id: String) {
            frontend.call(
                PortalBackendService.SERVICE_NAME, PortalBackendService.OBJECT_PATH,
                NotificationPortal.INTERFACE, "RemoveNotification", "ss", listOf(appId, id),
            ).use { assertEquals("", it.signature) }
        }
        suspend fun item(appId: String, id: String): NotificationItem = onOwner { itemOnOwner(appId, id) }
        fun itemOnOwner(appId: String, id: String): NotificationItem = host.notifications.single {
            it.origin == NotificationOrigin.Portal(appId, id)
        }
    }

    private suspend fun onContext(context: kotlinx.coroutines.CoroutineDispatcher, block: () -> Unit) = withContext(context) { block() }

    companion object {
        private const val AppA = "uk.yurin.kons.Portal-Test"
        private const val AppB = "uk.yurin.kons.PortalTestB"
    }
}

private class NotificationTargetWire(
    @field:Position(0) val kind: String,
    @field:Position(1) val number: UInt32,
) : Struct()

/** Real Linux descriptors: no Java reflection, fake descriptors or test-only transport hooks. */
private object NativeNotificationMemfd {
    private val linker = Linker.nativeLinker()
    private val symbols = linker.defaultLookup()
    private val create = linker.downcallHandle(
        symbols.find("memfd_create").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT),
    )
    private val write = linker.downcallHandle(
        symbols.find("write").orElseThrow(), FunctionDescriptor.of(JAVA_LONG, JAVA_INT, ADDRESS, JAVA_LONG),
    )
    private val close = linker.downcallHandle(symbols.find("close").orElseThrow(), FunctionDescriptor.of(JAVA_INT, JAVA_INT))

    fun create(bytes: ByteArray): Int = Arena.ofConfined().use { arena ->
        val descriptor = (create.invokeWithArguments(arena.allocateFrom("portal-notification-icon"), 3) as Number).toInt()
        check(descriptor >= 0) { "memfd_create failed" }
        try {
            val data = arena.allocate(bytes.size.toLong()).also { it.copyFrom(MemorySegment.ofArray(bytes)) }
            check((write.invokeWithArguments(descriptor, data, bytes.size.toLong()) as Number).toLong() == bytes.size.toLong())
            descriptor
        } catch (error: Throwable) {
            close(descriptor)
            throw error
        }
    }

    fun close(descriptor: Int) {
        check((close.invokeWithArguments(descriptor) as Number).toInt() == 0) { "close(memfd) failed" }
    }
}
