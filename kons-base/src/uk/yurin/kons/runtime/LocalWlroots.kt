package uk.yurin.kons.runtime

import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import kotlinx.coroutines.flow.StateFlow
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import uk.yurin.kons.input.InputDeviceConfig
import uk.yurin.skiko.wlroots.WlrootsGraphics
import uk.yurin.wlroots.OutputConfigRequest
import uk.yurin.wlroots.OutputId
import uk.yurin.wlroots.WlrootsBackend
import uk.yurin.wlroots.WlrootsInputDevice
import uk.yurin.wlroots.WlrootsOutput

/** Native state source; window/output inventories belong to wlroots, not the Compose host. */
val LocalWlroots = staticCompositionLocalOf<WlrootsBackend> {
    error("LocalWlroots requires a Compose scene host")
}

/** Rendering service supplied by the scene host; null in offscreen tests without a GPU host. */
val LocalGraphics = staticCompositionLocalOf<WlrootsGraphics?> { null }

/**
 * Max active output HiDPI scale factor (default 1f).
 * Compose layout stays in Wayland logical units (`Density(1f)`), while bitmap loaders and
 * offscreen raster caches multiply their pixel target by [LocalOutputScale] for crisp HiDPI rendering.
 */
val LocalOutputScale = compositionLocalOf<Float> { 1f }

/**
 * Runtime control surface exposed by the compositor host to the shell layer for
 * HiDPI display configuration, libinput mouse/touchpad settings, and session lock isolation.
 */
@Stable
interface CompositorController {
    /** Live backend output inventory. */
    val outputs: StateFlow<List<WlrootsOutput>>
    /** Live backend input device inventory. */
    val inputs: StateFlow<List<WlrootsInputDevice>>
    /** True while either the built-in shell lock or an external `ext-session-lock-v1` client holds the lock. */
    val sessionLocked: StateFlow<Boolean>
    /** True while an external `ext-session-lock-v1` client owns the lock surface. */
    val externalLockActive: StateFlow<Boolean>
    /** Monotonically increasing counter incremented when an external lock client crashes while locked. */
    val externalLockCrashCount: StateFlow<Long>
    /** True while any client holds a Wayland idle inhibitor (`idle-inhibit-v1`). */
    val idleInhibited: StateFlow<Boolean>
    /** Monotonic `System.nanoTime()` of the latest physical user input event. */
    val lastActivityNanos: StateFlow<Long>

    /** Enters or exits built-in compositor lock mode (clears native grabs/focus and blocks window capture). */
    fun setBuiltinLockActive(locked: Boolean)

    /** Applies mouse/touchpad libinput and scroll settings to all current and future pointer devices. */
    fun applyInputConfig(config: InputDeviceConfig)

    /** Applies mode/scale/transform/position to an output on the compositor owner thread. */
    fun applyOutputConfig(outputId: OutputId, request: OutputConfigRequest): Result<Unit>
}

/** Optional compositor controller; null in pure offscreen UI tests without a native runtime. */
val LocalCompositorController = staticCompositionLocalOf<CompositorController?> { null }

/** Captures the current desktop frame as an [ImageBitmap] on the compositor thread. */
fun WlrootsGraphics.captureDesktop(): ImageBitmap? =
    captureDesktopImage()?.use { it.toComposeImageBitmap() }

/** Encodes an [ImageBitmap] into PNG bytes. */
fun encodePng(bitmap: ImageBitmap): ByteArray? =
    Image.makeFromBitmap(bitmap.asSkiaBitmap()).use { image ->
        image.encodeToData(EncodedImageFormat.PNG)?.use { it.bytes }
    }
