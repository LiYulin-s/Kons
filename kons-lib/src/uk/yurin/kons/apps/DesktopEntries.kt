package uk.yurin.kons.apps

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.isExecutable
import kotlin.io.path.isRegularFile
import kotlin.io.path.readLines
import kotlin.io.path.relativeTo

/** Display metadata for an installed application, independent of launcher visibility or Exec. */
data class DesktopApplicationMetadata(val id: String, val name: String, val icon: String?)

/**
 * Freedesktop Desktop Entry support (spec 1.5): parsing, localization,
 * visibility rules and Exec expansion. Only the `[Desktop Entry]` group is
 * read; `[Desktop Action …]` groups carry their own Name/Exec and are ignored.
 */
object DesktopEntries {
    /**
     * Raw keys of the `[Desktop Entry]` group. Later duplicates are ignored as
     * the spec forbids them; comments and other groups are skipped.
     */
    fun parseGroup(lines: List<String>): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        var inEntry = false
        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith('#')) continue
            if (line.startsWith('[')) {
                inEntry = line == "[Desktop Entry]"
                continue
            }
            if (!inEntry) continue
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            result.putIfAbsent(line.substring(0, eq).trim(), line.substring(eq + 1).trim())
        }
        return result
    }

    /** Applies the spec's `\s \n \t \r \\` escapes of `string`/`localestring` values. */
    fun unescape(value: String): String {
        if ('\\' !in value) return value
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '\\' && i + 1 < value.length) {
                when (val n = value[i + 1]) {
                    's' -> out.append(' ')
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    'r' -> out.append('\r')
                    '\\' -> out.append('\\')
                    else -> out.append('\\').append(n)
                }
                i += 2
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    /** `;`-separated list values; `\;` is a literal semicolon. */
    fun splitList(value: String?): List<String> {
        if (value.isNullOrEmpty()) return emptyList()
        val items = ArrayList<String>()
        val current = StringBuilder()
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '\\' && i + 1 < value.length && value[i + 1] == ';') {
                current.append(';'); i += 2; continue
            }
            if (c == ';') {
                items += unescape(current.toString()); current.clear()
            } else {
                current.append(c)
            }
            i++
        }
        if (current.isNotEmpty()) items += unescape(current.toString())
        return items.filter { it.isNotEmpty() }
    }

    /**
     * Locale keys to try, most specific first, for a POSIX locale such as
     * `zh_CN.UTF-8@modifier`: lang_COUNTRY@MODIFIER, lang_COUNTRY,
     * lang@MODIFIER, lang. The encoding is ignored.
     */
    fun localeCandidates(locale: String?): List<String> {
        if (locale.isNullOrBlank() || locale == "C" || locale == "POSIX") return emptyList()
        val modifier = locale.substringAfter('@', "").takeIf { it.isNotEmpty() }
        val base = locale.substringBefore('@').substringBefore('.')
        val lang = base.substringBefore('_')
        val country = base.substringAfter('_', "").takeIf { it.isNotEmpty() }
        return buildList {
            if (country != null && modifier != null) add("${lang}_$country@$modifier")
            if (country != null) add("${lang}_$country")
            if (modifier != null) add("$lang@$modifier")
            add(lang)
        }
    }

    fun localized(group: Map<String, String>, key: String, locales: List<String>): String? {
        for (locale in locales) group["$key[$locale]"]?.let { return unescape(it) }
        return group[key]?.let(::unescape)
    }

    /** Process locale per POSIX precedence for messages. */
    fun messagesLocale(env: Map<String, String>): String? =
        env["LC_ALL"]?.takeIf { it.isNotEmpty() }
            ?: env["LC_MESSAGES"]?.takeIf { it.isNotEmpty() }
            ?: env["LANG"]?.takeIf { it.isNotEmpty() }

    /**
     * Converts a parsed group to a launchable app, or null when the entry is
     * not an application, has no Exec, or must not be shown in [desktops].
     * `Hidden` entries are handled by the scanner because they also mask
     * lower-precedence files with the same ID.
     */
    fun toApp(
        id: String,
        source: Path,
        group: Map<String, String>,
        locales: List<String>,
        desktops: List<String>,
        isExecutable: (String) -> Boolean,
    ): DesktopApp? {
        if (group["Type"] != "Application") return null
        if (group["NoDisplay"] == "true" || group["Hidden"] == "true") return null
        val exec = group["Exec"]?.let(::unescape)?.takeIf { it.isNotBlank() } ?: return null
        val onlyShowIn = splitList(group["OnlyShowIn"])
        if (onlyShowIn.isNotEmpty() && onlyShowIn.none { it in desktops }) return null
        if (splitList(group["NotShowIn"]).any { it in desktops }) return null
        group["TryExec"]?.let(::unescape)?.takeIf { it.isNotBlank() }?.let { if (!isExecutable(it)) return null }
        val name = localized(group, "Name", locales)?.takeIf { it.isNotBlank() } ?: return null
        return DesktopApp(
            id = id,
            name = name,
            genericName = localized(group, "GenericName", locales),
            comment = localized(group, "Comment", locales),
            icon = group["Icon"]?.let(::unescape)?.takeIf { it.isNotBlank() },
            exec = exec,
            workingDirectory = group["Path"]?.let(::unescape)?.takeIf { it.isNotBlank() },
            terminal = group["Terminal"] == "true",
            keywords = (locales.firstNotNullOfOrNull { group["Keywords[$it]"] } ?: group["Keywords"]).let(::splitList),
            categories = splitList(group["Categories"]),
            source = source,
        )
    }

    /** A frontend-nominated handler may be NoDisplay or activate exclusively over D-Bus. */
    fun toMetadata(
        id: String,
        group: Map<String, String>,
        locales: List<String>,
        isExecutable: (String) -> Boolean,
    ): DesktopApplicationMetadata? {
        if (group["Type"] != "Application" || group["Hidden"] == "true") return null
        if (group["Exec"]?.let(::unescape).isNullOrBlank() && group["DBusActivatable"] != "true") return null
        group["TryExec"]?.let(::unescape)?.takeIf { it.isNotBlank() }?.let { if (!isExecutable(it)) return null }
        val name = localized(group, "Name", locales)?.takeIf { it.isNotBlank() } ?: return null
        return DesktopApplicationMetadata(id, name, group["Icon"]?.let(::unescape)?.takeIf { it.isNotBlank() })
    }

    /**
     * Splits an Exec value into arguments using the spec's quoting rules:
     * double quotes group, and inside them `\"`, `` \` ``, `\$` and `\\`
     * escape. Field codes are expanded by [expandFieldCodes].
     */
    fun tokenizeExec(exec: String): List<String> {
        val args = ArrayList<String>()
        val current = StringBuilder()
        var inQuotes = false
        var hasToken = false
        var i = 0
        while (i < exec.length) {
            val c = exec[i]
            when {
                inQuotes && c == '\\' && i + 1 < exec.length && exec[i + 1] in "\"`$\\" -> {
                    current.append(exec[i + 1]); i++
                }
                c == '"' -> { inQuotes = !inQuotes; hasToken = true }
                !inQuotes && (c == ' ' || c == '\t') -> {
                    if (hasToken) { args += current.toString(); current.clear(); hasToken = false }
                }
                else -> { current.append(c); hasToken = true }
            }
            i++
        }
        if (hasToken) args += current.toString()
        return args
    }

    /**
     * Expands field codes for a launch without files or URLs: `%f %F %u %U`
     * and the deprecated codes are removed, `%i` becomes `--icon <Icon>`,
     * `%c` the translated name, `%k` the desktop file path and `%%` a `%`.
     */
    fun expandFieldCodes(args: List<String>, app: DesktopApp): List<String> {
        val out = ArrayList<String>(args.size)
        for (arg in args) {
            when (arg) {
                "%f", "%F", "%u", "%U", "%d", "%D", "%n", "%N", "%v", "%m" -> Unit
                "%i" -> app.icon?.let { icon -> out += "--icon"; out += icon }
                else -> {
                    val expanded = StringBuilder()
                    var i = 0
                    while (i < arg.length) {
                        val c = arg[i]
                        if (c == '%' && i + 1 < arg.length) {
                            when (arg[i + 1]) {
                                '%' -> expanded.append('%')
                                'c' -> expanded.append(app.name)
                                'k' -> expanded.append(app.source.toString())
                                else -> Unit
                            }
                            i += 2
                        } else {
                            expanded.append(c); i++
                        }
                    }
                    if (expanded.isNotEmpty()) out += expanded.toString()
                }
            }
        }
        return out
    }
}

/**
 * Collects applications from `applications/` under every XDG data directory.
 * A desktop file ID found in a higher-precedence directory wins, including a
 * `Hidden=true` file, which deletes the ID; within one directory, IDs come
 * from the relative path with `/` replaced by `-`.
 */
class DesktopAppScanner(
    private val dirs: XdgDirs = XdgDirs(),
    /** Desktop names matched by OnlyShowIn/NotShowIn; the consumer owns this policy. */
    private val desktops: List<String>,
) {
    private val locales = DesktopEntries.localeCandidates(DesktopEntries.messagesLocale(envOf(dirs)))
    private class Index(val sources: Map<String, Path>) {
        val metadata = java.util.concurrent.ConcurrentHashMap<String, MetadataResult>()
    }

    private data class MetadataResult(val value: DesktopApplicationMetadata?)

    @Volatile
    private var index = Index(emptyMap())


    fun scan(): List<DesktopApp> {
        val sources = LinkedHashMap<String, Path>()
        val apps = ArrayList<DesktopApp>()
        for (base in dirs.dataSearchPath) {
            val root = base.resolve("applications")
            if (!root.isDirectory()) continue
            val files = runCatching {
                Files.walk(root).use { stream ->
                    stream.filter { it.isRegularFile() && it.extension == "desktop" }.sorted().toList()
                }
            }.getOrDefault(emptyList())
            for (file in files) {
                val id = file.relativeTo(root).toString().replace('/', '-')
                if (sources.putIfAbsent(id, file) != null) continue
                val group = runCatching { DesktopEntries.parseGroup(file.readLines()) }.getOrNull() ?: continue
                DesktopEntries.toApp(id, file, group, locales, desktops, ::isExecutable)?.let(apps::add)
            }
        }
        index = Index(sources)
        return apps.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }

    /**
     * Looks up nominated IDs against the last scan's complete precedence index, including tombstones.
     * Keys preserve the caller's spelling; values carry the actual desktop-file ID. Never reconstruct
     * a path from hyphens: a literal `vendor-tool.desktop` and `vendor/tool.desktop` are ambiguous.
     * This performs file IO and belongs on the repository's IO dispatcher.
     */
    fun lookupMetadata(ids: List<String>): Map<String, DesktopApplicationMetadata> {
        val current = index
        return buildMap {
            for (requested in ids) {
                val id = when {
                    requested in current.sources -> requested
                    !requested.endsWith(".desktop") && "$requested.desktop" in current.sources -> "$requested.desktop"
                    else -> continue
                }
                val metadata = current.metadata.computeIfAbsent(id) {
                    val group = runCatching { DesktopEntries.parseGroup(current.sources.getValue(id).readLines()) }.getOrNull()
                    MetadataResult(group?.let { DesktopEntries.toMetadata(id, it, locales, ::isExecutable) })
                }.value
                if (metadata != null) put(requested, metadata)
            }
        }
    }

    /** TryExec: an absolute executable path or a name found executable on `PATH`. */
    fun isExecutable(program: String): Boolean =
        if (program.startsWith('/')) Path.of(program).isExecutable()
        else dirs.pathDirs.any { it.resolve(program).let { p -> p.isRegularFile() && p.isExecutable() } }

    private fun envOf(dirs: XdgDirs): Map<String, String> =
        listOf("LC_ALL", "LC_MESSAGES", "LANG").mapNotNull { key -> dirs[key]?.let { key to it } }.toMap()
}

/** Case-insensitive search over name, generic name, keywords and ID; prefix matches rank first. */
fun List<DesktopApp>.search(query: String): List<DesktopApp> {
    val q = query.trim()
    if (q.isEmpty()) return this
    fun score(app: DesktopApp): Int? = when {
        app.name.startsWith(q, ignoreCase = true) -> 0
        app.name.contains(q, ignoreCase = true) -> 1
        app.genericName?.contains(q, ignoreCase = true) == true -> 2
        app.keywords.any { it.contains(q, ignoreCase = true) } -> 3
        app.id.contains(q, ignoreCase = true) -> 4
        else -> null
    }
    return mapNotNull { app -> score(app)?.let { it to app } }.sortedBy { it.first }.map { it.second }
}
