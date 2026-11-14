package uk.yurin.kons.portal.wallpaper

/** Original validated bytes, retained in memory until consent; no persistent copy exists yet. */
class PortalWallpaperImage(
    val name: String,
    val encoded: ByteArray,
    val width: Int,
    val height: Int,
    val extension: String,
)

enum class PortalWallpaperTarget(val wireName: String) {
    Background("background"),
    Lockscreen("lockscreen"),
    Both("both"),
}

/** Product-owned decoding/storage/transaction policy. The portal never starts an unowned job. */
class WallpaperPortalCapabilities(
    val prepare: suspend (uri: String) -> PortalWallpaperImage,
    val apply: suspend (image: PortalWallpaperImage) -> Result<Unit>,
)
