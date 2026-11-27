package uk.yurin.kons.shell.workspace

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideIn
import androidx.compose.animation.slideOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.DrawableResource
import uk.yurin.kons.layout.Axis
import uk.yurin.kons.layout.FocusTransition
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_chevron_left
import uk.yurin.kons.resources.ic_chevron_right
import uk.yurin.kons.resources.ic_expand_less
import uk.yurin.kons.resources.ic_expand_more
import uk.yurin.kons.shell.ui.ShellIcon

/** How long a published focus transition stays visible. */
internal const val FocusTransitionMillis = 240L

/**
 * Shows the active layout's description of the last focus migration: an edge
 * chevron that slides in along a [FocusTransition.Directional] axis, or an
 * "n → m" pill for an [FocusTransition.Ordered] jump. Clears the model's
 * transition after [FocusTransitionMillis] unless a newer one replaced it.
 */
@Composable
internal fun BoxScope.FocusTransitionIndicator(wm: WindowManagerState) {
    val transition = wm.animatingFocusTransition
    val token = wm.focusTransitionToken
    LaunchedEffect(token) {
        if (transition == null) return@LaunchedEffect
        delay(FocusTransitionMillis)
        wm.finishFocusTransition(token)
    }
    // Keep the last committed value so the exit animation still knows what to draw.
    val last = remember(wm) { LastTransition() }
    SideEffect { if (transition != null) last.value = transition }
    val current = transition ?: last.value ?: return
    val alignment = when (current) {
        is FocusTransition.Directional -> when (current.axis) {
            Axis.Horizontal -> if (current.direction > 0) Alignment.CenterEnd else Alignment.CenterStart
            Axis.Vertical -> if (current.direction > 0) Alignment.BottomCenter else Alignment.TopCenter
        }
        else -> Alignment.BottomCenter
    }
    val travel = 24
    val from = when (current) {
        is FocusTransition.Directional -> when (current.axis) {
            Axis.Horizontal -> IntOffset(-current.direction * travel, 0)
            Axis.Vertical -> IntOffset(0, -current.direction * travel)
        }
        else -> IntOffset(0, travel)
    }
    AnimatedVisibility(
        visible = transition != null,
        enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()) +
            slideIn(MaterialTheme.motionScheme.fastSpatialSpec()) { from },
        exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) +
            slideOut(MaterialTheme.motionScheme.fastSpatialSpec()) { IntOffset(-from.x, -from.y) },
        modifier = Modifier.align(alignment).padding(16.dp),
    ) {
        when (current) {
            is FocusTransition.Directional -> Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.92f),
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                shadowElevation = 3.dp,
                modifier = Modifier.size(32.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    ShellIcon(chevron(current), contentDescription = null, modifier = Modifier.size(22.dp))
                }
            }
            is FocusTransition.Ordered -> Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.92f),
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                shadowElevation = 3.dp,
            ) {
                Text(
                    "${current.fromIndex + 1} → ${current.toIndex + 1}",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
            FocusTransition.Instant -> Unit
        }
    }
}

private fun chevron(transition: FocusTransition.Directional): DrawableResource = when (transition.axis) {
    Axis.Horizontal -> if (transition.direction > 0) Res.drawable.ic_chevron_right else Res.drawable.ic_chevron_left
    Axis.Vertical -> if (transition.direction > 0) Res.drawable.ic_expand_more else Res.drawable.ic_expand_less
}

private class LastTransition {
    var value: FocusTransition? = null
}
