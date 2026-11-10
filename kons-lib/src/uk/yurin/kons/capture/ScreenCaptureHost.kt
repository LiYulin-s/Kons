package uk.yurin.kons.capture

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.io.path.createDirectories
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uk.yurin.kons.apps.XdgDirs
import uk.yurin.kons.runtime.encodePng
import uk.yurin.kons.scope.Notifications
import uk.yurin.kons.scope.ScreenCapture
import uk.yurin.kons.scope.ScreenCaptureRecord

fun defaultScreenshotsDir(dirs: XdgDirs = XdgDirs()): Path {
    val pictures = dirs["XDG_PICTURES_DIR"]?.takeIf { it.startsWith("/") }?.let(Paths::get)
        ?: Paths.get(dirs["HOME"] ?: System.getProperty("user.home")).resolve("Pictures")
    return pictures.resolve("Screenshots")
}

private val ScreenshotTimestampFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")

/**
 * Coordinates desktop frame capture, PNG encoding, atomic file persistence,
 * and optional completion notifications.
 */
@Stable
class ScreenCaptureHost(
    private val outputDir: Path = defaultScreenshotsDir(),
    private val captureFrame: () -> ImageBitmap? = { null },
    private val notifications: Notifications? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) : ScreenCapture {
    override var lastCapture: ScreenCaptureRecord? by mutableStateOf(null)
        private set

    override var isCapturing: Boolean by mutableStateOf(false)
        private set

    override suspend fun capture(notify: Boolean): Result<ScreenCaptureRecord> {
        if (isCapturing) {
            return Result.failure(IllegalStateException("Screen capture already in progress"))
        }
        val bitmap = try {
            captureFrame()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            return Result.failure(failure)
        } ?: return Result.failure(IllegalStateException("No desktop frame available"))
        isCapturing = true
        try {
            val pngBytes = encodePng(bitmap)
                ?: return Result.failure(IllegalStateException("Failed to encode screenshot as PNG"))
            val timestamp = clock()
            val formatted = Instant.ofEpochMilli(timestamp)
                .atZone(ZoneOffset.UTC)
                .format(ScreenshotTimestampFormatter)
            val fileName = "Screenshot_${formatted}_$timestamp.png"
            val target = outputDir.resolve(fileName)
            withContext(Dispatchers.IO) {
                target.parent?.createDirectories()
                val tmp = outputDir.resolve("$fileName.tmp")
                Files.write(tmp, pngBytes)
                try {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
                }
            }
            val record = ScreenCaptureRecord(
                path = target,
                width = bitmap.width,
                height = bitmap.height,
                timestampMillis = timestamp,
                preview = bitmap,
            )
            lastCapture = record

            if (notify) {
                notifications?.post(
                    appName = "Screenshot",
                    appIcon = "camera-photo",
                    summary = "Screenshot saved",
                    body = fileName,
                    actions = emptyList(),
                )
            }
            return Result.success(record)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            return Result.failure(failure)
        } finally {
            isCapturing = false
        }
    }
}
