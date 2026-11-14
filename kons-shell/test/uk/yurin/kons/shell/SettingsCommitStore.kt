package uk.yurin.kons.shell

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import uk.yurin.kons.preferences.PreferenceStore
import uk.yurin.kons.shell.settings.ShellStateStore

/** The barrier runs inside the real DataStore update transform, before its atomic disk commit. */
internal class SettingsCommitStore(scope: CoroutineScope, file: Path) {
    private val dataStore = PreferenceDataStoreFactory.create(scope = scope, produceFile = { file.toFile() })
    var beforeCommit: suspend (Map<String, String>) -> Unit = {}
    val store = ShellStateStore(PreferenceStore(scope, object : DataStore<Preferences> {
        override val data: Flow<Preferences> get() = dataStore.data
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            dataStore.updateData { previous ->
                val next = transform(previous)
                beforeCommit(next.asMap().entries.associate { it.key.name to (it.value as String) })
                next
            }
    }))

    suspend fun awaitRaw(key: String, expected: String) {
        withTimeout(10_000) { dataStore.data.first { it[stringPreferencesKey(key)] == expected } }
    }
}
