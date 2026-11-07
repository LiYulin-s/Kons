package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_open_in_full

/**
 * One applet occupying a layout slot, framed exactly like a window.
 *
 * The header is the drag handle (a 48dp vertical drag reorders the slot past its neighbour) and
 * the "open" affordance; the body is the applet's own content so panels keep their own controls.
 */
@Composable
internal fun AppletCell(
    slot: WorkspaceSlot.Applet,
    content: @Composable (Modifier) -> Unit,
    onOpen: (AppletKind) -> Unit,
    onDismiss: (Long) -> Unit,
    onMoveBy: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    var dragTotal by remember(slot) { mutableFloatStateOf(0f) }
    val threshold = with(LocalDensity.current) { 48.dp.toPx() }
    WindowFrame(focused = false, modifier = modifier) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.fillMaxSize(),
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .onPressDragOrClick(
                            onDragStart = { dragTotal = 0f },
                            onDrag = { _, delta ->
                                dragTotal += delta.y
                                if (abs(dragTotal) >= threshold) {
                                    onMoveBy(if (dragTotal < 0) -1 else 1)
                                    dragTotal = 0f
                                }
                            },
                            onDragEnd = { dragTotal = 0f },
                            onDragCancel = { dragTotal = 0f },
                            onClick = { onOpen(slot.kind) },
                        )
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ShellIcon(slot.kind.icon, null, Modifier.size(18.dp))
                    Text(
                        slot.kind.label,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    ShellIcon(
                        Res.drawable.ic_open_in_full,
                        contentDescription = "Open ${slot.kind.label}",
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                HorizontalDivider()
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    content(Modifier.fillMaxSize())
                }
            }
        }
    }
}
