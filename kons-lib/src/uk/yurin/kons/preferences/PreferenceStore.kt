package uk.yurin.kons.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

/**
 * Typed values and raw protocol payloads sharing one Preferences DataStore.
 * Loading an absent or malformed value never writes a replacement to disk.
 * The caller owns [scope] and must cancel it when the store's session ends.
 */
class PreferenceStore(
    private val scope: CoroutineScope,
    private val dataStore: DataStore<Preferences>,
    private val json: Json = preferenceJson(),
) {
    constructor(
        scope: CoroutineScope,
        file: File,
        json: Json = preferenceJson(),
    ) : this(scope, createDataStore(scope, file), json)

    suspend fun <T> loadOrNull(key: PreferenceKey<T>): T? {
        val encoded = raw(key.key) ?: return null
        val decoded = runCatching { json.decodeFromString(key.serializer, encoded) }.getOrNull()
        return decoded?.let(key.normalize)
    }

    suspend fun <T> load(key: PreferenceKey<T>): T =
        loadOrNull(key) ?: key.normalize(key.default())

    /** Saves a normalized value and waits for its DataStore transaction to commit. */
    suspend fun <T> save(key: PreferenceKey<T>, value: T) {
        writeRaw(key.key, json.encodeToString(key.serializer, key.normalize(value)))
    }

    /** Enqueues a normalized value on the session-owned writer scope. */
    fun <T> persist(key: PreferenceKey<T>, value: T) {
        val encoded = json.encodeToString(key.serializer, key.normalize(value))
        scope.launch { writeRaw(key.key, encoded) }
    }

    suspend fun raw(key: String): String? = dataStore.data.first()[stringPreferencesKey(key)]

    /** Writes and awaits a raw payload, for protocols such as keybinding overrides. */
    suspend fun writeRaw(key: String, value: String) = writeRaw(mapOf(key to value))

    /** Commits related preference slices atomically in one DataStore transaction. */
    suspend fun writeRaw(values: Map<String, String>) {
        if (values.isEmpty()) return
        dataStore.edit { preferences ->
            for ((key, value) in values) preferences[stringPreferencesKey(key)] = value
        }
    }

    suspend fun strings(): Map<String, String> =
        dataStore.data.first().asMap().mapNotNull { (key, value) ->
            (value as? String)?.let { key.name to it }
        }.toMap()
}

private fun preferenceJson(): Json = Json {
    classDiscriminator = "class"
    encodeDefaults = true
    ignoreUnknownKeys = true
}

private fun createDataStore(scope: CoroutineScope, file: File): DataStore<Preferences> {
    file.parentFile?.mkdirs()
    return PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
}
