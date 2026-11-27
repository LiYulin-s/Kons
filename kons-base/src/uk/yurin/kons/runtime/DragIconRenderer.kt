package uk.yurin.kons.runtime

import androidx.compose.ui.geometry.Offset
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import org.jetbrains.skia.Canvas
import uk.yurin.skiko.wlroots.TextureSampling
import uk.yurin.wlroots.WlrootsOutput
import uk.yurin.wlroots.ffm.generated.WlrootsNative as C
import uk.yurin.wlroots.ffm.generated.timespec
import uk.yurin.wlroots.ffm.generated.wlr_cursor
import uk.yurin.wlroots.ffm.generated.wlr_surface
import uk.yurin.wlroots.ffm.generated.wlr_surface_state
import uk.yurin.wlroots.ffm.generated.wlr_surface_iterator_func_t

/** The WM owns DnD policy and icon lifetime; the base host only offers an overlay draw hook. */
internal class DragIconRenderer(private val runtime: CompositorRuntime) : AutoCloseable {
    private val arena = Arena.ofShared()
    private val frameTime = timespec.allocate(arena)
    private var drawingCanvas: Canvas? = null
    private var iconPosition = Offset.Zero
    private var lastFrameTime = Long.MIN_VALUE
    private var closed = false
    private val drawIcon = wlr_surface_iterator_func_t.allocate({ surface, x, y, _ ->
        try {
            val scale = runtime.outputScaleForPoint(
                runtime.backend.desktopBounds.left + iconPosition.x,
                runtime.backend.desktopBounds.top + iconPosition.y,
            )
            C.wlr_fractional_scale_v1_notify_scale(surface, scale.toDouble())
            C.wlr_surface_set_preferred_buffer_scale(
                surface,
                kotlin.math.ceil(scale.toDouble()).toInt().coerceAtLeast(1),
            )
            val current = wlr_surface.current(surface)
            runtime.graphics.drawSurface(
                canvas = checkNotNull(drawingCanvas),
                surface = surface,
                generation = wlr_surface_state.seq(current).toUInt().toLong(),
                x = iconPosition.x + x,
                y = iconPosition.y + y,
                sampling = TextureSampling.Copy,
            )
        } catch (failure: Throwable) {
            runtime.backend.requestStop(failure)
        }
    }, arena)
    private val finishIcon = wlr_surface_iterator_func_t.allocate({ surface, _, _, _ ->
        try { C.wlr_surface_send_frame_done(surface, frameTime) }
        catch (failure: Throwable) { runtime.backend.requestStop(failure) }
    }, arena)

    fun draw(canvas: Canvas, @Suppress("UNUSED_PARAMETER") nanoTime: Long) {
        if (closed) return
        val icon = runtime.input.dragIconSurface ?: return
        val cursor = runtime.backend.cursor
        val desktop = runtime.backend.desktopBounds
        val pointer = Offset(
            (wlr_cursor.x(cursor) - desktop.left).toFloat(),
            (wlr_cursor.y(cursor) - desktop.top).toFloat(),
        )
        iconPosition = pointer
        drawingCanvas = canvas
        try { C.wlr_surface_for_each_surface(icon, drawIcon, MemorySegment.NULL) }
        finally { drawingCanvas = null }
    }

    fun framePresented(@Suppress("UNUSED_PARAMETER") output: WlrootsOutput, nanoTime: Long) {
        if (closed || lastFrameTime == nanoTime) return
        val icon = runtime.input.dragIconSurface ?: return
        lastFrameTime = nanoTime
        timespec.tv_sec(frameTime, nanoTime / 1_000_000_000L)
        timespec.tv_nsec(frameTime, nanoTime % 1_000_000_000L)
        C.wlr_surface_for_each_surface(icon, finishIcon, MemorySegment.NULL)
    }

    override fun close() {
        runtime.backend.assertThread()
        if (closed) return
        closed = true
        arena.close()
    }
}
