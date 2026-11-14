package uk.yurin.kons.portal.appchooser

import java.io.IOException
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.isActive
import org.junit.jupiter.api.Test
import uk.yurin.kons.portal.support.PortalLifecycleTestOwner

class PortalAppChooserModelTest {
    private fun choice(id: String, name: String = id) = PortalApplicationChoice(id, name, null)

    @Test
    fun onlyAValidInitialLastChoiceSelectsAndEveryNominatedIdentityRemainsVisible() = PortalLifecycleTestOwner().use { owner ->
        val model = PortalAppChooserModel(owner.scope, listOf("alpha", "beta.desktop", "unknown"), "beta.desktop") {
            mapOf(
                "alpha" to choice("alpha.desktop", "Same name"),
                "beta.desktop" to choice("beta.desktop", "Same name"),
                "not-nominated" to choice("not-nominated"),
            )
        }
        try {
            owner.drain()
            assertEquals(listOf("alpha", "beta.desktop", "unknown"), model.state.value.candidates.map { it.id })
            assertEquals("beta.desktop", model.selectedChoice()?.id)
            assertEquals("alpha", model.state.value.candidates.first().application?.id, "the raw wire ID must not gain a suffix")
            assertNull(model.state.value.candidates.last().application)
            assertTrue(model.state.value.canConfirm)
            owner.onOwner { model.select("alpha") }
            assertEquals("alpha", model.selectedChoice()?.id)
            owner.onOwner { model.select("unknown"); model.select("not-nominated") }
            assertEquals("alpha", model.selectedChoice()?.id, "unknown and injected non-candidates cannot be selected")
        } finally { model.close() }
    }

    @Test
    fun missingOrUnavailableLastChoiceNeverFallsBackToTheFirstCandidate() = PortalLifecycleTestOwner().use { owner ->
        for (last in listOf(null, "missing", "unknown")) {
            val model = PortalAppChooserModel(owner.scope, listOf("first", "unknown"), last) {
                mapOf("first" to choice("first"))
            }
            try {
                owner.drain()
                assertNull(model.state.value.selectedId)
                assertNull(model.selectedChoice())
                assertFalse(model.state.value.canConfirm)
            } finally { model.close() }
        }
    }

    @Test
    fun removingSelectedChoiceClearsItImmediatelyAndAddingCandidatesDoesNotSelectANewFirst() = PortalLifecycleTestOwner().use { owner ->
        val model = PortalAppChooserModel(owner.scope, listOf("first", "second"), "first") { ids -> ids.associateWith { choice(it) } }
        try {
            owner.drain()
            assertEquals("first", model.selectedChoice()?.id)
            owner.onOwner {
                model.updateChoices(listOf("second", "third"))
                assertNull(model.state.value.selectedId)
                assertNull(model.selectedChoice())
                assertFalse(model.state.value.canConfirm)
            }
            assertNull(model.selectedChoice(), "UpdateChoices must not make Enter approve a replacement first row")
            owner.onOwner { model.select("second") }
            assertEquals("second", model.selectedChoice()?.id)
            owner.onOwner { model.updateChoices(emptyList()) }
            assertTrue(model.state.value.candidates.isEmpty())
            assertNull(model.selectedChoice())
        } finally { model.close() }
    }

    @Test
    fun lateLookupCannotRestoreOldChoicesOrTheirInitialLastChoice() = PortalLifecycleTestOwner().use { owner ->
        val pending = ArrayList<Continuation<Map<String, PortalApplicationChoice>>>()
        val model = PortalAppChooserModel(owner.scope, listOf("old"), "old") {
            suspendCoroutine { pending.add(it) }
        }
        try {
            owner.drain()
            owner.onOwner { model.updateChoices(listOf("new")) }
            assertEquals(2, pending.size)
            pending[1].resume(mapOf("new" to choice("new")))
            owner.drain()
            owner.onOwner { model.select("new") }
            assertEquals("new", model.selectedChoice()?.id)
            pending[0].resume(mapOf("old" to choice("old")))
            owner.drain()
            assertEquals(listOf("new"), model.state.value.candidates.map { it.id })
            assertEquals("new", model.selectedChoice()?.id)
        } finally { model.close() }
    }

    @Test
    fun refreshRevalidatesAvailabilityAndDoesNotReapplyTheInitialLastChoice() = PortalLifecycleTestOwner().use { owner ->
        val pending = ArrayList<Continuation<Map<String, PortalApplicationChoice>>>()
        val model = PortalAppChooserModel(owner.scope, listOf("last", "other"), "last") {
            suspendCoroutine { pending.add(it) }
        }
        try {
            owner.drain()
            pending[0].resume(mapOf("last" to choice("last"), "other" to choice("other")))
            owner.drain()
            assertEquals("last", model.selectedChoice()?.id)
            owner.onOwner {
                model.refresh()
                assertTrue(model.state.value.loading)
                assertNull(model.selectedChoice(), "confirmation must not use availability from a previous generation")
                model.select("other")
            }
            pending[1].resume(mapOf("other" to choice("other")))
            owner.drain()
            assertNull(model.state.value.selectedId)
            assertNull(model.selectedChoice())
            assertFalse(model.state.value.candidates.first().available)
            owner.onOwner { model.refresh() }
            pending[2].resume(mapOf("last" to choice("last"), "other" to choice("other")))
            owner.drain()
            assertNull(model.selectedChoice(), "a recovered initial last_choice must not silently select again")
        } finally { model.close() }
    }

    @Test
    fun lookupFailureKeepsDisabledRawCandidatesAndARefreshCanRecoverWithoutAutoSelection() = PortalLifecycleTestOwner().use { owner ->
        var fail = true
        val model = PortalAppChooserModel(owner.scope, listOf("candidate"), "candidate") {
            if (fail) throw IOException("metadata unreadable")
            mapOf("candidate" to choice("candidate"))
        }
        try {
            owner.drain()
            assertEquals("metadata unreadable", model.state.value.errorMessage)
            assertEquals(listOf("candidate"), model.state.value.candidates.map { it.id })
            assertFalse(model.state.value.candidates.single().available)
            assertNull(model.selectedChoice())
            fail = false
            owner.onOwner { model.refresh() }
            assertNull(model.state.value.errorMessage)
            assertTrue(model.state.value.candidates.single().available)
            assertNull(model.selectedChoice())
        } finally { model.close() }
    }

    @Test
    fun emptyAllUnavailableAndBlankMetadataNamesCannotBeApproved() = PortalLifecycleTestOwner().use { owner ->
        for (ids in listOf(emptyList(), listOf("unknown"), listOf("blank"), listOf(""))) {
            val model = PortalAppChooserModel(owner.scope, ids, ids.firstOrNull()) {
                mapOf("blank" to choice("blank", "  "), "" to choice("", "Invalid empty ID"))
            }
            try {
                owner.drain()
                ids.forEach { id -> owner.onOwner { model.select(id) } }
                assertFalse(model.state.value.canConfirm)
                assertNull(model.selectedChoice())
                assertTrue(model.state.value.candidates.all { !it.available })
            } finally { model.close() }
        }
    }

    @Test
    fun closingCancelsOnlyOwnedWorkAndLateMetadataCannotRestoreApproval() = PortalLifecycleTestOwner().use { owner ->
        lateinit var pending: Continuation<Map<String, PortalApplicationChoice>>
        var calls = 0
        val model = PortalAppChooserModel(owner.scope, listOf("candidate"), "candidate") {
            calls++
            suspendCoroutine { pending = it }
        }
        owner.drain()
        owner.onOwner { model.close(); model.close(); model.refresh(); model.updateChoices(listOf("new")); model.select("candidate") }
        pending.resume(mapOf("candidate" to choice("candidate")))
        owner.drain()
        assertEquals(1, calls)
        assertNull(model.selectedChoice())
        assertFalse(model.state.value.canConfirm)
        assertTrue(owner.scope.isActive)
    }
}
