package uk.yurin.kons.apps

import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class IconThemeTest {
    @TempDir
    lateinit var tmp: Path

    private val icons get() = tmp.resolve("share/icons")

    private fun theme(name: String, inherits: String?, vararg dirs: Pair<String, String>) {
        val root = icons.resolve(name)
        root.createDirectories()
        val header = buildString {
            appendLine("[Icon Theme]")
            appendLine("Name=$name")
            inherits?.let { appendLine("Inherits=$it") }
            appendLine("Directories=" + dirs.joinToString(",") { it.first })
        }
        val groups = dirs.joinToString("\n") { (path, body) -> "[$path]\n$body\n" }
        root.resolve("index.theme").writeText(header + "\n" + groups)
    }

    private fun icon(theme: String, dir: String, file: String): Path =
        icons.resolve(theme).resolve(dir).also { it.createDirectories() }.resolve(file).also { it.writeText("x") }

    private fun resolver(theme: String) = IconThemeResolver(
        XdgDirs(mapOf("HOME" to tmp.resolve("home").toString(), "XDG_DATA_DIRS" to tmp.resolve("share").toString())),
        themeName = theme,
    )

    @Test
    fun exactSizeWinsThenClosestThenInheritedThenHicolor() {
        theme("breeze", "breeze-base", "apps/16" to "Size=16\nType=Fixed", "apps/48" to "Size=48\nType=Fixed", "apps/scalable" to "Size=48\nMinSize=16\nMaxSize=512\nType=Scalable")
        theme("breeze-base", null, "apps/32" to "Size=32\nType=Fixed")
        theme("hicolor", null, "48x48/apps" to "Size=48\nType=Threshold")
        val small = icon("breeze", "apps/16", "kate.png")
        val big = icon("breeze", "apps/48", "kate.png")
        val inherited = icon("breeze-base", "apps/32", "dolphin.svg")
        val fallback = icon("hicolor", "48x48/apps", "mpv.png")
        val scalable = icon("breeze", "apps/scalable", "konsole.svg")

        val r = resolver("breeze")
        assertEquals(big, r.resolve("kate", 48))
        assertEquals(small, r.resolve("kate", 16))
        assertEquals(big, r.resolve("kate", 40), "closest fixed size when nothing matches exactly")
        assertEquals(scalable, r.resolve("konsole", 96))
        assertEquals(inherited, r.resolve("dolphin", 48), "a theme's own match beats hicolor; inherited theme searched first")
        assertEquals(fallback, r.resolve("mpv", 48))
        assertEquals(fallback, r.resolve("mpv.png", 48), "a file extension in Icon= is tolerated")
        assertNull(r.resolve("missing", 48))
    }

    @Test
    fun unthemedPixmapsAndAbsolutePaths() {
        theme("hicolor", null)
        val pixmap = tmp.resolve("share/icons").resolve("legacy.png").also { it.parent.createDirectories(); it.writeText("x") }
        val r = resolver("hicolor")
        assertEquals(pixmap, r.resolve("legacy", 48))
        assertEquals(pixmap, r.resolve(pixmap.toString(), 48))
        assertNull(r.resolve(tmp.resolve("nope.png").toString(), 48))
    }

    @Test
    fun inheritanceCyclesTerminate() {
        theme("a", "b", "x" to "Size=48")
        theme("b", "a", "x" to "Size=48")
        assertNull(resolver("a").resolve("anything", 48))
    }

    @Test
    fun detectsKdeThemeThenGtkThenDesktopDefault() {
        val config = tmp.resolve("config").also { it.createDirectories() }
        fun dirs(vararg extra: Pair<String, String>) = XdgDirs(mapOf("HOME" to tmp.toString(), "XDG_CONFIG_HOME" to config.toString()) + extra)
        assertEquals("hicolor", IconThemeResolver.detectTheme(dirs()))
        assertEquals("breeze", IconThemeResolver.detectTheme(dirs("XDG_CURRENT_DESKTOP" to "KDE")))
        config.resolve("gtk-3.0").createDirectories()
        config.resolve("gtk-3.0/settings.ini").writeText("[Settings]\ngtk-icon-theme-name=Adwaita\n")
        assertEquals("Adwaita", IconThemeResolver.detectTheme(dirs("XDG_CURRENT_DESKTOP" to "KDE")))
        config.resolve("kdeglobals").writeText("[General]\nTheme=nope\n[Icons]\nTheme=Papirus\n")
        assertEquals("Papirus", IconThemeResolver.detectTheme(dirs()))
        assertEquals("Custom", IconThemeResolver.detectTheme(dirs("KONS_ICON_THEME" to "Custom")))
    }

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
        val loader = AppIconLoader(resolver("hicolor"))
        val fromSvg = loader.rasterize(svg, 48)
        assertEquals(48 to 48, fromSvg.width to fromSvg.height)
        val pixels = IntArray(48 * 48).also { fromSvg.readPixels(it) }
        // The 16px document is scaled to fill all 48px, including the far corner.
        assertTrue(pixels.all { it == 0xFFFF0000.toInt() }, "SVG fills the target size")
        assertEquals(8 to 8, loader.rasterize(png, 48).let { it.width to it.height })
    }
}
