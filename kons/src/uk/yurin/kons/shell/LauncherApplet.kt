package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_apps
import uk.yurin.kons.resources.ic_close
import uk.yurin.kons.window.WindowId

/**
 * The launcher is a fixed shell surface with special behaviour, not an applet: a keybinding raises
 * it into the active workspace's layout as one slot.
 *
 * Phases: [Phase.Browsing] shows the app browser; [Phase.Launching] shows progress; the mapped
 * window replaces the slot in place. A failed launch, or a client that never maps within
 * [timeoutMillis], keeps the slot with its reason until dismissed.
 */
@Stable
internal class LauncherHost(
    private val wm: WindowManagerState,
    private val scope: CoroutineScope,
    private val start: suspend (DesktopApp) -> Result<Unit>,
    private val timeoutMillis: Long = 15_000,
) {
    internal sealed interface Phase {
        data object Browsing : Phase
        data class Launching(val app: DesktopApp) : Phase
        data class Failed(val app: DesktopApp, val message: String) : Phase
    }

    @Stable
    internal data class State(val phase: Phase = Phase.Browsing)

    private val statesById = mutableStateMapOf<Long, State>()

    /** Launcher slot states keyed by [AppletInstanceId.value]. */
    val states: Map<Long, State> get() = statesById

    private var nextId = 1L
    private var seen: Set<WindowId> = emptySet()

    /** `Super+Shift+N`: raise the launcher into the active workspace, or take it down again. */
    fun toggle() {
        val active = wm.activeLauncher()
        if (active != null) {
            dismiss(active.instance.value)
            return
        }
        val id = nextId++
        if (wm.placeLauncher(AppletInstanceId(id))) statesById[id] = State()
    }

    /** Starts [app]; the launcher slot becomes a launching placeholder the window replaces. */
    fun pick(app: DesktopApp) {
        val slot = wm.activeLauncher() ?: return
        val id = slot.instance.value
        statesById[id] = State(Phase.Launching(app))
        scope.launch {
            start(app).onFailure { error ->
                statesById[id] = State(Phase.Failed(app, error.message ?: "Launch failed"))
            }
            delay(timeoutMillis)
            if (statesById[id]?.phase is Phase.Launching) {
                statesById[id] = State(Phase.Failed(app, "No window appeared"))
            }
        }
    }

    /** Replaces launching placeholders with newly mapped windows; returns the placed windows. */
    fun onWindows(ids: List<WindowId>): List<WindowId> {
        val fresh = ids.filterNot { it in seen }
        seen = ids.toSet()
        if (fresh.isEmpty()) return emptyList()
        val pending = wm.activeSlots().filterIsInstance<WorkspaceSlot.Launcher>()
            .filter { statesById[it.instance.value]?.phase is Phase.Launching }
        val taken = ArrayList<WindowId>(pending.size)
        for ((slot, window) in pending.zip(fresh)) {
            if (!wm.replaceSlot(slot, WorkspaceSlot.Window(window))) continue
            statesById.remove(slot.instance.value)
            taken += window
        }
        return taken
    }

    fun dismiss(instance: Long) {
        wm.removeSlot(WorkspaceSlot.Launcher(AppletInstanceId(instance)))
        statesById.remove(instance)
    }
}

/** One launcher slot: header plus body chosen by the current phase. */
@Composable
internal fun LauncherCell(
    slot: WorkspaceSlot.Launcher,
    state: LauncherHost.State?,
    catalog: AppCatalog,
    iconLoader: AppIconLoader?,
    onPick: (DesktopApp) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    WindowFrame(focused = false, modifier = modifier) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.fillMaxSize(),
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ShellIcon(Res.drawable.ic_apps, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text("Launcher", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                    TooltipIconButton(Res.drawable.ic_close, "Close launcher", onDismiss, iconSize = 18.dp)
                }
                HorizontalDivider()
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    when (val phase = state?.phase ?: LauncherHost.Phase.Browsing) {
                        LauncherHost.Phase.Browsing -> AppBrowser(
                            catalog = catalog,
                            iconLoader = iconLoader,
                            onLaunch = onPick,
                            modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
                        )
                        is LauncherHost.Phase.Launching -> LauncherStatus(phase.app, iconLoader, null, onDismiss)
                        is LauncherHost.Phase.Failed -> LauncherStatus(phase.app, iconLoader, phase.message, onDismiss)
                    }
                }
            }
        }
    }
}

/** App identity with either progress or a failure reason plus a dismiss action. */
@Composable
private fun LauncherStatus(
    app: DesktopApp,
    iconLoader: AppIconLoader?,
    failure: String?,
    onDismiss: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        AppIcon(app, iconLoader, 48.dp)
        Spacer(Modifier.height(10.dp))
        Text(app.name, style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(10.dp))
        if (failure == null) {
            LinearProgressIndicator(Modifier.width(140.dp))
        } else {
            Text(
                failure,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            TextButton(onClick = onDismiss) { Text("Dismiss") }
        }
    }
}
