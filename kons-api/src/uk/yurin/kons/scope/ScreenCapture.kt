package uk.yurin.kons.scope

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.ui.graphics.ImageBitmap
import java.nio.file.Path

@Immutable
data class ScreenCaptureRecord(
    val path: Path,
    val width: Int,
    val height: Int,
    val timestampMillis: Long,
    val preview: ImageBitmap? = null,
)

@Stable
interface ScreenCapture {
    val lastCapture: ScreenCaptureRecord?
    val isCapturing: Boolean
    suspend fun capture(notify: Boolean = true): Result<ScreenCaptureRecord>
}
