package uk.yurin.kons.apps

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readLines
import kotlin.math.abs

/** One icon directory of a theme, from `index.theme` (Icon Theme spec 0.13). */
internal data class IconDirectory(
    val path: String,
    val size: Int,
    val scale: Int = 1,
    val type: Type = Type.Threshold,
    val minSize: Int = size,
    val maxSize: Int = size,
    val threshold: Int = 2,
) {
    enum class Type { Fixed, Scalable, Threshold }

    fun matchesSize(iconSize: Int, iconScale: Int): Boolean {
        if (scale != iconScale) return false
        return when (type) {
            Type.Fixed -> size == iconSize
            Type.Scalable -> iconSize in minSize..maxSize
            Type.Threshold -> iconSize in (size - threshold)..(size + threshold)
        }
    }

    fun sizeDistance(iconSize: Int, iconScale: Int): Int {
        val target = iconSize * iconScale
        return when (type) {
            Type.Fixed -> abs(size * scale - target)
            Type.Scalable -> when {
                target < minSize * scale -> minSize * scale - target
                target > maxSize * scale -> target - maxSize * scale
                else -> 0
            }
            Type.Threshold -> when {
                target < (size - threshold) * scale -> minSize * scale - target
                target > (size + threshold) * scale -> target - maxSize * scale
                else -> 0
            }
        }
    }
}

internal data class IconThemeIndex(val name: String, val inherits: List<String>, val directories: List<IconDirectory>)

/**
 * Freedesktop icon lookup: the configured theme, its `Inherits` chain, then
 * `hicolor`, then unthemed pixmaps. Directory listings are read once and
 * cached, so a lookup is set membership rather than hundreds of `stat` calls.
 */
internal class IconThemeResolver(
    private val dirs: XdgDirs = XdgDirs(),
    themeName: String? = null,
) {
    private val extensions = listOf("png", "svg")
    private val indexes = ConcurrentHashMap<String, IconThemeIndex?>()
    private val listings = ConcurrentHashMap<Path, Set<String>>()
    private val resolved = ConcurrentHashMap<Pair<String, Int>, Path?>()

    val theme: String = themeName ?: detectTheme(dirs)

    /** Resolved file for [icon] (a name or an absolute path) at [size] px, or null. */
    fun resolve(icon: String, size: Int, scale: Int = 1): Path? {
        if (icon.startsWith('/')) return Path.of(icon).takeIf { it.isRegularFile() }
        val name = icon.removeSuffix(".png").removeSuffix(".svg").removeSuffix(".xpm")
        return resolved.getOrPut(name to size * scale) { lookup(name, size, scale) ?: NOT_FOUND }
            .takeIf { it != NOT_FOUND }
    }

    private fun lookup(name: String, size: Int, scale: Int): Path? {
        val visited = HashSet<String>()
        for (theme in themeChain(theme, visited) + listOf("hicolor").filter { it !in visited }) {
            lookupInTheme(theme, name, size, scale)?.let { return it }
        }
        for (dir in dirs.iconBaseDirs + dirs.pixmapDirs) {
            val files = listing(dir)
            for (ext in extensions) if ("$name.$ext" in files) return dir.resolve("$name.$ext")
        }
        return null
    }

    private fun themeChain(theme: String, visited: MutableSet<String>): List<String> {
        if (!visited.add(theme)) return emptyList()
        val index = index(theme) ?: return emptyList()
        return listOf(theme) + index.inherits.flatMap { themeChain(it, visited) }
    }

    private fun lookupInTheme(theme: String, name: String, size: Int, scale: Int): Path? {
        val index = index(theme) ?: return null
        val bases = dirs.iconBaseDirs.map { it.resolve(theme) }.filter { it.isDirectory() }
        var closest: Path? = null
        var closestDistance = Int.MAX_VALUE
        for (directory in index.directories) {
            val exact = directory.matchesSize(size, scale)
            val distance = if (exact) 0 else directory.sizeDistance(size, scale)
            if (!exact && distance >= closestDistance) continue
            for (base in bases) {
                val dir = base.resolve(directory.path)
                val files = listing(dir)
                for (ext in extensions) {
                    if ("$name.$ext" !in files) continue
                    if (exact) return dir.resolve("$name.$ext")
                    closest = dir.resolve("$name.$ext")
                    closestDistance = distance
                }
            }
        }
        return closest
    }

    fun index(theme: String): IconThemeIndex? = indexes.getOrPut(theme) {
        val file = dirs.iconBaseDirs.map { it.resolve(theme).resolve("index.theme") }.firstOrNull { it.isRegularFile() }
        file?.let { runCatching { parseIndex(theme, it.readLines()) }.getOrNull() } ?: MISSING
    }.takeIf { it !== MISSING }

    private fun listing(dir: Path): Set<String> = listings.getOrPut(dir) {
        if (!dir.isDirectory()) emptySet()
        else runCatching { Files.list(dir).use { s -> s.map { it.name }.toList().toHashSet() } }.getOrDefault(emptySet())
    }

    companion object {
        private val NOT_FOUND: Path = Path.of("")
        private val MISSING = IconThemeIndex("", emptyList(), emptyList())

        fun parseIndex(theme: String, lines: List<String>): IconThemeIndex {
            val groups = LinkedHashMap<String, MutableMap<String, String>>()
            var current: MutableMap<String, String>? = null
            for (raw in lines) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith('#')) continue
                if (line.startsWith('[') && line.endsWith(']')) {
                    current = groups.getOrPut(line.substring(1, line.length - 1)) { LinkedHashMap() }
                    continue
                }
                val eq = line.indexOf('=')
                if (eq > 0) current?.putIfAbsent(line.substring(0, eq).trim(), line.substring(eq + 1).trim())
            }
            val head = groups["Icon Theme"].orEmpty()
            fun list(key: String) = head[key].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val directories = (list("Directories") + list("ScaledDirectories")).distinct().mapNotNull { path ->
                val group = groups[path] ?: return@mapNotNull null
                val size = group["Size"]?.toIntOrNull() ?: return@mapNotNull null
                IconDirectory(
                    path = path,
                    size = size,
                    scale = group["Scale"]?.toIntOrNull() ?: 1,
                    type = when (group["Type"]) {
                        "Fixed" -> IconDirectory.Type.Fixed
                        "Scalable" -> IconDirectory.Type.Scalable
                        else -> IconDirectory.Type.Threshold
                    },
                    minSize = group["MinSize"]?.toIntOrNull() ?: size,
                    maxSize = group["MaxSize"]?.toIntOrNull() ?: size,
                    threshold = group["Threshold"]?.toIntOrNull() ?: 2,
                )
            }
            return IconThemeIndex(theme, list("Inherits"), directories)
        }

        /**
         * `KONS_ICON_THEME`, then KDE's `kdeglobals [Icons] Theme`, then GTK's
         * `gtk-icon-theme-name`, then Plasma's default `breeze` on KDE, else `hicolor`.
         */
        fun detectTheme(dirs: XdgDirs): String {
            dirs["KONS_ICON_THEME"]?.takeIf { it.isNotBlank() }?.let { return it }
            iniValue(dirs.configHome.resolve("kdeglobals"), "Icons", "Theme")?.let { return it }
            iniValue(dirs.configHome.resolve("gtk-3.0/settings.ini"), "Settings", "gtk-icon-theme-name")?.let { return it }
            if (dirs["XDG_CURRENT_DESKTOP"]?.split(':')?.contains("KDE") == true) return "breeze"
            return "hicolor"
        }

        private fun iniValue(file: Path, group: String, key: String): String? {
            if (!file.isRegularFile()) return null
            var inGroup = false
            for (raw in runCatching { file.readLines() }.getOrDefault(emptyList())) {
                val line = raw.trim()
                if (line.startsWith('[')) { inGroup = line == "[$group]"; continue }
                if (inGroup && line.startsWith("$key=")) return line.substringAfter('=').trim().takeIf { it.isNotEmpty() }
            }
            return null
        }
    }
}
