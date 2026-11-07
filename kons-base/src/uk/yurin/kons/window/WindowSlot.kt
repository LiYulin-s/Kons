package uk.yurin.kons.window

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.Stable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import kotlinx.coroutines.flow.StateFlow

/** Stable identity of one mapped window; native addresses are never identities. */
@JvmInline
public value class WindowId(public val value: Long)

/**
 * Stable composable projection of one mapped native window.
 *
 * A slot is allocated once per mapped role and keeps its identity across
 * metadata changes and unmap/remap cycles. It delegates [WindowHandle], so
 * layouts read `title`, `decoration`, `isFocused` and call `requestClose()` /
 * `requestFocus()` directly; [invoke] presents the client surfaces.
 */
@Stable
public class WindowSlot internal constructor(
    window: WindowHandle,
    private val present: @Composable (Modifier, WindowState, WindowRequestHandler?) -> Unit,
) : WindowHandle by window {
    /**
     * Presents the window inside the caller's layout.
     *
     * [modifier] is authoritative: `weight`, `padding`, `graphicsLayer`, `clip`
     * and `zIndex` apply to the complete surface tree, including popups.
     * [state] carries WM-owned presentation inputs. [onRequest] is the event
     * sink for chrome- or client-initiated move/resize/maximize/fullscreen/
     * minimize intents; without it the slot is a passive mirror.
     */
    @Composable
    public operator fun invoke(
        modifier: Modifier = Modifier,
        state: WindowState = WindowState.Default,
        onRequest: WindowRequestHandler? = null,
    ) {
        present(modifier, state, onRequest)
    }
}

/**
 * Builds one slot. [inputModifier] is composed for each presentation and
 * appended after the caller's layout modifier, so a layout never repeats
 * keyboard, pointer, focus or coordinate forwarding.
 */
public fun windowSlot(
    window: WindowHandle,
    inputModifier: @Composable (WindowState, WindowRequestHandler?) -> Modifier = { _, _ -> Modifier },
): WindowSlot = WindowSlot(window) { modifier, state, onRequest ->
    if (window.isAlive && window.isMapped) {
        PresentWindow(window, modifier.then(inputModifier(state, onRequest)), state)
    }
}

/** Mapped windows in creation order; republished only on map/unmap/destroy. */
public val LocalWindows: ProvidableCompositionLocal<StateFlow<List<WindowSlot>>> =
    staticCompositionLocalOf { error("LocalWindows requires a WM-provided window source") }
