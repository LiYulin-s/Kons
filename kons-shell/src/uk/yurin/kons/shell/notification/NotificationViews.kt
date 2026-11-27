package uk.yurin.kons.shell.notification

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.notification.NotificationHost
import uk.yurin.kons.notification.NotificationItem
import uk.yurin.kons.notification.NotificationUrgency
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_clear_all
import uk.yurin.kons.resources.ic_close
import uk.yurin.kons.resources.ic_notifications
import uk.yurin.kons.resources.ic_notifications_off
import uk.yurin.kons.shell.ui.SectionTitle
import uk.yurin.kons.shell.ui.shellFocusHighlight
import uk.yurin.kons.runtime.LocalOutputScale
import uk.yurin.kons.shell.ui.ShellIcon
import uk.yurin.kons.shell.ui.TooltipIconButton

/**
 * Floating notification toast stack anchored at the top-right of the screen.
 */
@Composable
internal fun NotificationToastOverlay(
    host: NotificationHost,
    iconLoader: AppIconLoader? = null,
    modifier: Modifier = Modifier,
) {
    val popups = host.activePopups
    Column(
        modifier = modifier
            .width(340.dp)
            .testTag("notification-toast-overlay"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        popups.forEach { item ->
            key(item.id) {
                AnimatedVisibility(
                    visible = true,
                    enter = slideInHorizontally(
                        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
                    ) { it / 2 } + fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()),
                    exit = slideOutHorizontally(
                        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
                    ) { it / 2 } + fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
                ) {
                    // Preserve the popup's placement/animation, but cancel gestures belonging
                    // to a replaced revision instead of reusing its pressed clickable node.
                    key(item.generation) {
                        NotificationCard(
                            item = item,
                            iconLoader = iconLoader,
                            onInvokeAction = { key -> host.invokeAction(item, key) },
                            onDismiss = { host.dismissPopup(item) },
                            isPopup = true,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Notification history section embedded inside the unified right Control & Notification Center.
 */
@Composable
internal fun NotificationCenterSection(
    host: NotificationHost,
    iconLoader: AppIconLoader? = null,
    showSectionTitle: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val items = host.notifications
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (showSectionTitle || items.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (showSectionTitle) {
                        SectionTitle("Notifications")
                    }
                    if (items.isNotEmpty()) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ) {
                            Text(
                                text = "${items.size}",
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (items.isNotEmpty()) {
                        TextButton(
                            onClick = host::clearAll,
                            modifier = Modifier.testTag("clear-notifications-button"),
                        ) {
                            ShellIcon(
                                Res.drawable.ic_clear_all,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                "Clear all",
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.padding(start = 4.dp),
                            )
                        }
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = items.isEmpty(),
            enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()) +
                expandVertically(MaterialTheme.motionScheme.fastSpatialSpec()),
            exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) +
                shrinkVertically(MaterialTheme.motionScheme.fastSpatialSpec()),
        ) {
            Surface(
                shape = MaterialTheme.shapes.largeIncreased,
                color = MaterialTheme.colorScheme.surfaceContainer,
                contentColor = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 18.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ShellIcon(
                        if (host.doNotDisturb) Res.drawable.ic_notifications_off else Res.drawable.ic_notifications,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        if (host.doNotDisturb) "Do not disturb is active · No notifications" else "No notifications",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        items.forEach { item ->
            key(item.id, item.generation) {
                NotificationCard(
                    item = item,
                    iconLoader = iconLoader,
                    onInvokeAction = { actionKey -> host.invokeAction(item, actionKey) },
                    onDismiss = { host.dismissNotification(item) },
                    isPopup = false,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NotificationCard(
    item: NotificationItem,
    iconLoader: AppIconLoader?,
    onInvokeAction: (String) -> Unit,
    onDismiss: () -> Unit,
    isPopup: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val isCritical = item.urgency == NotificationUrgency.Critical
    val containerColor = if (isCritical) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainer
    }
    val contentColor = if (isCritical) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val secondaryColor = if (isCritical) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val defaultAction = item.defaultAction
    val shape = MaterialTheme.shapes.largeIncreased
    val clickModifier = if (defaultAction != null) {
        Modifier.clickable(
            role = Role.Button,
            onClickLabel = defaultAction.label.ifBlank { "Activate notification" },
            onClick = { onInvokeAction(defaultAction.key) },
        )
    } else {
        Modifier
            .shellFocusHighlight(shape = shape)
            .focusable()
    }

    Surface(
        shape = shape,
        color = containerColor,
        contentColor = contentColor,
        shadowElevation = if (isPopup) 8.dp else 0.dp,
        border = if (isCritical) BorderStroke(1.dp, MaterialTheme.colorScheme.error) else null,
        modifier = modifier
            .fillMaxWidth()
            .testTag("notification-card-${item.id}")
            .onKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                when (event.key) {
                    Key.Delete, Key.Backspace -> {
                        onDismiss()
                        true
                    }
                    Key.Enter, Key.NumPadEnter, Key.Spacebar -> if (defaultAction != null) {
                        onInvokeAction(defaultAction.key)
                        true
                    } else {
                        false
                    }
                    else -> false
                }
            }
            .then(clickModifier),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 8.dp, top = 10.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                NotificationAvatar(
                    iconName = item.appIcon.ifBlank { item.desktopEntry.orEmpty() },
                    image = item.iconImage,
                    appName = item.appName,
                    isCritical = isCritical,
                    loader = iconLoader,
                    size = 28.dp,
                )
                Column(Modifier.weight(1f)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = item.appName,
                            modifier = Modifier.weight(1f, fill = false),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = secondaryColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (isCritical) {
                            Surface(
                                shape = MaterialTheme.shapes.extraSmall,
                                color = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError,
                            ) {
                                Text(
                                    "Urgent",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                )
                            }
                        }
                    }
                }
                TooltipIconButton(
                    icon = Res.drawable.ic_close,
                    label = "Dismiss ${item.summary.ifBlank { item.appName }}",
                    onClick = onDismiss,
                    iconSize = 18.dp,
                )
            }

            if (item.summary.isNotBlank()) {
                Text(
                    text = item.summary,
                    style = MaterialTheme.typography.titleSmall,
                    color = contentColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(end = 6.dp),
                )
            }
            if (item.body.isNotBlank()) {
                Text(
                    text = item.body,
                    style = MaterialTheme.typography.bodySmall,
                    color = secondaryColor,
                    maxLines = if (isPopup) 4 else 6,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(end = 6.dp),
                )
            }
            val buttons = item.buttonActions
            if (buttons.isNotEmpty()) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp, end = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    buttons.forEach { action ->
                        FilledTonalButton(
                            onClick = { onInvokeAction(action.key) },
                            modifier = Modifier.heightIn(min = 32.dp),
                        ) {
                            Text(action.label, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NotificationAvatar(
    iconName: String,
    image: ImageBitmap?,
    appName: String,
    isCritical: Boolean,
    loader: AppIconLoader?,
    size: Dp,
) {
    val outputScale = LocalOutputScale.current
    val px = kotlin.math.ceil(with(LocalDensity.current) { size.toPx() } * outputScale).toInt().coerceAtLeast(16)
    val bitmap by produceState<ImageBitmap?>(null, image, iconName, px, loader) {
        value = image ?: if (iconName.isBlank() || loader == null) {
            null
        } else {
            withContext(Dispatchers.IO) { loader.load(iconName, px) }
        }
    }
    val loaded = image ?: bitmap
    if (loaded != null) {
        Image(
            painter = BitmapPainter(loaded),
            contentDescription = null,
            modifier = Modifier.size(size).clip(MaterialTheme.shapes.small),
        )
    } else {
        Box(
            Modifier
                .size(size)
                .clip(CircleShape)
                .background(
                    if (isCritical) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primaryContainer
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            val initial = appName.trim().take(1).uppercase()
            if (initial.isNotEmpty()) {
                Text(
                    text = initial,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isCritical) {
                        MaterialTheme.colorScheme.onError
                    } else {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    },
                )
            } else {
                ShellIcon(
                    Res.drawable.ic_notifications,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = if (isCritical) {
                        MaterialTheme.colorScheme.onError
                    } else {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    },
                )
            }
        }
    }
}
