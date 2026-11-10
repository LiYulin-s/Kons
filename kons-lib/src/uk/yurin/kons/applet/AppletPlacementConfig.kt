package uk.yurin.kons.applet

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

/** Host-owned enablement and placement, independent of an applet's preferences. */
@Immutable
@Serializable
data class AppletPlacementConfig(
    val enabled: Boolean = true,
    val inTopbar: Boolean = true,
    val inDrawer: Boolean = true,
    /** Equal orders retain registration order. */
    val order: Int = 0,
)
