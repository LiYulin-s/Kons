package uk.yurin.kons.plugin

import java.net.URLClassLoader
import java.nio.file.Path

/**
 * Isolated classloader for one trusted plugin JAR.
 *
 * - Blocks internal Kons shell, native compositor, portal, and wlroots packages so plugins
 *   remain on the public SDK boundary.
 * - Delegates JDK, Kotlin, Compose, Skiko, SLF4J, D-Bus/junixsocket (avoiding JNI double-load),
 *   and public `:kons-api` packages parent-first.
 * - Loads plugin classes and any bundled third-party dependencies child-first from the JAR.
 */
class PluginClassLoader(
    jarPath: Path,
    parent: ClassLoader = PluginClassLoader::class.java.classLoader,
) : URLClassLoader("kons-plugin-${jarPath.fileName}", arrayOf(jarPath.toUri().toURL()), parent) {

    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        synchronized(getClassLoadingLock(name)) {
            findLoadedClass(name)?.let { loaded ->
                if (resolve) resolveClass(loaded)
                return loaded
            }

            if (isBlockedHostPackage(name)) {
                throw ClassNotFoundException("Plugin access to internal host class '$name' is denied")
            }

            if (isParentFirstPackage(name)) {
                return super.loadClass(name, resolve)
            }

            val local = try {
                findClass(name)
            } catch (_: ClassNotFoundException) {
                null
            }
            if (local != null) {
                if (resolve) resolveClass(local)
                return local
            }

            return super.loadClass(name, resolve)
        }
    }

    companion object {
        private val BlockedPrefixes = listOf(
            "uk.yurin.kons.shell.",
            "uk.yurin.kons.runtime.",
            "uk.yurin.kons.portal.",
            "uk.yurin.kons.input.",
            "uk.yurin.kons.inputmethod.",
            "uk.yurin.kons.pipewire.",
            "uk.yurin.kons.capture.",
            "uk.yurin.kons.window.Native",
            "uk.yurin.wlroots.",
        )

        private val ParentFirstPrefixes = listOf(
            "java.",
            "javax.",
            "sun.",
            "jdk.",
            "kotlin.",
            "kotlinx.",
            "androidx.compose.",
            "androidx.lifecycle.",
            "org.jetbrains.compose.",
            "org.jetbrains.skia.",
            "org.jetbrains.skiko.",
            "org.slf4j.",
            "org.freedesktop.dbus.",
            "org.newsclub.",
            "uk.yurin.kons.applet.",
            "uk.yurin.kons.apps.",
            "uk.yurin.kons.config.",
            "uk.yurin.kons.keybind.",
            "uk.yurin.kons.launcher.",
            "uk.yurin.kons.layout.",
            "uk.yurin.kons.plugin.",
            "uk.yurin.kons.scope.",
            "uk.yurin.kons.wallpaper.",
            "uk.yurin.kons.window.",
        )

        internal fun isBlockedHostPackage(name: String): Boolean =
            BlockedPrefixes.any { name.startsWith(it) }

        internal fun isParentFirstPackage(name: String): Boolean =
            ParentFirstPrefixes.any { name.startsWith(it) }
    }
}
