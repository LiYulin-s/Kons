package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.window.WindowId

/**
 * Drives the launcher applet: one placeholder slot per launch, replaced in place by the client's
 * window once it maps.
 *
 * The match is FIFO: the first window id never seen before takes the oldest pending launcher slot.
 * A launch that reports failure, or whose client never maps within [timeoutMillis], keeps its slot
 * in the layout with a message until dismissed.
 */
@Stable
internal class LauncherHost(
    private val wm: WindowManagerState,
    private val scope: CoroutineScope,
    private val start: suspend (DesktopApp) -> Result<Unit>,
    private val timeoutMillis: Long = 15_000,
) {
    private val statesById = mutableStateMapOf<Long, Applet.Launcher>()

    /** Launcher applets keyed by [AppletInstanceId.value]. */
    val states: Map<Long, Applet.Launcher> get() = statesById

    private var nextId = 1L
    private var seen: Set<WindowId> = emptySet()

    fun launch(app: DesktopApp) {
        val id = nextId++
        statesById[id] = Applet.Launcher(app.id, app.name, app.icon)
        wm.placeApplet(AppletKind.Launcher, AppletInstanceId(id))
        scope.launch {
            start(app).onFailure { error ->
                statesById[id] = statesById[id]?.copy(failure = error.message ?: "Launch failed") ?: return@onFailure
            }
            delay(timeoutMillis)
            statesById[id]?.takeIf { it.failure == null }?.let { pending ->
                statesById[id] = pending.copy(failure = "No window appeared")
            }
        }
    }

    /** Replaces pending launcher slots with newly mapped windows; returns the windows it placed. */
    fun onWindows(ids: List<WindowId>): List<WindowId> {
        val fresh = ids.filterNot { it in seen }
        seen = ids.toSet()
        if (fresh.isEmpty()) return emptyList()
        val pending = wm.activeSlots()
            .filterIsInstance<WorkspaceSlot.Applet>()
            .filter { slot -> slot.kind == AppletKind.Launcher && statesById[slot.instance.value]?.failure == null }
        val taken = ArrayList<WindowId>(pending.size)
        for ((slot, window) in pending.zip(fresh)) {
            if (!wm.replaceSlot(slot, WorkspaceSlot.Window(window))) continue
            statesById.remove(slot.instance.value)
            taken += window
        }
        return taken
    }

    fun dismiss(instance: Long) {
        wm.removeSlot(WorkspaceSlot.Applet(AppletKind.Launcher, AppletInstanceId(instance)))
        statesById.remove(instance)
    }
}

/** The launcher applet's body: app identity, progress, and a dismiss action on failure. */
@Composable
internal fun LauncherAppletBody(
    applet: Applet.Launcher,
    catalog: AppCatalog,
    iconLoader: AppIconLoader?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val app = catalog.apps.firstOrNull { it.id == applet.appId }
    Column(
        modifier.fillMaxSize().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (app != null) {
            AppIcon(app, iconLoader, 56.dp)
        } else {
            AppIconFallback(applet.appName, 56.dp)
        }
        Spacer(Modifier.height(10.dp))
        Text(applet.appName, style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(12.dp))
        if (applet.failure == null) {
            LinearProgressIndicator(Modifier.width(160.dp))
            Spacer(Modifier.height(8.dp))
            Text(
                "Launching…",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Text(
                applet.failure,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            TextButton(onClick = onDismiss) { Text("Dismiss") }
        }
    }
}
