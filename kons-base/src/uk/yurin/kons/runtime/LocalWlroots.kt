package uk.yurin.kons.runtime

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import uk.yurin.skiko.wlroots.WlrootsGraphics
import uk.yurin.wlroots.WlrootsBackend

/** Native state source; window/output inventories belong to wlroots, not the Compose host. */
val LocalWlroots = staticCompositionLocalOf<WlrootsBackend> {
    error("LocalWlroots requires a Compose scene host")
}

/** Rendering service supplied by the scene host; null in offscreen tests without a GPU host. */
val LocalGraphics = staticCompositionLocalOf<WlrootsGraphics?> { null }

/** Captures the current desktop frame as an [ImageBitmap] on the compositor thread. */
fun WlrootsGraphics.captureDesktop(): ImageBitmap? =
    captureDesktopImage()?.use { it.toComposeImageBitmap() }

/** Encodes an [ImageBitmap] into PNG bytes. */
fun encodePng(bitmap: ImageBitmap): ByteArray? =
    Image.makeFromBitmap(bitmap.asSkiaBitmap()).use { image ->
        image.encodeToData(EncodedImageFormat.PNG)?.use { it.bytes }
    }
