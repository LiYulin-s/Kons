package uk.yurin.kons.shell.runtime.capabilities

import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.apps.ApplicationRepository
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.scope.Applications

internal class ApplicationsImpl(
    private val repository: ApplicationRepository,
    private val onLaunch: (DesktopApp) -> Unit,
) : Applications {
    override val installed: List<DesktopApp> get() = repository.snapshot.apps
    override val pinned: List<DesktopApp> get() = repository.snapshot.pinnedApps
    override val iconLoader: AppIconLoader? get() = repository.snapshot.iconLoader
    override val error: String? get() = repository.snapshot.errorMessage
    override val canEditPins: Boolean get() = true
    override fun launch(app: DesktopApp) = onLaunch(app)
    override fun pin(app: DesktopApp) = repository.pin(app.id)
    override fun unpin(app: DesktopApp) = repository.unpin(app.id)
    override fun movePinned(app: DesktopApp, delta: Int) = repository.movePinned(app.id, delta)
}
