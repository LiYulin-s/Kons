package uk.yurin.skiko.wlroots

/**
 * How window content samples the client buffer.
 *
 * The preference never changes correctness: an unsupported buffer always falls
 * back to [Copy], so callers cannot lose a frame by preferring [Borrow].
 */
public enum class TextureSampling {
    /** Copy the client pixels into a compositor-owned ARGB8888 GPU buffer. Always supported. */
    Copy,

    /** Borrow the client DMA-BUF / `GL_TEXTURE_2D` when supported; otherwise fall back to [Copy]. */
    Borrow,
}
