package uk.yurin.wlroots

import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * Loads the private Linux x86_64 `libwlroots-0.21.so` built from the pinned
 * wlroots source and embedded in this JAR.
 *
 * The generated `WlrootsNative` FFM bindings omit `-l :libwlroots-0.21.so` so
 * they never resolve an ABI-incompatible host `libwlroots-0.21.so` from system
 * library directories. Instead, calling [load] loads the private shared object
 * via [System.load], making its exported `wlr_*` symbols visible to
 * `WlrootsNative`'s `SymbolLookup.loaderLookup()`.
 */
public object WlrootsLibrary {
    internal const val NATIVE_RESOURCE: String = "META-INF/native/linux-x64/libwlroots-0.21.so"
    private const val NATIVE_FILE_NAME: String = "libwlroots-0.21.so"
    private const val OVERRIDE_PROPERTY: String = "kons.wlroots.library"

    @Volatile
    private var loaded: Boolean = false

    @Volatile
    private var loadFailure: Throwable? = null

    @Volatile
    private var loadedPath: Path? = null

    /**
     * Loads the private wlroots shared library once. Safe to call repeatedly
     * from any thread.
     */
    public fun load() {
        loadFailure?.let { throw it }
        if (loaded) return
        synchronized(this) {
            loadFailure?.let { throw it }
            if (loaded) return
            try {
                verifyPlatform()
                val path = resolveLibraryPath()
                System.load(path.toAbsolutePath().toString())
                loadedPath = path
                loaded = true
            } catch (failure: Throwable) {
                loadFailure = failure
                throw failure
            }
        }
    }

    internal fun loadedLibraryPath(): Path? = loadedPath

    private fun verifyPlatform() {
        val os = System.getProperty("os.name", "").lowercase(Locale.ROOT)
        val arch = System.getProperty("os.arch", "").lowercase(Locale.ROOT)
        val isLinux = "linux" in os
        val isX64 = arch == "amd64" || arch == "x86_64"
        if (!isLinux || !isX64) {
            throw UnsatisfiedLinkError(
                "Bundled wlroots only supports linux-x64, current host is $os-$arch"
            )
        }
    }

    private fun resolveLibraryPath(): Path {
        val override = System.getProperty(OVERRIDE_PROPERTY)
        if (override != null) {
            val path = Path.of(override)
            if (!path.isAbsolute || !Files.isRegularFile(path)) {
                throw UnsatisfiedLinkError(
                    "$OVERRIDE_PROPERTY must point to an existing shared library file: $override"
                )
            }
            return path
        }

        val resource = WlrootsLibrary::class.java.getResourceAsStream("/$NATIVE_RESOURCE")
            ?: throw UnsatisfiedLinkError(
                "Cannot find $NATIVE_RESOURCE on the classpath; the :wlroots JAR is incomplete"
            )

        val directory = Files.createTempDirectory("wlroots-native")
        val library = directory.resolve(NATIVE_FILE_NAME)
        directory.toFile().deleteOnExit()
        library.toFile().deleteOnExit()
        resource.use { Files.copy(it, library) }
        return library
    }
}
