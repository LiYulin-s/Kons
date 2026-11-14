package uk.yurin.kons.portal.screenshot

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uk.yurin.kons.apps.XdgDirs
import uk.yurin.kons.capture.persistScreenshotPng

fun defaultPortalScreenshotsDir(dirs: XdgDirs = XdgDirs()): Path {
    val home = dirs["HOME"] ?: System.getProperty("user.home")
    val cache = dirs["XDG_CACHE_HOME"]?.takeIf { it.startsWith('/') } ?: "$home/.cache"
    return Path.of(cache).resolve("kons/portal/screenshots")
}

/**
 * Owns only the files this shell session created, never an entire cache directory. Successful
 * results survive Request completion and frontend document export, until shell-session shutdown.
 * File operations are serialized on IO, including cancellation and shutdown cleanup.
 */
class PortalScreenshotFiles(
    private val directory: Path = defaultPortalScreenshotsDir(),
) : AutoCloseable {
    private val job = SupervisorJob()
    private val io = CoroutineScope(job + Dispatchers.IO)
    private val mutex = Mutex()
    private val files = LinkedHashSet<Path>()
    private val closed = AtomicBoolean()
    private val stopped = CompletableDeferred<Unit>()
    private var cleanupFailure: Throwable? = null

    /** Non-cancellable delivery ensures a completed file always has a caller-owned cleanup lease. */
    internal suspend fun create(png: ByteArray): PortalScreenshotFile = withContext(NonCancellable) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                check(!closed.get()) { "Screenshot storage is closed" }
                prepareDirectory()
                val target = directory.resolve("${UUID.randomUUID()}.png")
                persistScreenshotPng(target, png, attributes = arrayOf(PrivateFile))
                files.add(target)
                PortalScreenshotFile(this@PortalScreenshotFiles, target)
            }
        }
    }

    internal fun discard(path: Path) {
        if (closed.get()) return // shutdown already owns every registered path
        io.launch {
            mutex.withLock {
                if (files.remove(path)) {
                    try {
                        Files.deleteIfExists(path)
                    } catch (error: Throwable) {
                        files.add(path)
                        recordFailure(error)
                    }
                }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        io.launch {
            mutex.withLock {
                for (path in files) {
                    try { Files.deleteIfExists(path) } catch (error: Throwable) { recordFailure(error) }
                }
                files.clear()
            }
            stopped.complete(Unit)
            job.complete()
        }
    }

    internal suspend fun discardAndAwait(path: Path) = withContext(NonCancellable) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (files.remove(path)) {
                    try {
                        Files.deleteIfExists(path)
                    } catch (error: Throwable) {
                        files.add(path)
                        throw error
                    }
                }
            }
        }
    }

    suspend fun awaitClosed() {
        stopped.await()
        job.join()
        cleanupFailure?.let { throw it }
    }

    private fun prepareDirectory() {
        require(directory.isAbsolute) { "Portal screenshot storage must be absolute" }
        Files.createDirectories(directory, PrivateDirectory)
        check(!Files.isSymbolicLink(directory) && Files.isDirectory(directory, NOFOLLOW_LINKS)) {
            "Portal screenshot storage must be a real directory"
        }
        val uid = Files.getAttribute(Path.of("/proc/self"), "unix:uid")
        check(Files.getAttribute(directory, "unix:uid", NOFOLLOW_LINKS) == uid) {
            "Portal screenshot storage must belong to this user"
        }
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"))
    }

    private fun recordFailure(error: Throwable) {
        val previous = cleanupFailure
        if (previous == null) cleanupFailure = error else if (previous !== error) previous.addSuppressed(error)
    }

    private companion object {
        val PrivateDirectory = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
        val PrivateFile = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
    }
}

/** Pending results delete only their own file; completion transfers retention to the session. */
internal class PortalScreenshotFile(private val owner: PortalScreenshotFiles, val path: Path) : AutoCloseable {
    private var retained = false
    private var closed = false
    val isRetained: Boolean get() = retained
    fun retain() {
        check(!closed) { "A discarded screenshot cannot be retained" }
        retained = true
    }
    override fun close() {
        if (closed) return
        closed = true
        if (!retained) owner.discard(path)
    }
    suspend fun discardAndAwait() {
        if (!retained) {
            closed = true
            owner.discardAndAwait(path)
        }
    }
}
