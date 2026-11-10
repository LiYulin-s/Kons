package uk.yurin.kons.scope

import androidx.compose.runtime.Stable

/** Session-only software display effects, independent of panel visibility. */
@Stable
interface DisplayEffects {
    val brightness: Float
    val nightLight: Boolean
    /** Sets the brightness level, clamped by the host to 0.35..1. */
    fun setBrightness(level: Float)
    fun setNightLight(enabled: Boolean)
}
