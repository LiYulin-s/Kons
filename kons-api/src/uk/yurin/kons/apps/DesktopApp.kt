package uk.yurin.kons.apps

import androidx.compose.runtime.Immutable
import java.nio.file.Path

/** One launchable application from a `Type=Application` desktop entry. */
@Immutable
data class DesktopApp(
    /** Desktop file ID: path below `applications/` with `/` replaced by `-`. */
    val id: String,
    val name: String,
    val genericName: String?,
    val comment: String?,
    val icon: String?,
    val exec: String,
    val workingDirectory: String?,
    val terminal: Boolean,
    val keywords: List<String>,
    val categories: List<String>,
    val source: Path,
)
