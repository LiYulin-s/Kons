package uk.yurin.kons.apps

import java.nio.file.Path
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SkiaAppIconLoaderTest {
    @TempDir
    lateinit var tmp: Path

    @Test
    fun rasterizesPngAndSvgAtTheRequestedSize() {
        val svg = tmp.resolve("app.svg").also {
            it.writeText("""<svg xmlns="http://www.w3.org/2000/svg" width="16" height="16"><rect width="16" height="16" fill="#ff0000"/></svg>""")
        }
        val png = tmp.resolve("app.png").also { file ->
            Surface.makeRasterN32Premul(8, 8).use { surface ->
                surface.canvas.drawRect(Rect.makeWH(8f, 8f), Paint().apply { color = 0xFF00FF00.toInt() })
                surface.makeImageSnapshot().use { file.writeBytes(it.encodeToData(EncodedImageFormat.PNG)!!.bytes) }
            }
        }
        val loader = SkiaAppIconLoader { icon, _ -> Path.of(icon) }
        val fromSvg = assertNotNull(loader.load(svg.toString(), 48))
        assertEquals(48 to 48, fromSvg.width to fromSvg.height)
        val pixels = IntArray(48 * 48).also { fromSvg.readPixels(it) }
        // The 16px document is scaled to fill all 48px, including the far corner.
        assertTrue(pixels.all { it == 0xFFFF0000.toInt() }, "SVG fills the target size")
        val fromPng = assertNotNull(loader.load(png.toString(), 48))
        assertEquals(8 to 8, fromPng.width to fromPng.height)
    }
}
