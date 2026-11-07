package uk.yurin.wlroots

/** StateFlow is current state, not an event log; intermediate transitions may be conflated. */
enum class BackendPhase { Created, Started, Running, Stopping, Closed }

data class BackendState(
    val phase: BackendPhase = BackendPhase.Created,
    val socketName: String? = null,
    val desktopBounds: NativeRect = NativeRect.Empty,
    val failureMessage: String? = null,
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
)
