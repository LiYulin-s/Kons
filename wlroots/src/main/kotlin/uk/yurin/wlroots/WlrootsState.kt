package uk.yurin.wlroots

/** StateFlow is current state, not an event log; intermediate transitions may be conflated. */
enum class BackendPhase { Created, Started, Running, Stopping, Closed }

data class BackendState(
    val phase: BackendPhase = BackendPhase.Created,
    val socketName: String? = null,
    val desktopBounds: NativeRect = NativeRect.Empty,
    val failureMessage: String? = null,
)

/** One hardware mode reported by an output. */
data class OutputMode(
    val width: Int,
    val height: Int,
    val refreshMHz: Int,
    val preferred: Boolean = false,
) {
    val refreshHz: Double get() = refreshMHz / 1000.0
}

/** Owner-thread output configuration request applied via `WlrootsOutput.applyConfig`. */
data class OutputConfigRequest(
    val enabled: Boolean? = null,
    val modeWidth: Int? = null,
    val modeHeight: Int? = null,
    val modeRefreshMHz: Int? = null,
    val scale: Float? = null,
    val transform: Int? = null,
    val layoutX: Int? = null,
    val layoutY: Int? = null,
)

data class OutputState(
    val id: OutputId,
    val name: String,
    val bounds: NativeRect,
    val pixelWidth: Int,
    val pixelHeight: Int,
    val scale: Float,
    val transform: Int,
    val enabled: Boolean,
    val isAlive: Boolean,
    val description: String = name,
    val make: String = "",
    val model: String = "",
    val serial: String = "",
    val physicalWidthMm: Int = 0,
    val physicalHeightMm: Int = 0,
    val refreshMHz: Int = 0,
    val modes: List<OutputMode> = emptyList(),
) {
    /** Stable key for persisting display settings across reboots (EDID make/model/serial with connector fallback). */
    val configKey: String
        get() = listOf(make, model, serial)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .takeIf { it.size >= 2 }
            ?.joinToString(":")
            ?: name
}
