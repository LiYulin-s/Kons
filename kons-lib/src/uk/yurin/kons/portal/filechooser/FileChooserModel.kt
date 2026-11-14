package uk.yurin.kons.portal.filechooser

import java.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Owner-context controller. Only the injected filesystem reader and validation do blocking IO. */
class FileChooserModel(
    parentScope: CoroutineScope,
    val parameters: FileChooserParameters,
    private val files: FileChooserFiles = FileChooserFiles(),
    private val readDirectory: suspend (Path) -> List<FileChooserEntry> = files::readDirectory,
) : AutoCloseable {
    private val job = run {
        validateFileChooserParameters(parameters)
        SupervisorJob(parentScope.coroutineContext[Job])
    }
    private val scope = CoroutineScope(parentScope.coroutineContext + job)
    private val filters = fileChooserFilters(parameters).associateWith(::compilePortalFileFilter)
    private var allEntries = emptyList<FileChooserEntry>()
    private var generation = 0L
    private var revision = 0L
    private var navigation: Job? = null
    private var validation: Job? = null
    private var closed = false
    private var nameEdited = false
    private var rawFileName: Path? = parameters.currentName?.takeIf { it.isNotEmpty() }?.let(Path::of)
    private var pendingOverwrite: FileChooserSelection? = null
    private val mutableSnapshot = MutableStateFlow(
        FileChooserSnapshot(
            fileName = parameters.currentName.orEmpty(),
            filter = parameters.currentFilter ?: parameters.filters.firstOrNull(),
            choices = parameters.choices.associate { choice ->
                choice.id to if (choice.selected.isNotEmpty()) choice.selected
                else if (choice.options.isEmpty()) "false" else choice.options.firstOrNull()?.id.orEmpty()
            },
        ),
    )
    val snapshot: StateFlow<FileChooserSnapshot> = mutableSnapshot.asStateFlow()

    init {
        val expected = ++generation
        navigation = scope.launch {
            try {
                val location = files.initialLocation(parameters)
                val loaded = try {
                    Triple(location.directory, readDirectory(location.directory), location.warning)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (location.directory == files.home) throw failure
                    Triple(files.home, readDirectory(files.home), "建议位置不可用，已返回主目录：${failure.message ?: location.directory}")
                }
                if (closed || generation != expected) return@launch
                if (!nameEdited && location.fileName != null) {
                    rawFileName = location.fileName
                    mutableSnapshot.value = mutableSnapshot.value.copy(fileName = location.fileName.toString())
                }
                publishDirectory(loaded.first, loaded.second, loaded.third)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!closed && generation == expected) publish(mutableSnapshot.value.copy(loading = false, error = "无法读取主目录：${failure.message ?: failure.javaClass.simpleName}"))
            }
        }
    }

    fun navigate(path: Path) {
        if (closed) return
        invalidateSelection()
        val expected = ++generation
        navigation?.cancel()
        if (!path.isAbsolute) {
            publish(mutableSnapshot.value.copy(loading = false, error = "请输入绝对路径"))
            return
        }
        publish(mutableSnapshot.value.copy(loading = true, error = null))
        navigation = scope.launch {
            try {
                val directory = path.normalize()
                val entries = readDirectory(directory)
                if (!closed && generation == expected) publishDirectory(directory, entries, null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!closed && generation == expected) publish(mutableSnapshot.value.copy(loading = false, error = "无法读取目录：${failure.message ?: failure.javaClass.simpleName}"))
            }
        }
    }

    /** An unchanged path bar uses the original Path, not its lossy display rendering. */
    fun navigateText(text: String) {
        if (closed) return
        val current = mutableSnapshot.value.directory
        try {
            navigate(if (current != null && text == current.toString()) current else Path.of(text))
        } catch (failure: IllegalArgumentException) {
            invalidateSelection()
            generation++
            navigation?.cancel()
            publish(mutableSnapshot.value.copy(loading = false, error = "路径无效：${failure.message ?: failure.javaClass.simpleName}"))
        }
    }

    fun parent() { mutableSnapshot.value.directory?.parent?.let(::navigate) }
    fun home() = navigate(files.home)

    fun showHidden(show: Boolean) {
        if (closed) return
        invalidateSelection()
        val next = mutableSnapshot.value.copy(showHidden = show, error = null)
        val visible = visibleEntries(next)
        publish(next.copy(entries = visible, selectedPaths = next.selectedPaths.filter { path ->
            path == next.directory || visible.any { it.path == path }
        }))
    }

    fun selectFilter(filter: PortalFileFilter?) {
        if (closed || filter != null && filter !in filters) return
        invalidateSelection()
        val next = mutableSnapshot.value.copy(filter = filter, error = null)
        val visible = visibleEntries(next)
        publish(next.copy(entries = visible, selectedPaths = next.selectedPaths.filter { path -> path == next.directory || visible.any { it.path == path } }))
    }

    fun select(path: Path) {
        if (closed || mutableSnapshot.value.loading) return
        val entry = mutableSnapshot.value.entries.firstOrNull { it.path == path } ?: return
        if (entry.directory && (parameters.mode != FileChooserMode.OpenFile || !parameters.directory)) {
            navigate(entry.path)
            return
        }
        if (parameters.mode == FileChooserMode.SaveFiles || parameters.mode == FileChooserMode.OpenFile && parameters.directory != entry.directory) return
        invalidateSelection()
        if (parameters.mode == FileChooserMode.SaveFile) {
            nameEdited = true
            rawFileName = entry.path.fileName
            publish(mutableSnapshot.value.copy(selectedPaths = listOf(path), fileName = entry.name, error = null))
        } else {
            publish(mutableSnapshot.value.copy(selectedPaths = toggleSelection(path), error = null))
        }
    }

    fun selectCurrentDirectory() {
        if (closed || parameters.mode != FileChooserMode.OpenFile || !parameters.directory || mutableSnapshot.value.loading) return
        val directory = mutableSnapshot.value.directory ?: return
        invalidateSelection()
        publish(mutableSnapshot.value.copy(selectedPaths = toggleSelection(directory), error = null))
    }

    private fun toggleSelection(path: Path): List<Path> {
        val selected = mutableSnapshot.value.selectedPaths
        if (!parameters.multiple) return if (path in selected) emptyList() else listOf(path)
        // Path implements Iterable<Path>; collection +/- overloads would splice its components.
        return ArrayList<Path>(selected.size + 1).apply {
            addAll(selected)
            if (!remove(path)) add(path)
        }
    }

    fun setFileName(value: String) {
        if (closed || parameters.mode != FileChooserMode.SaveFile || value == mutableSnapshot.value.fileName) return
        invalidateSelection()
        nameEdited = true
        rawFileName = if ('/' in value) null else try { Path.of(value) } catch (_: IllegalArgumentException) { null }
        val valid = rawFileName?.let { runCatching { validatePortalFileName(it) }.isSuccess } == true
        publish(mutableSnapshot.value.copy(fileName = value, selectedPaths = emptyList(),
            error = if (value.isNotEmpty() && !valid) "文件名必须是单个名称，不能为 . 或 ..，也不能含 /" else null))
    }

    fun setChoice(id: String, value: String) {
        if (closed) return
        val choice = parameters.choices.firstOrNull { it.id == id } ?: return
        if (if (choice.options.isEmpty()) value != "true" && value != "false" else choice.options.none { it.id == value }) return
        invalidateSelection()
        publish(mutableSnapshot.value.copy(choices = mutableSnapshot.value.choices + (id to value), error = null))
    }

    fun setWritable(writable: Boolean) {
        if (closed || parameters.mode != FileChooserMode.OpenFile) return
        invalidateSelection()
        publish(mutableSnapshot.value.copy(writable = writable, error = null))
    }

    fun confirm(onConfirm: (FileChooserSelection) -> Unit) {
        if (closed || !mutableSnapshot.value.canConfirm) return
        val state = mutableSnapshot.value
        val paths = when (parameters.mode) {
            FileChooserMode.OpenFile -> state.selectedPaths
            FileChooserMode.SaveFile -> listOf(state.directory!!.resolve(rawFileName!!))
            FileChooserMode.SaveFiles -> parameters.files.map { state.directory!!.resolve(it) }
        }
        validate(FileChooserSelection(paths, state.filter, state.choices, state.writable), checkConflicts = true, onConfirm)
    }

    fun confirmOverwrite(onConfirm: (FileChooserSelection) -> Unit) {
        if (closed || mutableSnapshot.value.validating) return
        val selection = pendingOverwrite ?: return
        validate(selection.copy(overwriteConfirmed = true), checkConflicts = false, onConfirm)
    }

    fun rejectOverwrite() {
        if (closed) return
        invalidateSelection()
        publish(mutableSnapshot.value.copy(error = null))
    }

    private fun validate(selection: FileChooserSelection, checkConflicts: Boolean, onConfirm: (FileChooserSelection) -> Unit) {
        val expected = revision
        publish(mutableSnapshot.value.copy(validating = true, error = null))
        validation = scope.launch {
            try {
                val result = files.validateSelection(parameters, if (checkConflicts) selection.copy(overwriteConfirmed = true) else selection)
                val conflicts = if (result.isSuccess && checkConflicts && parameters.mode != FileChooserMode.OpenFile) files.conflicts(result.getOrThrow()) else emptyList()
                if (closed || revision != expected) return@launch
                val error = result.exceptionOrNull()
                if (error != null) {
                    publish(mutableSnapshot.value.copy(validating = false, error = "无法使用所选文件：${error.message ?: error.javaClass.simpleName}"))
                } else if (conflicts.isNotEmpty()) {
                    pendingOverwrite = selection
                    publish(mutableSnapshot.value.copy(validating = false, overwriteConflicts = conflicts))
                } else {
                    publish(mutableSnapshot.value.copy(validating = false))
                    onConfirm(selection.copy(paths = result.getOrThrow()))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!closed && revision == expected) publish(mutableSnapshot.value.copy(validating = false, error = "无法检查目标文件：${failure.message ?: failure.javaClass.simpleName}"))
            }
        }
    }

    private fun invalidateSelection() {
        revision++
        validation?.cancel()
        pendingOverwrite = null
        mutableSnapshot.value = mutableSnapshot.value.copy(validating = false, overwriteConflicts = emptyList())
    }

    private fun publishDirectory(directory: Path, entries: List<FileChooserEntry>, warning: String?) {
        allEntries = entries
        val next = mutableSnapshot.value.copy(directory = directory, selectedPaths = emptyList(), loading = false, error = warning)
        publish(next.copy(entries = visibleEntries(next)))
    }

    private fun visibleEntries(state: FileChooserSnapshot): List<FileChooserEntry> {
        val filter = state.filter?.let(filters::get)
        return allEntries.filter { (state.showHidden || !it.hidden) && (filter == null || filter(it)) }
    }

    private fun publish(state: FileChooserSnapshot) {
        val choicesValid = parameters.choices.all { choice ->
            val selected = state.choices[choice.id]
            if (choice.options.isEmpty()) selected == "true" || selected == "false" else choice.options.any { it.id == selected }
        }
        val hasSelection = when (parameters.mode) {
            FileChooserMode.OpenFile -> state.selectedPaths.isNotEmpty()
            FileChooserMode.SaveFile -> rawFileName?.let { runCatching { validatePortalFileName(it) }.isSuccess } == true
            FileChooserMode.SaveFiles -> parameters.files.isNotEmpty()
        }
        mutableSnapshot.value = state.copy(canConfirm = !closed && state.directory != null && !state.loading && !state.validating &&
            state.overwriteConflicts.isEmpty() && choicesValid && hasSelection)
    }

    override fun close() {
        if (closed) return
        closed = true
        generation++
        revision++
        mutableSnapshot.value = mutableSnapshot.value.copy(canConfirm = false, validating = false)
        scope.cancel()
    }
}
