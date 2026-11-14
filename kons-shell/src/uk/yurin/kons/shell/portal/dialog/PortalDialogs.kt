package uk.yurin.kons.shell.portal.dialog

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntRect
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.portal.dialog.PortalDecision
import uk.yurin.kons.portal.dialog.PortalDialogHost
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.shell.portal.access.PortalAccess
import uk.yurin.kons.shell.portal.appchooser.PortalAppChooser
import uk.yurin.kons.shell.portal.filechooser.PortalFileChooser
import uk.yurin.kons.shell.portal.globalshortcuts.PortalGlobalShortcuts
import uk.yurin.kons.shell.portal.screencast.PortalScreenCast
import uk.yurin.kons.shell.portal.screenshot.PortalPickColor
import uk.yurin.kons.shell.portal.screenshot.PortalScreenshot
import uk.yurin.kons.shell.portal.wallpaper.PortalWallpaper

/** [outputBounds] is the resolved parent's output rectangle in scene-root pixels. */
@Composable
internal fun PortalDialogs(
    host: PortalDialogHost,
    state: PortalDialogState,
    outputBounds: IntRect? = null,
    appName: (String) -> String? = { null },
    appIcon: (String) -> String? = { null },
    iconLoader: AppIconLoader? = null,
    createActivationToken: (String) -> String? = { null },
    modifier: Modifier = Modifier,
) {
    val prompt by host.prompt.collectAsState()
    SideEffect { state.present(prompt) }
    DisposableEffect(host, state) {
        onDispose { state.clear() }
    }
    val current = prompt ?: return
    val cancel = remember(host, current) {
        { if (host.prompt.value === current) host.cancel(current.identity.handle); Unit }
    }
    val complete: (PortalDecision) -> Unit = remember(host, current) {
        { decision -> if (host.prompt.value === current) host.complete(current.identity.handle, decision); Unit }
    }
    val appId = current.identity.appId
    val trustedName = if (appId.isBlank()) "未标识的应用" else appName(appId)?.takeIf { it.isNotBlank() } ?: appId
    val trustedIcon = if (appId.isBlank()) null else appIcon(appId)
    key(current) {
        when (current) {
            is PortalPrompt.Access -> PortalAccess(
                prompt = current,
                state = state,
                outputBounds = outputBounds,
                appName = trustedName,
                appIcon = trustedIcon,
                iconLoader = iconLoader,
                onCancel = cancel,
                onConfirm = { complete(PortalDecision.Access(it)) },
                modifier = modifier,
            )
            is PortalPrompt.FileChooser -> PortalFileChooser(
                prompt = current, state = state, outputBounds = outputBounds,
                appName = trustedName, appIcon = trustedIcon, iconLoader = iconLoader,
                onCancel = cancel,
                onConfirm = { complete(PortalDecision.FileChooser(it)) },
                modifier = modifier,
            )
            is PortalPrompt.AppChooser -> PortalAppChooser(
                prompt = current, state = state, outputBounds = outputBounds,
                appName = trustedName, appIcon = trustedIcon, iconLoader = iconLoader,
                onCancel = cancel,
                onConfirm = confirm@{ choice ->
                    if (host.prompt.value !== current || current.model.selectedChoice()?.id != choice.id) return@confirm
                    val token = createActivationToken(choice.id)
                    host.complete(
                        current.identity.handle,
                        if (token.isNullOrEmpty()) PortalDecision.Failed("Unable to create an activation token")
                        else PortalDecision.AppChooser(choice.id, token),
                    )
                },
                modifier = modifier,
            )
            is PortalPrompt.Wallpaper -> PortalWallpaper(
                prompt = current, state = state, outputBounds = outputBounds,
                appName = trustedName, appIcon = trustedIcon, iconLoader = iconLoader,
                onCancel = cancel,
                onConfirm = { complete(PortalDecision.Wallpaper) },
                modifier = modifier,
            )
            is PortalPrompt.GlobalShortcuts -> PortalGlobalShortcuts(
                prompt = current, state = state, outputBounds = outputBounds,
                appName = trustedName, appIcon = trustedIcon, iconLoader = iconLoader,
                onCancel = cancel,
                onConfirm = { complete(PortalDecision.GlobalShortcuts(it)) },
                modifier = modifier,
            )
            is PortalPrompt.Screenshot -> PortalScreenshot(
                prompt = current, state = state, outputBounds = outputBounds,
                appName = trustedName, appIcon = trustedIcon, iconLoader = iconLoader,
                onCancel = cancel,
                onConfirm = { complete(PortalDecision.Screenshot(it)) },
                modifier = modifier,
            )
            is PortalPrompt.PickColor -> PortalPickColor(
                prompt = current, state = state, outputBounds = outputBounds,
                appName = trustedName, appIcon = trustedIcon, iconLoader = iconLoader,
                onCancel = cancel,
                onApprove = { complete(PortalDecision.PickColorApproved) },
                onConfirm = { complete(PortalDecision.PickColor(it)) },
                modifier = modifier,
            )
            is PortalPrompt.ScreenCast -> PortalScreenCast(
                prompt = current, state = state, outputBounds = outputBounds,
                appName = trustedName, appIcon = trustedIcon, iconLoader = iconLoader,
                onCancel = cancel,
                onConfirm = { complete(PortalDecision.ScreenCast(it)) },
                modifier = modifier,
            )
        }
    }
}

