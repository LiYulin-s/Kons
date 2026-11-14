package uk.yurin.kons.shell

import java.io.IOException
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uk.yurin.kons.shell.appearance.Wallpaper
import uk.yurin.kons.shell.appearance.WallpaperKind
import uk.yurin.kons.shell.appearance.WallpaperPreferences
import uk.yurin.kons.shell.appearance.WallpaperPreferencesSerializer
import uk.yurin.kons.shell.launcher.LauncherState
import uk.yurin.kons.shell.settings.SettingsHost
import uk.yurin.kons.shell.settings.SettingsState
import uk.yurin.kons.shell.settings.ShellStateStore
import uk.yurin.kons.shell.settings.preferencesKey

@org.junit.jupiter.api.Timeout(30)
class SettingsHostTest {
    @TempDir lateinit var temporary: Path
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    @Test
    fun wallpaperSerializerAcceptsEveryHistoricalPresetAndWritesStructuredImages() {
        for (kind in WallpaperKind.entries) {
            val expected = WallpaperPreferences(kind)
            assertEquals(expected, json.decodeFromString(WallpaperPreferencesSerializer, "\"${kind.name}\""))
            assertEquals(expected, json.decodeFromString(WallpaperPreferencesSerializer, """{"preset":"${kind.name}","imagePath":null}"""))
        }
        val image = WallpaperPreferences(WallpaperKind.Forest, "/pictures/有 空格.png")
        val encoded = json.encodeToString(WallpaperPreferencesSerializer, image)
        assertEquals("""{"preset":"Forest","imagePath":"/pictures/有 空格.png"}""", encoded)
        assertEquals(image, json.decodeFromString(WallpaperPreferencesSerializer, encoded))
        assertEquals(WallpaperPreferences(), json.decodeFromString(WallpaperPreferencesSerializer, "\"RemovedPreset\""))
        kotlin.test.assertFailsWith<SerializationException> {
            json.decodeFromString(WallpaperPreferencesSerializer, """{"preset":"Aurora","imagePath":42}""")
        }
        val state = json.decodeFromString(SettingsState.serializer(), """{"wallpaperKind":"Dusk","darkTheme":false}""")
        assertEquals(WallpaperPreferences(WallpaperKind.Dusk), state.wallpaperKind)
        assertFalse(state.darkTheme)
        assertTrue(json.encodeToString(SettingsState.serializer(), state).contains("\"wallpaperKind\":{\"preset\":\"Dusk\",\"imagePath\":null}"))
    }

    @Test
    fun historicalDedicatedWallpaperStillOverridesSettingsAndMalformedPayloadsAreNeverRewrittenOnLoad() = runBlocking {
        val persistence = SupervisorJob()
        val io = CoroutineScope(Dispatchers.IO + persistence)
        val ownerJob = SupervisorJob(coroutineContext[Job])
        val owner = CoroutineScope(coroutineContext + ownerJob)
        val store = ShellStateStore(io, file = temporary.resolve("migration.preferences_pb").toFile())
        val host = SettingsHost(store, owner)
        try {
            val raw = mapOf("settings" to """{"wallpaperKind":"Ember","darkTheme":false}""", "wallpaper.mesh" to "\"Forest\"")
            store.preferences.writeRaw(raw)
            host.hydrate()
            assertEquals(WallpaperPreferences(WallpaperKind.Forest), host.state.wallpaperKind)
            assertFalse(host.state.darkTheme)
            assertEquals(raw, store.preferences.strings(), "hydration must not perform a migration write")
            val corrupt = mapOf("settings" to "{broken", "wallpaper.mesh" to """{"preset":17}""", "launcher.default" to "{broken")
            store.preferences.writeRaw(corrupt)
            assertEquals(null, store.loadSettings())
            assertEquals(corrupt, store.preferences.strings())
        } finally {
            host.close(); host.awaitClosed()
            ownerJob.cancelAndJoin()
            persistence.cancelAndJoin()
        }
    }

    @Test
    fun failedImageCommitCannotBeResurrectedByLaterThemeDeltaAndReloadUsesAtomicSlices() = runBlocking {
        val file = temporary.resolve("rebase.preferences_pb").toFile()
        val persistence = SupervisorJob()
        val io = CoroutineScope(Dispatchers.IO + persistence)
        val ownerJob = SupervisorJob(coroutineContext[Job])
        val owner = CoroutineScope(coroutineContext + ownerJob)
        val commits = SettingsCommitStore(io, file.toPath())
        val store = commits.store
        val old = SettingsState(wallpaperKind = WallpaperPreferences(WallpaperKind.Forest, "/old.png"))
        val image = old.wallpaperKind.copy(imagePath = "/new.png")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val candidates = mutableListOf<SettingsState>()
        val host = SettingsHost(store, owner)
        val expected = old.copy(darkTheme = false, launcher = old.launcher.copy(showPinned = false))
        try {
            store.saveSettings(old)
            commits.beforeCommit = { values ->
                candidates += json.decodeFromString(SettingsState.serializer(), values.getValue("settings"))
                if (candidates.size == 1) {
                    entered.complete(Unit)
                    release.await()
                    throw IOException("Deliberate image DataStore commit failure")
                }
            }
            host.hydrate()
            val request = async { host.applyWallpaper(image) }
            entered.await()
            commits.awaitRaw("wallpaper.mesh", json.encodeToString(WallpaperPreferencesSerializer, old.wallpaperKind))
            assertEquals(image, host.state.wallpaperKind)
            host.update(host.state.copy(darkTheme = false))
            host.update(host.state.copy(launcher = host.state.launcher.copy(showPinned = false)))
            release.complete(Unit)
            assertTrue(request.await().isFailure)
            host.awaitIdle()
            commits.awaitRaw("settings", json.encodeToString(SettingsState.serializer(), expected))
            assertEquals(expected, host.state)
            assertEquals(old.wallpaperKind, candidates[1].wallpaperKind, "the theme mutation rebases onto the committed wallpaper")
            assertEquals(3, candidates.size)
            assertEquals(expected, store.loadSettings())
            assertEquals(expected.wallpaperKind, store.preferences.load(Wallpaper.preferencesKey()))
            val strings = store.preferences.strings()
            assertEquals(expected, json.decodeFromString(SettingsState.serializer(), assertNotNull(strings["settings"])))
            assertEquals(expected.wallpaperKind, json.decodeFromString(WallpaperPreferencesSerializer, assertNotNull(strings["wallpaper.mesh"])))
            assertEquals(expected.launcher, json.decodeFromString(LauncherState.serializer(), assertNotNull(strings["launcher.default"])))
        } finally {
            release.complete(Unit)
            host.close(); host.awaitClosed()
            ownerJob.cancelAndJoin()
            persistence.cancelAndJoin()
        }
        val reloadJob = SupervisorJob()
        try {
            val reload = ShellStateStore(CoroutineScope(Dispatchers.IO + reloadJob), file = file)
            assertEquals(expected, reload.loadSettings(), "a fresh DataStore must see the old image and the new theme")
        } finally {
            reloadJob.cancelAndJoin()
        }
    }

    @Test
    fun queuedCancellationRemovesOnlyItsDeltaButStartedCancellationWaitsForCommit() = runBlocking {
        val persistence = SupervisorJob()
        val io = CoroutineScope(Dispatchers.IO + persistence)
        val ownerJob = SupervisorJob(coroutineContext[Job])
        val owner = CoroutineScope(coroutineContext + ownerJob)
        val commits = SettingsCommitStore(io, temporary.resolve("cancellation.preferences_pb"))
        val store = commits.store
        var entered = CompletableDeferred<Unit>()
        var release = CompletableDeferred<Unit>()
        commits.beforeCommit = { entered.complete(Unit); release.await() }
        val host = SettingsHost(store, owner)
        try {
            host.hydrate()
            host.update(host.state.copy(darkTheme = false))
            entered.await()
            val queued = async(start = CoroutineStart.UNDISPATCHED) { host.applyWallpaper(WallpaperPreferences(imagePath = "/queued.png")) }
            assertTrue(host.referencesWallpaper("/queued.png"))
            queued.cancelAndJoin()
            assertFalse(host.referencesWallpaper("/queued.png"))
            release.complete(Unit)
            host.awaitIdle()
            assertEquals(null, store.loadSettings()!!.wallpaperKind.imagePath)
            assertFalse(host.state.darkTheme)

            entered = CompletableDeferred()
            release = CompletableDeferred()
            val committed = async { host.applyWallpaper(WallpaperPreferences(WallpaperKind.Dusk, "/committed.png")) }
            entered.await()
            committed.cancel()
            yield()
            assertFalse(committed.isCompleted, "the request must not abandon an in-flight transaction")
            release.complete(Unit)
            committed.join()
            host.awaitIdle()
            assertEquals("/committed.png", store.loadSettings()!!.wallpaperKind.imagePath)
            assertTrue(host.referencesWallpaper("/committed.png"))
        } finally {
            release.complete(Unit)
            host.close(); host.awaitClosed()
            ownerJob.cancelAndJoin()
            persistence.cancelAndJoin()
        }
    }

    @Test
    fun shutdownDropsQueuedDeltasButDrainsTheTransactionAlreadyInsideDataStore() = runBlocking {
        val persistence = SupervisorJob()
        val ownerJob = SupervisorJob(coroutineContext[Job])
        val owner = CoroutineScope(coroutineContext + ownerJob)
        val commits = SettingsCommitStore(CoroutineScope(Dispatchers.IO + persistence), temporary.resolve("shutdown.preferences_pb"))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        commits.beforeCommit = { entered.complete(Unit); release.await() }
        val host = SettingsHost(commits.store, owner)
        val image = WallpaperPreferences(WallpaperKind.Ember, "/confirmed.png")
        try {
            host.hydrate()
            val request = async { host.applyWallpaper(image) }
            entered.await()
            host.update(host.state.copy(darkTheme = false))
            host.close()
            val stopped = async { host.awaitClosed() }
            yield()
            assertFalse(stopped.isCompleted)
            release.complete(Unit)
            stopped.await()
            assertTrue(request.await().isSuccess)
            assertEquals(image, commits.store.loadSettings()!!.wallpaperKind)
            assertTrue(commits.store.loadSettings()!!.darkTheme, "the unstarted theme mutation is discarded on close")
            assertTrue(host.applyWallpaper(WallpaperPreferences()).isFailure)
        } finally {
            release.complete(Unit)
            host.close(); host.awaitClosed()
            ownerJob.cancelAndJoin()
            persistence.cancelAndJoin()
        }
    }

    @Test
    fun memoryPreviewNeedsNoWriterScopeAndShutdownRejectsNewMutations() = runBlocking {
        val host = SettingsHost()
        host.update(host.state.copy(launcher = LauncherState(gridMinCellWidthDp = 1)))
        assertEquals(LauncherState.MinGridCellWidthDp, host.state.launcher.gridMinCellWidthDp)
        assertTrue(host.applyWallpaper(WallpaperPreferences(WallpaperKind.Ember, "/preview.png")).isSuccess)
        assertEquals("/preview.png", host.state.wallpaperKind.imagePath)
        host.close()
        host.awaitClosed()
        assertTrue(host.applyWallpaper(WallpaperPreferences()).isFailure)
    }
}
