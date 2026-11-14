package uk.yurin.kons.portal.filechooser

import java.net.URI
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.PathMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uk.yurin.kons.apps.XdgDirs

/** Decode the wire's Unix bytes without passing them through a UTF-8 display string. */
internal fun unixPortalPath(bytes: ByteArray): Path {
    val length = unixPayloadLength(bytes)
    require(length > 0 && bytes[0] == '/'.code.toByte()) { "A suggested path must be absolute" }
    return unixPathFromBytes(bytes, length, relative = false)
}

internal fun unixPortalFileName(bytes: ByteArray): Path {
    val length = unixPayloadLength(bytes)
    require(length > 0 && (0 until length).none { bytes[it] == '/'.code.toByte() }) {
        "A file name must be one relative path component"
    }
    require(!(length == 1 && bytes[0] == '.'.code.toByte()) &&
        !(length == 2 && bytes[0] == '.'.code.toByte() && bytes[1] == '.'.code.toByte())) {
        "A file name cannot be . or .."
    }
    return unixPathFromBytes(bytes, length, relative = true).fileName
}

private fun unixPayloadLength(bytes: ByteArray): Int {
    require(bytes.isNotEmpty() && bytes.last() == 0.toByte()) { "A Unix path must have one trailing NUL" }
    require((0 until bytes.lastIndex).none { bytes[it] == 0.toByte() }) { "A Unix path cannot contain an embedded NUL" }
    return bytes.lastIndex
}

private fun unixPathFromBytes(bytes: ByteArray, length: Int, relative: Boolean): Path {
    val hex = "0123456789ABCDEF"
    val uri = buildString(8 + length * 3) {
        append("file://")
        if (relative) append('/')
        for (index in 0 until length) {
            val value = bytes[index].toInt() and 0xff
            if (value == '/'.code) append('/') else {
                append('%')
                append(hex[value ushr 4])
                append(hex[value and 15])
            }
        }
    }
    return Path.of(URI.create(uri))
}

internal fun validateFileChooserParameters(parameters: FileChooserParameters) {
    require(parameters.currentFolder == null || parameters.currentFolder.isAbsolute) { "current_folder must be absolute" }
    require(parameters.currentFile == null || parameters.currentFile.isAbsolute) { "current_file must be absolute" }
    require(parameters.mode == FileChooserMode.OpenFile || (!parameters.multiple && !parameters.directory)) {
        "multiple and directory only apply to OpenFile"
    }
    require(parameters.mode == FileChooserMode.SaveFiles || parameters.files.isEmpty()) { "files only applies to SaveFiles" }
    if (parameters.mode == FileChooserMode.SaveFiles) {
        require(parameters.files.isNotEmpty()) { "SaveFiles needs at least one file name" }
        parameters.files.forEach(::validatePortalFileName)
    }
    parameters.currentName?.let {
        require('/' !in it) { "A suggested file name cannot contain a directory separator" }
        if (it.isNotEmpty()) validatePortalFileName(Path.of(it))
    }
    fileChooserFilters(parameters).forEach(::compilePortalFileFilter)
    require(parameters.choices.map { it.id }.distinct().size == parameters.choices.size) { "Choice IDs must be unique" }
    for (choice in parameters.choices) {
        require(choice.id.isNotEmpty() && choice.label.isNotEmpty()) { "Choices need an ID and label" }
        require(choice.options.map { it.id }.distinct().size == choice.options.size) { "Choice option IDs must be unique" }
        require(choice.options.all { it.id.isNotEmpty() && it.label.isNotEmpty() }) { "Choice options need an ID and label" }
        require(choice.selected.isEmpty() || if (choice.options.isEmpty()) {
            choice.selected == "true" || choice.selected == "false"
        } else choice.options.any { it.id == choice.selected }) { "Invalid initial choice value" }
    }
}

internal fun validatePortalFileName(name: Path) {
    require(!name.isAbsolute && name.nameCount == 1 && name.toString().isNotEmpty() &&
        name != Path.of(".") && name != Path.of("..")) { "A file name must be one nonempty relative component, not . or .." }
}

/** The spec recommends filter membership, but also permits an unconditional current filter. */
fun fileChooserFilters(parameters: FileChooserParameters): List<PortalFileFilter> =
    if (parameters.currentFilter == null || parameters.currentFilter in parameters.filters) parameters.filters
    else parameters.filters + parameters.currentFilter

internal fun compilePortalFileFilter(filter: PortalFileFilter): (FileChooserEntry) -> Boolean {
    val rules: List<(FileChooserEntry) -> Boolean> = filter.rules.map { rule ->
        require(rule.pattern.isNotEmpty() && '\u0000' !in rule.pattern) { "A filter rule cannot be empty or contain NUL" }
        when (rule.type) {
            PortalFileFilterType.Glob -> {
                val matcher: PathMatcher = FileSystems.getDefault().getPathMatcher("glob:${rule.pattern}")
                val matches: (FileChooserEntry) -> Boolean = { matcher.matches(it.path.fileName) }
                matches
            }
            PortalFileFilterType.Mime -> {
                val parts = rule.pattern.split('/')
                val token = Regex("[A-Za-z0-9!#$%&'+.^_`|~-]+")
                require(parts.size == 2 && token.matches(parts[0]) && (parts[1] == "*" || token.matches(parts[1]))) {
                    "Invalid MIME filter ${rule.pattern}"
                }
                val prefix = if (parts[1] == "*") "${parts[0]}/" else null
                val matches: (FileChooserEntry) -> Boolean = { entry ->
                    entry.mimeType?.let { type -> if (prefix != null) type.startsWith(prefix, ignoreCase = true) else type.equals(rule.pattern, ignoreCase = true) } == true
                }
                matches
            }
        }
    }
    return { entry -> entry.directory || rules.any { it(entry) } }
}

/** Filesystem work is always dispatched away from the compositor owner. No method mutates files. */
class FileChooserFiles(
    val home: Path = Path.of(XdgDirs()["HOME"] ?: System.getProperty("user.home")).toAbsolutePath(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    suspend fun readDirectory(path: Path): List<FileChooserEntry> = withContext(ioDispatcher) {
        require(path.isAbsolute) { "The directory must be absolute" }
        require(Files.isDirectory(path)) { "Not a directory: $path" }
        if (!Files.isReadable(path) || !Files.isExecutable(path)) throw AccessDeniedException(path.toString())
        Files.newDirectoryStream(path).use { stream ->
            stream.map { entry ->
                val directory = Files.isDirectory(entry)
                FileChooserEntry(entry, directory, Files.isHidden(entry), if (directory) null else Files.probeContentType(entry))
            }.sortedWith(compareByDescending<FileChooserEntry> { it.directory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
                .thenBy { it.path })
        }
    }

    internal suspend fun initialLocation(parameters: FileChooserParameters): FileChooserInitialLocation = withContext(ioDispatcher) {
        val suggested = parameters.currentFile.takeIf { parameters.mode == FileChooserMode.SaveFile }
        val current = suggested?.takeIf { Files.isRegularFile(it) && Files.isReadable(it) }
        FileChooserInitialLocation(
            directory = current?.parent ?: parameters.currentFolder ?: home,
            fileName = current?.fileName,
            warning = if (suggested != null && current == null) "建议的文件不可读或不存在，已使用备用位置：$suggested" else null,
        )
    }

    suspend fun conflicts(paths: List<Path>): List<Path> = withContext(ioDispatcher) {
        paths.filter { Files.exists(it, NOFOLLOW_LINKS) }
    }

    internal suspend fun validateSelection(parameters: FileChooserParameters, selection: FileChooserSelection): Result<List<Path>> =
        validateFileSelection(parameters, selection, ioDispatcher)
}

internal data class FileChooserInitialLocation(val directory: Path, val fileName: Path?, val warning: String?)

/** Revalidate immediately before success, including permissions and overwrite consent; never touch file contents. */
internal suspend fun validateFileSelection(
    parameters: FileChooserParameters,
    selection: FileChooserSelection,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): Result<List<Path>> = withContext(ioDispatcher) {
    try {
        validateFileChooserParameters(parameters)
        selection.filter?.let(::compilePortalFileFilter)
        require(selection.paths.isNotEmpty()) { "Select at least one item" }
        require(selection.paths.all { it.isAbsolute }) { "Selected paths must be absolute" }
        require(selection.choices.keys == parameters.choices.mapTo(HashSet()) { it.id }) { "Return every requested choice" }
        for (choice in parameters.choices) {
            val value = selection.choices[choice.id]
            require(if (choice.options.isEmpty()) value == "true" || value == "false"
                else choice.options.any { it.id == value }) { "Invalid value for choice ${choice.id}" }
        }
        val paths = selection.paths.map { it.normalize() }
        when (parameters.mode) {
            FileChooserMode.OpenFile -> {
                require(parameters.multiple || paths.size == 1) { "Only one item may be selected" }
                for (path in paths) {
                    require(if (parameters.directory) Files.isDirectory(path) else Files.isRegularFile(path)) {
                        if (parameters.directory) "Not a directory: $path" else "Not a regular file: $path"
                    }
                    if (!Files.isReadable(path) || parameters.directory && !Files.isExecutable(path)) {
                        throw AccessDeniedException(path.toString(), null, "Read access is not available")
                    }
                    if (selection.writable && !Files.isWritable(path)) {
                        throw AccessDeniedException(path.toString(), null, "Write access is not available")
                    }
                }
            }
            FileChooserMode.SaveFile, FileChooserMode.SaveFiles -> {
                require(!selection.writable) { "writable only applies to OpenFile" }
                if (parameters.mode == FileChooserMode.SaveFile) require(paths.size == 1) { "SaveFile needs one target" }
                else {
                    require(paths.size == parameters.files.size) { "SaveFiles must preserve every requested name" }
                    val directory = paths.first().parent
                    require(paths.indices.all { index -> paths[index].parent == directory && paths[index].fileName == parameters.files[index] }) {
                        "SaveFiles must preserve the requested names, order, and common folder"
                    }
                }
                for (path in paths) {
                    validatePortalFileName(path.fileName ?: throw IllegalArgumentException("A target needs a file name"))
                    val parent = path.parent ?: throw IllegalArgumentException("A target needs a parent directory")
                    require(Files.isDirectory(parent)) { "Not a directory: $parent" }
                    if (!Files.isWritable(parent) || !Files.isExecutable(parent)) {
                        throw AccessDeniedException(parent.toString(), null, "The destination is not writable")
                    }
                    if (Files.exists(path, NOFOLLOW_LINKS)) {
                        require(Files.isRegularFile(path)) { "Not a regular file: $path" }
                        if (!Files.isWritable(path)) throw AccessDeniedException(path.toString(), null, "The target is not writable")
                        require(selection.overwriteConfirmed) { "Confirm replacement of existing files" }
                    }
                }
            }
        }
        Result.success(paths)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }
}
