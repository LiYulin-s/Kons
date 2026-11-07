package uk.yurin.kons.runtime

import androidx.compose.ui.Modifier
import org.jetbrains.skia.Canvas
import uk.yurin.skiko.wlroots.WlrootsGraphics
import uk.yurin.wlroots.WlrootsBackend

/**
 * Application-owned policy hooks around the Compose scene. Every member is
 * invoked on the compositor thread; the scene host owns no window policy.
 */
interface ComposeHostCallbacks {
    /** Native state and the owner-thread event loop. */
    val backend: WlrootsBackend

    /** GPU presentation service paired with [backend]. */
    val graphics: WlrootsGraphics

    /** Requests a recomposition and a new output frame. */
    fun invalidate()

    /** Runs after each measure/layout pass, before input dispatch returns. */
    fun afterLayout()

    /** Input policy applied around all scene content. */
    fun rootModifier(): Modifier

    /** Draws host-owned overlay content into the same recorded frame. */
    fun drawOverlay(canvas: Canvas, frameTimeNanos: Long)
}
