package uk.yurin.kons.window

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.unit.IntSize
import uk.yurin.kons.runtime.LocalGraphics
import uk.yurin.skiko.wlroots.TextureSampling

/** Uniform scale and centring offset that fits window content into a preview box. */
@Immutable
internal data class PreviewFit(val scale: Float, val dx: Float, val dy: Float)

/** Contain-fits [content] into [box], centred; null when either side is empty. */
internal fun previewFit(content: IntSize, box: Size): PreviewFit? {
    if (content.width <= 0 || content.height <= 0) return null
    if (!(box.width > 0f && box.height > 0f)) return null
    val scale = minOf(box.width / content.width, box.height / content.height)
    return PreviewFit(
        scale = scale,
        dx = (box.width - content.width * scale) / 2f,
        dy = (box.height - content.height * scale) / 2f,
    )
}

/**
 * Passive, scaled mirror of a window's committed surfaces.
 *
 * Unlike [WindowSlot.invoke] this never attaches a presentation: it cannot be
 * focused, receive input, configure the client or compete with the window's
 * real slot, so any number of previews may exist for one window. The committed
 * content geometry is contain-fitted into the box and clipped; popups outside
 * the geometry are cut off. [placeholder] is composed underneath and stays
 * visible until the client has committed content.
 *
 * [sampling] must match the window's live presentation: the texture store keeps
 * one entry per surface, so mixing copy and borrow rebuilds it on every draw.
 */
@Composable
public fun WindowPreview(
    window: WindowHandle,
    modifier: Modifier = Modifier,
    sampling: TextureSampling = TextureSampling.Copy,
    placeholder: @Composable () -> Unit = {},
) {
    Box(modifier.clipToBounds(), propagateMinConstraints = true) {
        placeholder()
        // `surfaces` only changes on map/unmap; generations are read at draw time
        // so commits redraw without recomposing.
        if (window.isAlive && window.isMapped && window.surfaces.isNotEmpty()) {
            val graphics = checkNotNull(LocalGraphics.current) { "Window rendering requires a ComposeSceneHost" }
            Box(
                Modifier.drawBehind {
                    if (!window.isAlive || !window.isMapped) return@drawBehind
                    val fit = previewFit(window.contentGeometry.size, size) ?: return@drawBehind
                    drawIntoCanvas { canvas ->
                        val skia = canvas.skiaCanvas
                        skia.save()
                        try {
                            skia.translate(fit.dx, fit.dy)
                            skia.scale(fit.scale, fit.scale)
                            for (surface in window.surfaces) {
                                if (!surface.isAlive || !surface.isMapped) continue
                                val generation = surface.generation
                                if (generation <= 0L) continue
                                graphics.drawSurface(
                                    canvas = skia,
                                    surface = surface.handle,
                                    generation = generation,
                                    x = surface.x.toFloat(),
                                    y = surface.y.toFloat(),
                                    sampling = sampling,
                                )
                            }
                        } finally {
                            skia.restore()
                        }
                    }
                },
            )
        }
    }
}
