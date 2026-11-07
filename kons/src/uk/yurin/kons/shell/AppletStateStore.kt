package uk.yurin.kons.shell

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.KSerializer
import uk.yurin.kons.apps.XdgDirs

/**
 * Persists applets in one Preferences [DataStore] (`<XDG_CONFIG_HOME>/kons/applets.preferences_pb`).
 *
 * Each applet is one string entry keyed `applet.<fully-qualified class name>` whose value is the
 * polymorphic JSON written with `classDiscriminator = "class"`; key and payload therefore both carry
 * the class name, and reads are payload-driven so a class rename still loads under its old key.
 * Unknown classes and undecodable values are skipped rather than failing the shell.
 */
internal class AppletStateStore(
    /** Own IO scope: writes must not run on the compositor's dispatcher. */
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
    private val json: Json = Json {
        classDiscriminator = "class"
        encodeDefaults = true
        ignoreUnknownKeys = true
    },
    file: File = XdgDirs().configHome.resolve("kons/applets.preferences_pb").toFile(),
) {
    private val store: DataStore<Preferences> = run {
        file.parentFile?.mkdirs()
        PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
    }

    /** Every persisted applet; unknown classes and undecodable values are skipped, not fatal. */
    suspend fun load(): List<Applet> =
        store.data.first().asMap().mapNotNull { (key, value) ->
            if (!key.name.startsWith(KeyPrefix)) return@mapNotNull null
            decodeAppletState(value as? String, json, serializer<Applet>())
        }.filter { it.persisted }

    /** Key is `applet.<fully-qualified class name>`; value is the polymorphic JSON that repeats it. */
    fun persist(applet: Applet) {
        if (!applet.persisted) return
        val element = json.encodeToJsonElement(serializer<Applet>(), applet).jsonObject
        val className = element[json.configuration.classDiscriminator]!!.jsonPrimitive.content
        val key = stringPreferencesKey(KeyPrefix + className)
        val encoded = element.toString()
        scope.launch { store.edit { it[key] = encoded } }
    }

    /** Raw stored string for a preference key; exists so tests can assert the key/format contract. */
    internal suspend fun raw(key: String): String? = store.data.first()[stringPreferencesKey(key)]

    private companion object {
        const val KeyPrefix = "applet."
    }
}

/** One stored value → an applet, or null when it is absent, an unknown class, or a bad payload. */
internal fun <T> decodeAppletState(raw: String?, json: Json, serializer: KSerializer<T>): T? =
    raw?.let { runCatching { json.decodeFromString(serializer, it) }.getOrNull() }
