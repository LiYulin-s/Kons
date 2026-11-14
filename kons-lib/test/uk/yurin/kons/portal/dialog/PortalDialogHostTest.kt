package uk.yurin.kons.portal.dialog

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import org.junit.jupiter.api.Test
import uk.yurin.kons.portal.support.PortalLifecycleTestOwner
import uk.yurin.kons.portal.support.accessPrompt

class PortalDialogHostTest {
    @Test
    fun fifoPresentsOnePromptAndOnlyTheCurrentHandleCanComplete() = PortalLifecycleTestOwner().use { owner ->
        val firstPrompt = accessPrompt("first")
        val first = owner.async { owner.dialogs.request(firstPrompt) }
        val secondPrompt = accessPrompt("second")
        val second = owner.async { owner.dialogs.request(secondPrompt) }
        val thirdPrompt = accessPrompt("third")
        val third = owner.async { owner.dialogs.request(thirdPrompt) }
        owner.drain()
        assertSame(firstPrompt, owner.dialogs.prompt.value)

        owner.onOwner { owner.dialogs.complete("second", PortalDecision.Access(emptyMap())) }
        assertFalse(second.isCompleted)
        assertSame(firstPrompt, owner.dialogs.prompt.value)

        val accepted = PortalDecision.Access(mapOf("remember" to "true", "device" to "camera"))
        owner.onOwner { owner.dialogs.complete("first", accepted) }
        assertSame(accepted, owner.completed(first))
        assertSame(secondPrompt, owner.dialogs.prompt.value)
        owner.onOwner { owner.dialogs.complete("first", PortalDecision.Cancelled) }
        assertSame(secondPrompt, owner.dialogs.prompt.value)

        val failed = PortalDecision.Failed("The source disappeared")
        owner.onOwner { owner.dialogs.complete("second", failed) }
        assertSame(failed, owner.completed(second))
        assertSame(thirdPrompt, owner.dialogs.prompt.value)
        owner.onOwner { owner.dialogs.complete("third", PortalDecision.Cancelled) }
        assertSame(PortalDecision.Cancelled, owner.completed(third))
        assertNull(owner.dialogs.prompt.value)
    }

    @Test
    fun queuedCancellationRemovesOnlyThatEntry() = PortalLifecycleTestOwner().use { owner ->
        val firstPrompt = accessPrompt("first")
        val first = owner.async { owner.dialogs.request(firstPrompt) }
        val second = owner.async { owner.dialogs.request(accessPrompt("second")) }
        val thirdPrompt = accessPrompt("third")
        val third = owner.async { owner.dialogs.request(thirdPrompt) }
        owner.drain()

        owner.onOwner {
            owner.dialogs.cancel("second")
            owner.dialogs.cancel("second")
            owner.dialogs.cancel("missing")
        }
        assertSame(PortalDecision.Cancelled, owner.completed(second))
        assertSame(firstPrompt, owner.dialogs.prompt.value)
        owner.onOwner { owner.dialogs.complete("first", PortalDecision.Access(emptyMap())) }
        assertTrue(first.isCompleted)
        assertSame(thirdPrompt, owner.dialogs.prompt.value)
        owner.onOwner { owner.dialogs.cancel("third") }
        assertSame(PortalDecision.Cancelled, owner.completed(third))
        assertNull(owner.dialogs.prompt.value)
    }

    @Test
    fun callerCancellationReturnsToOwnerAndRemovesActiveAndQueuedWork() = PortalLifecycleTestOwner().use { owner ->
        val caller = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val active = caller.async { owner.dialogs.request(accessPrompt("active")) }
            val queued = caller.async { owner.dialogs.request(accessPrompt("queued")) }
            val survivorPrompt = accessPrompt("survivor")
            val survivor = owner.async { owner.dialogs.request(survivorPrompt) }
            owner.drain()
            assertEquals("active", owner.dialogs.prompt.value?.identity?.handle)

            queued.cancel()
            owner.drain()
            assertTrue(queued.isCancelled)
            assertEquals("active", owner.dialogs.prompt.value?.identity?.handle)
            active.cancel()
            owner.drain()
            assertTrue(active.isCancelled)
            assertSame(survivorPrompt, owner.dialogs.prompt.value)
            assertTrue(owner.scope.isActive, "Cancelling a caller must not cancel the owner scope")
            owner.onOwner { owner.dialogs.cancel("survivor") }
            assertSame(PortalDecision.Cancelled, owner.completed(survivor))
        } finally {
            caller.cancel()
            owner.drain()
        }
    }

    @Test
    fun blockedModalCannotCompleteAndDoesNotAllowLaterPromptsToOvertakeIt() = PortalLifecycleTestOwner().use { owner ->
        owner.onOwner { owner.dialogs.setCanPresentModal(false) }
        val modal = owner.async { owner.dialogs.request(accessPrompt("modal")) }
        val nonModalPrompt = accessPrompt("non-modal", modal = false)
        val nonModal = owner.async { owner.dialogs.request(nonModalPrompt) }
        owner.drain()
        assertNull(owner.dialogs.prompt.value)
        owner.onOwner { owner.dialogs.complete("modal", PortalDecision.Access(emptyMap())) }
        assertFalse(modal.isCompleted)
        assertFalse(nonModal.isCompleted)

        owner.onOwner { owner.dialogs.cancel("modal") }
        assertSame(PortalDecision.Cancelled, owner.completed(modal))
        assertSame(nonModalPrompt, owner.dialogs.prompt.value)
        owner.onOwner { owner.dialogs.complete("non-modal", PortalDecision.Access(emptyMap())) }
        assertEquals(PortalDecision.Access(emptyMap()), owner.completed(nonModal))
        assertNull(owner.dialogs.prompt.value)
    }

    @Test
    fun modalGateAffectsPendingWorkAndNeverRetractsTheActivePrompt() = PortalLifecycleTestOwner().use { owner ->
        val firstPrompt = accessPrompt("first")
        val first = owner.async { owner.dialogs.request(firstPrompt) }
        val secondPrompt = accessPrompt("second")
        val second = owner.async { owner.dialogs.request(secondPrompt) }
        owner.drain()
        owner.onOwner { owner.dialogs.setCanPresentModal(false) }
        assertSame(firstPrompt, owner.dialogs.prompt.value)
        owner.onOwner { owner.dialogs.complete("first", PortalDecision.Access(emptyMap())) }
        assertTrue(first.isCompleted)
        assertNull(owner.dialogs.prompt.value)
        assertFalse(second.isCompleted)
        owner.onOwner { owner.dialogs.setCanPresentModal(true) }
        assertSame(secondPrompt, owner.dialogs.prompt.value)
        owner.onOwner { owner.dialogs.cancel("second") }
        assertSame(PortalDecision.Cancelled, owner.completed(second))
    }

    @Test
    fun cancellingCallerWhileModalGateIsClosedDoesNotLeaveABlockedEntry() = PortalLifecycleTestOwner().use { owner ->
        owner.onOwner { owner.dialogs.setCanPresentModal(false) }
        val blocked = owner.async { owner.dialogs.request(accessPrompt("blocked")) }
        val nextPrompt = accessPrompt("next")
        val next = owner.async { owner.dialogs.request(nextPrompt) }
        owner.drain()
        blocked.cancel()
        owner.drain()
        owner.onOwner { owner.dialogs.setCanPresentModal(true) }
        assertTrue(blocked.isCancelled)
        assertSame(nextPrompt, owner.dialogs.prompt.value)
        owner.onOwner { owner.dialogs.cancel("next") }
        assertSame(PortalDecision.Cancelled, owner.completed(next))
    }

    @Test
    fun sessionCancellationRemovesItsActiveAndQueuedPrompts() = PortalLifecycleTestOwner().use { owner ->
        val active = owner.async { owner.dialogs.request(accessPrompt("active", session = "session-a")) }
        val queued = owner.async { owner.dialogs.request(accessPrompt("queued", session = "session-a")) }
        val otherPrompt = accessPrompt("other", session = "session-b")
        val other = owner.async { owner.dialogs.request(otherPrompt) }
        owner.drain()
        owner.onOwner { owner.dialogs.cancelSession("session-a") }
        assertSame(PortalDecision.Cancelled, owner.completed(active))
        assertSame(PortalDecision.Cancelled, owner.completed(queued))
        assertSame(otherPrompt, owner.dialogs.prompt.value)
        assertFalse(other.isCompleted)
        owner.onOwner { owner.dialogs.cancelSession("session-b") }
        assertSame(PortalDecision.Cancelled, owner.completed(other))
        assertNull(owner.dialogs.prompt.value)
    }

    @Test
    fun duplicateHandleIsRejectedAndAnOldFinallyCannotRemoveItsReplacement() = PortalLifecycleTestOwner().use { owner ->
        val first = owner.async { owner.dialogs.request(accessPrompt("reused")) }
        owner.drain()
        val duplicate = owner.async { owner.dialogs.request(accessPrompt("reused")) }
        owner.drain()
        assertFailsWith<IllegalArgumentException> { owner.completed(duplicate) }

        lateinit var replacement: Deferred<PortalDecision>
        val replacementPrompt = accessPrompt("reused").copy(title = "Replacement")
        owner.onOwner {
            owner.dialogs.complete("reused", PortalDecision.Access(emptyMap()))
            replacement = owner.scope.async(start = CoroutineStart.UNDISPATCHED) {
                owner.dialogs.request(replacementPrompt)
            }
        }
        assertEquals(PortalDecision.Access(emptyMap()), owner.completed(first))
        assertSame(replacementPrompt, owner.dialogs.prompt.value)
        assertFalse(replacement.isCompleted)
        owner.onOwner { owner.dialogs.cancel("reused") }
        assertSame(PortalDecision.Cancelled, owner.completed(replacement))
    }

    @Test
    fun closeCancelsAllBlockedWorkAndRejectsLaterPresentation() = PortalLifecycleTestOwner().use { owner ->
        owner.onOwner { owner.dialogs.setCanPresentModal(false) }
        val first = owner.async { owner.dialogs.request(accessPrompt("first")) }
        val second = owner.async { owner.dialogs.request(accessPrompt("second")) }
        owner.drain()
        owner.onOwner {
            owner.dialogs.close()
            owner.dialogs.close()
            owner.dialogs.setCanPresentModal(true)
            owner.dialogs.complete("first", PortalDecision.Access(emptyMap()))
        }
        assertSame(PortalDecision.Cancelled, owner.completed(first))
        assertSame(PortalDecision.Cancelled, owner.completed(second))
        val later = owner.async { owner.dialogs.request(accessPrompt("later")) }
        owner.drain()
        assertSame(PortalDecision.Cancelled, owner.completed(later))
        assertNull(owner.dialogs.prompt.value)
    }
}
