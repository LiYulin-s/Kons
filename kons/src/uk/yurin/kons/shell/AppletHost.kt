package uk.yurin.kons.shell

import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf

/**
 * Live applet values, seeded from [AppletStateStore] and written back on change. This is the only
 * place persisted state becomes Compose state, so the panel composables stay stateless.
 *
 * The launcher's per-instance values are not held here; [LauncherHost] owns those. A null [store]
 * keeps the host in-memory, which is what previews and UI tests use.
 */
@Stable
internal class AppletHost(private val store: AppletStateStore? = null) {
    private val live = mutableStateMapOf<AppletKind, Applet>()

    /** Typed defaults until [hydrate] completes, because DataStore's first read is asynchronous. */
    val theme: Applet.Theme
        get() = live[AppletKind.Theme] as? Applet.Theme ?: Applet.Theme()

    val brightness: Applet.Brightness
        get() = live[AppletKind.Brightness] as? Applet.Brightness ?: Applet.Brightness()

    operator fun get(kind: AppletKind): Applet? = live[kind] ?: kind.create()

    suspend fun hydrate() {
        store ?: return
        store.load().forEach { live[it.kind] = it }
    }

    fun update(next: Applet) {
        if (get(next.kind) == next) return
        live[next.kind] = next
        store?.persist(next)
    }
}
