package uk.yurin.kons.shell.applets.screenshot

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

@Immutable
@Serializable
internal data class ScreenshotPreferences(
    val notifyOnCapture: Boolean = true,
)
