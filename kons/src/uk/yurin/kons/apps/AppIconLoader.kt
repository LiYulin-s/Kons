package uk.yurin.kons.apps

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.extension
import kotlin.io.path.readBytes
import org.jetbrains.skia.Data
import org.jetbrains.skia.Image
import org.jetbrains.skia.Surface
import org.jetbrains.skia.svg.SVGDOM
import org.jetbrains.skia.svg.SVGLength
import org.jetbrains.skia.svg.SVGLengthUnit

/**
 * Rasterizes resolved app icons (PNG or SVG) to [ImageBitmap]s, cached per
 * file and size. Call off the compositor thread: it reads files and renders
 * SVG on the CPU.
 */
internal class AppIconLoader(private val resolver: IconThemeResolver = IconThemeResolver()) {
    private val cache = ConcurrentHashMap<Pair<Path, Int>, Result<ImageBitmap>>()

    fun load(icon: String, sizePx: Int): ImageBitmap? {
        val file = resolver.resolve(icon, sizePx) ?: return null
        return cache.getOrPut(file to sizePx) { runCatching { rasterize(file, sizePx) } }.getOrNull()
    }

    internal fun rasterize(file: Path, sizePx: Int): ImageBitmap = when (file.extension.lowercase()) {
        "svg" -> rasterizeSvg(file.readBytes(), sizePx)
        else -> Image.makeFromEncoded(file.readBytes()).use { it.toComposeImageBitmap() }
    }

    companion object {
        /** Renders an SVG into a square bitmap, scaled uniformly to [sizePx]. */
        fun rasterizeSvg(bytes: ByteArray, sizePx: Int): ImageBitmap {
            val dom = Data.makeFromBytes(runCatching { SvgCompat.normalize(bytes) }.getOrDefault(bytes)).use { SVGDOM(it) }
            dom.use {
                // Force the root to the target size; its viewBox (if any) maps the content.
                val root = dom.root ?: error("SVG has no root element")
                if (root.viewBox == null) {
                    val w = root.width.value.takeIf { root.width.unit == SVGLengthUnit.NUMBER || root.width.unit == SVGLengthUnit.PX }
                    val h = root.height.value.takeIf { root.height.unit == SVGLengthUnit.NUMBER || root.height.unit == SVGLengthUnit.PX }
                    if (w != null && h != null && w > 0f && h > 0f) {
                        root.viewBox = org.jetbrains.skia.Rect.makeWH(w, h)
                    }
                }
                root.width = SVGLength(sizePx.toFloat())
                root.height = SVGLength(sizePx.toFloat())
                dom.setContainerSize(sizePx.toFloat(), sizePx.toFloat())
                return Surface.makeRasterN32Premul(sizePx, sizePx).use { surface ->
                    dom.render(surface.canvas)
                    surface.makeImageSnapshot().use { it.toComposeImageBitmap() }
                }
            }
        }
    }
}
