package uk.yurin.kons.portal.dialog

import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.isActive
import org.junit.jupiter.api.Test
import uk.yurin.kons.portal.support.PortalLifecycleTestOwner
import uk.yurin.kons.portal.support.accessPrompt

class PortalPresentationBarrierTest {
    @Test
    fun anApprovedEntryKeepsLaterUiOutUntilItsCaptureOperationFinishes() = PortalLifecycleTestOwner().use { owner ->
        val capture = CompletableDeferred<Unit>()
        val enteredCapture = CompletableDeferred<Unit>()
        val firstPrompt = accessPrompt("capture")
        val first = owner.async {
            owner.dialogs.withPresentationBarrier(firstPrompt) { decision ->
                assertEquals(PortalDecision.Access(emptyMap()), decision)
                assertNull(owner.dialogs.prompt.value)
                enteredCapture.complete(Unit)
                capture.await()
                assertNull(owner.dialogs.prompt.value, "a later dialog must not enter the captured normal recording")
                decision
            }
        }
        val secondPrompt = accessPrompt("next")
        val second = owner.async { owner.dialogs.request(secondPrompt) }
        owner.drain()
        assertSame(firstPrompt, owner.dialogs.prompt.value)
        owner.onOwner { owner.dialogs.complete("capture", PortalDecision.Access(emptyMap())) }
        assertTrue(enteredCapture.isCompleted)
        assertFalse(first.isCompleted)
        assertFalse(second.isCompleted)
        assertNull(owner.dialogs.prompt.value)
        owner.onOwner { owner.dialogs.setCanPresentModal(false); owner.dialogs.setCanPresentModal(true) }
        assertNull(owner.dialogs.prompt.value, "input readiness does not release a recording barrier")
        owner.onOwner { capture.complete(Unit) }
        assertEquals(PortalDecision.Access(emptyMap()), owner.completed(first))
        assertSame(secondPrompt, owner.dialogs.prompt.value)
        owner.onOwner { owner.dialogs.cancel("next") }
        assertSame(PortalDecision.Cancelled, owner.completed(second))
    }

    @Test
    fun cancellingAQueuedBarrierDoesNotHoldOrReleaseAnotherEntriesCaptureSlot() = PortalLifecycleTestOwner().use { owner ->
        val firstCapture = CompletableDeferred<Unit>()
        val queuedCancellation = CompletableDeferred<Unit>()
        val first = owner.async {
            owner.dialogs.withPresentationBarrier(accessPrompt("first")) { firstCapture.await(); it }
        }
        val queued = owner.async {
            owner.dialogs.withPresentationBarrier(accessPrompt("queued")) {
                assertSame(PortalDecision.Cancelled, it)
                queuedCancellation.await()
                it
            }
        }
        val lastPrompt = accessPrompt("last")
        val last = owner.async { owner.dialogs.request(lastPrompt) }
        owner.drain()
        owner.onOwner { owner.dialogs.complete("first", PortalDecision.Access(emptyMap())) }
        assertNull(owner.dialogs.prompt.value)
        owner.onOwner { owner.dialogs.cancel("queued") }
        assertFalse(queued.isCompleted)
        assertNull(owner.dialogs.prompt.value)
        owner.onOwner { queuedCancellation.complete(Unit) }
        assertSame(PortalDecision.Cancelled, owner.completed(queued))
        assertFalse(first.isCompleted)
        assertFalse(last.isCompleted)
        assertNull(owner.dialogs.prompt.value, "the queued entry's finally must not release the active entry's barrier")
        owner.onOwner { firstCapture.complete(Unit) }
        assertEquals(PortalDecision.Access(emptyMap()), owner.completed(first))
        assertSame(lastPrompt, owner.dialogs.prompt.value)
        owner.onOwner { owner.dialogs.cancel("last") }
        assertSame(PortalDecision.Cancelled, owner.completed(last))
    }

    @Test
    fun aNeverPresentedCancelledEntryDoesNotDelayNormalFifoWhileItsCallerCleansUp() = PortalLifecycleTestOwner().use { owner ->
        val cancelledCleanup = CompletableDeferred<Unit>()
        val active = owner.async { owner.dialogs.request(accessPrompt("ordinary")) }
        val queued = owner.async {
            owner.dialogs.withPresentationBarrier(accessPrompt("queued")) { cancelledCleanup.await(); it }
        }
        val survivorPrompt = accessPrompt("survivor")
        val survivor = owner.async { owner.dialogs.request(survivorPrompt) }
        owner.drain()
        owner.onOwner { owner.dialogs.cancel("queued") }
        owner.onOwner { owner.dialogs.complete("ordinary", PortalDecision.Access(emptyMap())) }
        assertEquals(PortalDecision.Access(emptyMap()), owner.completed(active))
        assertSame(survivorPrompt, owner.dialogs.prompt.value)
        assertFalse(queued.isCompleted)
        owner.onOwner { cancelledCleanup.complete(Unit) }
        assertSame(PortalDecision.Cancelled, owner.completed(queued))
        assertSame(survivorPrompt, owner.dialogs.prompt.value)
        owner.onOwner { owner.dialogs.cancel("survivor") }
        assertSame(PortalDecision.Cancelled, owner.completed(survivor))
    }

    @Test
    fun cancellingTheCaptureCallerReleasesTheSlotWithoutCancellingTheOwner() = PortalLifecycleTestOwner().use { owner ->
        val capture = CompletableDeferred<Unit>()
        val first = owner.async {
            owner.dialogs.withPresentationBarrier(accessPrompt("capture")) { capture.await(); it }
        }
        val nextPrompt = accessPrompt("next")
        val next = owner.async { owner.dialogs.request(nextPrompt) }
        owner.drain()
        owner.onOwner { owner.dialogs.complete("capture", PortalDecision.Access(emptyMap())) }
        assertNull(owner.dialogs.prompt.value)
        first.cancel()
        owner.drain()
        assertTrue(first.isCancelled)
        assertTrue(owner.scope.isActive)
        assertSame(nextPrompt, owner.dialogs.prompt.value)
        owner.onOwner { owner.dialogs.cancel("next") }
        assertSame(PortalDecision.Cancelled, owner.completed(next))
    }

    @Test
    fun aCaptureFailureReleasesTheEmptySlotAndPropagatesToItsCaller() = PortalLifecycleTestOwner().use { owner ->
        val error = IOException("native readback failed")
        val first = owner.async {
            owner.dialogs.withPresentationBarrier(accessPrompt("capture")) { throw error }
        }
        val nextPrompt = accessPrompt("next")
        val next = owner.async { owner.dialogs.request(nextPrompt) }
        owner.drain()
        owner.onOwner { owner.dialogs.complete("capture", PortalDecision.Access(emptyMap())) }
        assertFailsWith<IOException> { owner.completed(first) }
        assertSame(nextPrompt, owner.dialogs.prompt.value)
        assertTrue(owner.scope.isActive)
        owner.onOwner { owner.dialogs.cancel("next") }
        assertSame(PortalDecision.Cancelled, owner.completed(next))
    }

    @Test
    fun closeClearsBlockedUiAndReleasingAnOldBarrierNeverPresentsAnythingAgain() = PortalLifecycleTestOwner().use { owner ->
        val capture = CompletableDeferred<Unit>()
        val first = owner.async {
            owner.dialogs.withPresentationBarrier(accessPrompt("capture")) { capture.await(); it }
        }
        val queued = owner.async { owner.dialogs.request(accessPrompt("queued")) }
        owner.drain()
        owner.onOwner { owner.dialogs.complete("capture", PortalDecision.Access(emptyMap())) }
        owner.onOwner { owner.dialogs.close(); owner.dialogs.close() }
        assertSame(PortalDecision.Cancelled, owner.completed(queued))
        assertNull(owner.dialogs.prompt.value)
        val later = owner.async { owner.dialogs.withPresentationBarrier(accessPrompt("later")) { it } }
        owner.drain()
        assertSame(PortalDecision.Cancelled, owner.completed(later))
        owner.onOwner { capture.complete(Unit); owner.dialogs.setCanPresentModal(true) }
        assertEquals(PortalDecision.Access(emptyMap()), owner.completed(first))
        assertNull(owner.dialogs.prompt.value)
    }

    @Test
    fun sessionCancellationOfAnActiveBarrierRemovesItsOtherQueuedPromptsTogether() = PortalLifecycleTestOwner().use { owner ->
        val active = owner.async { owner.dialogs.withPresentationBarrier(accessPrompt("active", session = "one")) { it } }
        val queued = owner.async { owner.dialogs.request(accessPrompt("queued", session = "one")) }
        val survivorPrompt = accessPrompt("survivor", session = "two")
        val survivor = owner.async { owner.dialogs.request(survivorPrompt) }
        owner.drain()
        owner.onOwner { owner.dialogs.cancelSession("one") }
        assertSame(PortalDecision.Cancelled, owner.completed(active))
        assertSame(PortalDecision.Cancelled, owner.completed(queued))
        assertSame(survivorPrompt, owner.dialogs.prompt.value)
        owner.onOwner { owner.dialogs.cancel("survivor") }
        assertSame(PortalDecision.Cancelled, owner.completed(survivor))
    }

    @Test
    fun modalGateAndSameHandlePhaseReuseStillObserveBarrierOwnership() = PortalLifecycleTestOwner().use { owner ->
        val captured = CompletableDeferred<Unit>()
        val first = owner.async { owner.dialogs.withPresentationBarrier(accessPrompt("same")) { captured.await(); it } }
        val nextPrompt = accessPrompt("next")
        val next = owner.async { owner.dialogs.request(nextPrompt) }
        owner.drain()
        owner.onOwner {
            owner.dialogs.complete("same", PortalDecision.Access(emptyMap()))
            owner.dialogs.setCanPresentModal(false)
        }
        val duplicate = owner.async { owner.dialogs.request(accessPrompt("same")) }
        owner.drain()
        assertFailsWith<IllegalArgumentException> { owner.completed(duplicate) }
        owner.onOwner { captured.complete(Unit) }
        assertEquals(PortalDecision.Access(emptyMap()), owner.completed(first))
        assertNull(owner.dialogs.prompt.value)
        owner.onOwner { owner.dialogs.setCanPresentModal(true) }
        assertSame(nextPrompt, owner.dialogs.prompt.value)
        owner.onOwner { owner.dialogs.cancel("next") }
        assertSame(PortalDecision.Cancelled, owner.completed(next))
        val pickerPrompt = accessPrompt("same").copy(title = "Second phase")
        val picker = owner.async { owner.dialogs.request(pickerPrompt) }
        owner.drain()
        assertSame(pickerPrompt, owner.dialogs.prompt.value)
        owner.onOwner { owner.dialogs.cancel("same") }
        assertSame(PortalDecision.Cancelled, owner.completed(picker))
    }
}
