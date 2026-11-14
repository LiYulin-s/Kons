package uk.yurin.kons.portal.backend

import uk.yurin.kons.dbus.DbusFailure
import uk.yurin.kons.dbus.DesktopBus
import java.io.StringReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import org.xml.sax.InputSource
import uk.yurin.kons.portal.dialog.PortalChoice
import uk.yurin.kons.portal.dialog.PortalChoiceOption
import uk.yurin.kons.portal.dialog.PortalDecision
import uk.yurin.kons.portal.dialog.PortalDialogHost
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.portal.request.PortalIdentity
import uk.yurin.kons.portal.request.PortalRequestState
import uk.yurin.kons.portal.support.PortalBusClient
import uk.yurin.kons.portal.support.PortalClosedObservation
import uk.yurin.kons.portal.support.PortalWireMessage
import uk.yurin.kons.portal.support.PrivatePortalBus
import uk.yurin.kons.portal.support.PrivatePortalClients

class PortalRequestTest {
    @Test
    fun accessDialogExportsTwoReturnArgumentsAndPreservesAnonymousTypedPrompt() = portalTest {
        runningBackend()
        assertNotEquals(frontend.uniqueName, stranger.uniqueName)
        val accessInterface = assertNotNull(interfaceElement(introspect(RootPath), AccessInterface))
        val method = accessInterface.children("method").single { it.getAttribute("name") == "AccessDialog" }
        val outputs = method.children("arg").filter { it.getAttribute("direction") == "out" }
        assertEquals(listOf("u", "a{sv}"), outputs.map { it.getAttribute("type") })
        assertEquals(listOf("response", "results"), outputs.map { it.getAttribute("name") })
        assertTrue(accessInterface.children("property").isEmpty(), "Access has no version property")

        val handle = requestPath("anonymous")
        val options = buildJsonObject {
            put("modal", false)
            put("icon", "camera-web-symbolic")
            put("grant_label", "Share camera")
            put("deny_label", "Keep private")
            put("choices", buildJsonArray {
                add(buildJsonArray {
                    add("remember"); add("Remember"); add(JsonArray(emptyList())); add("false")
                })
                add(buildJsonArray {
                    add("quality"); add("Quality")
                    add(buildJsonArray {
                        add(buildJsonArray { add("low"); add("Low") })
                        add(buildJsonArray { add("high"); add("High") })
                    })
                    add("low")
                })
            })
        }
        val reply = access(handle, appId = "", parent = "wayland:parent-token", options = options)
        val prompt = awaitPrompt(handle)
        assertEquals(PortalIdentity(handle, "", "wayland:parent-token"), prompt.identity)
        assertEquals("Camera permission", prompt.title)
        assertEquals("A camera is requested", prompt.subtitle)
        assertEquals("Only grant access to an application you trust.", prompt.body)
        assertEquals("camera-web-symbolic", prompt.icon)
        assertEquals("Share camera", prompt.grantLabel)
        assertEquals("Keep private", prompt.denyLabel)
        assertFalse(prompt.modal)
        assertEquals(
            listOf(
                PortalChoice("remember", "Remember", emptyList(), "false"),
                PortalChoice(
                    "quality", "Quality",
                    listOf(PortalChoiceOption("low", "Low"), PortalChoiceOption("high", "High")),
                    "low",
                ),
            ),
            prompt.choices,
        )
        onOwner { dialogs.complete(handle, PortalDecision.Access(mapOf("remember" to "true", "quality" to "high"))) }
        val result = reply.await()
        assertEquals(0u, result.response)
        assertEquals("ua{sv}", result.signature)
        assertEquals("a(ss)", result.variantSignatures.getValue("choices").jsonPrimitive.content)
        assertEquals(
            listOf(listOf("remember", "true"), listOf("quality", "high")),
            result.results.getValue("choices").jsonArray.map { choice ->
                choice.jsonArray.map { it.jsonPrimitive.content }
            },
        )
        assertOneReply(result)
        onOwner { assertNull(dialogs.prompt.value) }
        assertRequestGone(handle)
    }

    @Test
    fun onlyCurrentFrontendCanCreateAndCloseRequestsRegardlessOfClaimedApplication() = portalTest {
        val service = runningBackend()
        expectDbusError(AccessDenied) {
            access(requestPath("forged"), caller = stranger, appId = AppId, parent = frontend.uniqueName).await()
        }
        onOwner { assertNull(dialogs.prompt.value) }
        val handle = requestPath("authorized")
        val reply = access(handle)
        awaitPrompt(handle)
        val request = onOwner { service.requests.require(handle, frontend.uniqueName, AppId) }
        expectDbusError(AccessDenied) { closeRequest(handle, stranger) }
        onOwner {
            assertEquals(PortalRequestState.Pending, request.state)
            assertEquals(handle, dialogs.prompt.value?.identity?.handle)
        }
        closeRequest(handle)
        assertEquals(1u, reply.await().response)
        onOwner { assertEquals(PortalRequestState.Cancelled, request.state) }
        assertRequestGone(handle)
    }

    @Test
    fun queuedCloseRemovesOnlyItsRequestAndReleasesResourcesExactlyOnce() = portalTest {
        val service = runningBackend()
        val first = requestPath("fifo_first")
        val queued = requestPath("fifo_queued")
        val firstReply = access(first)
        awaitPrompt(first)
        val queuedReply = access(queued)
        awaitExport(queued, RequestInterface)
        val releases = AtomicInteger()
        val queuedRequest = onOwner {
            service.requests.require(queued, frontend.uniqueName, AppId).also {
                it.own(AutoCloseable { releases.incrementAndGet() })
            }
        }
        expectDbusError(InvalidArgument) { access(queued).await() }
        expectDbusError(AccessDenied) { closeRequest(queued, stranger) }
        onOwner {
            dialogs.complete(queued, PortalDecision.Access(emptyMap()))
            assertEquals(first, dialogs.prompt.value?.identity?.handle)
            assertEquals(PortalRequestState.Pending, queuedRequest.state)
        }
        closeRequest(queued)
        assertEquals(1u, queuedReply.await().response)
        onOwner {
            assertEquals(first, dialogs.prompt.value?.identity?.handle)
            assertEquals(PortalRequestState.Cancelled, queuedRequest.state)
            assertFalse(queuedRequest.cancel())
            assertFalse(queuedRequest.complete())
            queuedRequest.own(AutoCloseable { releases.incrementAndGet() })
        }
        assertEquals(2, releases.get(), "The original and late resource are each closed once")
        assertRequestGone(queued)
        onOwner { dialogs.complete(first, PortalDecision.Access(emptyMap())) }
        assertEquals(0u, firstReply.await().response)
        onOwner { assertNull(dialogs.prompt.value) }
        assertRequestGone(first)
    }

    @Test
    fun userMayWaitPastTenSecondsWhileQueuedRequestCloseRemainsResponsive() = portalTest {
        runningBackend()
        val handle = requestPath("long_user_wait")
        val queued = requestPath("long_wait_queued")
        val reply = access(handle)
        awaitPrompt(handle)
        // This is the regression boundary for the previous transport's ten-second deferred
        // reply lifetime. Start only after the real wire call has reached the visible prompt.
        val waitStarted = System.nanoTime()
        val threshold = clientScope.async(start = CoroutineStart.UNDISPATCHED) { delay(11.seconds) }
        val queuedReply = access(queued)
        withTimeout(5.seconds) {
            awaitExport(queued, RequestInterface)
            closeRequest(queued)
            assertEquals(1u, queuedReply.await().response)
            assertRequestGone(queued)
            backendBarrier()
        }
        onOwner { assertEquals(handle, dialogs.prompt.value?.identity?.handle) }
        assertFalse(reply.isCompleted, "Cancelling queued work must not complete the pending user call")
        threshold.await()
        assertTrue(System.nanoTime() - waitStarted >= 11_000_000_000L)
        assertFalse(reply.isCompleted, "An unanswered user call must still exist after ten seconds")
        onOwner { dialogs.complete(handle, PortalDecision.Access(emptyMap())) }
        val result = reply.await()
        assertEquals(0u, result.response)
        assertEquals("ua{sv}", result.signature)
        assertOneReply(result)
        assertRequestGone(handle)
        onOwner { assertNull(dialogs.prompt.value) }
    }

    @Test
    fun confirmationAndWireCloseHaveOneTerminalWinnerWithoutResurrectingUiOrExport() = portalTest {
        val service = runningBackend()
        repeat(12) { index ->
            val handle = requestPath("race_$index")
            val reply = access(handle)
            awaitPrompt(handle)
            val releases = AtomicInteger()
            val request = onOwner {
                service.requests.require(handle, frontend.uniqueName, AppId).also {
                    it.own(AutoCloseable { releases.incrementAndGet() })
                }
            }
            val go = CompletableDeferred<Unit>()
            val confirmation = ownerScope.async {
                go.await()
                dialogs.complete(handle, PortalDecision.Access(emptyMap()))
            }
            val cancellation = clientScope.async {
                go.await()
                runCatching { closeRequest(handle) }
            }
            go.complete(Unit)
            confirmation.await()
            val close = cancellation.await()
            close.exceptionOrNull()?.let { error ->
                val dbus = assertIs<DbusFailure>(error)
                assertTrue(dbus.name in MissingObjectErrors + InvalidArgument, "Unexpected Close error: $dbus")
            }
            val result = reply.await()
            assertTrue(result.response == 0u || result.response == 1u)
            onOwner {
                assertEquals(
                    if (result.response == 0u) PortalRequestState.Completed else PortalRequestState.Cancelled,
                    request.state,
                )
                dialogs.complete(handle, PortalDecision.Access(emptyMap()))
                dialogs.cancel(handle)
                assertFalse(request.complete())
                assertFalse(request.cancel())
                assertNull(dialogs.prompt.value)
                assertTrue(runCatching { service.requests.require(handle, frontend.uniqueName) }.isFailure)
            }
            assertEquals(1, releases.get())
            assertOneReply(result)
            assertRequestGone(handle)
        }
    }

    @Test
    fun frontendNameLossCancelsActiveQueuedAndSessionWorkBeforeAcceptingNewOwner() = portalTest {
        val service = runningBackend()
        val active = requestPath("owner_active")
        val queued = requestPath("owner_queued")
        val activeReply = access(active)
        awaitPrompt(active)
        val queuedReply = access(queued)
        awaitExport(queued, RequestInterface)
        val releases = AtomicInteger()
        val sessionHandle = sessionPath("owner_session")
        val closed = watchSessionClosed(sessionHandle)
        onOwner {
            service.requests.require(active, frontend.uniqueName).own(AutoCloseable { releases.incrementAndGet() })
            service.requests.require(queued, frontend.uniqueName).own(AutoCloseable { releases.incrementAndGet() })
            service.createSession(sessionHandle, frontend.uniqueName, AppId)
                .own(AutoCloseable { releases.incrementAndGet() })
        }
        withContext(Dispatchers.IO) { frontend.releaseName(FrontendName) }
        assertEquals(1u, activeReply.await().response)
        assertEquals(1u, queuedReply.await().response)
        closed.received.await()
        assertEquals(3, releases.get())
        onOwner { assertNull(dialogs.prompt.value) }
        assertRequestGone(active)
        assertRequestGone(queued)
        assertNotExported(sessionHandle, SessionInterface)
        expectDbusError(AccessDenied) { access(requestPath("former_owner")).await() }

        assertEquals(1u, withContext(Dispatchers.IO) {
            stranger.requestName(FrontendName, 4u)
        })
        awaitFrontendOwner(stranger)
        val replacement = requestPath("new_owner")
        val replacementReply = access(replacement, caller = stranger)
        awaitPrompt(replacement)
        expectDbusError(AccessDenied) { closeRequest(replacement, frontend) }
        onOwner { dialogs.complete(replacement, PortalDecision.Access(emptyMap())) }
        assertEquals(0u, replacementReply.await().response)
        onOwner { service.sessions.closeOwner(frontend.uniqueName) }
        backendBarrier()
        assertEquals(1, closed.count.get())
        assertRequestGone(replacement)
    }

    @Test
    fun realSessionExportsVersionAndOneArgumentFreeClosedAndRejectsOtherOwnersOrApps() = portalTest {
        val service = runningBackend()
        val handle = sessionPath("close")
        val releases = AtomicInteger()
        val closed = watchSessionClosed(handle)
        val session = onOwner {
            service.createSession(handle, frontend.uniqueName, AppId).also {
                it.own(AutoCloseable { releases.incrementAndGet() })
            }
        }
        val version = call(frontend, handle, PropertiesInterface, "Get", "ss", listOf(SessionInterface, "version"))
        assertEquals("v", version.signature)
        assertEquals(1, version.values.single().jsonPrimitive.int)
        val exported = assertNotNull(interfaceElement(introspect(handle), SessionInterface))
        assertTrue(exported.children("signal").single { it.getAttribute("name") == "Closed" }.children("arg").isEmpty())
        assertEquals("u", exported.children("property").single { it.getAttribute("name") == "version" }.getAttribute("type"))
        expectDbusError(AccessDenied) { closeSession(handle, stranger) }
        expectDbusError(InvalidArgument) {
            onOwner { service.createSession(handle, frontend.uniqueName, "org.example.Other") }
        }
        onOwner {
            assertSame(session, service.sessions.require(handle, frontend.uniqueName, AppId))
            assertTrue(runCatching { service.sessions.require(handle, frontend.uniqueName, "org.example.Other") }.isFailure)
            assertTrue(runCatching { service.sessions.require(handle, stranger.uniqueName, AppId) }.isFailure)
        }
        assertEquals(0, releases.get())
        closeSession(handle)
        val signal = closed.received.await()
        assertEquals(handle, signal.path)
        assertEquals(backendOwner(), signal.sender)
        assertEquals("", signal.signature, "impl Session.Closed has no parameters")
        onOwner {
            session.close()
            session.close()
            assertTrue(runCatching { service.sessions.require(handle, frontend.uniqueName, AppId) }.isFailure)
        }
        backendBarrier()
        assertEquals(1, releases.get())
        assertEquals(1, closed.count.get())
        assertNotExported(handle, SessionInterface)
        expectDbusError(*MissingObjectErrors.toTypedArray()) { closeSession(handle) }
    }

    @Test
    fun wireSessionCloseCancelsItsQueuedDialogsButNotAnotherSession() = portalTest {
        val service = runningBackend()
        val handle = sessionPath("dialogs")
        val otherHandle = sessionPath("other_dialogs")
        val session = onOwner {
            service.createSession(handle, frontend.uniqueName, AppId).also {
                service.createSession(otherHandle, frontend.uniqueName, AppId)
            }
        }
        fun prompt(suffix: String, sessionHandle: String) = PortalPrompt.Access(
            PortalIdentity(requestPath(suffix), AppId, sessionHandle = sessionHandle),
            "Session permission", "Session subtitle", "Session body",
        )
        // Access itself has no session parameter. Exercise future session-owned prompt lifetimes
        // through the real internal registry seam, while Close and Closed remain real bus traffic.
        val first = onOwner { ownerScope.async(start = CoroutineStart.UNDISPATCHED) { dialogs.request(prompt("session_first", handle)) } }
        val queued = onOwner { ownerScope.async(start = CoroutineStart.UNDISPATCHED) { dialogs.request(prompt("session_queued", handle)) } }
        val unrelated = onOwner { ownerScope.async(start = CoroutineStart.UNDISPATCHED) { dialogs.request(prompt("session_other", otherHandle)) } }
        awaitPrompt(requestPath("session_first"))
        val closed = watchSessionClosed(handle)
        closeSession(handle)
        assertEquals(PortalDecision.Cancelled, first.await())
        assertEquals(PortalDecision.Cancelled, queued.await())
        closed.received.await()
        awaitPrompt(requestPath("session_other"))
        assertFalse(unrelated.isCompleted)
        onOwner {
            session.close()
            dialogs.complete(requestPath("session_other"), PortalDecision.Access(emptyMap()))
        }
        assertEquals(PortalDecision.Access(emptyMap()), unrelated.await())
        backendBarrier()
        assertEquals(1, closed.count.get())
        assertNotExported(handle, SessionInterface)
    }

    @Test
    fun malformedArgumentsAndDuplicateHandlesFailWithoutReplacingPendingWork() = portalTest {
        val service = runningBackend()
        val malformed = requestPath("bad_signature")
        expectDbusError("org.freedesktop.DBus.Error.InvalidArgs") {
            val rejected = access(malformed, invalidHandleType = true)
            val presented = ownerScope.async { awaitPrompt(malformed) }
            try {
                select<Unit> {
                    rejected.onAwait { error("An invalid AccessDialog signature returned a successful method reply") }
                    presented.onAwait {
                        onOwner { dialogs.cancel(malformed) }
                        error("AccessDialog accepted an s handle where its wire protocol requires o")
                    }
                }
            } finally {
                presented.cancelAndJoin()
            }
        }
        expectDbusError(InvalidArgument) {
            access(requestPath("bad_modal"), options = buildJsonObject { put("modal", "true") }).await()
        }
        expectDbusError(InvalidArgument) { access(RootPath).await() }
        val handle = requestPath("duplicate")
        val original = access(handle)
        awaitPrompt(handle)
        val request = onOwner { service.requests.require(handle, frontend.uniqueName, AppId) }
        expectDbusError(InvalidArgument) { access(handle, appId = "org.example.Other").await() }
        onOwner {
            assertSame(request, service.requests.require(handle, frontend.uniqueName, AppId))
            assertTrue(runCatching { service.requests.require(handle, frontend.uniqueName, "org.example.Other") }.isFailure)
            assertEquals(AppId, dialogs.prompt.value?.identity?.appId)
            dialogs.complete(handle, PortalDecision.Failed("Source disappeared"))
        }
        assertEquals(2u, original.await().response)
        assertRequestGone(handle)
        onOwner { assertNull(dialogs.prompt.value) }
    }

    @Test
    fun conflictingBackendNameIsNeitherReplacedNorQueuedAndFailureDoesNotRetry() = portalTest {
        val blocker = bus.connect()
        assertEquals(1u, withContext(Dispatchers.IO) {
            blocker.requestName(BackendName, 5u) // ALLOW_REPLACEMENT | DO_NOT_QUEUE
        })
        val attempts = AtomicInteger()
        val failedConnectionName = CompletableDeferred<String>()
        val service = createBackend {
            attempts.incrementAndGet()
            bus.connect().also { failedConnectionName.complete(it.uniqueName) }
        }
        val first = onOwner { service.start() }
        assertTrue(first.isFailure)
        val failure = assertNotNull(first.exceptionOrNull())
        onOwner {
            assertEquals(PortalBackendState.Failed, service.state.value)
            assertSame(failure, service.failure)
            assertSame(failure, service.start().exceptionOrNull())
        }
        assertEquals(1, attempts.get())
        assertFalse(nameHasOwner(failedConnectionName.await()), "Failed startup must close its connection")
        assertEquals(blocker.uniqueName, backendOwner())
        assertEquals(listOf(blocker.uniqueName), queuedBackendOwners())
        withContext(Dispatchers.IO) { blocker.releaseName(BackendName) }
        assertFalse(nameHasOwner(BackendName), "Failed startup must not acquire the name when its former owner leaves")
        onOwner { assertTrue(service.start().isFailure) }
        assertEquals(1, attempts.get())
    }

    @Test
    fun concurrentStartupAndCancelledWaiterShareOneConnectionAndClosedServiceCannotRestart() = portalTest {
        ownFrontend()
        val entered = CompletableDeferred<Unit>()
        val proceed = CountDownLatch(1)
        val attempts = AtomicInteger()
        val opened = CompletableDeferred<String>()
        val service = createBackend {
            attempts.incrementAndGet()
            entered.complete(Unit)
            proceed.await()
            bus.connect().also { opened.complete(it.uniqueName) }
        }
        try {
            val starts = onOwner { List(12) { ownerScope.async(start = CoroutineStart.UNDISPATCHED) { service.start() } } }
            entered.await()
            onOwner {
                assertEquals(PortalBackendState.Starting, service.state.value)
                assertTrue(starts.none { it.isCompleted })
            }
            starts.first().cancelAndJoin()
            assertEquals(1, attempts.get())
            proceed.countDown()
            starts.drop(1).forEach { assertTrue(it.await().isSuccess) }
            val connectionName = opened.await()
            assertEquals(connectionName, backendOwner())
            onOwner {
                assertEquals(PortalBackendState.Running, service.state.value)
                assertTrue(service.start().isSuccess)
                assertNull(service.failure)
                service.close()
                assertEquals(PortalBackendState.Stopping, service.state.value)
            }
            service.awaitClosed()
            onOwner {
                assertEquals(PortalBackendState.Closed, service.state.value)
                service.close()
                assertTrue(service.start().isFailure)
            }
            assertEquals(1, attempts.get())
            assertFalse(nameHasOwner(connectionName))
            assertFalse(nameHasOwner(BackendName))
        } finally {
            proceed.countDown()
        }
    }

    @Test
    fun closeDuringBlockedConnectionFactoryReleasesLateConnectionBeforeOwnerScopeEnds() = portalTest {
        ownFrontend()
        val entered = CompletableDeferred<Unit>()
        val proceed = CountDownLatch(1)
        val opened = CompletableDeferred<String>()
        val attempts = AtomicInteger()
        val service = createBackend {
            attempts.incrementAndGet()
            entered.complete(Unit)
            proceed.await()
            bus.connect().also { opened.complete(it.uniqueName) }
        }
        try {
            val starting = ownerScope.async { service.start() }
            entered.await()
            onOwner {
                assertEquals(PortalBackendState.Starting, service.state.value)
                service.close()
                assertEquals(PortalBackendState.Stopping, service.state.value)
                assertTrue(service.start().isFailure)
            }
            assertTrue(starting.await().isFailure)
            assertFalse(opened.isCompleted)
            proceed.countDown()
            val lateName = opened.await()
            service.awaitClosed()
            onOwner {
                assertEquals(PortalBackendState.Closed, service.state.value)
                assertTrue(service.start().isFailure)
                assertNull(dialogs.prompt.value)
            }
            assertEquals(1, attempts.get())
            assertFalse(nameHasOwner(BackendName))
            assertFalse(nameHasOwner(lateName), "The late transport's unique connection must also be gone")
        } finally {
            proceed.countDown()
        }
    }
}

private class PortalFixture private constructor(
    val bus: PrivatePortalBus,
    private val wire: PrivatePortalClients,
) {
    val frontend = wire.frontend
    val stranger = wire.stranger
    private val observer = bus.connect()
    private val dispatcher = Executors.newSingleThreadExecutor { task -> Thread(task, "portal-test-owner") }.asCoroutineDispatcher()
    val ownerScope = CoroutineScope(dispatcher + SupervisorJob())
    val clientScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    val dialogs = PortalDialogHost(ownerScope)
    private lateinit var service: PortalBackendService

    suspend fun <T> onOwner(block: suspend () -> T): T = withContext(dispatcher) { block() }

    suspend fun ownFrontend() {
        assertEquals(1u, frontend.requestName(FrontendName, 4u))
    }

    suspend fun createBackend(factory: () -> DesktopBus = bus::connect): PortalBackendService = onOwner {
        check(!::service.isInitialized)
        PortalBackendService(ownerScope, dialogs, connectionFactory = factory).also {
            service = it
            assertEquals(PortalBackendState.Idle, it.state.value)
            assertNull(it.failure)
        }
    }

    suspend fun runningBackend(): PortalBackendService {
        ownFrontend()
        return createBackend().also { backend ->
            assertTrue(onOwner { backend.start() }.isSuccess)
            onOwner { assertEquals(PortalBackendState.Running, backend.state.value) }
        }
    }

    fun access(
        handle: String,
        caller: PortalBusClient = frontend,
        appId: String = AppId,
        parent: String = "",
        options: JsonObject = JsonObject(emptyMap()),
        invalidHandleType: Boolean = false,
    ): Deferred<AccessReplyWire> = clientScope.async(start = CoroutineStart.UNDISPATCHED) {
        val reply = caller.command("access") {
            put("handle", handle)
            put("app_id", appId)
            put("parent", parent)
            put("title", "Camera permission")
            put("subtitle", "A camera is requested")
            put("body", "Only grant access to an application you trust.")
            put("options", options)
            put("invalid_handle_type", invalidHandleType)
        }.await()
        assertEquals("ua{sv}", reply.signature, "The real wire reply must have two top-level values, not a struct")
        assertEquals(2, reply.values.size)
        AccessReplyWire(
            reply.values[0].jsonPrimitive.content.toUInt(),
            reply.values[1].jsonObject,
            reply.requestId,
            reply.signature,
            reply.variants,
        )
    }

    suspend fun awaitPrompt(handle: String): PortalPrompt.Access = onOwner {
        assertIs<PortalPrompt.Access>(dialogs.prompt.first { it?.identity?.handle == handle })
    }

    suspend fun call(
        caller: PortalBusClient,
        path: String,
        interfaceName: String,
        member: String,
        signature: String = "",
        arguments: List<String> = emptyList(),
    ): PortalWireMessage = caller.command("call") {
        put("path", path)
        put("interface", interfaceName)
        put("member", member)
        put("signature", signature)
        put("args", buildJsonArray { arguments.forEach { add(it) } })
    }.await()

    suspend fun closeRequest(handle: String, caller: PortalBusClient = frontend) {
        assertEquals("", call(caller, handle, RequestInterface, "Close").signature)
    }

    suspend fun closeSession(handle: String, caller: PortalBusClient = frontend) {
        assertEquals("", call(caller, handle, SessionInterface, "Close").signature)
    }

    suspend fun introspect(handle: String): String {
        val reply = call(wire.observer, handle, "org.freedesktop.DBus.Introspectable", "Introspect")
        assertEquals("s", reply.signature)
        return reply.values.single().jsonPrimitive.content
    }

    suspend fun backendBarrier() {
        assertEquals("", call(wire.observer, RootPath, "org.freedesktop.DBus.Peer", "Ping").signature)
    }

    suspend fun awaitFrontendOwner(caller: PortalBusClient) {
        while (true) {
            val error = expectDbusError(AccessDenied, InvalidArgument) { access(RootPath, caller = caller).await() }
            if (error.name == InvalidArgument) return
        }
    }

    suspend fun awaitExport(handle: String, interfaceName: String) {
        // Independent incoming workers need an actual completed wire exchange as a readiness
        // barrier. There are no timing delays, local dispatch aliases, or fake portal methods.
        while (true) {
            val xml = try {
                introspect(handle)
            } catch (error: DbusFailure) {
                if (error.name !in MissingObjectErrors) throw error
                continue
            }
            if (interfaceElement(xml, interfaceName) != null) return
        }
    }

    suspend fun assertRequestGone(handle: String) {
        assertNotExported(handle, RequestInterface)
        expectDbusError(*MissingObjectErrors.toTypedArray()) { closeRequest(handle) }
    }

    suspend fun assertNotExported(handle: String, interfaceName: String) {
        val xml = try {
            introspect(handle)
        } catch (error: DbusFailure) {
            assertTrue(error.name in MissingObjectErrors, "Unexpected introspection error: $error")
            return
        }
        assertNull(interfaceElement(xml, interfaceName), "Terminal object $handle still exports $interfaceName")
    }

    suspend fun backendOwner(): String = observer.call(
        BusInterface, BusPath, BusInterface, "GetNameOwner", "s", listOf(BackendName),
    ).use { reply ->
        assertEquals("s", reply.signature)
        assertIs<String>(reply.values.single())
    }

    suspend fun nameHasOwner(name: String): Boolean = observer.call(
        BusInterface, BusPath, BusInterface, "NameHasOwner", "s", listOf(name),
    ).use { reply ->
        assertEquals("b", reply.signature)
        assertIs<Boolean>(reply.values.single())
    }

    suspend fun queuedBackendOwners(): List<String> = wire.observer.command("call") {
        put("destination", BusInterface)
        put("path", BusPath)
        put("interface", BusInterface)
        put("member", "ListQueuedOwners")
        put("signature", "s")
        put("args", buildJsonArray { add(BackendName) })
    }.await().let { reply ->
        assertEquals("as", reply.signature)
        reply.values.single().jsonArray.map { it.jsonPrimitive.content }
    }

    suspend fun watchSessionClosed(handle: String): PortalClosedObservation = wire.watchClosed(handle)

    suspend fun assertOneReply(reply: AccessReplyWire) {
        assertEquals("", call(frontend, RootPath, "org.freedesktop.DBus.Peer", "Ping").signature)
        assertEquals(1, wire.replyCount(reply.requestId), "AccessDialog must emit exactly one terminal reply")
    }

    suspend fun close() {
        var failure: Throwable? = null
        suspend fun clean(action: suspend () -> Unit) {
            try {
                action()
            } catch (error: Throwable) {
                if (failure == null) failure = error else failure!!.addSuppressed(error)
            }
        }
        clean { onOwner { if (::service.isInitialized) service.close() else dialogs.close() } }
        clean { if (::service.isInitialized) withTimeout(30.seconds) { service.awaitClosed() } }
        clean { clientScope.coroutineContext.job.cancelAndJoin() }
        clean { ownerScope.coroutineContext.job.cancelAndJoin() }
        clean { dispatcher.close() }
        clean { withContext(Dispatchers.IO) { bus.close() } }
        failure?.let { throw it }
    }

    companion object {
        suspend fun open(): PortalFixture {
            val bus = PrivatePortalBus.start()
            try {
                return PortalFixture(bus, PrivatePortalClients.start(bus))
            } catch (error: Throwable) {
                runCatching { bus.close() }.exceptionOrNull()?.let(error::addSuppressed)
                throw error
            }
        }
    }
}

private data class AccessReplyWire(
    val response: UInt,
    val results: JsonObject,
    val requestId: Int,
    val signature: String,
    val variantSignatures: JsonObject,
)


private fun portalTest(block: suspend PortalFixture.() -> Unit) = runBlocking {
    val fixture = PortalFixture.open()
    var failure: Throwable? = null
    try {
        withTimeout(30.seconds) { fixture.block() }
    } catch (error: Throwable) {
        failure = error
        throw error
    } finally {
        withContext(NonCancellable) {
            try {
                fixture.close()
            } catch (cleanup: Throwable) {
                if (failure != null) failure.addSuppressed(cleanup) else throw cleanup
            }
        }
    }
}

private suspend fun expectDbusError(vararg names: String, block: suspend () -> Any?): DbusFailure {
    val error = try {
        block()
        null
    } catch (error: Throwable) {
        error
    }
    val dbus = assertIs<DbusFailure>(error, "Expected D-Bus error ${names.toList()}")
    assertTrue(dbus.name in names, "Expected ${names.toList()}, got $dbus")
    return dbus
}

private fun interfaceElement(xml: String, name: String): Element? {
    val factory = DocumentBuilderFactory.newInstance().apply {
        setFeature("http://xml.org/sax/features/external-general-entities", false)
        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        isXIncludeAware = false
        isExpandEntityReferences = false
    }
    val root = factory.newDocumentBuilder().parse(InputSource(StringReader(xml))).documentElement
    return root.children("interface").firstOrNull { it.getAttribute("name") == name }
}

private fun Element.children(tag: String): List<Element> = buildList {
    var child = firstChild
    while (child != null) {
        if (child is Element && child.tagName == tag) add(child)
        child = child.nextSibling
    }
}

private fun requestPath(name: String) = "/org/freedesktop/portal/desktop/request/kons_test/$name"
private fun sessionPath(name: String) = "/org/freedesktop/portal/desktop/session/kons_test/$name"

private const val RootPath = "/org/freedesktop/portal/desktop"
private const val BusPath = "/org/freedesktop/DBus"
private const val AppId = "org.example.PortalClient"
private const val AccessDenied = "org.freedesktop.DBus.Error.AccessDenied"
private const val InvalidArgument = "org.freedesktop.portal.Error.InvalidArgument"
private val MissingObjectErrors = setOf("org.freedesktop.DBus.Error.UnknownObject", "org.freedesktop.DBus.Error.UnknownMethod")
private const val FrontendName = "org.freedesktop.portal.Desktop"
private const val BackendName = "org.freedesktop.impl.portal.desktop.kons"
private const val BusInterface = "org.freedesktop.DBus"
private const val AccessInterface = "org.freedesktop.impl.portal.Access"
private const val RequestInterface = "org.freedesktop.impl.portal.Request"
private const val SessionInterface = "org.freedesktop.impl.portal.Session"
private const val PropertiesInterface = "org.freedesktop.DBus.Properties"
