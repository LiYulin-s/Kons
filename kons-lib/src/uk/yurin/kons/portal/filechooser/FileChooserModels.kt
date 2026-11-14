package uk.yurin.kons.portal.filechooser

import java.nio.file.Path
import uk.yurin.kons.portal.dialog.PortalChoice

enum class FileChooserMode { OpenFile, SaveFile, SaveFiles }

enum class PortalFileFilterType { Glob, Mime }

data class PortalFileFilterRule(val type: PortalFileFilterType, val pattern: String)

data class PortalFileFilter(val name: String, val rules: List<PortalFileFilterRule>)

data class FileChooserParameters(
    val mode: FileChooserMode,
    val title: String,
    val modal: Boolean = true,
    val acceptLabel: String? = null,
    val multiple: Boolean = false,
    val directory: Boolean = false,
    val filters: List<PortalFileFilter> = emptyList(),
    val currentFilter: PortalFileFilter? = null,
    val choices: List<PortalChoice> = emptyList(),
    val currentFolder: Path? = null,
    val currentFile: Path? = null,
    val currentName: String? = null,
    val files: List<Path> = emptyList(),
)

data class FileChooserSelection(
    val paths: List<Path>,
    val filter: PortalFileFilter? = null,
    val choices: Map<String, String> = emptyMap(),
    val writable: Boolean = false,
    val overwriteConfirmed: Boolean = false,
)

data class FileChooserEntry(
    val path: Path,
    val directory: Boolean,
    val hidden: Boolean,
    val mimeType: String?,
) {
    /** Display only: every operation retains [path], including undecodable Unix names. */
    val name: String = path.fileName.toString()
}

data class FileChooserSnapshot(
    val directory: Path? = null,
    val entries: List<FileChooserEntry> = emptyList(),
    val selectedPaths: List<Path> = emptyList(),
    val fileName: String = "",
    val showHidden: Boolean = false,
    val filter: PortalFileFilter? = null,
    val choices: Map<String, String> = emptyMap(),
    val writable: Boolean = false,
    val loading: Boolean = true,
    val validating: Boolean = false,
    val error: String? = null,
    val overwriteConflicts: List<Path> = emptyList(),
    val canConfirm: Boolean = false,
)
