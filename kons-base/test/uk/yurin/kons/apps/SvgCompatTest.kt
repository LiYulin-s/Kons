package uk.yurin.kons.apps

import kotlin.test.assertEquals
import org.junit.jupiter.api.Test

class SvgCompatTest {
    private fun pixels(svg: String, size: Int = 16): IntArray {
        val bitmap = SkiaAppIconLoader.rasterizeSvg(svg.toByteArray(), size)
        return IntArray(size * size).also { bitmap.readPixels(it) }
    }

    @Test
    fun classStylesheetsAreInlined() {
        // Pattern from Code-OSS's icon: fills only via <style> classes.
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 16 16">
              <style>.bg{fill:#ff0000} .a, .b { fill: #00ff00 } /* .bg{fill:#000} */</style>
              <rect class="bg" width="16" height="16"/>
              <rect class="b" width="8" height="16"/>
              <rect class="a" style="fill:#0000ff" x="8" width="8" height="8"/>
            </svg>
        """.trimIndent()
        val p = pixels(svg)
        assertEquals(0xFF00FF00.toInt(), p[8 * 16 + 2], "class from a selector list")
        assertEquals(0xFF0000FF.toInt(), p[2 * 16 + 12], "inline style beats the class rule")
        assertEquals(0xFFFF0000.toInt(), p[12 * 16 + 12], "plain class rule; commented rule ignored")
    }

    @Test
    fun breezeColorSchemeClassesDriveCurrentColor() {
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 16 16">
              <style id="current-color-scheme">.ColorScheme-Text{color:#ff0000;}</style>
              <rect class="ColorScheme-Text" style="fill:currentColor" width="16" height="16"/>
            </svg>
        """.trimIndent()
        assertEquals(0xFFFF0000.toInt(), pixels(svg)[8 * 16 + 8])
    }

    @Test
    fun compactTransformNumbersAreSeparated() {
        assertEquals("matrix(1.125 0 0 1 -51.07 0)", SvgCompat.normalizeTransform("matrix(1.125 0 0 1-51.07 0)"))
        assertEquals("matrix(.70711 .70711 -.70711 .70711 105.48 -635.28)", SvgCompat.normalizeTransform("matrix(.70711.70711-.70711.70711 105.48-635.28)"))
        assertEquals("translate(-384.57 -499.8) scale(2e-1)", SvgCompat.normalizeTransform("translate(-384.57-499.8) scale(2e-1)"))

        // Pattern from Breeze's ark.svg: the gradient vanishes without separators.
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 16 16">
              <defs><linearGradient id="g" gradientUnits="userSpaceOnUse" x1="0" x2="16" gradientTransform="matrix(1 0 0 1-0 0)">
                <stop stop-color="#00ff00"/><stop offset="1" stop-color="#00ff00"/>
              </linearGradient></defs>
              <rect width="16" height="16" fill="url(#g)" transform="translate(0-0)"/>
            </svg>
        """.trimIndent()
        assertEquals(0xFF00FF00.toInt(), pixels(svg)[8 * 16 + 8])
    }

    @Test
    fun externalEntitiesAreNotLoaded() {
        val svg = """<?xml version="1.0"?>
            <!DOCTYPE svg PUBLIC "-//W3C//DTD SVG 1.1//EN" "http://www.w3.org/Graphics/SVG/1.1/DTD/svg11.dtd">
            <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 16 16"><rect width="16" height="16" fill="#ff0000"/></svg>
        """.trimIndent()
        // Offline and without fetching the DTD.
        assertEquals(0xFFFF0000.toInt(), pixels(svg)[8 * 16 + 8])
    }
}
