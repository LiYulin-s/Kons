package uk.yurin.kons.apps

import java.io.IOException
import java.nio.file.ClosedWatchServiceException
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_DELETE
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.nio.file.StandardWatchEventKinds.OVERFLOW
import java.nio.file.WatchEvent
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.nio.file.attribute.BasicFileAttributes

/** Directories/files whose changes can alter installed applications or their icons. */
data class ApplicationWatchPaths(
    val applicationRoots: List<Path>,
    val iconRoots: List<Path>,
    val themeFiles: List<Path>,
) {
    fun normalized(): ApplicationWatchPaths = ApplicationWatchPaths(
        applicationRoots = applicationRoots.map { it.toAbsolutePath().normalize() }.distinct(),
        iconRoots = iconRoots.map { it.toAbsolutePath().normalize() }.distinct(),
        themeFiles = themeFiles.map { it.toAbsolutePath().normalize() }.distinct(),
    )

    companion object {
        fun from(dirs: XdgDirs): ApplicationWatchPaths = ApplicationWatchPaths(
            applicationRoots = dirs.dataSearchPath.map { it.resolve("applications") },
            iconRoots = dirs.iconBaseDirs + dirs.pixmapDirs,
            themeFiles = listOf(
                dirs.configHome.resolve("kdeglobals"),
                dirs.configHome.resolve("gtk-3.0/settings.ini"),
            ),
        ).normalized()
    }
}

/**
 * Watches application, icon and icon-theme locations and reports which cache
 * generation was invalidated. Callbacks run on the thread driving [run] or the
 * thread calling [registerInitialDirectories]/[setIconFiles]; the repository
 * routes them through its own serialized command queue.
 */
internal class ApplicationDirectoryWatcher(
    private val paths: ApplicationWatchPaths,
    private val onInvalidate: (Int) -> Unit,
    private val onError: (String?) -> Unit,
) : AutoCloseable {
    private data class DirInterest(
        val bits: Int = 0,
        val inRoot: Boolean = false,
        val files: Set<String> = emptySet(),
    ) {
        fun merge(bits: Int, inRoot: Boolean, file: String?): DirInterest =
            DirInterest(this.bits or bits, this.inRoot || inRoot, if (file == null) files else files + file)
    }

    private val lock = Any()
    private val registrationLock = Any()
    private var service: WatchService? = null
    private var closed = false
    private val keys = HashMap<Path, WatchKey>()
    private val keyDirs = HashMap<WatchKey, Path>()
    private val interests = HashMap<Path, DirInterest>()
    private val extraIconFiles = LinkedHashSet<Path>()
    private var reportedError: String? = null

    /** Registers current and ancestor directories; safe to call before [run]. */
    fun registerInitialDirectories() {
        syncRegistrations()
    }

    /** Adds files referenced by accepted application metadata (absolute icon paths). */
    fun setIconFiles(files: Set<Path>) {
        val normalized = LinkedHashSet(files.map { it.toAbsolutePath().normalize() })
        val changed = synchronized(lock) {
            if (closed) return
            if (extraIconFiles == normalized) {
                false
            } else {
                extraIconFiles.clear()
                extraIconFiles += normalized
                true
            }
        }
        if (changed) syncRegistrations()
    }

    /** Blocks on the watch service; returns when the watcher is closed. */
    fun run() {
        while (true) {
            val service = synchronized(lock) {
                if (closed) return
                service
            } ?: run {
                syncRegistrations()
                return
            }
            val key = try {
                service.take()
            } catch (_: ClosedWatchServiceException) {
                return
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            val dir = synchronized(lock) { keyDirs[key] }
            val interest = synchronized(lock) { dir?.let { interests[it] } }
            var invalidate = 0
            var overflow = false
            var structural = false
            for (event in key.pollEvents()) {
                if (event.kind() == OVERFLOW) {
                    overflow = true
                    continue
                }
                val name = (event.context() as? Path)?.fileName?.toString() ?: continue
                val changed = dir?.resolve(name) ?: continue
                if (event.kind() == ENTRY_CREATE || event.kind() == ENTRY_DELETE) structural = true
                if (interest != null) {
                    invalidate = invalidate or invalidateBits(interest, event.kind(), name, changed)
                }
            }
            val valid = key.reset()
            if (!valid) {
                synchronized(lock) {
                    if (dir != null) {
                        keys.remove(dir)
                        interests.remove(dir)
                    }
                    keyDirs.remove(key)
                }
                structural = true
            }
            if (overflow) {
                invalidate = invalidate or METADATA or ICONS
                structural = true
            }
            if (structural) syncRegistrations()
            if (invalidate != 0) onInvalidate(invalidate)
        }
    }

    override fun close() {
        val service = synchronized(lock) {
            if (closed) return
            closed = true
            keys.values.forEach { it.cancel() }
            keys.clear()
            keyDirs.clear()
            interests.clear()
            service.also { service = null }
        }
        try {
            service?.close()
        } catch (_: IOException) {
            // Closing the notification descriptor cannot fail usefully.
        }
    }

    private fun syncRegistrations() {
        synchronized(registrationLock) {
            val desired = desiredDirectories()
            val failures = ArrayList<String>()
            val watchService = synchronized(lock) {
                if (closed) return
                service ?: try {
                    FileSystems.getDefault().newWatchService().also { service = it }
                } catch (failure: Throwable) {
                    failures += describe(failure)
                    null
                }
            }
            if (watchService == null) {
                reportFailure(failures.joinToString("; "))
                return
            }

            val toRegister = ArrayList<Path>()
            synchronized(lock) {
                val removed = keys.keys.filter { it !in desired }
                for (dir in removed) {
                    keys.remove(dir)?.cancel()
                    interests.remove(dir)
                }
                keyDirs.entries.removeAll { (_, dir) -> dir !in keys }

                for ((dir, interest) in desired) {
                    val merged = interests[dir]
                        ?.merge(interest.bits, interest.inRoot, null)
                        ?.let { existing ->
                            interest.files.fold(existing) { acc, file ->
                                acc.merge(interest.bits, interest.inRoot, file)
                            }
                        }
                        ?: interest.files.fold(interest) { acc, file ->
                            acc.merge(interest.bits, interest.inRoot, file)
                        }
                    interests[dir] = merged
                    if (dir !in keys) toRegister.add(dir)
                }
            }

            for (dir in toRegister) {
                try {
                    val key = dir.register(watchService, ENTRY_CREATE, ENTRY_DELETE, ENTRY_MODIFY)
                    synchronized(lock) {
                        if (closed) {
                            key.cancel()
                            return
                        }
                        keys[dir] = key
                        keyDirs[key] = dir
                    }
                } catch (_: ClosedWatchServiceException) {
                    return
                } catch (failure: Throwable) {
                    failures += "$dir: ${describe(failure)}"
                    synchronized(lock) { interests.remove(dir) }
                }
            }

            reportFailure(failures.joinToString("; ").takeIf { failures.isNotEmpty() })
        }
    }

    private fun reportFailure(message: String?) {
        if (reportedError == message) return
        reportedError = message
        onError(message)
    }

    private fun desiredDirectories(): Map<Path, DirInterest> {
        val result = HashMap<Path, DirInterest>()

        fun add(dir: Path, bits: Int, inRoot: Boolean, file: String? = null) {
            val normalized = dir.toAbsolutePath().normalize()
            result[normalized] = (result[normalized] ?: DirInterest()).merge(bits, inRoot, file)
        }

        fun addAncestorChain(path: Path, bits: Int) {
            var child = path
            var current = path.parent
            while (current != null) {
                if (Files.isDirectory(current)) {
                    add(current, bits, inRoot = false, file = child.fileName?.toString())
                    return
                }
                child = current
                current = current.parent
            }
        }

        fun addRoot(root: Path, bits: Int) {
            val normalized = root.toAbsolutePath().normalize()
            normalized.parent?.let { parent ->
                if (Files.isDirectory(parent)) add(parent, bits, inRoot = false, file = normalized.fileName?.toString())
            }
            if (Files.isDirectory(normalized)) {
                walkDirectories(normalized) { dir -> add(dir, bits, inRoot = true) }
            } else {
                addAncestorChain(normalized, bits)
            }
        }

        fun addFile(file: Path, bits: Int) {
            val normalized = file.toAbsolutePath().normalize()
            val parent = normalized.parent ?: return
            if (Files.isDirectory(parent)) {
                add(parent, bits, inRoot = false, file = normalized.fileName?.toString())
            } else {
                addAncestorChain(normalized, bits)
            }
        }

        paths.applicationRoots.forEach { addRoot(it, METADATA or ICONS) }
        paths.iconRoots.forEach { addRoot(it, ICONS) }
        paths.themeFiles.forEach { addFile(it, ICONS) }
        val extra = synchronized(lock) { extraIconFiles.toList() }
        extra.forEach { addFile(it, ICONS) }
        return result
    }

    private fun walkDirectories(root: Path, visit: (Path) -> Unit) {
        try {
            Files.walkFileTree(
                root,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        visit(dir)
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                        FileVisitResult.CONTINUE
                },
            )
        } catch (_: Throwable) {
            // A partially readable tree still contributes the directories it yielded;
            // the failure is not fatal and a later resync can retry.
        }
    }

    private fun invalidateBits(
        interest: DirInterest,
        kind: WatchEvent.Kind<*>,
        name: String,
        changed: Path,
    ): Int {
        var invalidate = 0
        if (interest.bits and METADATA != 0) {
            val metadataEvent = if (interest.inRoot) {
                when (kind) {
                    ENTRY_CREATE -> name.endsWith(".desktop") || isDirectory(changed)
                    ENTRY_DELETE -> true
                    else -> name.endsWith(".desktop")
                }
            } else {
                name in interest.files
            }
            if (metadataEvent) invalidate = invalidate or METADATA or ICONS
        }
        if (interest.bits and ICONS != 0) {
            val iconEvent = if (interest.inRoot) {
                when (kind) {
                    ENTRY_CREATE, ENTRY_DELETE -> true
                    else -> name.endsWith(".png") || name.endsWith(".svg") || name.endsWith(".xpm") || name == "index.theme"
                }
            } else {
                name in interest.files
            }
            if (iconEvent) invalidate = invalidate or ICONS
        }
        return invalidate
    }

    private fun isDirectory(path: Path): Boolean = try {
        Files.isDirectory(path)
    } catch (_: Throwable) {
        false
    }

    private fun describe(failure: Throwable): String =
        failure.message?.takeIf { it.isNotBlank() } ?: failure::class.simpleName ?: "unknown error"

    companion object {
        const val METADATA = 1
        const val ICONS = 2
    }
}
