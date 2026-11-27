package uk.yurin.kons.runtime

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import java.lang.foreign.Arena
import kotlinx.coroutines.Job
import uk.yurin.kons.inputmethod.InputMethodPlatform
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.text.input.PlatformTextInputService
import org.jetbrains.skia.Canvas
import org.jetbrains.skiko.SkikoRenderDelegate
import uk.yurin.wlroots.ffm.allocateCString
import uk.yurin.wlroots.ffm.generated.WlrootsNative as C

/**
 * Owns one Compose scene and feeds it from the wlroots render delegate.
 *
 * The host implements scene lifecycle, input entry points and pointer-icon
 * application; window placement, stacking and protocol policy stay in
 * [ComposeHostCallbacks]. Every method runs on the compositor thread.
 */
@OptIn(InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
class ComposeSceneHost(
    private val callbacks: ComposeHostCallbacks,
    private val inputMethodPlatform: InputMethodPlatform,
) : SkikoRenderDelegate, AutoCloseable {
    private val arena = Arena.ofShared()
    private val cursorNames = listOf("default", "pointer", "text", "crosshair").associateWith { arena.allocateCString(it) }
    private var cursorName = "default"
    private var appliedCursorName: String? = null
    private var outputScale by mutableFloatStateOf(1f)
    private var closed = false
    private var size by mutableStateOf(IntSize.Zero)
    private var modifiers by mutableStateOf(PointerKeyboardModifiers())
    private val info = object : WindowInfo {
        override val isWindowFocused: Boolean get() = true
        override val containerSize: IntSize get() = size
        override val containerDpSize: DpSize get() = DpSize(size.width.dp, size.height.dp)
        override val keyboardModifiers: PointerKeyboardModifiers get() = modifiers
    }
    private val platform = object : PlatformContext by PlatformContext.Empty() {
        override val windowInfo: WindowInfo get() = info
        override val measureDrawLayerBounds: Boolean get() = true
        override val textInputService: PlatformTextInputService get() = inputMethodPlatform.textInputService
        override suspend fun startInputMethod(request: PlatformTextInputMethodRequest): Nothing =
            inputMethodPlatform.startInputMethod(request)
        override fun setPointerIcon(pointerIcon: PointerIcon) {
            cursorName = when (pointerIcon) {
                PointerIcon.Hand -> "pointer"
                PointerIcon.Text -> "text"
                PointerIcon.Crosshair -> "crosshair"
                else -> "default"
            }
        }
    }
    private val recomposer = FrameRecomposer(callbacks.backend.dispatcher, callbacks::invalidate)
    val scene: ComposeScene = CanvasLayersComposeScene(
        frameRecomposer = recomposer,
        density = Density(1f),
        size = IntSize.Zero,
        platformContext = platform,
        invalidateLayout = callbacks::invalidate,
        invalidateDraw = callbacks::invalidate,
    )

    fun setContent(content: @Composable () -> Unit) {
        check(!closed) { "ComposeSceneHost is closed" }
        scene.setContent {
            CompositionLocalProvider(
                LocalWlroots provides callbacks.backend,
                LocalGraphics provides callbacks.graphics,
                LocalOutputScale provides outputScale,
            ) {
                Box(Modifier.fillMaxSize().then(callbacks.rootModifier())) {
                    content()
                }
            }
        }
    }

    fun resize(value: IntSize) {
        if (size == value || closed) return
        size = value
        scene.size = value
        callbacks.invalidate()
    }

    fun beforeInput() {
        if (closed) return
        callbacks.backend.assertThread()
        scene.measureAndLayout()
        callbacks.afterLayout()
        inputMethodPlatform.afterLayout()
    }

    fun updateModifiers(value: PointerKeyboardModifiers) { modifiers = value }

    fun updateOutputScale(scale: Float) {
        val normalized = scale.coerceIn(1f, 4f)
        if (outputScale != normalized) {
            outputScale = normalized
            callbacks.invalidate()
        }
    }

    fun invalidateAppliedPointerIcon() {
        appliedCursorName = null
    }

    fun applyPointerIcon() {
        if (closed) return
        if (appliedCursorName == cursorName) return
        appliedCursorName = cursorName
        C.wlr_cursor_set_xcursor(callbacks.backend.cursor, callbacks.backend.xcursorManager, cursorNames.getValue(cursorName))
    }

    override fun onRender(canvas: Canvas, width: Int, height: Int, nanoTime: Long) {
        if (closed) return
        resize(IntSize(width, height))
        recomposer.performFrame(nanoTime)
        scene.measureAndLayout()
        callbacks.afterLayout()
        inputMethodPlatform.afterLayout()
        scene.draw(canvas.asComposeCanvas())
        callbacks.drawOverlay(canvas, nanoTime)
    }


    override fun close() {
        if (closed) return
        closed = true
        try { scene.close() }
        finally {
            recomposer.close()
            arena.close()
        }
    }

    /** Disposed effects can still be returning from IO; keep their owner dispatcher alive. */
    internal suspend fun awaitClosed() {
        recomposer.compositionContext.effectCoroutineContext[Job]?.join()
    }
}
