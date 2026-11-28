package uk.yurin.kons.scope

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.flow.StateFlow

/** Content category of one captured clipboard history entry. */
enum class ClipboardItemKind {
    Text,
    Image,
}

/** Immutable summary of a single entry in the session clipboard history. */
@Immutable
data class ClipboardItem(
    val id: Long,
    val kind: ClipboardItemKind,
    val mimeType: String,
    val textPreview: String,
    val byteSize: Int,
    val timestampMillis: Long,
    val pinned: Boolean = false,
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
)

/** Snapshot of the session clipboard history. */
@Immutable
data class ClipboardState(
    val items: List<ClipboardItem> = emptyList(),
    val activeItemId: Long? = null,
    val paused: Boolean = false,
)

/** Session clipboard history and selection publishing controls exposed through [ShellScope]. */
@Stable
interface ClipboardControls {
    val state: StateFlow<ClipboardState>

    /** Re-publishes entry [id] onto the active Wayland clipboard. Returns true if found. */
    fun select(id: Long): Boolean

    /** Publishes plain UTF-8 [text] to the Wayland clipboard and records it in history. */
    fun copyText(text: String)

    /** Toggles pinned/favorite status for entry [id]; pinned items survive automatic eviction and clearUnpinned. */
    fun togglePin(id: Long)

    /** Removes entry [id] from history. */
    fun remove(id: Long)

    /** Removes all non-pinned history entries. */
    fun clearUnpinned()

    /** Removes every history entry (including pinned) and clears the active Wayland selection. */
    fun clearAll()

    /** Pauses or resumes automatic recording of new Wayland selections. */
    fun setPaused(paused: Boolean)

    /** Returns a decoded downscaled preview thumbnail for an image entry, or null if unavailable. */
    fun thumbnail(id: Long): ImageBitmap? = null
}
