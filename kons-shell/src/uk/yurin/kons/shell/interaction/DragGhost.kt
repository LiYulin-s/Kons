package uk.yurin.kons.shell.interaction

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.shell.workspace.WorkspaceContent
import uk.yurin.kons.window.WindowSlot

@Composable
internal fun DragGhost(
    drag: ShellDragState,
    wm: WindowManagerState,
    windows: List<WindowSlot>,
    applets: AppletHost,
) {
    val content = when (val payload = drag.payload) {
        is ShellDragPayload.Slot -> wm.entry(payload.id)?.content ?: return
        is ShellDragPayload.NewApplet -> WorkspaceContent.Applet(payload.kind)
        null -> return
    }
    val label = when (content) {
        is WorkspaceContent.Window -> {
            val window = windows.firstOrNull { it.id == content.windowId } ?: return
            window.title.ifEmpty { window.appId ?: "Window" }
        }
        is WorkspaceContent.Applet -> content.kind.label
        WorkspaceContent.Launcher -> "Launcher"
    }
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        shape = RoundedCornerShape(12.dp),
        shadowElevation = 8.dp,
        modifier = Modifier.offset {
            IntOffset(drag.rootPosition.x.roundToInt() + 12, drag.rootPosition.y.roundToInt() + 12)
        }.zIndex(20f),
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (content is WorkspaceContent.Applet) {
                applets.RenderCompact(content.kind, Modifier.size(16.dp))
            }
            Text(label, style = MaterialTheme.typography.labelLarge)
        }
    }
}
