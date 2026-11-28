package uk.yurin.kons.shell.applets.clipboard

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import uk.yurin.kons.clipboard.ClipboardConfig

@Immutable
@Serializable
internal data class ClipboardPreferences(
    val maxItems: Int = 50,
    val ignoreSensitive: Boolean = true,
    val persistToDisk: Boolean = false,
    val keepAfterClientExit: Boolean = true,
) {
    fun normalized(): ClipboardPreferences = copy(
        maxItems = maxItems.coerceIn(10, 200),
    )

    fun toHostConfig(): ClipboardConfig = ClipboardConfig(
        maxItems = maxItems.coerceIn(10, 200),
        ignoreSensitive = ignoreSensitive,
        persistToDisk = persistToDisk,
        keepAfterClientExit = keepAfterClientExit,
    )
}
