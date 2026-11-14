package uk.yurin.kons.portal.globalshortcuts

import androidx.compose.ui.input.key.Key
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import uk.yurin.kons.dbus.DbusFailure
import uk.yurin.kons.keybind.BindingKey
import uk.yurin.kons.keybind.KeyChord
import uk.yurin.kons.keybind.KeybindActivation
import uk.yurin.kons.keybind.KeybindEntry
import uk.yurin.kons.keybind.KeybindHost
import uk.yurin.kons.keybind.StoredKeyChord
import uk.yurin.kons.preferences.PreferenceStore
import uk.yurin.kons.runtime.KeyBindingEvent
import uk.yurin.kons.portal.request.PortalIdentity
import uk.yurin.kons.portal.request.portalCleanup
import uk.yurin.kons.portal.session.PortalSession
import uk.yurin.kons.portal.wire.invalidPortalArgument
import uk.yurin.kons.portal.wire.portalAccessDenied

@Serializable
internal data class StoredGlobalShortcut(val description: String, val chords: List<StoredKeyChord>)

internal sealed interface GlobalShortcutMessage

internal sealed interface GlobalShortcutEvent : GlobalShortcutMessage {
    val owner: String
    val sessionHandle: String

    data class Activation(
        override val owner: String,
        override val sessionHandle: String,
        val shortcutId: String,
        val timestampMillis: ULong,
        val activated: Boolean,
        val activationToken: String?,
    ) : GlobalShortcutEvent

    data class Changed(
        override val owner: String,
        override val sessionHandle: String,
        val shortcuts: List<GlobalShortcutDraft>,
    ) : GlobalShortcutEvent
}

/** An immutable press identity; deactivation is idempotent and never consults a new binding table. */
class GlobalShortcutActivation internal constructor(
    val sessionHandle: String,
    val shortcutId: String,
    val generation: Long,
    private val release: (GlobalShortcutActivation, ULong) -> Unit,
) {
    var deactivated: Boolean = false
        private set

    fun deactivate(timestampMillis: ULong) {
        if (deactivated) return
        deactivated = true
        release(this, timestampMillis)
    }
}

/**
 * Session-owned global shortcut policy and persistence. The shell explicitly binds its real
 * compiled shortcut host once it exists; an unattached capability is an error, not an inert host.
 * Every non-suspending call belongs to the compositor owner, as do session and activation leases.
 */
class GlobalShortcutsController(
    scope: CoroutineScope,
    private val store: PreferenceStore?,
) : AutoCloseable {
    internal class Session(val portal: PortalSession) {
        val handle: String get() = portal.handle
        val owner: String get() = portal.owner
        val appId: String get() = portal.appId
        var bindAttempted = false
        var editing = false
        var configuring = false
        var pendingCommit = false
        var generation = 0L
        var definitions: List<GlobalShortcutDefinition> = emptyList()
        var shortcuts: List<GlobalShortcutDraft> = emptyList()
        var registration: AutoCloseable? = null
        var operation: Job? = null
        val activations = LinkedHashSet<GlobalShortcutActivation>()
    }

    private class Binding(
        val host: KeybindHost,
        val resolveKeysym: (String) -> Key?,
        val createActivationToken: (String) -> String?,
        val timestampMillis: () -> ULong,
        val prepareSessionDialog: (PortalIdentity, () -> Unit) -> AutoCloseable,
    )
    private class Action(val session: Session, val shortcutId: String, val generation: Long)
    private val ownerContext = scope.coroutineContext.minusKey(Job)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val serializer = MapSerializer(String.serializer(), MapSerializer(String.serializer(), StoredGlobalShortcut.serializer()))
    private val preferenceMutex = Mutex()
    private var saved: Map<String, Map<String, StoredGlobalShortcut>> = emptyMap()
    private var loaded = false
    private val sessions = LinkedHashMap<String, Session>()
    private val actions = HashMap<String, Action>()
    private val operations = LinkedHashSet<Job>()
    private var closingJobs = emptyList<Job>()
    private var binding: Binding? = null
    private var listener: ((GlobalShortcutEvent) -> Unit)? = null
    private var closed = false

    /** The malformed original payload is not rewritten merely by listing or opening a draft. */
    var preferenceMessage: String? = null
        private set

    fun bind(
        host: KeybindHost,
        resolveKeysym: (String) -> Key?,
        createActivationToken: (String) -> String?,
        timestampMillis: () -> ULong,
        prepareSessionDialog: (PortalIdentity, () -> Unit) -> AutoCloseable,
    ): AutoCloseable {
        check(!closed) { "Global shortcuts are closed" }
        check(binding == null) { "Global shortcuts are already bound to the shell" }
        val next = Binding(host, resolveKeysym, createActivationToken, timestampMillis, prepareSessionDialog)
        binding = next
        return AutoCloseable {
            if (binding === next) {
                // End leases before forgetting the runtime's timestamp base and native capability.
                try { closeSessions() } finally { binding = null }
            }
        }
    }

    internal fun subscribe(callback: (GlobalShortcutEvent) -> Unit): AutoCloseable {
        check(!closed) { "Global shortcuts are closed" }
        check(listener == null) { "Global shortcuts already have a protocol attachment" }
        listener = callback
        return AutoCloseable { if (listener === callback) listener = null }
    }

    internal fun createSession(portal: PortalSession): Session {
        requireBinding()
        check(portal.handle !in sessions) { "Duplicate global shortcuts session" }
        val session = Session(portal)
        sessions[session.handle] = session
        portal.own(AutoCloseable {
            if (sessions.remove(session.handle, session)) {
                var failure: Throwable? = null
                failure = portalCleanup(failure) { session.operation?.cancel() }
                session.generation++
                failure = portalCleanup(failure) { endActivations(session) }
                failure = portalCleanup(failure) { removeActions(session) }
                val registration = session.registration
                session.registration = null
                failure = portalCleanup(failure) { registration?.close() }
                failure?.let { throw it }
            }
        })
        return session
    }

    internal fun requireSession(handle: String, owner: String): Session {
        requireBinding()
        val session = sessions[handle] ?: invalidPortalArgument("Unknown global shortcuts session")
        if (session.owner != owner) portalAccessDenied()
        return session
    }

    internal suspend fun list(session: Session): List<GlobalShortcutDraft> = tracked {
        requireLive(session)
        if (session.bindAttempted) session.shortcuts.filter { it.chords.isNotEmpty() }
        else preferenceMutex.withLock {
            loadPreferences()
            if (session.appId.isEmpty()) emptyList() else saved[session.appId].orEmpty().mapNotNull { (id, value) ->
                val chords = decodeChords(value.chords)
                chords.takeIf { it.isNotEmpty() }?.let { GlobalShortcutDraft(id, value.description, null, it) }
            }
        }
    }

    internal suspend fun model(session: Session, definitions: List<GlobalShortcutDefinition>): GlobalShortcutsModel = tracked {
        val capability = requireLive(session)
        val previous = preferenceMutex.withLock {
            loadPreferences()
            if (session.appId.isEmpty()) emptyMap() else saved[session.appId].orEmpty()
        }
        requireLive(session)
        val initial = definitions.map { definition ->
            val current = session.shortcuts.firstOrNull { it.id == definition.id }
            val stored = previous[definition.id]
            val chords = when {
                current != null -> current.chords
                stored != null -> decodeChords(stored.chords)
                else -> definition.preferredTrigger?.let { resolvePortalShortcutTrigger(it, capability.resolveKeysym) }?.let(::listOf).orEmpty()
            }
            GlobalShortcutDraft(
                definition.id, definition.description, definition.preferredTrigger, chords,
                enabled = current?.enabled ?: (stored == null || chords.isNotEmpty()),
                needsKeySelection = current == null && stored == null && chords.isEmpty(),
            )
        }
        GlobalShortcutsModel(initial) { candidate -> validate(session, definitions, candidate) }
    }

    internal fun prepareSessionDialog(identity: PortalIdentity, cancel: () -> Unit): AutoCloseable =
        requireBinding().prepareSessionDialog(identity, cancel)

    internal fun validate(
        session: Session,
        definitions: List<GlobalShortcutDefinition>,
        chords: Map<String, List<KeyChord>>,
    ): Result<Unit> = runCatching {
        val capability = requireLive(session)
        require(chords.keys == definitions.mapTo(HashSet()) { it.id }) { "Incomplete shortcut selection" }
        capability.host.validateExternal(session.handle, catalog(session, definitions), runtimeChords(session, chords)).getOrThrow()
    }

    /** Explicit user approval precedes this call; publication and reply follow a real commit. */
    internal suspend fun approve(
        session: Session,
        definitions: List<GlobalShortcutDefinition>,
        chords: Map<String, List<KeyChord>>,
        configuring: Boolean,
    ): Result<Unit> = tracked {
        try {
            preferenceMutex.withLock {
                val capability = requireLive(session)
                validate(session, definitions, chords).getOrThrow()
                loadPreferences()
                requireLive(session)
                validate(session, definitions, chords).getOrThrow()
                val normalized = chords.mapValues { it.value.distinct() }
                val previous = session.shortcuts
                val wasRegistered = session.registration != null
                val entries = catalog(session, definitions)
                val candidate = runtimeChords(session, normalized)
                session.pendingCommit = true
                session.generation++
                endActivations(session)
                // Preserve old reservations during disk IO, including swaps between actions:
                // one inactive action owns the union until the commit resolves.
                val reserved = if (wasRegistered && entries.isNotEmpty()) {
                    val union = (previous.flatMap { it.chords } + normalized.values.flatten()).distinct()
                    entries.associate { it.id to if (it === entries.first()) union else emptyList() }
                } else candidate
                if (wasRegistered) capability.host.replaceExternal(session.handle, reserved).getOrThrow()
                else session.registration = capability.host.registerExternal(session.handle, entries, reserved).getOrThrow()
                installActions(session, definitions)
                try {
                    if (session.appId.isNotEmpty()) {
                        val updates = definitions.associate { definition ->
                            definition.id to StoredGlobalShortcut(definition.description, normalized.getValue(definition.id).map {
                                StoredKeyChord(it.key.name, it.modifiers)
                            })
                        }
                        val next = saved + (session.appId to (saved[session.appId].orEmpty() + updates))
                        store?.writeRaw(PreferencesKey, json.encodeToString(serializer, next))
                        saved = next
                        preferenceMessage = null
                    }
                    currentCoroutineContext().ensureActive()
                    requireLive(session)
                    capability.host.replaceExternal(session.handle, candidate).getOrThrow()
                    session.definitions = definitions.toList()
                    session.shortcuts = definitions.map { definition ->
                        val selected = normalized.getValue(definition.id)
                        GlobalShortcutDraft(definition.id, definition.description, definition.preferredTrigger, selected, enabled = selected.isNotEmpty())
                    }
                    session.pendingCommit = false
                    installActions(session, definitions)
                    if (configuring) listener?.invoke(GlobalShortcutEvent.Changed(session.owner, session.handle, session.shortcuts.filter { it.enabled }))
                    Result.success(Unit)
                } catch (error: Throwable) {
                    if (sessions[session.handle] === session) {
                        removeActions(session)
                        session.pendingCommit = false
                        if (wasRegistered) {
                            capability.host.replaceExternal(session.handle, runtimeChords(session, previous.associate { it.id to it.chords })).getOrThrow()
                            installActions(session, session.definitions)
                        } else {
                            session.registration?.close()
                            session.registration = null
                        }
                    }
                    throw error
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    fun containsAction(actionId: String): Boolean = actions.containsKey(actionId)

    /** Called only for a real, newly consumed physical press, never a suggestion, repeat or UI edit. */
    fun activate(actionId: String, physical: KeyBindingEvent): GlobalShortcutActivation? {
        val action = actions[actionId] ?: return null
        val session = action.session
        val capability = requireLive(session)
        if (session.pendingCommit || action.generation != session.generation) return null
        val token = capability.createActivationToken(session.appId)?.takeIf { it.isNotEmpty() }
        val activation = GlobalShortcutActivation(session.handle, action.shortcutId, action.generation) { lease, timestamp ->
            if (session.activations.remove(lease)) {
                listener?.invoke(GlobalShortcutEvent.Activation(session.owner, session.handle, lease.shortcutId, timestamp, false, null))
            }
        }
        session.activations += activation
        listener?.invoke(GlobalShortcutEvent.Activation(session.owner, session.handle, action.shortcutId, physical.timestampMillis, true, token))
        return activation
    }

    private fun endActivations(session: Session) {
        if (session.activations.isEmpty()) return
        val now = requireBinding().timestampMillis()
        var failure: Throwable? = null
        session.activations.toList().forEach { activation -> failure = portalCleanup(failure) { activation.deactivate(now) } }
        failure?.let { throw it }
    }

    private fun installActions(session: Session, definitions: List<GlobalShortcutDefinition>) {
        removeActions(session)
        for (definition in definitions) {
            if (session.pendingCommit || session.shortcuts.any { it.id == definition.id && it.enabled && it.chords.isNotEmpty() }) {
                actions[actionId(session.appId, definition.id, session.handle)] = Action(session, definition.id, session.generation)
            }
        }
    }

    private fun removeActions(session: Session) {
        val iterator = actions.values.iterator()
        while (iterator.hasNext()) if (iterator.next().session === session) iterator.remove()
    }

    private fun catalog(session: Session, definitions: List<GlobalShortcutDefinition>) = definitions.map { definition ->
        KeybindEntry(actionId(session.appId, definition.id, session.handle), definition.description, session.appId.ifEmpty { "Unidentified application" }, emptyList(), KeybindActivation.GlobalWhenEnabled, session.handle)
    }

    private fun runtimeChords(session: Session, chords: Map<String, List<KeyChord>>) = chords.mapKeys { (id, _) -> actionId(session.appId, id, session.handle) }

    private fun requireBinding(): Binding {
        if (closed) throw DbusFailure("org.freedesktop.DBus.Error.Disconnected", "Global shortcuts are closed")
        val capability = binding ?: throw DbusFailure("org.freedesktop.DBus.Error.Disconnected", "The shell shortcut capability is not bound")
        if (!capability.host.ready) throw DbusFailure("org.freedesktop.DBus.Error.Disconnected", "The shell shortcut catalog is not ready")
        return capability
    }

    private fun requireLive(session: Session): Binding {
        val capability = requireBinding()
        if (sessions[session.handle] !== session) invalidPortalArgument("The global shortcuts session is closed")
        return capability
    }

    private suspend fun loadPreferences() {
        if (loaded) return
        val raw = store?.raw(PreferencesKey)
        if (raw != null) {
            try {
                val decoded = json.decodeFromString(serializer, raw)
                require(decoded.keys.none { it.isEmpty() })
                for (shortcuts in decoded.values) for ((id, shortcut) in shortcuts) {
                    require(id.isNotEmpty() && shortcut.description.isNotEmpty())
                    decodeChords(shortcut.chords)
                }
                saved = decoded
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                preferenceMessage = "Saved application shortcuts are invalid; the original preferences were left unchanged."
                saved = emptyMap()
            }
        }
        loaded = true
    }

    private fun decodeChords(stored: List<StoredKeyChord>): List<KeyChord> = stored.map {
        KeyChord(BindingKey.valueOf(it.key), it.modifiers)
    }.distinct()

    private suspend fun <T> tracked(operation: suspend () -> T): T = withContext(ownerContext) {
        check(!closed) { "Global shortcuts are closed" }
        val job = checkNotNull(currentCoroutineContext()[Job])
        operations += job
        try { operation() } finally { operations.remove(job) }
    }

    private fun closeSessions() {
        var failure: Throwable? = null
        sessions.values.toList().forEach { session -> failure = portalCleanup(failure) { session.portal.close() } }
        failure?.let { throw it }
    }

    override fun close() {
        if (closed) return
        // Deactivation still needs the bound native clock and the protocol listener.
        try {
            closeSessions()
        } finally {
            closed = true
            binding = null
            closingJobs = operations.toList()
            closingJobs.forEach { it.cancel() }
        }
    }

    suspend fun awaitClosed() {
        withContext(NonCancellable) { closingJobs.joinAll() }
    }

    companion object {
        const val PreferencesKey = "portal.global-shortcuts"

        fun actionId(appId: String, shortcutId: String, sessionHandle: String): String {
            val encoder = Base64.getUrlEncoder().withoutPadding()
            fun encode(value: String) = encoder.encodeToString(value.toByteArray(Charsets.UTF_8))
            return "portal:${encode(appId)}:${encode(shortcutId)}:${encode(sessionHandle)}"
        }
    }
}
