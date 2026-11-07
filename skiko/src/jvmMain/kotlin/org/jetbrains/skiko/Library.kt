package org.jetbrains.skiko

import java.nio.file.Files

/**
 * Loads the Linux x86_64 native Skia/JNI library embedded in this jar.
 *
 * The library is shipped as `META-INF/native/linux-x64/libskiko-linux-x64.so`
 * and is extracted to a private temporary directory before `System.load`,
 * because the JVM requires a filesystem path. No AWT, `java.library.path`
 * lookup, or Maven-local runtime artifact is involved.
 */
object Library {
    internal const val NATIVE_RESOURCE = "META-INF/native/linux-x64/libskiko-linux-x64.so"
    private const val NATIVE_FILE_NAME = "libskiko-linux-x64.so"

    @Volatile
    private var loaded = false

    @Volatile
    private var loadFailure: Throwable? = null

    @Volatile
    private var loadingThread: Thread? = null

    /**
     * Loads the native library once. Recursive calls from class initializers
     * triggered by `_nAfterLoad()` on the loading thread return immediately.
     */
    fun load() {
        loadFailure?.let { throw it }
        if (loaded) return
        synchronized(this) {
            loadFailure?.let { throw it }
            if (loaded) return
            if (loadingThread === Thread.currentThread()) return
            if (hostOs != OS.Linux || hostArch != Arch.X64) {
                throw LibraryLoadException(
                    "This Skiko build only supports linux-x64, current host is ${hostOs.id}-${hostArch.id}"
                )
            }
            loadingThread = Thread.currentThread()
            try {
                val directory = Files.createTempDirectory("skiko-native")
                val library = directory.resolve(NATIVE_FILE_NAME)
                directory.toFile().deleteOnExit()
                library.toFile().deleteOnExit()
                val resource = Library::class.java.getResourceAsStream("/$NATIVE_RESOURCE")
                    ?: throw LibraryLoadException(
                        "Cannot find $NATIVE_RESOURCE in the classpath; the skiko jar is incomplete"
                    )
                resource.use { Files.copy(it, library) }
                try {
                    System.load(library.toAbsolutePath().toString())
                } catch (failure: UnsatisfiedLinkError) {
                    throw LibraryLoadException("Failed to load $library", cause = failure)
                }
                org.jetbrains.skia.impl.Library._nAfterLoad()
                loaded = true
            } catch (failure: Throwable) {
                loadFailure = failure
                throw failure
            } finally {
                loadingThread = null
            }
        }
    }
}
