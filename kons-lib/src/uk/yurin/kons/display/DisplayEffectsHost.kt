package uk.yurin.kons.display

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import uk.yurin.kons.scope.DisplayEffects

@Stable
class DisplayEffectsHost : DisplayEffects {
    private var currentBrightness by mutableStateOf(1f)
    private var currentNightLight by mutableStateOf(false)

    override val brightness: Float
        get() = currentBrightness

    override val nightLight: Boolean
        get() = currentNightLight

    override fun setBrightness(level: Float) {
        currentBrightness = level.coerceIn(0.35f, 1f)
    }

    override fun setNightLight(enabled: Boolean) {
        currentNightLight = enabled
    }
}
