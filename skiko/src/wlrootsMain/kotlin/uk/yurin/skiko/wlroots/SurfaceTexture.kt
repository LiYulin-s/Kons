package uk.yurin.skiko.wlroots

import org.jetbrains.skia.Image

/**
 * Identifies the GPU path that produced a [SurfaceTexture].
 *
 * The path is an implementation detail reported for native integration tests;
 * callers must not use it to change drawing decisions.
 */
public enum class TextureMode {
    /** The surface pixels were copied into a compositor-owned ARGB8888 GPU buffer. */
    Copied,

    /** The image samples the client's live GL_TEXTURE_2D DMA-BUF without a copy. */
    Borrowed,
}

/**
 * A read-only GPU view of one committed `wlr_surface` buffer.
 *
 * The [image] samples a texture owned by the compositor (or, for
 * [TextureMode.Borrowed], by the client buffer). The store retains the
 * native-side lifetime, so callers **must not close** [image]: closing it would
 * release the store's reference while a recorded Compose Picture may still
 * reference the same native image. Callers only use it during drawing; the
 * store invalidates and replaces it when the client commits new content, the
 * surface is unmapped, or the requested texture mode changes.
 *
 * [width] and [height] are raw buffer pixel dimensions. Buffer transform,
 * scale, viewport and xdg geometry are applied by
 * [WlrootsGraphics.drawSurface], not by this object.
 */
public class SurfaceTexture internal constructor(
    public val image: Image,
    public val width: Int,
    public val height: Int,
    public val mode: TextureMode,
)
