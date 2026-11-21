package uk.yurin.kons.shell.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import uk.yurin.kons.applet.LocalAppletTileExpanded
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_expand_more

@Composable
internal fun QuickControlTile(
    label: String,
    icon: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    checked: Boolean? = null,
    enabled: Boolean = true,
    emphasized: Boolean = false,
    expanded: Boolean = LocalAppletTileExpanded.current,
    onExpand: (() -> Unit)? = null,
    expandLabel: String = "Expand $label",
) {
    val active = checked == true || emphasized
    val colors = MaterialTheme.colorScheme
    val containerColor by animateColorAsState(
        targetValue = when {
            active -> colors.primary
            expanded -> colors.secondaryContainer
            else -> colors.surfaceContainer
        },
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "quickControlContainerColor",
    )
    val contentColor by animateColorAsState(
        targetValue = when {
            active -> colors.onPrimary
            expanded -> colors.onSecondaryContainer
            else -> colors.onSurface
        },
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "quickControlContentColor",
    )
    val secondaryColor by animateColorAsState(
        targetValue = when {
            active -> colors.onPrimary.copy(alpha = 0.82f)
            expanded -> colors.onSecondaryContainer.copy(alpha = 0.82f)
            else -> colors.onSurfaceVariant
        },
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "quickControlSecondaryColor",
    )
    val mainContentAlpha by animateFloatAsState(
        targetValue = if (enabled) 1f else 0.38f,
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "quickControlMainContentAlpha",
    )
    val shape = MaterialTheme.shapes.large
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
        shape = shape,
        color = containerColor,
        contentColor = contentColor,
    ) {
        Box(modifier = Modifier.fillMaxWidth().heightIn(min = 76.dp)) {
            CompositionLocalProvider(
                LocalContentColor provides contentColor.copy(alpha = contentColor.alpha * mainContentAlpha),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 76.dp)
                        .clip(shape)
                        .then(mainAction)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .padding(end = if (onExpand != null) 28.dp else 0.dp),
                    ) {
                        Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
                            icon()
                        }
                    }
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = if (subtitle == null) 2 else 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!subtitle.isNullOrBlank()) {
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = secondaryColor.copy(alpha = secondaryColor.alpha * mainContentAlpha),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            if (onExpand != null) {
                TileExpandButton(
                    expanded = expanded,
                    label = expandLabel,
                    onClick = onExpand,
                    modifier = Modifier.align(Alignment.TopEnd).padding(4.dp),
                )
            }
        }
    }
}

/** Unified single-row slider tile combining a toggle pill/icon button, inline Slider, readout, and expand chevron. */
@Composable
internal fun QuickSliderTile(
    icon: @Composable () -> Unit,
    onToggle: () -> Unit,
    toggleDescription: String,
    sliderValue: Float,
    onSliderValueChange: (Float) -> Unit,
    sliderRange: ClosedFloatingPointRange<Float>,
    sliderDescription: String,
    modifier: Modifier = Modifier,
    toggleLabel: String? = null,
    valueLabel: String? = null,
    checked: Boolean? = null,
    enabled: Boolean = true,
    expanded: Boolean = LocalAppletTileExpanded.current,
    onExpand: (() -> Unit)? = null,
    expandLabel: String = "Expand $sliderDescription",
) {
    val active = checked == true
    val colors = MaterialTheme.colorScheme
    val cardColor by animateColorAsState(
        targetValue = if (expanded) colors.secondaryContainer else colors.surfaceContainer,
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "quickSliderCardColor",
    )
    val cardContentColor by animateColorAsState(
        targetValue = if (expanded) colors.onSecondaryContainer else colors.onSurface,
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "quickSliderCardContentColor",
    )
    val valueColor by animateColorAsState(
        targetValue = if (expanded) colors.onSecondaryContainer.copy(alpha = 0.82f) else colors.onSurfaceVariant,
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "quickSliderValueColor",
    )
    val pillColor by animateColorAsState(
        targetValue = when {
            active -> colors.primary
            expanded -> colors.surfaceContainerHighest
            else -> colors.surfaceContainerHigh
        },
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "quickSliderPillColor",
    )
    val pillContentColor by animateColorAsState(
        targetValue = if (active) colors.onPrimary else colors.onSurface,
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "quickSliderPillContentColor",
    )
    val pillContentAlpha by animateFloatAsState(
        targetValue = if (enabled) 1f else 0.38f,
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "quickSliderPillContentAlpha",
    )
    val toggleShape = if (toggleLabel != null) MaterialTheme.shapes.medium else CircleShape
    val toggleModifier = if (checked != null) {
        Modifier.toggleable(
            value = checked,
            enabled = enabled,
            role = Role.Switch,
            interactionSource = null,
            indication = ripple(),
            onValueChange = { onToggle() },
        )
    } else {
        Modifier.clickable(
            enabled = enabled,
            role = Role.Button,
            interactionSource = null,
            indication = ripple(),
            onClick = onToggle,
        )
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = cardColor,
        contentColor = cardContentColor,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                shape = toggleShape,
                color = pillColor,
                contentColor = pillContentColor,
            ) {
                CompositionLocalProvider(
                    LocalContentColor provides pillContentColor.copy(alpha = pillContentColor.alpha * pillContentAlpha),
                ) {
                    if (toggleLabel == null) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(toggleShape)
                                .then(toggleModifier)
                                .semantics { contentDescription = toggleDescription },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
                                icon()
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier
                                .heightIn(min = 40.dp)
                                .clip(toggleShape)
                                .then(toggleModifier)
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
                                icon()
                            }
                            Text(
                                text = toggleLabel,
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            Slider(
                value = sliderValue,
                onValueChange = onSliderValueChange,
                valueRange = sliderRange,
                enabled = enabled,
                modifier = Modifier
                    .weight(1f)
                    .semantics { contentDescription = sliderDescription },
            )
            if (!valueLabel.isNullOrBlank()) {
                Text(
                    text = valueLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = valueColor.copy(alpha = valueColor.alpha * pillContentAlpha),
                    maxLines = 1,
                )
            }
            if (onExpand != null) {
                TileExpandButton(
                    expanded = expanded,
                    label = expandLabel,
                    onClick = onExpand,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TileExpandButton(
    expanded: Boolean,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "tileExpandChevron",
    )
    Box(modifier) {
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
            tooltip = { PlainTooltip { Text(label) } },
            state = rememberTooltipState(),
        ) {
            IconButton(
                onClick = onClick,
                modifier = Modifier
                    .size(36.dp)
                    .semantics {
                        contentDescription = label
                        stateDescription = if (expanded) "Expanded" else "Collapsed"
                    },
            ) {
                ShellIcon(
                    Res.drawable.ic_expand_more,
                    contentDescription = null,
                    modifier = Modifier
                        .size(20.dp)
                        .graphicsLayer { rotationZ = rotation },
                )
            }
        }
    }
}
