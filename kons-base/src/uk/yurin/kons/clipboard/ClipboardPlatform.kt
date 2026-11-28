package uk.yurin.kons.clipboard

import androidx.compose.runtime.staticCompositionLocalOf
import uk.yurin.wlroots.WlrootsBackend
import uk.yurin.wlroots.WlrootsClipboard

/** Decoupled clipboard selection capture payload delivered from `:kons-base` to `:kons-lib`. */
data class ClipboardCapture(
    val mimeTypes: List<String>,
    val primaryMime: String,
    val bytes: ByteArray,
    val isSensitive: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ClipboardCapture) return false
        return mimeTypes == other.mimeTypes &&
            primaryMime == other.primaryMime &&
            bytes.contentEquals(other.bytes) &&
            isSensitive == other.isSensitive
    }

    override fun hashCode(): Int {
        var result = mimeTypes.hashCode()
        result = 31 * result + primaryMime.hashCode()
        result = 31 * result + bytes.contentHashCode()
        result = 31 * result + isSensitive.hashCode()
        return result
    }
}

/** Platform bridge between native Wayland selection events and the session clipboard host. */
interface ClipboardPlatform {
    fun subscribe(listener: (ClipboardCapture) -> Unit): AutoCloseable
    fun publishSelection(offers: Map<String, ByteArray>)
    fun clearSelection()
    fun setKeepAfterClientExit(enabled: Boolean)
}

/** Optional clipboard platform; null in offscreen UI tests without a native compositor runtime. */
val LocalClipboardPlatform = staticCompositionLocalOf<ClipboardPlatform?> { null }

internal class CompositorClipboardPlatform(
    private val backend: WlrootsBackend,
) : ClipboardPlatform {
    private val clipboard: WlrootsClipboard get() = backend.clipboard

    override fun subscribe(listener: (ClipboardCapture) -> Unit): AutoCloseable {
        val cb: (uk.yurin.wlroots.ClipboardCaptureEvent) -> Unit = { event ->
            listener(
                ClipboardCapture(
                    mimeTypes = event.mimeTypes,
                    primaryMime = event.primaryMime,
                    bytes = event.bytes,
                    isSensitive = event.isSensitive,
                ),
            )
        }
        clipboard.captureListener = cb
        return AutoCloseable {
            if (clipboard.captureListener === cb) {
                clipboard.captureListener = null
            }
        }
    }

    override fun publishSelection(offers: Map<String, ByteArray>) {
        if (offers.isEmpty()) return
        runCatching {
            backend.dispatcher.post(Runnable {
                clipboard.publishSelection(offers)
            })
        }
    }

    override fun clearSelection() {
        runCatching {
            backend.dispatcher.post(Runnable {
                clipboard.clearSelection()
            })
        }
    }

    override fun setKeepAfterClientExit(enabled: Boolean) {
        clipboard.keepAfterClientExit = enabled
    }
}
