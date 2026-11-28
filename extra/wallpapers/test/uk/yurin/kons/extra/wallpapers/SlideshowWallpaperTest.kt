package uk.yurin.kons.extra.wallpapers

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.jetbrains.skia.Color4f
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Surface
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SlideshowWallpaperTest {
    @TempDir
    lateinit var tempDir: Path

    private fun writeSolidPng(path: Path, r: Float, g: Float, b: Float, w: Int = 128, h: Int = 96) {
        val bytes = Surface.makeRasterN32Premul(w, h).use { surface ->
            Paint().use { paint ->
                paint.color4f = Color4f(r, g, b, 1f)
                surface.canvas.drawPaint(paint)
            }
            surface.makeImageSnapshot().use { img ->
                img.encodeToData(EncodedImageFormat.PNG)!!.use { it.bytes }
            }
        }
        Files.createDirectories(path.parent)
        Files.write(path, bytes)
    }

    @Test
    fun scansDirectoryRecursivelyAndShufflesDeterministically() {
        writeSolidPng(tempDir.resolve("b.png"), 0.1f, 0.8f, 0.2f)
        writeSolidPng(tempDir.resolve("a.png"), 0.9f, 0.2f, 0.2f)
        writeSolidPng(tempDir.resolve("sub/c.png"), 0.2f, 0.3f, 0.95f)
        Files.writeString(tempDir.resolve("readme.txt"), "not an image")
        Files.writeString(tempDir.resolve(".hidden.png"), "ignored")

        val flat = scanSlideshowImages(tempDir.toString(), includeSubdirectories = false)
        assertEquals(listOf("a.png", "b.png"), flat.map { it.fileName.toString() })

        val recursive = scanSlideshowImages(tempDir.toString(), includeSubdirectories = true)
        assertEquals(listOf("a.png", "b.png", "c.png"), recursive.map { it.fileName.toString() })

        val shuffle1 = scanSlideshowImages(tempDir.toString(), includeSubdirectories = true, shuffle = true, shuffleSeed = 42L)
        val shuffle2 = scanSlideshowImages(tempDir.toString(), includeSubdirectories = true, shuffle = true, shuffleSeed = 42L)
        assertEquals(shuffle1, shuffle2)
        assertEquals(3, shuffle1.size)
    }

    @Test
    fun decodesImageDownscalesAndExtractsVibrantMonetSeed() {
        val imgPath = tempDir.resolve("emerald.png")
        writeSolidPng(imgPath, r = 0.05f, g = 0.82f, b = 0.35f, w = 400, h = 200)

        val decoded = assertNotNull(decodeSlideBytes(imgPath, Files.readAllBytes(imgPath), maxDimension = 160))
        assertEquals(160, decoded.bitmap.width)
        assertEquals(80, decoded.bitmap.height)
        assertTrue(decoded.themeSeed.green > decoded.themeSeed.red * 2f, "Expected green accent seed, got ${decoded.themeSeed}")
    }

    @Test
    fun normalizesIntervalsAndWrapsIndices() {
        assertEquals(10, SlideshowPreferences(intervalSeconds = 1).normalized().intervalSeconds)
        assertEquals(86_400, SlideshowPreferences(intervalSeconds = 999_999).normalized().intervalSeconds)
        assertEquals(0, resolveSlideIndex(3, 3))
        assertEquals(2, resolveSlideIndex(-1, 3))
        assertEquals("extra.slideshow", SlideshowWallpaperSpec.id)
    }
}
