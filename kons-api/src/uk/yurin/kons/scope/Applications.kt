package uk.yurin.kons.scope

import androidx.compose.runtime.Stable
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.apps.DesktopApp

@Stable
interface Applications {
    val installed: List<DesktopApp>
    val pinned: List<DesktopApp>
    val iconLoader: AppIconLoader?
    val error: String?
    val canEditPins: Boolean
    fun launch(app: DesktopApp)
    fun pin(app: DesktopApp)
    fun unpin(app: DesktopApp)
    fun movePinned(app: DesktopApp, delta: Int)
}
