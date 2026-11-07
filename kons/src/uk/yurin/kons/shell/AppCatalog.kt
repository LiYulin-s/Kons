package uk.yurin.kons.shell

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.apps.DesktopAppScanner
import uk.yurin.kons.apps.PinnedAppStore

/**
 * Installed applications and the user's pins. Scanning and persistence run on
 * the IO dispatcher; the published lists are snapshot state read by the
 * launcher. Pins keep their order and survive apps being uninstalled and
 * reinstalled; [pinnedApps] only shows the ones currently installed.
 */
@Stable
internal class AppCatalog(
    private val scanner: () -> List<DesktopApp> = { DesktopAppScanner().scan() },
    private val store: PinnedAppStore? = PinnedAppStore(),
) {
    var apps: List<DesktopApp> by mutableStateOf(emptyList()); private set
    var pinnedIds: List<String> by mutableStateOf(emptyList()); private set
    private var pinsLoaded = false

    val pinnedApps: List<DesktopApp>
        get() {
            val byId = apps.associateBy { it.id }
            return pinnedIds.mapNotNull(byId::get)
        }

    fun isPinned(app: DesktopApp) = app.id in pinnedIds

    /** Rescans desktop entries; the first call also loads (or seeds) the pins. */
    suspend fun refresh() {
        val scanned = withContext(Dispatchers.IO) { scanner() }
        if (!pinsLoaded) {
            pinnedIds = withContext(Dispatchers.IO) { store?.load() } ?: PinnedAppStore.defaults(scanned.map { it.id })
            pinsLoaded = true
        }
        apps = scanned
    }

    suspend fun togglePin(app: DesktopApp) {
        pinnedIds = if (app.id in pinnedIds) pinnedIds - app.id else pinnedIds + app.id
        val snapshot = pinnedIds
        withContext(Dispatchers.IO) { store?.save(snapshot) }
    }

    /** Moves a pinned app one position; [delta] is -1 (earlier) or +1 (later). */
    suspend fun movePin(app: DesktopApp, delta: Int) {
        val index = pinnedIds.indexOf(app.id)
        val target = index + delta
        if (index < 0 || target !in pinnedIds.indices) return
        pinnedIds = pinnedIds.toMutableList().also { it[index] = it[target]; it[target] = app.id }
        val snapshot = pinnedIds
        withContext(Dispatchers.IO) { store?.save(snapshot) }
    }
}
