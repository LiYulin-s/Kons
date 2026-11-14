package uk.yurin.kons.portal.request

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import uk.yurin.kons.portal.dialog.PortalDecision
import uk.yurin.kons.portal.support.PortalLifecycleTestOwner
import uk.yurin.kons.portal.support.PortalTestResource
import uk.yurin.kons.portal.support.accessPrompt

class PortalRequestRegistryTest {
    @Test
    fun duplicateAndCrossOwnerOrApplicationLookupsCannotReplaceOrMutateARequest() = PortalLifecycleTestOwner().use { owner ->
        val events = mutableListOf<String>()
        val export = PortalTestResource("export", events)
        val identity = PortalIdentity("request", "")
        val request = owner.onOwner { owner.requests.register(identity, "frontend-a", export) }
        val rejectedExport = PortalTestResource("rejected-export", events)

        owner.onOwner {
            assertSame(request, owner.requests.require("request", "frontend-a"))
            assertSame(request, owner.requests.require("request", "frontend-a", ""))
            assertFailsWith<IllegalArgumentException> { owner.requests.require("missing", "frontend-a") }
            assertFailsWith<IllegalArgumentException> { owner.requests.require("request", "frontend-b") }
            assertFailsWith<IllegalArgumentException> { owner.requests.require("request", "frontend-a", "other.app") }
            assertFailsWith<IllegalArgumentException> {
                owner.requests.register(identity.copy(appId = "other.app"), "frontend-b", rejectedExport)
            }
            assertSame(request, owner.requests.require("request", "frontend-a", ""))
        }
        assertEquals(PortalRequestState.Pending, request.state)
        assertEquals(0, export.closes)
        assertEquals(0, rejectedExport.closes, "A rejected registration does not acquire the caller's export")
        rejectedExport.close()

        owner.onOwner { assertTrue(request.complete()) }
        assertEquals(PortalRequestState.Completed, request.state)
        owner.onOwner { assertFailsWith<IllegalArgumentException> { owner.requests.require("request", "frontend-a") } }
        val replacementExport = PortalTestResource("replacement", events)
        val replacement = owner.onOwner { owner.requests.register(identity, "frontend-b", replacementExport) }
        owner.onOwner {
            assertFalse(request.cancel())
            assertSame(replacement, owner.requests.require("request", "frontend-b"))
            replacement.cancel()
        }
        assertEquals(1, export.closes)
        assertEquals(1, replacementExport.closes)
    }

    @Test
    fun bothSerializedTerminalContenderOrdersHaveExactlyOneWinner() {
        for (completeFirst in listOf(true, false)) {
            PortalLifecycleTestOwner().use { owner ->
                val events = mutableListOf<String>()
                val export = PortalTestResource("export", events)
                val request = owner.onOwner {
                    owner.requests.register(PortalIdentity("request", "app"), "frontend", export).also {
                        it.own(PortalTestResource("resource-one", events))
                        it.own(PortalTestResource("resource-two", events))
                    }
                }
                val dialog = owner.async { owner.dialogs.request(accessPrompt("request", appId = "app")) }
                val cancellation = owner.async { request.awaitCancellation() }
                owner.drain()
                val first = owner.async { if (completeFirst) request.complete() else request.cancel() }
                val second = owner.async { if (completeFirst) request.cancel() else request.complete() }
                owner.drain()

                assertTrue(owner.completed(first))
                assertFalse(owner.completed(second))
                assertEquals(
                    if (completeFirst) PortalRequestState.Completed else PortalRequestState.Cancelled,
                    request.state,
                )
                assertEquals(listOf("resource-two", "resource-one", "export"), events)
                assertEquals(1, export.closes)
                assertSame(PortalDecision.Cancelled, owner.completed(dialog))
                assertNull(owner.dialogs.prompt.value)
                owner.onOwner {
                    assertFalse(request.complete())
                    assertFalse(request.cancel())
                    assertFailsWith<IllegalArgumentException> { owner.requests.require("request", "frontend") }
                }
                if (completeFirst) {
                    assertFalse(cancellation.isCompleted, "Normal completion is not a cancellation signal")
                    cancellation.cancel()
                    owner.drain()
                } else {
                    owner.completed(cancellation)
                    val lateWaiter = owner.async { request.awaitCancellation() }
                    owner.drain()
                    owner.completed(lateWaiter)
                }
            }
        }
    }

    @Test
    fun failedCloseStillReleasesAllResourcesUnexportsAndSignalsCancellation() = PortalLifecycleTestOwner().use { owner ->
        val events = mutableListOf<String>()
        val firstFailure = IllegalStateException("resource-two failed")
        val secondFailure = IllegalArgumentException("resource-one failed")
        val exportFailure = IllegalStateException("export failed")
        val export = PortalTestResource("export", events, exportFailure)
        val request = owner.onOwner {
            owner.requests.register(PortalIdentity("request", "app"), "frontend", export).also {
                it.own(PortalTestResource("resource-one", events, secondFailure))
                it.own(PortalTestResource("resource-two", events, firstFailure))
            }
        }
        val dialog = owner.async { owner.dialogs.request(accessPrompt("request")) }
        val cancellation = owner.async {
            request.awaitCancellation()
            events += "cancelled"
        }
        owner.drain()
        val thrown = assertFailsWith<IllegalStateException> { owner.onOwner { request.cancel() } }

        assertSame(firstFailure, thrown)
        assertEquals(listOf(secondFailure, exportFailure), thrown.suppressed.toList())
        assertEquals(listOf("resource-two", "resource-one", "export", "cancelled"), events)
        assertEquals(PortalRequestState.Cancelled, request.state)
        owner.completed(cancellation)
        assertSame(PortalDecision.Cancelled, owner.completed(dialog))
        assertNull(owner.dialogs.prompt.value)
        owner.onOwner {
            assertFailsWith<IllegalArgumentException> { owner.requests.require("request", "frontend") }
            assertFalse(request.cancel())
            assertFalse(request.complete())
        }
        assertEquals(1, export.closes)
    }

    @Test
    fun resourcesAcquiredAfterEitherTerminalStateAreImmediatelyReleased() {
        for (cancel in listOf(true, false)) {
            PortalLifecycleTestOwner().use { owner ->
                val events = mutableListOf<String>()
                val request = owner.onOwner {
                    owner.requests.register(PortalIdentity("request", "app"), "frontend", PortalTestResource("export", events))
                }
                owner.onOwner { if (cancel) request.cancel() else request.complete() }
                val late = PortalTestResource("late", events)
                val failure = IllegalStateException("late resource failed")
                val lateFailed = PortalTestResource("late-failed", events, failure)
                owner.onOwner {
                    request.own(late)
                    assertSame(failure, assertFailsWith<IllegalStateException> { request.own(lateFailed) })
                }
                assertEquals(1, late.closes)
                assertEquals(1, lateFailed.closes)
                assertEquals(listOf("export", "late", "late-failed"), events)
            }
        }
    }

    @Test
    fun ownerLossCancelsEveryMatchingRequestEvenWhenOneCleanupFails() = PortalLifecycleTestOwner().use { owner ->
        val events = mutableListOf<String>()
        val failure = IllegalStateException("request-a failed")
        val firstExport = PortalTestResource("export-a", events, failure)
        val secondExport = PortalTestResource("export-b", events)
        val otherExport = PortalTestResource("export-other", events)
        val first = owner.onOwner { owner.requests.register(PortalIdentity("a", "app-a"), "old-owner", firstExport) }
        val second = owner.onOwner { owner.requests.register(PortalIdentity("b", "app-b"), "old-owner", secondExport) }
        val other = owner.onOwner { owner.requests.register(PortalIdentity("other", "app-a"), "new-owner", otherExport) }
        val firstDialog = owner.async { owner.dialogs.request(accessPrompt("a")) }
        val secondDialog = owner.async { owner.dialogs.request(accessPrompt("b")) }
        val otherPrompt = accessPrompt("other")
        val otherDialog = owner.async { owner.dialogs.request(otherPrompt) }
        owner.drain()

        assertSame(failure, assertFailsWith<IllegalStateException> { owner.onOwner { owner.requests.cancelOwner("old-owner") } })
        assertEquals(PortalRequestState.Cancelled, first.state)
        assertEquals(PortalRequestState.Cancelled, second.state)
        assertEquals(PortalRequestState.Pending, other.state)
        assertEquals(1, firstExport.closes)
        assertEquals(1, secondExport.closes)
        assertEquals(0, otherExport.closes)
        assertSame(PortalDecision.Cancelled, owner.completed(firstDialog))
        assertSame(PortalDecision.Cancelled, owner.completed(secondDialog))
        assertSame(otherPrompt, owner.dialogs.prompt.value)
        assertFalse(otherDialog.isCompleted)
        owner.onOwner {
            owner.requests.cancelOwner("old-owner")
            assertSame(other, owner.requests.require("other", "new-owner", "app-a"))
            other.cancel()
        }
        assertSame(PortalDecision.Cancelled, owner.completed(otherDialog))
    }

    @Test
    fun sessionCancellationOnlyTouchesItsBoundRequests() = PortalLifecycleTestOwner().use { owner ->
        val events = mutableListOf<String>()
        fun register(handle: String, session: String?) = owner.onOwner {
            owner.requests.register(
                PortalIdentity(handle, "app", sessionHandle = session),
                "frontend",
                PortalTestResource(handle, events),
            )
        }
        val matchingOne = register("one", "session-a")
        val matchingTwo = register("two", "session-a")
        val otherSession = register("other", "session-b")
        val sessionless = register("sessionless", null)
        owner.onOwner { owner.requests.cancelSession("session-a") }
        assertEquals(PortalRequestState.Cancelled, matchingOne.state)
        assertEquals(PortalRequestState.Cancelled, matchingTwo.state)
        assertEquals(PortalRequestState.Pending, otherSession.state)
        assertEquals(PortalRequestState.Pending, sessionless.state)
        assertEquals(listOf("one", "two"), events)
    }

    @Test
    fun registryCloseContinuesAfterFailuresAndNeverAcceptsNewExports() = PortalLifecycleTestOwner().use { owner ->
        val events = mutableListOf<String>()
        val firstFailure = IllegalStateException("first failed")
        val secondFailure = IllegalStateException("second failed")
        val first = owner.onOwner {
            owner.requests.register(PortalIdentity("one", "app"), "frontend", PortalTestResource("one", events, firstFailure))
        }
        val second = owner.onOwner {
            owner.requests.register(PortalIdentity("two", "app"), "frontend", PortalTestResource("two", events, secondFailure))
        }
        val thrown = assertFailsWith<IllegalStateException> { owner.onOwner { owner.requests.close() } }
        assertSame(firstFailure, thrown)
        assertEquals(listOf(secondFailure), thrown.suppressed.toList())
        assertEquals(PortalRequestState.Cancelled, first.state)
        assertEquals(PortalRequestState.Cancelled, second.state)
        assertEquals(listOf("one", "two"), events)
        val rejected = PortalTestResource("rejected", events)
        owner.onOwner {
            owner.requests.close()
            assertFailsWith<IllegalStateException> {
                owner.requests.register(PortalIdentity("three", "app"), "frontend", rejected)
            }
        }
        assertEquals(0, rejected.closes)
        rejected.close()
    }
}
