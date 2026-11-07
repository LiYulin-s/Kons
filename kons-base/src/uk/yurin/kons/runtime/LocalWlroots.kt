package uk.yurin.kons.runtime

import androidx.compose.runtime.staticCompositionLocalOf
import uk.yurin.wlroots.WlrootsBackend
import uk.yurin.skiko.wlroots.WlrootsGraphics

/** Native state source; window/output inventories belong to wlroots, not the Compose host. */
val LocalWlroots = staticCompositionLocalOf<WlrootsBackend> {
    error("LocalWlroots requires a Compose scene host")
}

/** Rendering service supplied by the scene host; contains no window-management policy. */
internal val LocalGraphics = staticCompositionLocalOf<WlrootsGraphics> {
    error("Window rendering requires a ComposeSceneHost")
}
