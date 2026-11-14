package uk.yurin.skiko.wlroots

/** One deferred shared recording/presentation batch, not a second Compose frame. */
public data class WlrootsCaptureBatch(
    val frameTimeNanos: Long,
    val recordingGeneration: Long,
)
