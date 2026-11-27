package uk.yurin.kons.plugin

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import uk.yurin.kons.apps.XdgDirs

object PluginDiscovery {
    const val EnvPluginDirs: String = "KONS_PLUGIN_DIRS"

    /**
     * Resolves plugin JAR search directories in precedence order:
     * `$XDG_DATA_HOME/kons/plugins`, `$XDG_DATA_DIRS/kons/plugins`, and optional `$KONS_PLUGIN_DIRS`.
     */
    fun defaultSearchDirs(dirs: XdgDirs = XdgDirs()): List<Path> {
        val result = LinkedHashSet<Path>()
        result.add(dirs.dataHome.resolve("kons/plugins").toAbsolutePath().normalize())
        for (dataDir in dirs.dataDirs) {
            result.add(dataDir.resolve("kons/plugins").toAbsolutePath().normalize())
        }
        val extraEnv = dirs[EnvPluginDirs].orEmpty()
        for (entry in extraEnv.split(':')) {
            val trimmed = entry.trim()
            if (trimmed.isEmpty()) continue
            result.add(Paths.get(trimmed).toAbsolutePath().normalize())
        }
        return result.toList()
    }

    /** Optional read-only PEM/DER certificate directories for system/user trusted signers. */
    fun defaultTrustedCertDirs(dirs: XdgDirs = XdgDirs()): List<Path> = listOf(
        dirs.configHome.resolve("kons/trusted-certs").toAbsolutePath().normalize(),
        Paths.get("/etc/kons/trusted-certs"),
    )

    /** Discovers all `*.jar` files directly inside [searchDirs], deduplicated by canonical path. */
    fun discoverJars(searchDirs: List<Path>): List<Path> {
        val seen = LinkedHashSet<Path>()
        val jars = ArrayList<Path>()
        for (dir in searchDirs) {
            if (!Files.isDirectory(dir)) continue
            val found = runCatching {
                Files.list(dir).use { stream ->
                    stream.filter { Files.isRegularFile(it) }
                        .filter { it.fileName.toString().endsWith(".jar", ignoreCase = true) }
                        .sorted()
                        .toList()
                }
            }.getOrDefault(emptyList())
            for (jar in found) {
                val canonical = runCatching { jar.toRealPath() }.getOrElse { jar.toAbsolutePath().normalize() }
                if (seen.add(canonical)) {
                    jars.add(jar.toAbsolutePath().normalize())
                }
            }
        }
        return jars
    }
}
