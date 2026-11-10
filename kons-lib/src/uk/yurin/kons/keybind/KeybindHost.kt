package uk.yurin.kons.keybind

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.KeyEvent
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import uk.yurin.kons.preferences.PreferenceStore
import uk.yurin.kons.scope.Shortcuts

/** One persisted chord; [key] is a [BindingKey] member name. */
@Serializable
data class StoredKeyChord(val key: String, val modifiers: Int = 0)

/** Metadata for one host-registered command. A null owner identifies a core command. */
@Immutable
data class KeybindEntry(
    val id: String,
    val label: String,
    val group: String,
    val defaultChords: List<KeyChord>,
    val activation: KeybindActivation,
    val ownerId: String? = null,
)

fun KeybindSpec.toEntry(ownerId: String? = null, label: String = this.label): KeybindEntry = KeybindEntry(
    id = id,
    label = label,
    group = group,
    defaultChords = defaultChords,
    activation = activation,
    ownerId = ownerId,
)

/**
 * Persisted per-action overrides over an explicit command catalog. Passing null
 * for [store] selects an in-memory host; it never opens another preference file.
 */
@Stable
class KeybindHost(
    entries: List<KeybindEntry>,
    private val store: PreferenceStore?,
) : Shortcuts {
    val entries: List<KeybindEntry> = entries.toList()
    private val json = Json { ignoreUnknownKeys = true }
    private val entryById: Map<String, KeybindEntry> = buildMap {
        for (entry in entries) {
            require(entry.id !in this) { "Duplicate keybind action id: ${entry.id}" }
            put(entry.id, entry)
        }
    }
    private val defaultCompiled = compile(merged(emptyMap())).getOrThrow()

    var actionOverrides: Map<String, List<KeyChord>> by mutableStateOf(emptyMap())
        private set

    private var globalTable: KeyBindingTable<KeybindEntry> by mutableStateOf(defaultCompiled.globalTable)
    private var layoutTables: Map<String, KeyBindingTable<KeybindEntry>> by mutableStateOf(defaultCompiled.layoutTables)

    var ready: Boolean by mutableStateOf(false)
        private set
    var saving: Boolean by mutableStateOf(false)
        private set
    var message: String? by mutableStateOf(null)
        private set

    /** Effective chords for [id]; an empty list means disabled or unknown. */
    fun chords(id: String): List<KeyChord> =
        actionOverrides[id] ?: entryById[id]?.defaultChords.orEmpty()

    override fun hint(actionId: String): String? = primaryHint(actionId)

    /**
     * Active-layout bindings take precedence over global bindings. The caller
     * supplies live activation context; matching rebuilds no table or collection.
     */
    fun matchActionId(
        event: KeyEvent,
        enabledOwnerIds: Set<String>,
        activeLayoutId: String?,
    ): String? {
        if (activeLayoutId != null) {
            layoutTables[activeLayoutId]?.match(event)?.let { return it.id }
        }
        val global = globalTable.match(event) ?: return null
        if (global.ownerId != null && global.ownerId !in enabledOwnerIds) return null
        return global.id
    }

    suspend fun hydrate() {
        try {
            val raw = store?.raw(KeybindingsKey)
            if (raw == null) {
                actionOverrides = emptyMap()
                applyCompiled(defaultCompiled)
                message = null
            } else {
                val loaded = parse(raw)
                actionOverrides = loaded.overrides
                applyCompiled(loaded.compiled)
                message = loaded.message
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            actionOverrides = emptyMap()
            applyCompiled(defaultCompiled)
            message = "Shortcuts could not be loaded; using defaults."
        }
        ready = true
    }

    suspend fun replace(id: String, chords: List<KeyChord>): Boolean {
        if (!ready || saving || id !in entryById) return false
        return commit(actionOverrides + (id to chords.distinct()))
    }

    suspend fun reset(id: String): Boolean {
        if (!ready || saving || id !in entryById) return false
        return commit(actionOverrides - id)
    }

    suspend fun resetAll(): Boolean {
        if (!ready || saving) return false
        return commit(emptyMap())
    }

    private fun applyCompiled(compiled: CompiledTables) {
        globalTable = compiled.globalTable
        layoutTables = compiled.layoutTables
    }

    /** Validate before publishing; rejected candidates never alter stored data. */
    private suspend fun commit(candidate: Map<String, List<KeyChord>>): Boolean {
        val compiled = compile(merged(candidate)).getOrElse { failure ->
            message = failure.message
            return false
        }
        saving = true
        try {
            actionOverrides = candidate
            applyCompiled(compiled)
            message = null
            store?.writeRaw(KeybindingsKey, encode(candidate))
            return true
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            message = "Shortcuts apply to this session but were not saved: " +
                (failure.message ?: failure::class.simpleName)
            return false
        } finally {
            saving = false
        }
    }

    private fun merged(overrides: Map<String, List<KeyChord>>): Map<String, List<KeyChord>> =
        entries.associate { entry -> entry.id to (overrides[entry.id] ?: entry.defaultChords) }

    private class CompiledTables(
        val globalTable: KeyBindingTable<KeybindEntry>,
        val layoutTables: Map<String, KeyBindingTable<KeybindEntry>>,
    )

    private fun compile(effective: Map<String, List<KeyChord>>): Result<CompiledTables> {
        val globalChords = LinkedHashMap<KeyChord, KeybindEntry>()
        val layoutChordsByOwner = LinkedHashMap<String, LinkedHashMap<KeyChord, KeybindEntry>>()
        for (entry in entries) {
            if (entry.activation != KeybindActivation.GlobalWhenEnabled) continue
            for (chord in effective[entry.id].orEmpty()) {
                val owner = globalChords[chord]
                if (owner != null && owner.id != entry.id) {
                    return Result.failure(
                        IllegalArgumentException("${chord.label()} is already bound to ${owner.label}"),
                    )
                }
                globalChords[chord] = entry
            }
        }

        // Different layouts may share chords; global and same-layout conflicts fail.
        for (entry in entries) {
            if (entry.activation != KeybindActivation.ActiveLayout) continue
            val ownerId = entry.ownerId ?: continue
            val layoutMap = layoutChordsByOwner.getOrPut(ownerId) { LinkedHashMap() }
            for (chord in effective[entry.id].orEmpty()) {
                val globalOwner = globalChords[chord]
                if (globalOwner != null) {
                    return Result.failure(
                        IllegalArgumentException("${chord.label()} is already bound to ${globalOwner.label}"),
                    )
                }
                val sameLayoutOwner = layoutMap[chord]
                if (sameLayoutOwner != null && sameLayoutOwner.id != entry.id) {
                    return Result.failure(
                        IllegalArgumentException("${chord.label()} is already bound to ${sameLayoutOwner.label}"),
                    )
                }
                layoutMap[chord] = entry
            }
        }

        return Result.success(
            CompiledTables(
                globalTable = KeyBindingTable(globalChords),
                layoutTables = layoutChordsByOwner.mapValues { (_, map) -> KeyBindingTable(map) },
            ),
        )
    }

    private class Loaded(
        val overrides: Map<String, List<KeyChord>>,
        val compiled: CompiledTables,
        val message: String?,
    )

    private fun parse(raw: String): Loaded {
        val root = runCatching { json.parseToJsonElement(raw) }.getOrNull() as? JsonObject
            ?: return defaultsWith("Shortcut settings are not a valid JSON object; using defaults.")
        val parsed = LinkedHashMap<String, List<KeyChord>>()
        val notes = ArrayList<String>()
        for ((id, element) in root) {
            val entry = entryById[id] ?: continue
            val chords = parseChords(element)
            if (chords == null) {
                notes += "Ignored invalid shortcuts for ${entry.label}; that action uses its default."
            } else {
                parsed[id] = chords
            }
        }
        val compiled = compile(merged(parsed)).getOrElse { failure ->
            notes += "${failure.message}; all shortcuts use their defaults."
            return defaultsWith(notes.joinToString(" "))
        }
        return Loaded(parsed, compiled, notes.takeIf { it.isNotEmpty() }?.joinToString(" "))
    }

    /** null means this action's whole override must fall back. */
    private fun parseChords(element: JsonElement): List<KeyChord>? {
        val array = element as? JsonArray ?: return null
        val chords = ArrayList<KeyChord>(array.size)
        for (item in array) {
            val stored = runCatching {
                json.decodeFromJsonElement(StoredKeyChord.serializer(), item)
            }.getOrNull() ?: return null
            val key = BindingKey.entries.firstOrNull { it.name == stored.key } ?: return null
            chords += runCatching { KeyChord(key, stored.modifiers) }.getOrNull() ?: return null
        }
        return chords.distinct()
    }

    private fun defaultsWith(message: String): Loaded = Loaded(emptyMap(), defaultCompiled, message)

    private fun encode(overrides: Map<String, List<KeyChord>>): String = buildJsonObject {
        for (entry in entries) {
            val chords = overrides[entry.id] ?: continue
            put(
                entry.id,
                buildJsonArray {
                    for (chord in chords) {
                        add(
                            json.encodeToJsonElement(
                                StoredKeyChord.serializer(),
                                StoredKeyChord(chord.key.name, chord.modifiers),
                            ),
                        )
                    }
                },
            )
        }
    }.toString()

    private companion object {
        const val KeybindingsKey = "keybindings"
    }
}
