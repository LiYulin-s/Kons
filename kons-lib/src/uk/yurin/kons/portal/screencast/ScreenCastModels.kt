package uk.yurin.kons.portal.screencast

import androidx.compose.ui.graphics.ImageBitmap
import uk.yurin.kons.capture.CaptureSource
import uk.yurin.kons.capture.CaptureSourceSnapshot

/** A live compositor source and an optional, immutable thumbnail of that exact source. */
data class ScreenCastSourceChoice(
    val snapshot: CaptureSourceSnapshot,
    val preview: ImageBitmap? = null,
)

data class ScreenCastSelectionState(
    val choices: List<ScreenCastSourceChoice> = emptyList(),
    val selected: Set<CaptureSource> = emptySet(),
    val error: String? = null,
    val canConfirm: Boolean = false,
)

/** User-facing session metadata only; native stream ownership remains in the media backend. */
data class ScreenCastSharingSession(
    val sessionHandle: String,
    val appId: String,
    val sources: List<String>,
)
