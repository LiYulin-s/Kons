package uk.yurin.kons.apps

import java.nio.file.Path
import java.nio.file.Paths

/**
 * XDG Base Directory locations, resolved from an explicit environment so
 * tests can supply their own. Paths follow the spec's precedence: the user
 * directory first, then the system list.
 */
internal class XdgDirs(private val env: Map<String, String> = System.getenv()) {
    private val home: Path = Paths.get(env["HOME"] ?: System.getProperty("user.home"))

    val dataHome: Path = env["XDG_DATA_HOME"]?.takeIf { it.isAbsolutePath() }?.let(Paths::get)
        ?: home.resolve(".local/share")

    val dataDirs: List<Path> = (env["XDG_DATA_DIRS"]?.takeIf { it.isNotBlank() } ?: "/usr/local/share:/usr/share")
        .split(':').filter { it.isAbsolutePath() }.map(Paths::get)

    val configHome: Path = env["XDG_CONFIG_HOME"]?.takeIf { it.isAbsolutePath() }?.let(Paths::get)
        ?: home.resolve(".config")

    /** `$XDG_DATA_HOME` followed by `$XDG_DATA_DIRS`, highest precedence first. */
    val dataSearchPath: List<Path> get() = listOf(dataHome) + dataDirs

    /** Legacy `~/.icons` plus `icons` under every data directory, per the Icon Theme spec. */
    val iconBaseDirs: List<Path> get() = listOf(home.resolve(".icons")) + dataSearchPath.map { it.resolve("icons") }

    val pixmapDirs: List<Path> get() = listOf(Paths.get("/usr/share/pixmaps"))

    val pathDirs: List<Path> = (env["PATH"] ?: "").split(':').filter { it.isAbsolutePath() }.map(Paths::get)

    operator fun get(name: String): String? = env[name]

    private fun String.isAbsolutePath() = startsWith('/')
}
