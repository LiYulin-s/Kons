package uk.yurin.skiko.wlroots

import java.lang.foreign.MemorySegment
import java.lang.ref.Reference
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Pixmap
import org.jetbrains.skia.Surface
import org.jetbrains.skia.SurfaceOrigin

/**
 * Owner-thread GPU target with upright BGRA_8888 premultiplied readback.
 * Its surface and readback descriptor are reused until dimensions change.
 * The caller owns destination memory; its pointer is retained only during
 * [readPixelsInto], never by the target or a queued capture request.
 */
public class WlrootsCaptureTarget internal constructor(internal val graphics: WlrootsGraphics) : AutoCloseable {
    private val gpu: WlrootsGpuContext get() = graphics.gpu
    private val pixmap = Pixmap()
    private var surface: Surface? = null
    private var imageInfo: ImageInfo? = null
    private var widthValue = 0
    private var heightValue = 0
    private var generationValue = 0L
    private var validFrame = false
    private var drawing = false
    private var closeRequested = false
    private var closed = false

    public val width: Int
        get() {
            gpu.backend.assertThread()
            return widthValue
        }
    public val height: Int
        get() {
            gpu.backend.assertThread()
            return heightValue
        }
    public val allocationGeneration: Long
        get() {
            gpu.backend.assertThread()
            return generationValue
        }

    /** Clears transparently and draws into a persistent, independently allocated GPU surface. */
    public fun draw(width: Int, height: Int, draw: (Canvas) -> Unit): Boolean =
        drawFrame(width, height, clear = true, draw)

    /** Adds pixels without clearing a successfully drawn window frame. */
    internal fun overlay(draw: (Canvas) -> Unit): Boolean {
        gpu.backend.assertThread()
        if (!validFrame) return false
        return drawFrame(widthValue, heightValue, clear = false, draw)
    }

    private fun drawFrame(width: Int, height: Int, clear: Boolean, draw: (Canvas) -> Unit): Boolean {
        gpu.backend.assertThread()
        if (closed || closeRequested || width <= 0 || height <= 0 ||
            width > MAX_DIMENSION || height > MAX_DIMENSION
        ) return false
        check(!drawing) { "A capture target cannot be drawn reentrantly" }
        if (!graphics.beginCaptureOperation()) return false
        drawing = true
        validFrame = false
        try {
            return gpu.withCurrent {
                val current = prepare(width, height)
                if (clear) graphics.beforeCaptureDraw()
                val canvas = current.canvas
                val saved = canvas.saveCount
                canvas.save()
                try {
                    if (clear) canvas.clear(0)
                    draw(canvas)
                } finally {
                    canvas.restoreToCount(saved)
                }
                current.flushAndSubmit()
                gpu.checkGl("Drawing a capture target")
                validFrame = !closeRequested && graphics.captureIsOpen
                validFrame
            }
        } finally {
            drawing = false
            try {
                if (closeRequested) finishClose()
            } finally {
                graphics.endCaptureOperation()
            }
        }
    }

    private fun prepare(width: Int, height: Int): Surface {
        val current = surface
        if (current != null && widthValue == width && heightValue == height) return current
        val info = ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.PREMUL, ColorSpace.sRGB)
        // Failure is a capture error, never a reason to produce a raster or
        // fabricated black frame. EGL/renderer loss remains backend-fatal.
        val renderInfo = ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.PREMUL, ColorSpace.sRGB)
        val created = Surface.makeRenderTarget(gpu.skia, false, renderInfo, 0, SurfaceOrigin.TOP_LEFT, null)
        surface = created
        imageInfo = info
        widthValue = width
        heightValue = height
        generationValue++
        current?.close()
        return created
    }

    /** Reads directly into caller-owned native memory without a per-frame bitmap or byte array. */
    public fun readPixelsInto(destination: MemorySegment, strideBytes: Int): Boolean {
        gpu.backend.assertThread()
        if (closed || closeRequested || drawing || !validFrame) return false
        val current = surface ?: return false
        val info = imageInfo ?: return false
        val rowBytes = widthValue.toLong() * 4L
        val required = (heightValue.toLong() - 1L) * strideBytes.toLong() + rowBytes
        if (strideBytes.toLong() < rowBytes || !destination.isNative || destination.isReadOnly ||
            !destination.scope().isAlive || !destination.isAccessibleBy(Thread.currentThread()) ||
            destination.address() == 0L || destination.byteSize() < required
        ) return false
        if (!graphics.beginCaptureOperation()) return false
        try {
            return gpu.withCurrent {
                pixmap.reset(info, destination.address(), strideBytes)
                try {
                    val read = current.readPixels(pixmap, 0, 0)
                    gpu.checkGl("Reading a capture target")
                    read && graphics.captureIsOpen
                } finally {
                    pixmap.reset()
                    Reference.reachabilityFence(destination)
                }
            }
        } finally {
            graphics.endCaptureOperation()
        }
    }

    /** One-shot CPU snapshot for legacy screenshot callers; streaming uses [readPixelsInto]. */
    public fun snapshotImage(): Image? {
        gpu.backend.assertThread()
        if (closed || closeRequested || drawing || !validFrame) return null
        val current = surface ?: return null
        val info = imageInfo ?: return null
        if (!graphics.beginCaptureOperation()) return null
        try {
            return gpu.withCurrent {
                val bitmap = Bitmap()
                try {
                    if (!bitmap.allocPixels(info)) return@withCurrent null
                    val read = current.readPixels(bitmap, 0, 0)
                    gpu.checkGl("Snapshotting a capture target")
                    if (!read || !graphics.captureIsOpen) return@withCurrent null
                    bitmap.setImmutable()
                    Image.makeFromBitmap(bitmap)
                } finally {
                    bitmap.close()
                }
            }
        } finally {
            graphics.endCaptureOperation()
        }
    }

    override fun close() {
        gpu.backend.assertThread()
        if (closed || closeRequested) return
        closeRequested = true
        validFrame = false
        if (!drawing) finishClose()
    }

    private fun finishClose() {
        if (closed) return
        closed = true
        val current = surface
        surface = null
        imageInfo = null
        widthValue = 0
        heightValue = 0
        try {
            if (current != null) {
                if (gpu.backend.isRendererLost) {
                    gpu.abandonIfLost()
                    current.close()
                } else {
                    gpu.withCurrent { current.close() }
                }
            }
        } finally {
            try {
                pixmap.close()
            } finally {
                graphics.releaseCaptureTarget(this)
            }
        }
    }

    private companion object {
        const val MAX_DIMENSION = 1 shl 15
    }
}
