package uk.yurin.kons.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@org.junit.jupiter.api.Timeout(30)
class PreferenceStoreTest {
    @TempDir lateinit var temporary: Path

    @Test
    fun relatedSlicesUseOneRealDataStoreTransactionAndFailureLeavesEverySliceUnchanged() = runBlocking {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        val updates = AtomicInteger()
        val dataStore = PreferenceDataStoreFactory.create(scope = scope, produceFile = { temporary.resolve("atomic.preferences_pb").toFile() })
        var fail = false
        val store = PreferenceStore(scope, object : DataStore<Preferences> {
            override val data: Flow<Preferences> get() = dataStore.data
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                updates.incrementAndGet()
                return dataStore.updateData { previous ->
                    val next = transform(previous)
                    if (fail) throw IOException("Deliberate transaction failure")
                    next
                }
            }
        })
        try {
            store.writeRaw("unrelated", "keep")
            val original = mapOf("settings" to "old-settings", "wallpaper.mesh" to "old-wallpaper", "launcher.default" to "old-launcher")
            val before = updates.get()
            store.writeRaw(original)
            assertEquals(before + 1, updates.get())
            assertEquals(original + ("unrelated" to "keep"), store.strings(), "awaiting writeRaw observes the committed transaction")
            fail = true
            assertFailsWith<IOException> { store.writeRaw(original.mapValues { "new-${it.value}" }) }
            assertEquals(original + ("unrelated" to "keep"), store.strings(), "no slice escapes an aborted DataStore edit")
            fail = false
            val next = original.mapValues { "new-${it.value}" }
            store.writeRaw(next)
            assertEquals(next + ("unrelated" to "keep"), store.strings())
        } finally {
            job.cancelAndJoin()
        }
    }
}
