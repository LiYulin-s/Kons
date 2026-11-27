package uk.yurin.kons.extra.appindicator

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

object SniPixmapDecoder {
    /** Picks the smallest pixmap >= [targetPx], otherwise the largest available. */
    fun selectBestPixmap(pixmaps: List<TrayPixmap>, targetPx: Int): TrayPixmap? {
        val valid = pixmaps.filter { it.width > 0 && it.height > 0 && it.argb32.size >= it.width * it.height * 4 }
        if (valid.isEmpty()) return null
        val largeEnough = valid.filter { maxOf(it.width, it.height) >= targetPx }
        return if (largeEnough.isNotEmpty()) {
            largeEnough.minByOrNull { abs(maxOf(it.width, it.height) - targetPx) }
        } else {
            valid.maxByOrNull { maxOf(it.width, it.height) }
        }
    }

    /**
     * Converts a StatusNotifierItem ARGB32 network-byte-order ([A, R, G, B]) pixmap
     * into a Compose [ImageBitmap].
     */
    fun decodeArgb32Pixmap(pixmap: TrayPixmap): ImageBitmap? {
        val pixelCount = pixmap.width.toLong() * pixmap.height.toLong()
        if (pixmap.width <= 0 || pixmap.height <= 0 || pixelCount > 4_096L * 4_096L) return null
        val expectedBytes = (pixelCount * 4L).toInt()
        if (pixmap.argb32.size < expectedBytes) return null

        // Convert big-endian ARGB [A, R, G, B] -> Skia BGRA_8888 [B, G, R, A].
        val bgra = ByteArray(expectedBytes)
        var offset = 0
        while (offset < expectedBytes) {
            val a = pixmap.argb32[offset]
            val r = pixmap.argb32[offset + 1]
            val g = pixmap.argb32[offset + 2]
            val b = pixmap.argb32[offset + 3]
            bgra[offset] = b
            bgra[offset + 1] = g
            bgra[offset + 2] = r
            bgra[offset + 3] = a
            offset += 4
        }

        val info = ImageInfo(pixmap.width, pixmap.height, ColorType.BGRA_8888, ColorAlphaType.UNPREMUL)
        return runCatching {
            Image.makeRaster(info, bgra, pixmap.width * 4).use { skiaImage ->
                skiaImage.toComposeImageBitmap()
            }
        }.getOrNull()
    }

    /** Loads a raster icon directly from a custom [iconThemePath] directory or absolute file path. */
    fun loadIconFromPath(iconThemePath: String?, iconName: String?): ImageBitmap? {
        if (iconName.isNullOrBlank()) return null
        val candidates = ArrayList<Path>()
        if (iconName.startsWith("/")) {
            candidates.add(Path.of(iconName))
        } else if (!iconThemePath.isNullOrBlank()) {
            val base = Path.of(iconThemePath)
            if (Files.isDirectory(base)) {
                for (ext in listOf("", ".png", ".webp", ".jpg", ".jpeg")) {
                    candidates.add(base.resolve("$iconName$ext"))
                }
                for (sub in listOf("hicolor/48x48/apps", "hicolor/32x32/apps", "hicolor/24x24/apps", "hicolor/22x22/apps")) {
                    candidates.add(base.resolve("$sub/$iconName.png"))
                }
            }
        }
        for (candidate in candidates) {
            if (!Files.isRegularFile(candidate)) continue
            val decoded = runCatching {
                val bytes = Files.readAllBytes(candidate)
                Image.makeFromEncoded(bytes).use { it.toComposeImageBitmap() }
            }.getOrNull()
            if (decoded != null) return decoded
        }
        return null
    }
}
