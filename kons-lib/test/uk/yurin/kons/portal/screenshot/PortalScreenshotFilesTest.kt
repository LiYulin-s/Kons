package uk.yurin.kons.portal.screenshot

import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Image
import org.jetbrains.skia.Surface
import org.junit.jupiter.api.Test
import uk.yurin.kons.capture.encodeScreenshotPng
import uk.yurin.kons.capture.persistScreenshotPng

class PortalScreenshotFilesTest {
    @Test
    fun realPngResultsHavePrivatePermissionsAndAReadableEscapedFileUri() = runBlocking {
        withStorageDirectory { root ->
            val directory = Files.createDirectory(root.resolve("截图 captures"))
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxrwxrwx"))
            val png = png()
            val service = PortalScreenshotFiles(directory)
            var result: PortalScreenshotFile? = null
            try {
                val file = service.create(png).also { result = it }
                assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(directory))
                assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file.path))
                assertTrue(Files.isRegularFile(file.path, NOFOLLOW_LINKS))
                assertEquals(directory, file.path.parent)
                val uri = URI(file.path.toUri().toASCIIString())
                assertEquals("file", uri.scheme)
                assertTrue(uri.toASCIIString().contains("%20"))
                assertTrue(uri.toASCIIString().contains("%E6%88%AA"))
                assertEquals(file.path, Path.of(uri))
                assertContentEquals(png, Files.readAllBytes(Path.of(uri)))
                assertRealPng(Files.readAllBytes(Path.of(uri)))
                assertEquals(setOf(file.path), entries(directory), "atomic persistence must not leave a temporary PNG")
            } finally {
                result?.close()
                service.closeAndAwait()
            }
            assertTrue(entries(directory).isEmpty())
        }
    }

    @Test
    fun retainedFilesSurviveRequestLikeHandleCloseUntilSessionShutdown() = runBlocking {
        withStorageDirectory { root ->
            val directory = root.resolve("retained")
            val service = PortalScreenshotFiles(directory)
            val handles = mutableListOf<PortalScreenshotFile>()
            val png = png()
            try {
                repeat(2) {
                    val file = service.create(png).also(handles::add)
                    assertFalse(file.isRetained)
                    file.retain()
                    file.close()
                    file.close()
                    file.discardAndAwait()
                    assertTrue(file.isRetained)
                    assertContentEquals(png, Files.readAllBytes(file.path))
                    assertRealPng(Files.readAllBytes(file.path))
                }
                assertEquals(handles.map { it.path }.toSet(), entries(directory))
            } finally {
                handles.forEach(PortalScreenshotFile::close)
                service.close()
                service.closeAndAwait()
            }
            handles.forEach { assertFalse(Files.exists(it.path, NOFOLLOW_LINKS)) }
            assertTrue(entries(directory).isEmpty())
        }
    }

    @Test
    fun cancelledFileCleanupPreservesOtherRequestsOtherSessionsAndPreexistingFiles() = runBlocking {
        withStorageDirectory { root ->
            val directory = Files.createDirectory(root.resolve("shared"))
            val png = png()
            val preexisting = Files.write(directory.resolve("preexisting.png"), png)
            val firstSession = PortalScreenshotFiles(directory)
            val secondSession = PortalScreenshotFiles(directory)
            val handles = mutableListOf<PortalScreenshotFile>()
            try {
                val cancelled = firstSession.create(png).also(handles::add)
                val retained = firstSession.create(png).also(handles::add)
                retained.retain()
                retained.close()
                val otherSession = secondSession.create(png).also(handles::add)
                otherSession.retain()
                otherSession.close()
                val request = launch(start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally {
                        cancelled.close()
                        cancelled.discardAndAwait()
                    }
                }
                try {
                    request.cancelAndJoin()
                    assertFalse(Files.exists(cancelled.path, NOFOLLOW_LINKS))
                    assertFalse(cancelled.isRetained)
                    assertFailsWith<IllegalStateException> { cancelled.retain() }
                    cancelled.close()
                    cancelled.discardAndAwait()
                    assertEquals(setOf(preexisting, retained.path, otherSession.path), entries(directory))
                    for (path in listOf(preexisting, retained.path, otherSession.path)) {
                        assertContentEquals(png, Files.readAllBytes(path))
                    }
                    firstSession.closeAndAwait()
                    assertFalse(Files.exists(retained.path, NOFOLLOW_LINKS))
                    assertEquals(setOf(preexisting, otherSession.path), entries(directory))
                    assertRealPng(Files.readAllBytes(otherSession.path))
                    secondSession.closeAndAwait()
                    assertEquals(setOf(preexisting), entries(directory))
                    assertContentEquals(png, Files.readAllBytes(preexisting))
                } finally {
                    withContext(NonCancellable) { request.cancelAndJoin() }
                }
            } finally {
                handles.forEach(PortalScreenshotFile::close)
                firstSession.closeAndAwait()
                secondSession.closeAndAwait()
            }
        }
    }

    @Test
    fun pendingCloseCanBeAwaitedAndDoesNotPreventAFreshRealCaptureInTheSameSession() = runBlocking {
        withStorageDirectory { root ->
            val directory = root.resolve("pending")
            val service = PortalScreenshotFiles(directory)
            val handles = mutableListOf<PortalScreenshotFile>()
            val png = png()
            try {
                val cancelled = service.create(png).also(handles::add)
                cancelled.close()
                cancelled.discardAndAwait()
                assertFalse(Files.exists(cancelled.path, NOFOLLOW_LINKS))
                assertTrue(entries(directory).isEmpty())
                val next = service.create(png).also(handles::add)
                assertTrue(next.path != cancelled.path)
                assertRealPng(Files.readAllBytes(next.path))
                assertEquals(setOf(next.path), entries(directory))
                next.discardAndAwait()
                assertFalse(Files.exists(next.path, NOFOLLOW_LINKS))
                assertTrue(entries(directory).isEmpty(), "discard must also remove every atomic-write temporary")
            } finally {
                handles.forEach(PortalScreenshotFile::close)
                service.closeAndAwait()
            }
        }
    }

    @Test
    fun anExistingDestinationIsRejectedWithoutChangingIt() = runBlocking {
        withStorageDirectory { directory ->
            val destination = Files.createDirectory(directory.resolve("existing.png"))
            val marker = Files.writeString(destination.resolve("keep.txt"), "preexisting directory")
            val png = png()
            assertFailsWith<IOException> { persistScreenshotPng(destination, png) }
            assertEquals(setOf(destination), entries(directory))
            assertEquals(setOf(marker), entries(destination))
            assertEquals("preexisting directory", Files.readString(marker))
        }
    }

    @Test
    fun aRealAtomicMoveFailureRemovesTheWrittenTemporaryPng() = runBlocking {
        withStorageDirectory { directory ->
            // Linux NAME_MAX rejects the final basename, after the ordinary temporary PNG was
            // successfully created and written inside the same directory.
            val destination = directory.resolve("${"x".repeat(300)}.png")
            assertFailsWith<IOException> { persistScreenshotPng(destination, png()) }
            assertTrue(entries(directory).isEmpty(), "a failed final rename must not leave its temporary capture")
        }
    }

    @Test
    fun symlinkAndRegularFileStorageDestinationsAreRejectedWithoutTouchingTheirContents() = runBlocking {
        withStorageDirectory { root ->
            val png = png()
            val actualDirectory = Files.createDirectory(root.resolve("actual"))
            val originalPermissions = PosixFilePermissions.fromString("rwxr-x---")
            Files.setPosixFilePermissions(actualDirectory, originalPermissions)
            val preexisting = Files.write(actualDirectory.resolve("keep.png"), png)
            val link = Files.createSymbolicLink(root.resolve("alias"), actualDirectory)
            val regularFile = Files.write(root.resolve("not-a-directory.png"), png)
            for (destination in listOf(link, regularFile)) {
                val service = PortalScreenshotFiles(destination)
                try {
                    assertFails { service.create(png) }
                } finally { service.closeAndAwait() }
                assertContentEquals(png, Files.readAllBytes(preexisting))
                assertContentEquals(png, Files.readAllBytes(regularFile))
                assertEquals(setOf(preexisting), entries(actualDirectory))
                assertEquals(originalPermissions, Files.getPosixFilePermissions(actualDirectory))
                assertTrue(Files.isSymbolicLink(link))
                assertEquals(setOf(actualDirectory, link, regularFile), entries(root))
            }
        }
    }

    @Test
    fun closingStorageRejectsLateCreatesAndNeverRecreatesOrLeaksAResult() = runBlocking {
        withStorageDirectory { root ->
            val png = png()
            for (createFirst in listOf(false, true)) {
                val directory = root.resolve(if (createFirst) "used" else "never-used")
                val service = PortalScreenshotFiles(directory)
                var handle: PortalScreenshotFile? = null
                try {
                    if (createFirst) handle = service.create(png).also { it.retain(); it.close() }
                    service.close()
                    assertFailsWith<IllegalStateException> { service.create(png) }
                    service.closeAndAwait()
                    assertFailsWith<IllegalStateException> { service.create(png) }
                    if (createFirst) {
                        assertFalse(Files.exists(handle!!.path, NOFOLLOW_LINKS))
                        assertTrue(entries(directory).isEmpty())
                    } else {
                        assertFalse(Files.exists(directory, NOFOLLOW_LINKS))
                    }
                } finally {
                    handle?.close()
                    service.closeAndAwait()
                }
            }
        }
    }

    private fun png(): ByteArray = Surface.makeRasterN32Premul(3, 2).use { surface ->
        surface.canvas.clear(Pixel)
        surface.makeImageSnapshot().use(::encodeScreenshotPng)
    }

    private fun assertRealPng(png: ByteArray) {
        Image.makeFromEncoded(png).use { image ->
            assertEquals(3, image.width)
            assertEquals(2, image.height)
            Bitmap.makeFromImage(image).use { bitmap ->
                for (y in 0 until 2) for (x in 0 until 3) assertEquals(Pixel, bitmap.getColor(x, y))
            }
        }
    }

    private fun entries(directory: Path): Set<Path> = Files.list(directory).use { it.toList().toSet() }

    private suspend fun PortalScreenshotFiles.closeAndAwait() {
        close()
        withTimeout(5_000) { awaitClosed() }
    }

    private suspend fun <T> withStorageDirectory(block: suspend (Path) -> T): T {
        val repo = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("gradlew")) }
        val artifacts = Files.createDirectories(repo.resolve("build/native-smoke/portals/screenshot-files"))
        val directory = Files.createTempDirectory(artifacts, "test-")
        return try { block(directory) } finally {
            Files.walk(directory).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    private companion object {
        const val Pixel: Int = 0xff123456.toInt()
    }
}
