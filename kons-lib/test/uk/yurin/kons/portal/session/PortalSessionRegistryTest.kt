package uk.yurin.kons.portal.session

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import org.junit.jupiter.api.Test
import uk.yurin.kons.portal.dialog.PortalDecision
import uk.yurin.kons.portal.request.PortalIdentity
import uk.yurin.kons.portal.request.PortalRequestState
import uk.yurin.kons.portal.support.PortalLifecycleTestOwner
import uk.yurin.kons.portal.support.PortalTestResource
import uk.yurin.kons.portal.support.accessPrompt

class PortalSessionRegistryTest {
    @Test
    fun duplicateAndCrossApplicationOrOwnerOperationsCannotReplaceASession() = PortalLifecycleTestOwner().use { owner ->
        val events = mutableListOf<String>()
        val export = PortalTestResource("export", events)
        var closedSignals = 0
        val session = owner.onOwner { owner.sessions.create("session", "frontend-a", "", export) { closedSignals++ } }
        val rejected = PortalTestResource("rejected", events)

        owner.onOwner {
            assertSame(session, owner.sessions.require("session", "frontend-a", ""))
            assertFailsWith<IllegalArgumentException> { owner.sessions.require("missing", "frontend-a", "") }
            assertFailsWith<IllegalArgumentException> { owner.sessions.require("session", "frontend-b", "") }
            assertFailsWith<IllegalArgumentException> { owner.sessions.require("session", "frontend-a", "other.app") }
            assertFailsWith<IllegalArgumentException> {
                owner.sessions.create("session", "frontend-b", "other.app", rejected) { error("Not acquired") }
            }
            assertSame(session, owner.sessions.require("session", "frontend-a", ""))
        }
        assertEquals(0, export.closes)
        assertEquals(0, rejected.closes, "A rejected creation does not acquire the caller's export")
        assertEquals(0, closedSignals)
        rejected.close()
        owner.onOwner { session.close() }
        assertEquals(1, export.closes)
        assertEquals(1, closedSignals)
        owner.onOwner { assertFailsWith<IllegalArgumentException> { owner.sessions.require("session", "frontend-a", "") } }

        val replacementExport = PortalTestResource("replacement", events)
        val replacement = owner.onOwner {
            owner.sessions.create("session", "frontend-b", "other.app", replacementExport) { closedSignals++ }
        }
        owner.onOwner {
            session.close()
            assertSame(replacement, owner.sessions.require("session", "frontend-b", "other.app"))
            replacement.close()
        }
        assertEquals(1, export.closes)
        assertEquals(1, replacementExport.closes)
        assertEquals(2, closedSignals)
    }

    @Test
    fun closeCancelsRequestsAndAllSessionDialogsBeforeResourcesSignalAndUnexport() = PortalLifecycleTestOwner().use { owner ->
        val events = mutableListOf<String>()
        val sessionExport = PortalTestResource("session-export", events)
        val requestExport = PortalTestResource("request-export", events)
        val request = owner.onOwner {
            owner.requests.register(
                PortalIdentity("request", "app", sessionHandle = "session"),
                "frontend",
                requestExport,
            ).also { it.own(PortalTestResource("request-resource", events)) }
        }
        val session = owner.onOwner {
            owner.sessions.create("session", "frontend", "app", sessionExport) {
                assertEquals(PortalRequestState.Cancelled, request.state)
                assertEquals(0, sessionExport.closes, "Closed is emitted while the session export is still live")
                assertEquals("other", owner.dialogs.prompt.value?.identity?.handle)
                events += "closed"
            }.also {
                it.own(PortalTestResource("session-resource-one", events))
                it.own(PortalTestResource("session-resource-two", events))
            }
        }
        val requestDialog = owner.async { owner.dialogs.request(accessPrompt("request", session = "session")) }
        val additionalDialog = owner.async { owner.dialogs.request(accessPrompt("additional", session = "session")) }
        val otherPrompt = accessPrompt("other", session = "other-session")
        val otherDialog = owner.async { owner.dialogs.request(otherPrompt) }
        owner.drain()
        owner.onOwner { session.close() }

        assertSame(PortalDecision.Cancelled, owner.completed(requestDialog))
        assertSame(PortalDecision.Cancelled, owner.completed(additionalDialog))
        assertSame(otherPrompt, owner.dialogs.prompt.value)
        assertFalse(otherDialog.isCompleted)
        assertEquals(
            listOf(
                "request-resource", "request-export", "session-resource-two", "session-resource-one",
                "closed", "session-export",
            ),
            events,
        )
        owner.onOwner {
            session.close()
            assertFailsWith<IllegalArgumentException> { owner.requests.require("request", "frontend", "app") }
            assertFailsWith<IllegalArgumentException> { owner.sessions.require("session", "frontend", "app") }
            owner.dialogs.cancel("other")
        }
        assertSame(PortalDecision.Cancelled, owner.completed(otherDialog))
        assertEquals(1, sessionExport.closes)
        assertEquals(1, requestExport.closes)
    }

    @Test
    fun closeAggregatesRequestResourceSignalAndExportFailuresWithoutStrandingAnything() = PortalLifecycleTestOwner().use { owner ->
        val events = mutableListOf<String>()
        val requestFailure = IllegalStateException("request failed")
        val resourceFailure = IllegalStateException("session resource failed")
        val signalFailure = IllegalStateException("Closed signal failed")
        val exportFailure = IllegalStateException("session unexport failed")
        val requestExport = PortalTestResource("request-export", events, requestFailure)
        val laterRequestExport = PortalTestResource("later-request-export", events)
        val sessionExport = PortalTestResource("session-export", events, exportFailure)
        val request = owner.onOwner {
            owner.requests.register(PortalIdentity("request", "app", sessionHandle = "session"), "frontend", requestExport)
        }
        val laterRequest = owner.onOwner {
            owner.requests.register(PortalIdentity("later-request", "app", sessionHandle = "session"), "frontend", laterRequestExport)
        }
        var signals = 0
        val session = owner.onOwner {
            owner.sessions.create("session", "frontend", "app", sessionExport) {
                signals++
                assertEquals(0, sessionExport.closes)
                events += "closed"
                throw signalFailure
            }.also {
                it.own(PortalTestResource("resource-one", events))
                it.own(PortalTestResource("resource-two", events, resourceFailure))
            }
        }
        val firstDialog = owner.async { owner.dialogs.request(accessPrompt("request", session = "session")) }
        val laterDialog = owner.async { owner.dialogs.request(accessPrompt("later-request", session = "session")) }
        owner.drain()
        val thrown = assertFailsWith<IllegalStateException> { owner.onOwner { session.close() } }

        assertSame(requestFailure, thrown)
        assertEquals(listOf(resourceFailure, signalFailure, exportFailure), thrown.suppressed.toList())
        assertEquals(
            listOf("request-export", "later-request-export", "resource-two", "resource-one", "closed", "session-export"),
            events,
        )
        assertEquals(PortalRequestState.Cancelled, request.state)
        assertEquals(PortalRequestState.Cancelled, laterRequest.state)
        assertSame(PortalDecision.Cancelled, owner.completed(firstDialog))
        assertSame(PortalDecision.Cancelled, owner.completed(laterDialog))
        owner.onOwner {
            session.close()
            assertFailsWith<IllegalArgumentException> { owner.sessions.require("session", "frontend", "app") }
        }
        assertEquals(1, signals)
        assertEquals(1, sessionExport.closes)
        assertEquals(1, laterRequestExport.closes)
    }

    @Test
    fun lateOwnedResourcesCloseImmediatelyAndReportTheirOwnFailure() = PortalLifecycleTestOwner().use { owner ->
        val events = mutableListOf<String>()
        val session = owner.onOwner {
            owner.sessions.create("session", "frontend", "app", PortalTestResource("export", events)) { events += "closed" }
        }
        owner.onOwner { session.close() }
        val late = PortalTestResource("late", events)
        val failure = IllegalStateException("late resource failed")
        val failed = PortalTestResource("failed", events, failure)
        owner.onOwner {
            session.own(late)
            assertSame(failure, assertFailsWith<IllegalStateException> { session.own(failed) })
            session.close()
        }
        assertEquals(listOf("closed", "export", "late", "failed"), events)
        assertEquals(1, late.closes)
        assertEquals(1, failed.closes)
    }

    @Test
    fun ownerLossClosesAllItsSessionsDespiteFailureAndKeepsOtherOwnerAlive() = PortalLifecycleTestOwner().use { owner ->
        val events = mutableListOf<String>()
        val failure = IllegalStateException("old owner cleanup failed")
        val firstExport = PortalTestResource("one-export", events, failure)
        val secondExport = PortalTestResource("two-export", events)
        val otherExport = PortalTestResource("other-export", events)
        val first = owner.onOwner {
            owner.sessions.create("one", "old-owner", "app-a", firstExport) { events += "one-closed" }
        }
        val second = owner.onOwner {
            owner.sessions.create("two", "old-owner", "app-b", secondExport) { events += "two-closed" }
        }
        val other = owner.onOwner {
            owner.sessions.create("other", "new-owner", "app-a", otherExport) { events += "other-closed" }
        }
        assertSame(failure, assertFailsWith<IllegalStateException> { owner.onOwner { owner.sessions.closeOwner("old-owner") } })
        owner.onOwner {
            assertFailsWith<IllegalArgumentException> { owner.sessions.require("one", "old-owner", "app-a") }
            assertFailsWith<IllegalArgumentException> { owner.sessions.require("two", "old-owner", "app-b") }
            assertSame(other, owner.sessions.require("other", "new-owner", "app-a"))
            owner.sessions.closeOwner("old-owner")
            first.close()
            second.close()
        }
        assertEquals(listOf("one-closed", "one-export", "two-closed", "two-export"), events)
        assertEquals(1, firstExport.closes)
        assertEquals(1, secondExport.closes)
        assertEquals(0, otherExport.closes)
        owner.onOwner { other.close() }
        assertEquals(1, otherExport.closes)
    }

    @Test
    fun registryCloseReleasesEverySessionAndRejectsFurtherCreation() = PortalLifecycleTestOwner().use { owner ->
        val events = mutableListOf<String>()
        val firstFailure = IllegalStateException("one failed")
        val secondFailure = IllegalStateException("two failed")
        owner.onOwner {
            owner.sessions.create("one", "frontend-a", "app", PortalTestResource("one", events, firstFailure)) { events += "one-closed" }
            owner.sessions.create("two", "frontend-b", "app", PortalTestResource("two", events, secondFailure)) { events += "two-closed" }
        }
        val thrown = assertFailsWith<IllegalStateException> { owner.onOwner { owner.sessions.close() } }
        assertSame(firstFailure, thrown)
        assertEquals(listOf(secondFailure), thrown.suppressed.toList())
        assertEquals(listOf("one-closed", "one", "two-closed", "two"), events)
        val rejected = PortalTestResource("rejected", events)
        owner.onOwner {
            owner.sessions.close()
            assertFailsWith<IllegalStateException> {
                owner.sessions.create("three", "frontend", "app", rejected) { error("Not acquired") }
            }
        }
        assertEquals(0, rejected.closes)
        rejected.close()
    }
}
