package uk.yurin.kons.shell

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.coroutines.CoroutineContext
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Surface
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uk.yurin.kons.shell.appearance.ShellWallpaperPortal
import uk.yurin.kons.shell.appearance.WallpaperFrame
import uk.yurin.kons.shell.appearance.WallpaperKind
import uk.yurin.kons.shell.appearance.WallpaperPicture
import uk.yurin.kons.shell.appearance.WallpaperPreferences
import uk.yurin.kons.shell.appearance.decodeWallpaperImage
import uk.yurin.kons.shell.appearance.loadWallpaperFrame
import uk.yurin.kons.shell.appearance.prepareWallpaperImage
import uk.yurin.kons.shell.settings.SettingsHost
import uk.yurin.kons.shell.settings.SettingsState
import uk.yurin.kons.shell.settings.ShellStateStore

@OptIn(ExperimentalComposeUiApi::class)
@org.junit.jupiter.api.Timeout(30)
class WallpaperPortalTest {
    @TempDir lateinit var temporary: Path

    @AfterEach fun resetScene() { SceneDispatcher.reset() }

    private fun png(color: Int): ByteArray = Surface.makeRasterN32Premul(20, 12).use { surface ->
        surface.canvas.clear(color)
        surface.makeImageSnapshot().use { image ->
            assertNotNull(image.encodeToData(EncodedImageFormat.PNG)).use { it.bytes }
        }
    }

    private fun source(name: String = "有 空格.txt", color: Int = 0xffff2200.toInt()): Path =
        temporary.resolve(name).also { Files.write(it, png(color)) }

    @Test
    fun prepareUsesRasterBytesNotExtensionAndConsentCopySurvivesSourceDeletionAndReload() = runBlocking {
        val file = temporary.resolve("state.preferences_pb").toFile()
        val persistence = SupervisorJob()
        val ownerJob = SupervisorJob(coroutineContext[Job])
        val owner = CoroutineScope(coroutineContext + ownerJob)
        val store = ShellStateStore(CoroutineScope(Dispatchers.IO + persistence), file = file)
        val host = SettingsHost(store, owner)
        val data = temporary.resolve("data")
        val portal = ShellWallpaperPortal(host, data)
        var saved: WallpaperPreferences? = null
        try {
            store.saveSettings(SettingsState(wallpaperKind = WallpaperPreferences(WallpaperKind.Forest)))
            host.hydrate()
            val original = source()
            val expected = Files.readAllBytes(original)
            val image = portal.capabilities.prepare(original.toUri().toASCIIString())
            assertEquals("png", image.extension)
            assertEquals(20, image.width)
            assertEquals(12, image.height)
            assertFalse(Files.exists(data), "unapproved preparation must not create the wallpaper directory")
            Files.delete(original)
            assertTrue(portal.capabilities.apply(image).isSuccess)
            val current = host.state.wallpaperKind
            saved = current
            val controlled = Path.of(assertNotNull(current.imagePath))
            assertEquals(data.resolve("kons/wallpapers").toAbsolutePath(), controlled.parent)
            val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(expected))
            assertEquals("$digest.png", controlled.fileName.toString())
            assertContentEquals(expected, Files.readAllBytes(controlled))
            assertEquals(WallpaperKind.Forest, current.preset)
            assertEquals(saved, store.loadSettings()!!.wallpaperKind, "success waits for all three preference slices")
            assertEquals(1L, Files.list(controlled.parent).use { it.count() }, "no temporary image is left behind")
        } finally {
            host.close(); host.awaitClosed()
            ownerJob.cancelAndJoin()
            persistence.cancelAndJoin()
        }
        val reloadJob = SupervisorJob()
        try {
            val reloaded = ShellStateStore(CoroutineScope(Dispatchers.IO + reloadJob), file = file)
            val value = assertNotNull(reloaded.loadSettings()).wallpaperKind
            assertEquals(saved, value)
            val frame = loadWallpaperFrame(value)
            assertEquals(null, frame.error)
            assertTrue(frame.bitmap.toPixelMap()[10, 6].red > 0.9f)
            val sceneJob = SupervisorJob()
            val sceneOwner = CoroutineScope(SceneDispatcher + sceneJob)
            val scene = testShellScene(120, 80, TestShellScope(sceneOwner)) {
                WallpaperPicture(value, {}, load = { frame })
            }
            try {
                for (time in 0L..600L step 16) {
                    SceneDispatcher.advanceTo(time)
                    scene.render(time * 1_000_000).close()
                }
                scene.render(700_000_000).use {
                    val pixel = it.toComposeImageBitmap().toPixelMap()[60, 40]
                    assertTrue(pixel.red > 0.9f && pixel.green < 0.3f, "the persisted decoded image must actually render")
                }
            } finally {
                scene.close()
                sceneJob.cancelAndJoin()
            }
        } finally {
            reloadJob.cancelAndJoin()
        }
    }

    @Test
    fun invalidRasterAndNonLocalUriAreRejectedWithoutCreatingControlledFiles() = runBlocking {
        val data = temporary.resolve("rejected-data")
        val portal = ShellWallpaperPortal(SettingsHost(), data)
        val corrupt = temporary.resolve("looks-valid.png")
        Files.write(corrupt, png(0xff00ff00.toInt()).copyOf(28))
        assertFailsWith<Exception> { portal.capabilities.prepare(corrupt.toUri().toASCIIString()) }
        assertFailsWith<IllegalArgumentException> { portal.capabilities.prepare("https://example.invalid/wallpaper.png") }
        assertFailsWith<IllegalArgumentException> { portal.capabilities.prepare("file://remote.example/picture.png") }
        assertFalse(Files.exists(data))
    }

    @Test
    fun failedCommitDeletesOnlyNewUnreferencedCopyAndNeverAnExistingHashOrHistory() = runBlocking {
        val ownerJob = SupervisorJob(coroutineContext[Job])
        val owner = CoroutineScope(coroutineContext + ownerJob)
        val persistence = SupervisorJob()
        val commits = SettingsCommitStore(CoroutineScope(Dispatchers.IO + persistence), temporary.resolve("copy-failure.preferences_pb"))
        commits.beforeCommit = { throw IOException("No space for preferences") }
        val host = SettingsHost(commits.store, owner)
        val data = temporary.resolve("failure-data")
        val portal = ShellWallpaperPortal(host, data)
        try {
            val image = portal.capabilities.prepare(source().toUri().toASCIIString())
            assertTrue(portal.capabilities.apply(image).isFailure)
            val directory = data.resolve("kons/wallpapers")
            assertEquals(0L, Files.list(directory).use { it.count() }, "failed new image copy is unreferenced and removed")
            val memory = SettingsHost()
            val accepted = ShellWallpaperPortal(memory, data)
            assertTrue(accepted.capabilities.apply(image).isSuccess)
            val existing = Path.of(assertNotNull(memory.state.wallpaperKind.imagePath))
            val history = directory.resolve("historical-user-image.png")
            Files.writeString(history, "not owned by this request")
            assertTrue(portal.capabilities.apply(image).isFailure)
            assertContentEquals(image.encoded, Files.readAllBytes(existing), "an existing hash is not this request's file to delete")
            assertEquals("not owned by this request", Files.readString(history))
            memory.close()
        } finally {
            host.close(); host.awaitClosed()
            ownerJob.cancelAndJoin()
            persistence.cancelAndJoin()
        }
    }

    @Test
    fun cancellationDuringCopyStillReapsTheLateNewFileBeforeReturning() = runBlocking {
        val executor = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val entered = CompletableDeferred<Unit>()
        val proceed = CountDownLatch(1)
        val gatedIo = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                executor.dispatch(context, Runnable {
                    entered.complete(Unit)
                    proceed.await()
                    block.run()
                })
            }
        }
        val host = SettingsHost()
        val data = temporary.resolve("copy-boundary")
        val portal = ShellWallpaperPortal(host, data, gatedIo)
        try {
            val image = portal.capabilities.prepare(source().toUri().toASCIIString())
            val request = async { portal.capabilities.apply(image) }
            entered.await()
            request.cancel()
            assertFalse(request.isCompleted)
            proceed.countDown()
            request.join()
            assertEquals(null, host.state.wallpaperKind.imagePath)
            assertEquals(0L, Files.list(data.resolve("kons/wallpapers")).use { it.count() })
        } finally {
            proceed.countDown()
            host.close()
            executor.close()
        }
    }

    @Test
    fun requestCancellationWhileQueuedCleansCopyButAfterTransactionStartsKeepsCommittedImage() = runBlocking {
        val persistence = SupervisorJob()
        val ownerJob = SupervisorJob(coroutineContext[Job])
        val owner = CoroutineScope(coroutineContext + ownerJob)
        val commits = SettingsCommitStore(CoroutineScope(Dispatchers.IO + persistence), temporary.resolve("copy-cancel.preferences_pb"))
        val store = commits.store
        var entered = CompletableDeferred<Unit>()
        var release = CompletableDeferred<Unit>()
        commits.beforeCommit = { entered.complete(Unit); release.await() }
        val host = SettingsHost(store, owner)
        val portal = ShellWallpaperPortal(host, temporary.resolve("cancel-data"))
        try {
            host.hydrate()
            host.update(host.state.copy(darkTheme = false))
            entered.await()
            val image = portal.capabilities.prepare(source().toUri().toASCIIString())
            val queued = async { portal.capabilities.apply(image) }
            withTimeout(10_000) { while (host.state.wallpaperKind.imagePath == null) yield() }
            val queuedPath = Path.of(assertNotNull(host.state.wallpaperKind.imagePath))
            assertTrue(Files.exists(queuedPath))
            queued.cancelAndJoin()
            assertFalse(Files.exists(queuedPath), "cancelled queued mutation must release its new copy")
            release.complete(Unit)
            host.awaitIdle()
            assertEquals(null, store.loadSettings()!!.wallpaperKind.imagePath)

            entered = CompletableDeferred()
            release = CompletableDeferred()
            val committing = async { portal.capabilities.apply(image) }
            entered.await()
            val committedPath = Path.of(assertNotNull(host.state.wallpaperKind.imagePath))
            committing.cancel()
            yield()
            assertFalse(committing.isCompleted)
            release.complete(Unit)
            committing.join()
            host.awaitIdle()
            assertTrue(Files.exists(committedPath), "Close cannot roll back a confirmed committed wallpaper")
            assertEquals(committedPath.toString(), store.loadSettings()!!.wallpaperKind.imagePath)
            assertFalse(host.state.darkTheme)
        } finally {
            release.complete(Unit)
            host.close(); host.awaitClosed()
            ownerJob.cancelAndJoin()
            persistence.cancelAndJoin()
        }
    }

    @Test
    fun missingImageFallsBackToSavedPresetWithoutChangingTheBadPreference() = runBlocking {
        val value = WallpaperPreferences(WallpaperKind.Dusk, temporary.resolve("deleted.png").toString())
        val frame = loadWallpaperFrame(value)
        assertEquals(value, frame.preferences)
        assertNotNull(frame.error)
        val expected = loadWallpaperFrame(value.copy(imagePath = null))
        assertContentEquals(expected.bitmap.toPixelMap().buffer, frame.bitmap.toPixelMap().buffer)
        Files.writeString(Path.of(assertNotNull(value.imagePath)), "broken image bytes")
        val corrupt = loadWallpaperFrame(value)
        assertEquals(value, corrupt.preferences)
        assertNotNull(corrupt.error)
        assertContentEquals(expected.bitmap.toPixelMap().buffer, corrupt.bitmap.toPixelMap().buffer)
        val host = SettingsHost()
        assertTrue(host.applyWallpaper(value).isSuccess)
        assertEquals(value, host.state.wallpaperKind)
        host.close()
    }

    @Test
    fun lateOldImageLoadCannotReplaceNewGenerationPixels() = runBlocking {
        val old = WallpaperPreferences(WallpaperKind.Ember, "/old.png")
        val next = WallpaperPreferences(WallpaperKind.Forest, "/next.png")
        val red = decodeWallpaperImage(png(0xffff0000.toInt())).bitmap
        val green = decodeWallpaperImage(png(0xff00ff00.toInt())).bitmap
        val oldStarted = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        var preferences by mutableStateOf(old)
        val loader: suspend (WallpaperPreferences) -> WallpaperFrame = { value ->
            if (value == old) {
                withContext(NonCancellable) { oldStarted.complete(Unit); releaseOld.await() }
                WallpaperFrame(old, red)
            } else WallpaperFrame(next, green)
        }
        val sceneJob = SupervisorJob()
        val sceneOwner = CoroutineScope(SceneDispatcher + sceneJob)
        val scene = testShellScene(120, 80, TestShellScope(sceneOwner)) {
            WallpaperPicture(preferences, {}, load = loader)
        }
        var time = 0L
        fun frame() {
            Snapshot.sendApplyNotifications()
            time += 16
            SceneDispatcher.advanceTo(time)
            scene.render(time * 1_000_000).close()
        }
        try {
            frame()
            assertTrue(oldStarted.isCompleted)
            preferences = next
            repeat(35) { frame() }
            releaseOld.complete(Unit)
            repeat(10) { frame() }
            scene.render(time * 1_000_000).use {
                val pixel = it.toComposeImageBitmap().toPixelMap()[60, 40]
                assertTrue(pixel.green > 0.9f && pixel.red < 0.1f, "an uncooperative old IO completion must stay obsolete")
            }
        } finally {
            releaseOld.complete(Unit)
            scene.close()
            sceneJob.cancelAndJoin()
        }
    }
}
