package uk.yurin.kons.shell.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_expand_more

@Composable
internal fun QuickControlTile(
    label: String,
    icon: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    checked: Boolean? = null,
    enabled: Boolean = true,
    emphasized: Boolean = false,
    onExpand: (() -> Unit)? = null,
    expandLabel: String = "Expand $label",
) {
    val active = checked == true || emphasized
    val colors = MaterialTheme.colorScheme
    val containerColor by animateColorAsState(
        targetValue = if (active) colors.primary else colors.surfaceContainer,
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "quickControlContainerColor",
    )
    val contentColor by animateColorAsState(
        targetValue = if (active) colors.onPrimary else colors.onSurface,
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "quickControlContentColor",
    )
    val mainContentAlpha by animateFloatAsState(
        targetValue = if (enabled) 1f else 0.38f,
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "quickControlMainContentAlpha",
    )
    val mainAction = if (checked != null) {
        Modifier.toggleable(
            value = checked,
            enabled = enabled,
            role = Role.Switch,
            interactionSource = null,
            indication = ripple(),
            onValueChange = { onClick() },
        )
    } else {
        Modifier.clickable(
            enabled = enabled,
            role = Role.Button,
            interactionSource = null,
            indication = ripple(),
            onClick = onClick,
        )
    }
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        color = containerColor,
        contentColor = contentColor,
    ) {
        Row(
            modifier = Modifier.heightIn(min = 88.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CompositionLocalProvider(
                LocalContentColor provides contentColor.copy(alpha = contentColor.alpha * mainContentAlpha),
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 88.dp)
                        .then(mainAction)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
                ) {
                    Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                        icon()
                    }
                    Text(
                        text = label,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (onExpand != null) {
                TooltipIconButton(
                    icon = Res.drawable.ic_expand_more,
                    label = expandLabel,
                    onClick = onExpand,
                    modifier = Modifier.padding(end = 12.dp).size(48.dp),
                )
            }
        }
    }
}
