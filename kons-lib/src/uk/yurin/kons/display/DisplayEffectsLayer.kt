package uk.yurin.kons.display

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import uk.yurin.kons.scope.DisplayEffects

/** Session software effects, drawn dim first and warm second without participating in input. */
@Composable
fun DisplayEffectsLayer(effects: DisplayEffects, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize()) {
        BrightnessLayer(effects.brightness)
        NightLightLayer(effects.nightLight)
    }
}

/** Smoothly dims the output below 1.0 without altering native client surfaces. */
@Composable
private fun BrightnessLayer(level: Float) {
    val clamped = level.coerceIn(0.35f, 1f)
    val alpha by animateFloatAsState(
        targetValue = 1f - clamped,
        animationSpec = tween(180),
        label = "brightnessAlpha",
    )
    if (alpha > 0.005f) {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = alpha)))
    }
}

/** Warm amber tint overlay for reduced blue light. */
@Composable
private fun NightLightLayer(enabled: Boolean) {
    val alpha by animateFloatAsState(
        targetValue = if (enabled) 0.14f else 0f,
        animationSpec = tween(250),
        label = "nightLightAlpha",
    )
    if (alpha > 0.005f) {
        Box(Modifier.fillMaxSize().background(Color(0xFFFF8F00).copy(alpha = alpha)))
    }
}
