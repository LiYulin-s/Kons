package uk.yurin.kons.shell.applets

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_close
import uk.yurin.kons.resources.ic_tune
import uk.yurin.kons.shell.ui.TooltipIconButton

/** The applet's own header; its surrounding frame and drag state belong to the slot host. */
@Composable
internal fun AppletSlotContent(
    kind: AppletSpec<*>,
    applets: AppletHost,
    dragHandle: Modifier,
    onOpen: () -> Unit,
    onRemove: () -> Unit,
    actions: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (Modifier) -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = modifier.fillMaxSize(),
    ) {
        Column {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainer)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = 48.dp)
                        .semantics { contentDescription = "Move ${kind.label}" }
                        .then(dragHandle),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    applets.RenderCompact(kind, Modifier.size(24.dp))
                    Text(
                        kind.label,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                TooltipIconButton(Res.drawable.ic_tune, "Configure ${kind.label}", onOpen)
                TooltipIconButton(Res.drawable.ic_close, "Remove ${kind.label}", onRemove)
                actions()
            }
            content(Modifier.weight(1f).fillMaxWidth().padding(12.dp))
        }
    }
}
