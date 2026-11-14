package uk.yurin.kons.shell.settings

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.materialkolor.PaletteStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.yurin.kons.config.ComponentPreferences
import uk.yurin.kons.shell.appearance.Wallpaper
import uk.yurin.kons.shell.appearance.WallpaperPreferences
import uk.yurin.kons.shell.launcher.Launcher
import uk.yurin.kons.shell.launcher.LauncherKind
import uk.yurin.kons.shell.launcher.LauncherState

/** Owner-context policy: optimistic field deltas, one FIFO writer, and a committed baseline. */
@Stable
internal class SettingsHost(
    private val store: SettingsPersistence? = null,
    private val scope: CoroutineScope? = null,
) : AutoCloseable {
    init {
        require(store == null || scope != null) { "Persistent settings require their session's owner scope" }
    }

    var state: SettingsState by mutableStateOf(SettingsState())
        private set
    var message: String? by mutableStateOf(null)
        private set
    private var committed = state
    private val pending = ArrayDeque<Mutation>()
    private var writer: Job? = null
    private var hydrated = store == null
    private var hydration: CompletableDeferred<Result<Unit>>? = null
    private var closed = false

    val launcherPreferences: ComponentPreferences<LauncherState> = object : ComponentPreferences<LauncherState> {
        override val value: LauncherState get() = state.launcher
        override fun update(transform: (LauncherState) -> LauncherState) {
            this@SettingsHost.update(state.copy(launcher = transform(state.launcher)))
        }
    }

    val wallpaperPreferences: ComponentPreferences<WallpaperPreferences> = object : ComponentPreferences<WallpaperPreferences> {
        override val value: WallpaperPreferences get() = state.wallpaperKind
        override fun update(transform: (WallpaperPreferences) -> WallpaperPreferences) {
            this@SettingsHost.update(state.copy(wallpaperKind = transform(state.wallpaperKind)))
        }
    }

    suspend fun hydrate() {
        if (hydrated) return
        hydration?.let { it.await().getOrThrow(); return }
        val ready = CompletableDeferred<Result<Unit>>()
        hydration = ready
        try {
            store?.loadSettings()?.let { committed = normalize(it) }
            hydrated = true
            rebuildDisplay()
            ready.complete(Result.success(Unit))
        } catch (error: Throwable) {
            ready.complete(Result.failure(error))
            throw error
        } finally {
            hydration = null
        }
    }

    fun update(next: SettingsState) {
        check(!closed) { "Settings are closed" }
        enqueue(normalize(next))
    }

    /** Cancellation removes queued work, but an already-started DataStore commit cannot be undone. */
    suspend fun applyWallpaper(value: WallpaperPreferences): Result<Unit> {
        currentCoroutineContext().ensureActive()
        if (closed) return Result.failure(IllegalStateException("Settings are closed"))
        val mutation = enqueue(normalize(state.copy(wallpaperKind = value)), forceWallpaper = true)!!
        try {
            return mutation.completion.await()
        } catch (cancellation: CancellationException) {
            if (!mutation.started) {
                pending.remove(mutation)
                mutation.completion.complete(Result.failure(cancellation))
                rebuildDisplay()
            } else {
                // The session writer, not this request, owns the irreversible transaction.
                withContext(NonCancellable) { mutation.completion.await() }
            }
            throw cancellation
        }
    }

    /** Includes committed and queued references, not just the currently displayed optimistic image. */
    fun referencesWallpaper(path: String): Boolean = committed.wallpaperKind.imagePath == path ||
        pending.any { it.wallpaper?.imagePath == path }

    suspend fun awaitIdle() {
        writer?.join()
    }

    override fun close() {
        if (closed) return
        closed = true
        val error = CancellationException("Settings are closing")
        val queued = pending.filterNot { it.started }
        queued.forEach { pending.remove(it); it.completion.complete(Result.failure(error)) }
        rebuildDisplay()
    }

    suspend fun awaitClosed() {
        check(closed) { "Close settings before awaiting shutdown" }
        writer?.join()
    }

    private fun enqueue(next: SettingsState, forceWallpaper: Boolean = false): Mutation? {
        if (next == state && !forceWallpaper) return null
        val delta = Mutation.between(state, next)
        val mutation = if (forceWallpaper) delta.copy(wallpaper = next.wallpaperKind) else delta
        if (store == null) {
            committed = mutation.apply(committed)
            state = committed
            mutation.started = true
            mutation.completion.complete(Result.success(Unit))
        } else {
            pending.addLast(mutation)
            rebuildDisplay()
            if (writer == null) {
                val job = checkNotNull(scope).launch(start = CoroutineStart.LAZY) { writePending() }
                writer = job
                job.start()
            }
        }
        return mutation
    }

    private suspend fun writePending() {
        try {
            hydrate()
            while (pending.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val mutation = pending.first()
                mutation.started = true
                val candidate = normalize(mutation.apply(committed))
                val result = try {
                    // A request Close or shutdown cannot interrupt a transaction after this boundary.
                    withContext(NonCancellable) { checkNotNull(store).saveSettings(candidate) }
                    committed = candidate
                    message = null
                    Result.success(Unit)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Throwable) {
                    message = error.message ?: "Unable to save settings"
                    Result.failure(error)
                }
                pending.removeFirst()
                rebuildDisplay()
                mutation.completion.complete(result)
            }
        } catch (error: Throwable) {
            message = error.message ?: "Unable to save settings"
            pending.forEach { it.completion.complete(Result.failure(error)) }
            pending.clear()
            rebuildDisplay()
            if (error is CancellationException) throw error
        } finally {
            writer = null
        }
    }

    private fun rebuildDisplay() {
        state = pending.fold(committed) { value, mutation -> mutation.apply(value) }
    }

    private fun normalize(value: SettingsState): SettingsState {
        val launcher = Launcher.normalizePreferences(value.launcher)
        val wallpaper = Wallpaper.normalizePreferences(value.wallpaperKind)
        return if (launcher == value.launcher && wallpaper == value.wallpaperKind) value
        else value.copy(launcher = launcher, wallpaperKind = wallpaper)
    }

    private data class Mutation(
        val darkTheme: Boolean?,
        val dynamicColor: Boolean?,
        val paletteStyle: PaletteStyle?,
        val wallpaper: WallpaperPreferences?,
        val reduceTransparency: Boolean?,
        val launcherShowPinned: Boolean?,
        val launcherGridMinCellWidthDp: Int?,
        val launcherKind: LauncherKind?,
        val completion: CompletableDeferred<Result<Unit>> = CompletableDeferred(),
        var started: Boolean = false,
    ) {
        fun apply(value: SettingsState) = value.copy(
            darkTheme = darkTheme ?: value.darkTheme,
            dynamicColor = dynamicColor ?: value.dynamicColor,
            paletteStyle = paletteStyle ?: value.paletteStyle,
            wallpaperKind = wallpaper ?: value.wallpaperKind,
            reduceTransparency = reduceTransparency ?: value.reduceTransparency,
            launcher = if (launcherShowPinned == null && launcherGridMinCellWidthDp == null && launcherKind == null) value.launcher
            else value.launcher.copy(
                showPinned = launcherShowPinned ?: value.launcher.showPinned,
                gridMinCellWidthDp = launcherGridMinCellWidthDp ?: value.launcher.gridMinCellWidthDp,
                kind = launcherKind ?: value.launcher.kind,
            ),
        )

        companion object {
            fun between(old: SettingsState, next: SettingsState) = Mutation(
                darkTheme = next.darkTheme.takeIf { it != old.darkTheme },
                dynamicColor = next.dynamicColor.takeIf { it != old.dynamicColor },
                paletteStyle = next.paletteStyle.takeIf { it != old.paletteStyle },
                wallpaper = next.wallpaperKind.takeIf { it != old.wallpaperKind },
                reduceTransparency = next.reduceTransparency.takeIf { it != old.reduceTransparency },
                launcherShowPinned = next.launcher.showPinned.takeIf { it != old.launcher.showPinned },
                launcherGridMinCellWidthDp = next.launcher.gridMinCellWidthDp.takeIf { it != old.launcher.gridMinCellWidthDp },
                launcherKind = next.launcher.kind.takeIf { it != old.launcher.kind },
            )
        }
    }
}
