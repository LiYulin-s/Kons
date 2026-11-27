package uk.yurin.kons.keybind

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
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
 * Persisted per-action overrides over a static command catalog plus optional
 * dynamic plugin entries and session-only external registrations. Passing null
 * for [store] selects an in-memory host.
 * All routing mutations, lease closure and suspending calls belong to the owner
 * thread; persistence resumes on that same thread before changing host state.
 */
@Stable
class KeybindHost(
    entries: List<KeybindEntry>,
    private val store: PreferenceStore?,
) : Shortcuts {
    private val staticEntries: List<KeybindEntry> = entries.toList()
    private val staticById: Map<String, KeybindEntry> = buildMap {
        for (entry in staticEntries) {
            require(entry.id !in this) { "Duplicate keybind action id: ${entry.id}" }
            put(entry.id, entry)
        }
    }
    private var dynamicEntries by mutableStateOf<List<KeybindEntry>>(emptyList())
    private var entryById: Map<String, KeybindEntry> = staticById
    private val allEntries = derivedStateOf(structuralEqualityPolicy()) {
        staticEntries + dynamicEntries
    }

    /** The visible settings catalog (core, built-in components, and active plugins); external actions never appear here. */
    val entries: List<KeybindEntry> get() = allEntries.value

    private val json = Json { ignoreUnknownKeys = true }
    private val externalByOwner = LinkedHashMap<String, ExternalRegistration>()

    /** Persisted overrides for currently unloaded plugin actions, retained across saves. */
    private var deferredOverrides: Map<String, List<KeyChord>> = emptyMap()

    var actionOverrides: Map<String, List<KeyChord>> by mutableStateOf(emptyMap())
        private set

    private var dynamicFallbacks: Set<String> = emptySet()

    private var compiledTables: CompiledTables by mutableStateOf(compile(emptyMap()).getOrThrow())
    var ready: Boolean by mutableStateOf(false)
        private set
    var saving: Boolean by mutableStateOf(false)
        private set
    var message: String? by mutableStateOf(null)
        private set

    /** Effective chords for [id]; an empty list means disabled or unknown. */
    fun chords(id: String): List<KeyChord> {
        entryById[id]?.let { entry ->
            if (id in dynamicFallbacks && id !in actionOverrides) return emptyList()
            return actionOverrides[id] ?: entry.defaultChords
        }
        for (registration in externalByOwner.values) {
            registration.chords[id]?.let { return it }
        }
        return emptyList()
    }

    override fun chord(actionId: String): KeycapChord? = primaryHintChord(actionId)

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
        val compiled = compiledTables
        if (activeLayoutId != null) {
            compiled.layoutTables[activeLayoutId]?.match(event)?.let { return it.id }
        }
        val global = compiled.globalTable.match(event) ?: return null
        if (
            global.ownerId != null &&
            global.id !in compiled.externalActionIds &&
            global.ownerId !in enabledOwnerIds
        ) return null
        return global.id
    }

    suspend fun hydrate() {
        val loaded = try {
            val raw = store?.raw(KeybindingsKey)
            if (raw == null) defaultsWith(null) else parse(raw)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            defaultsWith("Shortcuts could not be loaded; using defaults.")
        }
        deferredOverrides = loaded.deferred
        actionOverrides = loaded.overrides
        compiledTables = loaded.compiled
        message = loaded.message
        ready = true
    }

    /**
     * Updates dynamic (plugin-contributed) keybind entries without breaking core or user shortcuts.
     * Any dynamic entry whose chords collide with an existing binding is registered unbound and
     * reported in the returned warning list.
     */
    fun setDynamicEntries(dynamic: List<KeybindEntry>): List<String> {
        val warnings = ArrayList<String>()
        val accepted = ArrayList<KeybindEntry>(dynamic.size)
        val seen = HashSet<String>(staticById.keys)
        for (entry in dynamic) {
            if (!seen.add(entry.id)) {
                warnings += "Skipped duplicate plugin shortcut '${entry.id}'."
                continue
            }
            accepted += entry
        }

        val nextEntryById = LinkedHashMap<String, KeybindEntry>(staticById.size + accepted.size)
        nextEntryById.putAll(staticById)
        for (entry in accepted) nextEntryById[entry.id] = entry

        // Move overrides between active and deferred maps as plugins load/unload.
        val allKnownOverrides = LinkedHashMap<String, List<KeyChord>>(deferredOverrides)
        allKnownOverrides.putAll(actionOverrides)
        val nextActiveOverrides = LinkedHashMap<String, List<KeyChord>>()
        val nextDeferredOverrides = LinkedHashMap<String, List<KeyChord>>()
        for ((id, chords) in allKnownOverrides) {
            if (id in nextEntryById) nextActiveOverrides[id] = chords else nextDeferredOverrides[id] = chords
        }

        // Compile static + external entries first, then layer dynamic entries conflict-safely.
        val baseOverrides = nextActiveOverrides.filterKeys { it in staticById }
        val resolvedDynamicOverrides = LinkedHashMap(nextActiveOverrides)
        val fallbacks = HashSet<String>()

        var runningDynamic = emptyList<KeybindEntry>()
        var compiled = compile(
            overrides = baseOverrides,
            external = externalByOwner,
            dynamicCatalog = emptyList(),
            fallbackIds = emptySet(),
            catalogById = nextEntryById,
        ).getOrElse {
            compile(
                overrides = actionOverrides.filterKeys { it in staticById },
                external = externalByOwner,
                dynamicCatalog = emptyList(),
                fallbackIds = emptySet(),
                catalogById = nextEntryById,
            ).getOrThrow()
        }

        for (entry in accepted) {
            val candidateDynamic = runningDynamic + entry
            val attempt = compile(
                overrides = resolvedDynamicOverrides,
                external = externalByOwner,
                dynamicCatalog = candidateDynamic,
                fallbackIds = fallbacks,
                catalogById = nextEntryById,
            )
            if (attempt.isSuccess) {
                runningDynamic = candidateDynamic
                compiled = attempt.getOrThrow()
            } else {
                warnings += "Plugin shortcut '${entry.label}' was left unbound: ${attempt.exceptionOrNull()?.message}"
                resolvedDynamicOverrides.remove(entry.id)
                fallbacks += entry.id
                runningDynamic = candidateDynamic
                compiled = compile(
                    overrides = resolvedDynamicOverrides,
                    external = externalByOwner,
                    dynamicCatalog = runningDynamic,
                    fallbackIds = fallbacks,
                    catalogById = nextEntryById,
                ).getOrThrow()
            }
        }

        dynamicEntries = accepted
        entryById = nextEntryById
        dynamicFallbacks = fallbacks
        deferredOverrides = nextDeferredOverrides
        actionOverrides = resolvedDynamicOverrides
        compiledTables = compiled
        return warnings
    }

    /**
     * Dry-runs a complete external catalog without reserving its IDs or chords.
     * The same owner's live registration is excluded from conflict validation.
     */
    fun validateExternal(
        ownerId: String,
        entries: List<KeybindEntry>,
        chords: Map<String, List<KeyChord>>,
    ): Result<Unit> = runCatching {
        val registration = externalRegistration(ownerId, entries, chords)
        compile(actionOverrides, externalByOwner + (ownerId to registration)).getOrThrow()
    }.map {}

    /**
     * Registers caller-owned, globally unique action IDs until the returned lease
     * closes. Entries must be global, and [chords] must contain every catalog ID
     * exactly once; an empty list disables that action. The owner is a registration
     * identity, not an applet-enable flag, and is copied onto each entry.
     */
    fun registerExternal(
        ownerId: String,
        entries: List<KeybindEntry>,
        chords: Map<String, List<KeyChord>>,
    ): Result<AutoCloseable> = runCatching {
        require(ownerId !in externalByOwner) { "External shortcut owner is already registered: $ownerId" }
        val registration = externalRegistration(ownerId, entries, chords)
        val compiled = compile(actionOverrides, externalByOwner + (ownerId to registration)).getOrThrow()
        externalByOwner[ownerId] = registration
        compiledTables = compiled
        var closed = false
        AutoCloseable {
            if (!closed) {
                closed = true
                externalByOwner.remove(ownerId)
                compiledTables = compile(actionOverrides).getOrThrow()
            }
        }
    }

    /** Atomically changes chords without changing the registered action catalog. */
    fun replaceExternal(
        ownerId: String,
        chords: Map<String, List<KeyChord>>,
    ): Result<Unit> = runCatching {
        val registration = requireNotNull(externalByOwner[ownerId]) {
            "External shortcut owner is not registered: $ownerId"
        }
        val snapshot = externalChords(registration.entries, chords)
        val replacement = ExternalRegistration(registration.entries, snapshot)
        val compiled = compile(actionOverrides, externalByOwner + (ownerId to replacement)).getOrThrow()
        registration.chords = snapshot
        compiledTables = compiled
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

    /** Validate before publishing; rejected candidates never alter stored data. */
    private suspend fun commit(candidate: Map<String, List<KeyChord>>): Boolean {
        val compiled = compile(candidate).getOrElse { failure ->
            message = failure.message
            return false
        }
        saving = true
        try {
            actionOverrides = candidate
            compiledTables = compiled
            message = null
            // Publish only before suspension. External mutations during the write
            // rebuild from these overrides and must not be overwritten on resume.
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

    private class ExternalRegistration(
        val entries: List<KeybindEntry>,
        var chords: Map<String, List<KeyChord>>,
    )

    private fun externalRegistration(
        ownerId: String,
        entries: List<KeybindEntry>,
        chords: Map<String, List<KeyChord>>,
    ): ExternalRegistration {
        require(ownerId.isNotBlank()) { "External shortcut owner must not be blank" }
        val snapshot = entries.map { entry ->
            require(entry.id.isNotBlank()) { "External shortcut action id must not be blank" }
            require(entry.activation == KeybindActivation.GlobalWhenEnabled) {
                "External shortcut actions must use global activation: ${entry.id}"
            }
            entry.copy(ownerId = ownerId, defaultChords = entry.defaultChords.toList())
        }
        return ExternalRegistration(snapshot, externalChords(snapshot, chords))
    }

    private fun externalChords(
        entries: List<KeybindEntry>,
        chords: Map<String, List<KeyChord>>,
    ): Map<String, List<KeyChord>> {
        val ids = HashSet<String>()
        for (entry in entries) {
            require(ids.add(entry.id)) { "Duplicate keybind action id: ${entry.id}" }
        }
        require(chords.keys == ids) { "External shortcut chords must contain exactly the registered action IDs" }
        return chords.mapValues { (_, list) -> list.distinct() }
    }

    private class CompiledTables(
        val globalTable: KeyBindingTable<KeybindEntry>,
        val layoutTables: Map<String, KeyBindingTable<KeybindEntry>>,
        val externalActionIds: Set<String>,
    )

    private fun compile(
        overrides: Map<String, List<KeyChord>>,
        external: Map<String, ExternalRegistration> = externalByOwner,
        dynamicCatalog: List<KeybindEntry> = dynamicEntries,
        fallbackIds: Set<String> = dynamicFallbacks,
        catalogById: Map<String, KeybindEntry> = entryById,
    ): Result<CompiledTables> = runCatching {
        val globalChords = LinkedHashMap<KeyChord, KeybindEntry>()
        val layoutChordsByOwner = LinkedHashMap<String, LinkedHashMap<KeyChord, KeybindEntry>>()
        val externalActionIds = HashSet<String>()

        fun addChords(entry: KeybindEntry, chords: List<KeyChord>) {
            val target = when (entry.activation) {
                KeybindActivation.GlobalWhenEnabled -> globalChords
                KeybindActivation.ActiveLayout -> {
                    val ownerId = entry.ownerId ?: return
                    layoutChordsByOwner.getOrPut(ownerId) { LinkedHashMap() }
                }
            }
            for (chord in chords) {
                val previous = target[chord]
                require(previous == null || previous.id == entry.id) {
                    "${chord.label()} is already bound to ${previous?.label}"
                }
                target[chord] = entry
            }
        }

        for (entry in staticEntries) {
            addChords(entry, overrides[entry.id] ?: entry.defaultChords)
        }
        for (entry in dynamicCatalog) {
            val chords = when {
                entry.id in overrides -> overrides.getValue(entry.id)
                entry.id in fallbackIds -> emptyList()
                else -> entry.defaultChords
            }
            addChords(entry, chords)
        }
        for (registration in external.values) {
            for (entry in registration.entries) {
                require(entry.id !in catalogById && externalActionIds.add(entry.id)) {
                    "Duplicate keybind action id: ${entry.id}"
                }
                addChords(entry, registration.chords.getValue(entry.id))
            }
        }

        // Different layouts may share chords; every global reservation conflicts
        // with every layout, independently of the current activation context.
        for (layoutChords in layoutChordsByOwner.values) {
            for (chord in layoutChords.keys) {
                val globalOwner = globalChords[chord]
                require(globalOwner == null) {
                    "${chord.label()} is already bound to ${globalOwner?.label}"
                }
            }
        }
        CompiledTables(
            globalTable = KeyBindingTable(globalChords),
            layoutTables = layoutChordsByOwner.mapValues { (_, map) -> KeyBindingTable(map) },
            externalActionIds = externalActionIds,
        )
    }

    private class Loaded(
        val overrides: Map<String, List<KeyChord>>,
        val deferred: Map<String, List<KeyChord>>,
        val compiled: CompiledTables,
        val message: String?,
    )

    private fun parse(raw: String): Loaded {
        val root = runCatching { json.parseToJsonElement(raw) }.getOrNull() as? JsonObject
            ?: return defaultsWith("Shortcut settings are not a valid JSON object; using defaults.")
        val parsed = LinkedHashMap<String, List<KeyChord>>()
        val deferred = LinkedHashMap<String, List<KeyChord>>()
        val notes = ArrayList<String>()
        val externalIds = externalByOwner.values.flatMapTo(HashSet()) { reg -> reg.entries.map { it.id } }
        for ((id, element) in root) {
            val entry = entryById[id]
            val chords = parseChords(element)
            if (entry == null) {
                if (id !in externalIds && chords != null) deferred[id] = chords
                continue
            }
            if (chords == null) {
                notes += "Ignored invalid shortcuts for ${entry.label}; that action uses its default."
            } else {
                parsed[id] = chords
            }
        }
        val compiled = compile(parsed).getOrElse { failure ->
            notes += "${failure.message}; all shortcuts use their defaults."
            return defaultsWith(notes.joinToString(" "), deferred)
        }
        return Loaded(parsed, deferred, compiled, notes.takeIf { it.isNotEmpty() }?.joinToString(" "))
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

    private fun defaultsWith(
        message: String?,
        deferred: Map<String, List<KeyChord>> = emptyMap(),
    ): Loaded {
        val compiled = compile(emptyMap()).getOrElse {
            return Loaded(
                actionOverrides,
                deferred,
                compiledTables,
                listOfNotNull(
                    message,
                    "Current shortcuts were kept because defaults conflict with active external shortcuts.",
                ).joinToString(" "),
            )
        }
        return Loaded(emptyMap(), deferred, compiled, message)
    }

    private fun encode(overrides: Map<String, List<KeyChord>>): String = buildJsonObject {
        val externalIds = externalByOwner.values.flatMapTo(HashSet()) { reg -> reg.entries.map { it.id } }
        for (entry in entries) {
            val chords = overrides[entry.id] ?: continue
            put(entry.id, encodeChords(chords))
        }
        for ((id, chords) in deferredOverrides) {
            if (id in entryById || id in externalIds) continue
            put(id, encodeChords(chords))
        }
    }.toString()

    private fun encodeChords(chords: List<KeyChord>): JsonArray = buildJsonArray {
        for (chord in chords) {
            add(
                json.encodeToJsonElement(
                    StoredKeyChord.serializer(),
                    StoredKeyChord(chord.key.name, chord.modifiers),
                ),
            )
        }
    }

    private companion object {
        const val KeybindingsKey = "keybindings"
    }
}
