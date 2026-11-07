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
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.serializer
import uk.yurin.kons.apps.XdgDirs

/**
 * Persists shell state in one Preferences [DataStore] (`<XDG_CONFIG_HOME>/kons/state.preferences_pb`):
 *
 * - `settings` → [SettingsState]
 * - `applet.<fully-qualified class name>` → the polymorphic [Applet] JSON, whose `class`
 *   discriminator repeats that class name (the identity a future plugin registry needs)
 * - `applet.config.<AppletKind.name>` → [AppletConfig] (enable/placement, owned by Settings)
 *
 * Reads are payload-driven, so a renamed class still loads under its old key. Unknown classes and
 * undecodable values are skipped rather than failing the shell.
 */
internal class ShellStateStore(
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
    private val json: Json = Json {
        classDiscriminator = "class"
        encodeDefaults = true
        ignoreUnknownKeys = true
    },
    file: File = XdgDirs().configHome.resolve("kons/state.preferences_pb").toFile(),
) {
    private val store: DataStore<Preferences> = run {
        file.parentFile?.mkdirs()
        PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
    }

    suspend fun loadSettings(): SettingsState? =
        decodeAppletState(strings()[SettingsKey], json, SettingsState.serializer())

    fun persistSettings(state: SettingsState) = writeString(SettingsKey, json.encodeToString(SettingsState.serializer(), state))

    suspend fun loadApplets(): List<Applet> = strings()
        .filterKeys { it.startsWith(AppletPrefix) && !it.startsWith(AppletConfigPrefix) }
        .values
        .mapNotNull { decodeAppletState(it, json, serializer<Applet>()) }

    fun persistApplet(applet: Applet) {
        val element = json.encodeToJsonElement(serializer<Applet>(), applet).jsonObject
        val className = element[json.configuration.classDiscriminator]!!.jsonPrimitive.content
        writeString(AppletPrefix + className, element.toString())
    }

    suspend fun loadAppletConfigs(): Map<AppletKind, AppletConfig> = buildMap {
        strings().forEach { (key, raw) ->
            if (!key.startsWith(AppletConfigPrefix)) return@forEach
            val name = key.removePrefix(AppletConfigPrefix)
            val kind = AppletKind.entries.firstOrNull { it.name == name } ?: return@forEach
            decodeAppletState(raw, json, AppletConfig.serializer())?.let { put(kind, it) }
        }
    }

    fun persistAppletConfig(kind: AppletKind, config: AppletConfig) =
        writeString(AppletConfigPrefix + kind.name, json.encodeToString(AppletConfig.serializer(), config))

    /** Raw strings by preference key; also the test seam for key/format assertions. */
    internal suspend fun strings(): Map<String, String> =
        store.data.first().asMap().mapNotNull { (key, value) ->
            (value as? String)?.let { key.name to it }
        }.toMap()

    internal suspend fun raw(key: String): String? = store.data.first()[stringPreferencesKey(key)]

    private fun writeString(key: String, value: String) {
        val preferenceKey = stringPreferencesKey(key)
        scope.launch { store.edit { it[preferenceKey] = value } }
    }

    private companion object {
        const val SettingsKey = "settings"
        const val AppletPrefix = "applet."
        const val AppletConfigPrefix = "applet.config."
    }
}

/** One stored value → a value, or null when it is absent, an unknown class, or a bad payload. */
internal fun <T> decodeAppletState(raw: String?, json: Json, serializer: KSerializer<T>): T? =
    raw?.let { runCatching { json.decodeFromString(serializer, it) }.getOrNull() }
