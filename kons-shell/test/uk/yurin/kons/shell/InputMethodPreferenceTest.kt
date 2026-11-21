// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import uk.yurin.kons.preferences.PreferenceStore
import uk.yurin.kons.shell.inputmethod.InputMethodPreferenceState
import uk.yurin.kons.shell.inputmethod.OskMode

@Timeout(30)
class InputMethodPreferenceTest {
    @TempDir lateinit var directory: Path

    private inner class Storage {
        val file = directory.resolve("state.preferences_pb")
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        private val dataStore = PreferenceDataStoreFactory.create(scope = scope, produceFile = { file.toFile() })
        var fail = false
        var beforeCommit: (suspend () -> Unit)? = null
        val store = PreferenceStore(scope, object : DataStore<Preferences> {
            override val data: Flow<Preferences> get() = dataStore.data
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                dataStore.updateData { previous ->
                    val next = transform(previous)
                    beforeCommit?.invoke()
                    if (fail) throw IOException("Deliberate transaction failure")
                    next
                }
        })
        suspend fun close() = job.cancelAndJoin()
    }

    @Test
    fun absentPreferencesAreNotWrittenAndAnExplicitModeSurvivesReopeningTheStore() = runBlocking {
        val first = Storage()
        val state = InputMethodPreferenceState(first.store, this)
        try {
            state.awaitLoaded()
            assertEquals(OskMode.AutoTouch, state.value.oskMode)
            assertNull(first.store.raw("input-method"))
            first.store.writeRaw("unrelated", "preserved")
            assertTrue(state.setMode(OskMode.Manual))
            assertEquals(OskMode.Manual, state.value.oskMode)
            assertEquals("preserved", first.store.raw("unrelated"))
        } finally {
            state.close()
            state.awaitClosed()
            first.close()
        }
        val reopened = Storage()
        val restored = InputMethodPreferenceState(reopened.store, this)
        try {
            restored.awaitLoaded()
            assertNull(restored.error)
            assertEquals(OskMode.Manual, restored.value.oskMode)
            assertEquals("preserved", reopened.store.raw("unrelated"))
        } finally {
            restored.close()
            restored.awaitClosed()
            reopened.close()
        }
    }

    @Test
    fun malformedModeRemainsByteIdenticalUntilTheUserExplicitlyReplacesIt() = runBlocking {
        val storage = Storage()
        val damaged = "{\"oskMode\":\"not-a-mode\"}"
        storage.store.writeRaw("input-method", damaged)
        val original = Files.readAllBytes(storage.file)
        val state = InputMethodPreferenceState(storage.store, this)
        try {
            state.awaitLoaded()
            assertNotNull(state.error)
            assertEquals(damaged, storage.store.raw("input-method"))
            assertContentEquals(original, Files.readAllBytes(storage.file))
            assertTrue(state.setMode(OskMode.Always))
            assertNull(state.error)
            assertEquals(OskMode.Always, state.value.oskMode)
        } finally {
            state.close()
            state.awaitClosed()
            storage.close()
        }
        val reopened = Storage()
        val restored = InputMethodPreferenceState(reopened.store, this)
        try {
            restored.awaitLoaded()
            assertEquals(OskMode.Always, restored.value.oskMode)
            assertNull(restored.error)
        } finally {
            restored.close()
            restored.awaitClosed()
            reopened.close()
        }
    }

    @Test
    fun failedSaveKeepsTheCommittedModeAndCloseWaitsForAnAlreadyStartedCommit() = runBlocking {
        val storage = Storage()
        val state = InputMethodPreferenceState(storage.store, this)
        val release = CompletableDeferred<Unit>()
        try {
            assertTrue(state.setMode(OskMode.Manual))
            val original = Files.readAllBytes(storage.file)
            storage.fail = true
            assertFalse(state.setMode(OskMode.Always))
            assertNotNull(state.error)
            assertEquals(OskMode.Manual, state.value.oskMode)
            assertContentEquals(original, Files.readAllBytes(storage.file))
            storage.fail = false
            val started = CompletableDeferred<Unit>()
            storage.beforeCommit = { started.complete(Unit); release.await() }
            val saving = async(start = CoroutineStart.UNDISPATCHED) { state.setMode(OskMode.Always) }
            started.await()
            assertTrue(state.saving)
            assertEquals(OskMode.Manual, state.value.oskMode)
            state.close()
            val closed = async(start = CoroutineStart.UNDISPATCHED) { state.awaitClosed() }
            assertFalse(closed.isCompleted)
            release.complete(Unit)
            assertTrue(saving.await())
            closed.await()
            assertEquals(OskMode.Always, state.value.oskMode)
            assertNull(state.error)
            assertFalse(state.saving)
            assertFalse(state.setMode(OskMode.AutoTouch))
        } finally {
            release.complete(Unit)
            state.close()
            state.awaitClosed()
            storage.close()
        }
    }
}
