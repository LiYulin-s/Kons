package uk.yurin.kons.shell

import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

/**
 * Live applet values and their enable/placement config. Settings own the config; this class only
 * stores it and re-exposes the derived lists the topbar and drawers read.
 *
 * A null [store] keeps the host in-memory, which is what previews and UI tests use.
 */
@Stable
internal class AppletHost(private val store: ShellStateStore? = null) {
    private val values = mutableStateMapOf<AppletKind, Applet>()
    private val configs = mutableStateMapOf<AppletKind, AppletConfig>()

    fun get(kind: AppletKind): Applet = values[kind] ?: kind.create()

    val brightness: Applet.Brightness get() = get(AppletKind.Brightness) as Applet.Brightness

    fun config(kind: AppletKind): AppletConfig = configs[kind] ?: AppletConfig()

    /** Applets Settings has enabled, in registry order. */
    val enabledKinds: List<AppletKind> get() = AppletKind.entries.filter { config(it).enabled }

    /** Enabled applets whose compact view belongs in the topbar. */
    val topbarKinds: List<AppletKind> get() = enabledKinds.filter { config(it).inTopbar }

    suspend fun hydrate() {
        val store = store ?: return
        store.loadApplets().forEach { values[it.kind] = it }
        store.loadAppletConfigs().forEach { (kind, config) -> configs[kind] = config }
    }

    fun update(next: Applet) {
        if (get(next.kind) == next) return
        values[next.kind] = next
        store?.persistApplet(next)
    }

    fun setConfig(kind: AppletKind, config: AppletConfig) {
        if (config(kind) == config) return
        configs[kind] = config
        store?.persistAppletConfig(kind, config)
    }
}

/** Shell appearance settings, persisted independently of applets. */
@Stable
internal class SettingsHost(private val store: ShellStateStore? = null) {
    var state: SettingsState by mutableStateOf(SettingsState())
        private set

    suspend fun hydrate() {
        store?.loadSettings()?.let { state = it }
    }

    fun update(next: SettingsState) {
        if (next == state) return
        state = next
        store?.persistSettings(next)
    }
}
