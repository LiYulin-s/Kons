package uk.yurin.skiko.wlroots

import java.lang.foreign.Arena
import org.jetbrains.skia.Matrix33
import uk.yurin.wlroots.NativeRect
import uk.yurin.wlroots.OutputState
import uk.yurin.wlroots.ffm.generated.WlrootsNative as C
import uk.yurin.wlroots.ffm.generated.wlr_box

internal class WlrootsOutputMapping(
    val sceneToBuffer: Matrix33,
    val bufferToDesktop: Matrix33,
    val inverseTransform: Int,
    val transformedWidth: Int,
    val transformedHeight: Int,
)

/** One authoritative affine mapping for presentation and native-buffer capture. */
internal class WlrootsOutputTransform(arena: Arena) {
    private val source = wlr_box.allocate(arena)
    private val destination = wlr_box.allocate(arena)
    private val probe = FloatArray(6)
    private var previousWidth = 0
    private var previousHeight = 0
    private var previousDesktop: NativeRect? = null
    private var previousState: OutputState? = null
    private var cached: WlrootsOutputMapping? = null

    /**
     * wlroots transforms three points to derive every rotation/reflection. The
     * recorded picture starts at the desktop origin; the inverse maps native
     * buffer pixels to absolute, upright logical desktop coordinates.
     */
    fun mapping(
        bufferWidth: Int,
        bufferHeight: Int,
        desktopBounds: NativeRect,
        snapshot: OutputState,
    ): WlrootsOutputMapping? {
        if (previousWidth == bufferWidth && previousHeight == bufferHeight &&
            previousDesktop == desktopBounds && previousState == snapshot
        ) return cached
        val bounds = snapshot.bounds
        if (bounds.width <= 0 || bounds.height <= 0 || bufferWidth <= 0 || bufferHeight <= 0 ||
            snapshot.transform !in 0..7 || !snapshot.scale.isFinite() || snapshot.scale <= 0f
        ) return null

        val odd = (snapshot.transform and 1) != 0
        val transformedWidth = if (odd) bufferHeight else bufferWidth
        val transformedHeight = if (odd) bufferWidth else bufferHeight
        val inverse = C.wlr_output_transform_invert(snapshot.transform)
        mapPoint(0, 0, inverse, transformedWidth, transformedHeight, 0)
        mapPoint(transformedWidth, 0, inverse, transformedWidth, transformedHeight, 2)
        mapPoint(0, transformedHeight, inverse, transformedWidth, transformedHeight, 4)

        val p0x = probe[0]
        val p0y = probe[1]
        val scaleX = transformedWidth.toFloat() / bounds.width.toFloat()
        val scaleY = transformedHeight.toFloat() / bounds.height.toFloat()
        val m00 = (probe[2] - p0x) / transformedWidth.toFloat() * scaleX
        val m10 = (probe[3] - p0y) / transformedWidth.toFloat() * scaleX
        val m01 = (probe[4] - p0x) / transformedHeight.toFloat() * scaleY
        val m11 = (probe[5] - p0y) / transformedHeight.toFloat() * scaleY
        val originX = (bounds.left.toLong() - desktopBounds.left.toLong()).toFloat()
        val originY = (bounds.top.toLong() - desktopBounds.top.toLong()).toFloat()
        val m02 = p0x - m00 * originX - m01 * originY
        val m12 = p0y - m10 * originX - m11 * originY
        val determinant = m00 * m11 - m01 * m10
        if (!determinant.isFinite() || determinant == 0f) return null
        val i00 = m11 / determinant
        val i01 = -m01 / determinant
        val i10 = -m10 / determinant
        val i11 = m00 / determinant
        val mapping = WlrootsOutputMapping(
            sceneToBuffer = Matrix33(m00, m01, m02, m10, m11, m12, 0f, 0f, 1f),
            bufferToDesktop = Matrix33(
                i00, i01, desktopBounds.left.toFloat() - i00 * m02 - i01 * m12,
                i10, i11, desktopBounds.top.toFloat() - i10 * m02 - i11 * m12,
                0f, 0f, 1f,
            ),
            inverseTransform = inverse,
            transformedWidth = transformedWidth,
            transformedHeight = transformedHeight,
        )
        previousWidth = bufferWidth
        previousHeight = bufferHeight
        previousDesktop = desktopBounds
        previousState = snapshot
        cached = mapping
        return mapping
    }

    private fun mapPoint(x: Int, y: Int, transform: Int, width: Int, height: Int, offset: Int) {
        wlr_box.x(source, x)
        wlr_box.y(source, y)
        wlr_box.width(source, 0)
        wlr_box.height(source, 0)
        C.wlr_box_transform(destination, source, transform, width, height)
        probe[offset] = wlr_box.x(destination).toFloat()
        probe[offset + 1] = wlr_box.y(destination).toFloat()
    }
}
