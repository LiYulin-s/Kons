package uk.yurin.kons.capture

import androidx.compose.ui.graphics.ImageBitmap
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileAttribute
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import uk.yurin.kons.runtime.encodePng

/** Encoding stays with the image owner; persistence below performs no image/native operations. */
internal fun encodeScreenshotPng(bitmap: ImageBitmap): ByteArray =
    encodePng(bitmap) ?: error("Failed to encode screenshot as PNG")

internal fun encodeScreenshotPng(image: Image): ByteArray =
    image.encodeToData(EncodedImageFormat.PNG)?.use { it.bytes }
        ?: error("Failed to encode screenshot as PNG")

/** Caller supplies the IO context and, for private captures, restrictive creation attributes. */
internal fun persistScreenshotPng(
    target: Path,
    png: ByteArray,
    replaceExisting: Boolean = false,
    attributes: Array<out FileAttribute<*>> = emptyArray(),
): Path {
    val directory = requireNotNull(target.parent) { "A screenshot requires an absolute parent directory" }
    if (!replaceExisting && Files.exists(target, NOFOLLOW_LINKS)) throw FileAlreadyExistsException(target.toString())
    val temporary = Files.createTempFile(directory, ".screenshot-", ".png.tmp", *attributes)
    try {
        Files.write(temporary, png)
        val replace = if (replaceExisting) arrayOf(StandardCopyOption.REPLACE_EXISTING) else emptyArray()
        try {
            Files.move(temporary, target, *replace, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary, target, *replace)
        }
        return target
    } finally {
        Files.deleteIfExists(temporary)
    }
}
