package uk.yurin.kons.shell.launcher

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.launcher.LauncherContext
import uk.yurin.kons.launcher.LauncherHost
import uk.yurin.kons.launcher.LauncherSpec
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_close
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.shell.ui.TooltipIconButton
import uk.yurin.kons.shell.workspace.SlotId

/** Current phase content and its own controls; the slot host owns focus, geometry and transitions. */
@Composable
internal fun <S> ShellLaunchContent(
    slotId: SlotId,
    phase: ShellLaunchPhase,
    launcher: LauncherSpec<S>,
    launcherState: S,
    searchFocusRequester: FocusRequester,
    onSelect: (SlotId, DesktopApp) -> Unit,
    onDismiss: (SlotId) -> Unit,
    dragHandle: Modifier = Modifier,
    actions: @Composable () -> Unit = {},
    modifier: Modifier = Modifier,
    launcherHost: LauncherHost<*>? = null,
) {
    val applications = LocalShellScope.current.applications
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = modifier.fillMaxSize(),
    ) {
        Column(Modifier.fillMaxSize()) {
            when (phase) {
                ShellLaunchPhase.Browsing -> {
                    applications.error?.let { error ->
                        Text(
                            error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                        )
                    }
                    val context = LauncherContext(
                        searchFocusRequester = searchFocusRequester,
                        dragHandle = dragHandle,
                        actions = actions,
                        onSelect = { onSelect(slotId, it) },
                        onDismiss = { onDismiss(slotId) },
                    )
                    if (launcherHost != null) {
                        launcherHost.RenderActiveContent(
                            context = context,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                        )
                    } else {
                        launcher.Content(
                            state = launcherState,
                            context = context,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                        )
                    }
                }
                is ShellLaunchPhase.Launching -> LaunchStatus(
                    app = phase.app,
                    iconLoader = applications.iconLoader,
                    failure = null,
                    onDismiss = { onDismiss(slotId) },
                    dragHandle = dragHandle,
                    actions = actions,
                )
                is ShellLaunchPhase.Failed -> LaunchStatus(
                    app = phase.app,
                    iconLoader = applications.iconLoader,
                    failure = phase.message,
                    onDismiss = { onDismiss(slotId) },
                    dragHandle = dragHandle,
                    actions = actions,
                )
            }
        }
    }
}

@Composable
private fun LaunchStatus(
    app: DesktopApp,
    iconLoader: AppIconLoader?,
    failure: String?,
    onDismiss: () -> Unit,
    dragHandle: Modifier,
    actions: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = 48.dp)
                    .semantics { contentDescription = "Move ${app.name}" }
                    .then(dragHandle),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AppIcon(app, iconLoader, 40.dp)
                Text(
                    app.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            TooltipIconButton(Res.drawable.ic_close, "Close launcher", onDismiss)
            actions()
        }
        Box(
            Modifier.weight(1f).fillMaxWidth().padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (failure == null) {
                CircularProgressIndicator(modifier = Modifier.size(48.dp))
            } else {
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                ) {
                    Column(
                        Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(failure, style = MaterialTheme.typography.bodyLarge)
                        FilledTonalButton(onClick = onDismiss) { Text("Dismiss") }
                    }
                }
            }
        }
    }
}
