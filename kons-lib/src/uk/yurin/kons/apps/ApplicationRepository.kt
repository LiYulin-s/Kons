package uk.yurin.kons.apps

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/** One consistent view of installed applications, their pins and the icon generation. */
@Immutable
data class ApplicationSnapshot(
    val apps: List<DesktopApp> = emptyList(),
    val byId: Map<String, DesktopApp> = emptyMap(),
    val pinnedIds: List<String> = emptyList(),
    val pinnedApps: List<DesktopApp> = emptyList(),
    val iconLoader: AppIconLoader? = null,
    val errorMessage: String? = null,
)

/**
 * Application cache with injected scanning, pin policy and persistence. Loads once
 * on [start], then refreshes when watched application/icon directories change.
 * All publication and pin persistence runs through one serialized owner coroutine;
 * a launcher opening or closing never triggers a scan.
 * When [loadPins] is absent or returns null, [defaultPins] supplies the initial pins.
 * Without [savePins], pins stay in memory; loading and choosing defaults never save them.
 */
@Stable
class ApplicationRepository(
    parentScope: CoroutineScope,
    private val scanner: () -> List<DesktopApp>,
    private val defaultPins: (Collection<String>) -> List<String>,
    private val iconLoaderFactory: () -> AppIconLoader,
    watchPaths: ApplicationWatchPaths,
    private val loadPins: (() -> List<String>?)? = null,
    private val savePins: ((List<String>) -> Unit)? = null,
    private val metadataLookup: ((List<String>) -> Map<String, DesktopApplicationMetadata>)? = null,
) : AutoCloseable {
    private sealed interface Command {
        data object Wake : Command
        data class Pin(val id: String) : Command
        data class Unpin(val id: String) : Command
        data class MovePinned(val id: String, val delta: Int) : Command
        data class WatchError(val message: String?) : Command
        data class LookupMetadata(
            val ids: List<String>,
            val result: CompletableDeferred<Map<String, DesktopApplicationMetadata>>,
        ) : Command
    }

    private val repositoryJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + repositoryJob)
    private val commands = Channel<Command>(Channel.UNLIMITED)
    private val dirty = AtomicInteger(0)
    private val watcher = ApplicationDirectoryWatcher(
        paths = watchPaths,
        onInvalidate = { bits ->
            dirty.updateAndGet { current -> current or bits }
            commands.trySend(Command.Wake)
        },
        onError = { message -> commands.trySend(Command.WatchError(message)) },
    )

    private var snapshotState by mutableStateOf(ApplicationSnapshot())
    val snapshot: ApplicationSnapshot get() = snapshotState

    @Volatile
    private var started = false

    @Volatile
    private var closed = false

    private var apps: List<DesktopApp> = emptyList()
    private var byId: Map<String, DesktopApp> = emptyMap()
    private var pinnedIds: List<String> = emptyList()
    private var pinsDecided = false
    private var iconLoader: AppIconLoader? = null
    private var refreshError: String? = null
    private var watchError: String? = null
    private var pinError: String? = null

    /** Registers the watcher and loads the first snapshot exactly once. */
    fun start() {
        if (started || closed) return
        started = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { watcher.registerInitialDirectories() }
                scope.launch(Dispatchers.IO) {
                    try {
                        runInterruptible { watcher.run() }
                    } finally {
                        watcher.close()
                    }
                }
                initialLoad()
                for (command in commands) handle(command)
            } finally {
                close()
            }
        }
    }

    /**
     * Resolves only nominated handlers, preserving requested IDs as map keys. Ordinary launcher
     * entries use the shared snapshot; [metadataLookup] supplies NoDisplay/D-Bus-only metadata.
     * The owner queue serializes lookup with directory refresh, and the targeted parser runs on IO.
     */
    suspend fun lookupMetadata(ids: List<String>): Map<String, DesktopApplicationMetadata> {
        if (closed) throw CancellationException("Application repository is closed")
        start()
        val result = CompletableDeferred<Map<String, DesktopApplicationMetadata>>(repositoryJob)
        try {
            commands.send(Command.LookupMetadata(ids.distinct(), result))
            return result.await()
        } finally {
            result.cancel()
        }
    }

    fun pin(id: String) {
        if (closed) return
        commands.trySend(Command.Pin(id))
    }

    fun unpin(id: String) {
        if (closed) return
        commands.trySend(Command.Unpin(id))
    }

    fun movePinned(id: String, delta: Int) {
        if (closed) return
        commands.trySend(Command.MovePinned(id, delta))
    }

    override fun close() {
        if (closed) return
        closed = true
        watcher.close()
        commands.close()
        repositoryJob.cancel()
    }

    private suspend fun initialLoad() {
        val loadedPins = withContext(Dispatchers.IO) { loadPins?.invoke() }
        if (loadedPins != null) {
            pinnedIds = loadedPins
            pinsDecided = true
        }
        val scanned = scan() ?: return
        acceptApps(scanned)
    }

    private suspend fun handle(command: Command) {
        when (command) {
            Command.Wake -> drainInvalidations()
            is Command.Pin -> {
                pinsDecided = true
                updatePins { current -> if (command.id in current) current else current + command.id }
            }
            is Command.Unpin -> {
                pinsDecided = true
                updatePins { current -> current - command.id }
            }
            is Command.MovePinned -> applyMovePinned(command.id, command.delta)
            is Command.WatchError -> {
                watchError = command.message?.let { "Application watching failed: $it" }
                publish()
            }
            is Command.LookupMetadata -> {
                if (command.result.isActive) {
                    try {
                        command.result.complete(resolveMetadata(command.ids))
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (failure: Throwable) {
                        command.result.completeExceptionally(failure)
                    }
                }
            }
        }
    }

    private suspend fun resolveMetadata(ids: List<String>): Map<String, DesktopApplicationMetadata> {
        val result = LinkedHashMap<String, DesktopApplicationMetadata>()
        val missing = ArrayList<String>()
        for (id in ids) {
            val app = byId[id] ?: if (!id.endsWith(".desktop")) byId["$id.desktop"] else null
            if (app == null) missing.add(id)
            else result[id] = DesktopApplicationMetadata(app.id, app.name, app.icon)
        }
        val lookup = metadataLookup
        if (missing.isNotEmpty() && lookup != null) {
            val metadata = withContext(Dispatchers.IO) { lookup(missing) }
            for (id in missing) metadata[id]?.let { result[id] = it }
        }
        return result
    }

    private suspend fun drainInvalidations() {
        while (true) {
            delay(InvalidationDebounceMillis)
            val bits = dirty.getAndSet(0)
            if (bits == 0) return
            applyRefresh(bits)
        }
    }

    private suspend fun applyRefresh(bits: Int) {
        if (bits and ApplicationDirectoryWatcher.METADATA != 0) {
            val scanned = scan() ?: return
            acceptApps(scanned)
        } else if (bits and ApplicationDirectoryWatcher.ICONS != 0) {
            val loader = createLoader() ?: return
            iconLoader = loader
            refreshError = null
            publish()
        }
    }

    /** Scans once; a failure keeps the previous snapshot and reports it. */
    private suspend fun scan(): List<DesktopApp>? = try {
        withContext(Dispatchers.IO) { scanner() }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: Throwable) {
        refreshError = "Application refresh failed: ${describe(failure)}"
        publish()
        null
    }

    private suspend fun acceptApps(list: List<DesktopApp>) {
        val loader = createLoader() ?: return
        withContext(Dispatchers.IO) { watcher.setIconFiles(iconWatchFiles(list)) }
        apps = list
        byId = list.associateBy { it.id }
        iconLoader = loader
        refreshError = null
        if (!pinsDecided) {
            pinnedIds = defaultPins(list.map { it.id })
            pinsDecided = true
        }
        publish()
    }

    private suspend fun createLoader(): AppIconLoader? = try {
        withContext(Dispatchers.IO) { iconLoaderFactory() }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: Throwable) {
        refreshError = "Application refresh failed: ${describe(failure)}"
        publish()
        null
    }

    private suspend fun applyMovePinned(id: String, delta: Int) {
        val index = pinnedIds.indexOf(id)
        val target = index + delta
        if (index < 0 || target !in pinnedIds.indices) return
        updatePins { current ->
            current.toMutableList().also { list ->
                list[index] = list[target]
                list[target] = id
            }
        }
    }

    private suspend fun updatePins(transform: (List<String>) -> List<String>) {
        val candidate = transform(pinnedIds)
        if (candidate == pinnedIds) return
        val failure = withContext(Dispatchers.IO) {
            try {
                savePins?.invoke(candidate)
                null
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                failure
            }
        }
        if (failure == null) {
            pinnedIds = candidate
            pinError = null
        } else {
            pinError = "Pinned apps could not be saved: ${describe(failure)}"
        }
        publish()
    }

    private fun publish() {
        if (closed) return
        val resolved = pinnedIds.mapNotNull(byId::get)
        snapshotState = ApplicationSnapshot(
            apps = apps,
            byId = byId,
            pinnedIds = pinnedIds,
            pinnedApps = resolved,
            iconLoader = iconLoader,
            errorMessage = pinError ?: watchError ?: refreshError,
        )
    }

    private fun iconWatchFiles(list: List<DesktopApp>): Set<Path> = buildSet {
        for (app in list) {
            val icon = app.icon ?: continue
            if (!icon.startsWith('/')) continue
            runCatching { Path.of(icon) }.getOrNull()?.let(::add)
        }
    }

    private fun describe(failure: Throwable): String =
        failure.message?.takeIf { it.isNotBlank() } ?: failure::class.simpleName ?: "unknown error"

    private companion object {
        const val InvalidationDebounceMillis = 200L
    }
}
