package uk.yurin.kons.shell.appearance

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Data
import org.jetbrains.skia.Image
import uk.yurin.kons.portal.wallpaper.PortalWallpaperImage

internal data class DecodedWallpaperImage(val bitmap: ImageBitmap, val extension: String)

/** Codec.readPixels forces a complete raster decode; parsing an image header is not acceptance. */
internal fun decodeWallpaperImage(bytes: ByteArray): DecodedWallpaperImage = withDecodedWallpaper(bytes) { bitmap, extension ->
    DecodedWallpaperImage(Image.makeFromBitmap(bitmap).use { it.toComposeImageBitmap() }, extension)
}

private inline fun <T> withDecodedWallpaper(bytes: ByteArray, block: (Bitmap, String) -> T): T =
    Data.makeFromBytes(bytes).use { data ->
        Codec.makeFromData(data).use { codec ->
            Bitmap().use { bitmap ->
                bitmap.allocPixels(codec.imageInfo)
                codec.readPixels(bitmap)
                require(bitmap.width > 0 && bitmap.height > 0 && !bitmap.drawsNothing()) { "The image has no pixels" }
                bitmap.setImmutable()
                block(bitmap, codec.encodedImageFormat.name.lowercase())
            }
        }
    }

internal suspend fun prepareWallpaperImage(uri: String): PortalWallpaperImage = withContext(Dispatchers.IO) {
    val source = URI(uri)
    require(source.scheme.equals("file", ignoreCase = true) && source.rawAuthority.isNullOrEmpty() &&
        source.rawQuery == null && source.rawFragment == null) { "Only local file wallpaper URIs are supported" }
    val path = Path.of(source)
    require(path.isAbsolute) { "The wallpaper path must be absolute" }
    val bytes = Files.readAllBytes(path)
    withDecodedWallpaper(bytes) { bitmap, extension ->
        PortalWallpaperImage(path.fileName.toString(), bytes, bitmap.width, bitmap.height, extension)
    }
}

internal data class WallpaperFrame(
    val preferences: WallpaperPreferences,
    val bitmap: ImageBitmap,
    val error: String? = null,
)

internal suspend fun loadWallpaperFrame(preferences: WallpaperPreferences): WallpaperFrame = withContext(Dispatchers.IO) {
    val imagePath = preferences.imagePath
    if (imagePath == null) return@withContext WallpaperFrame(preferences, WallpaperRenderer.render(preferences.preset))
    try {
        WallpaperFrame(preferences, decodeWallpaperImage(Files.readAllBytes(Path.of(imagePath))).bitmap)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (error: Exception) {
        WallpaperFrame(
            preferences,
            WallpaperRenderer.render(preferences.preset),
            "无法读取壁纸 ${preferences.label}：${error.message ?: "图片已损坏或不可用"}",
        )
    }
}
