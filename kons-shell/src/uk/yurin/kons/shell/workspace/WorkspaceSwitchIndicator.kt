package uk.yurin.kons.shell.workspace

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.delay
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_chevron_left
import uk.yurin.kons.resources.ic_chevron_right
import uk.yurin.kons.shell.ui.ShellIcon

/** How long a published workspace switch OSD hint stays visible. */
internal const val WorkspaceSwitchHintMillis = 650L

/**
 * On-screen display (OSD) pill shown when switching workspaces.
 * Displays the transition direction chevron, target workspace number and name,
 * active layout mode, slot count, and mini workspace position dots.
 */
@Composable
internal fun BoxScope.WorkspaceSwitchIndicator(wm: WindowManagerState) {
    val transition = wm.animatingWorkspaceSwitch
    val token = wm.workspaceSwitchToken
    val last = remember { LastWorkspaceSwitch() }
    if (transition != null) {
        SideEffect { last.value = transition }
    }
    LaunchedEffect(transition, token) {
        if (transition == null) return@LaunchedEffect
        delay(WorkspaceSwitchHintMillis)
        wm.finishWorkspaceSwitch(token)
    }
    val current = transition ?: last.value
    val direction = current?.direction ?: 1
    val totalWorkspaces = wm.workspaces.size.coerceAtLeast(1)

    AnimatedVisibility(
        visible = transition != null,
        modifier = Modifier
            .align(Alignment.TopCenter)
            .padding(top = 20.dp)
            .zIndex(8f),
        enter = fadeIn(tween(150)) + slideInHorizontally(
            animationSpec = tween(200, easing = FastOutSlowInEasing),
        ) { width -> (width / 3) * direction },
        exit = fadeOut(tween(180)) + slideOutHorizontally(
            animationSpec = tween(180, easing = FastOutSlowInEasing),
        ) { width -> -(width / 4) * direction },
    ) {
        if (current != null) {
            val slotSummary = when (current.slotCount) {
                0 -> "Empty"
                1 -> "1 slot"
                else -> "${current.slotCount} slots"
            }
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.95f),
                contentColor = MaterialTheme.colorScheme.onSurface,
                tonalElevation = 8.dp,
                shadowElevation = 8.dp,
                border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                modifier = Modifier
                    .testTag("workspace-switch-indicator")
                    .semantics {
                        contentDescription = "Switched to ${current.toName} (${current.layoutLabel}, $slotSummary)"
                    },
            ) {
                Row(
                    Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (current.direction < 0) {
                        ShellIcon(
                            Res.drawable.ic_chevron_left,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Box(
                        Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "${current.toNumber}",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = current.toName,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "${current.layoutLabel} · $slotSummary",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (totalWorkspaces > 1) {
                            Row(
                                Modifier.padding(top = 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                for (index in 1..totalWorkspaces) {
                                    val isTarget = index == current.toNumber
                                    Box(
                                        Modifier
                                            .size(width = if (isTarget) 14.dp else 6.dp, height = 6.dp)
                                            .clip(CircleShape)
                                            .background(
                                                if (isTarget) {
                                                    MaterialTheme.colorScheme.primary
                                                } else {
                                                    MaterialTheme.colorScheme.outlineVariant
                                                },
                                            ),
                                    )
                                }
                            }
                        }
                    }
                    if (current.direction >= 0) {
                        ShellIcon(
                            Res.drawable.ic_chevron_right,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
}

private class LastWorkspaceSwitch {
    var value: WorkspaceSwitchTransition? = null
}
