package uk.yurin.kons.shell.runtime

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.input.key.KeyEvent
import kotlinx.coroutines.CancellationException
import uk.yurin.kons.inputmethod.InputMethodAvailability
import uk.yurin.kons.portal.globalshortcuts.GlobalShortcutActivation
import uk.yurin.kons.runtime.KeyBindingEvent
import uk.yurin.kons.runtime.KeyBindingHandler
import uk.yurin.kons.runtime.LocalKeyBindings
import uk.yurin.kons.scope.ShellScope
import uk.yurin.kons.shell.chrome.ActiveDrawer
import uk.yurin.kons.shell.chrome.ShellNavigationState
import uk.yurin.kons.shell.keybind.ShellKeybinds
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.shell.inputmethod.InputMethodOwner
import uk.yurin.kons.shell.inputmethod.ShellInputMethodHost
import uk.yurin.kons.shell.keybind.InputMethodActionIds

/**
 * A ready, editable portal modal may still switch engines or show the OSK, but
 * only while the current prompt actually owns the active text target; every
 * other shell or portal shortcut keeps the dialog's plain interception.
 */
internal fun modalAllowsInputMethodDispatch(
    prompt: PortalPrompt,
    actionId: String,
    inputMethod: ShellInputMethodHost,
): Boolean {
    if (actionId !in InputMethodActionIds) return false
    val state = inputMethod.uiState.value
    if (state.availability != InputMethodAvailability.Ready || state.target == null || !state.contentType.editable) return false
    return inputMethod.presentation.activeOwner == InputMethodOwner.Portal(prompt.identity.handle)
}

@Composable
internal fun rememberShellKeybinds(
    session: ShellSession,
    actions: ShellActions,
    inputMethod: ShellInputMethodHost,
): ShellKeybinds =
    remember(session, actions, inputMethod) {
        val navigation = actions.navigation
        ShellKeybinds(
            wm = session.wm,
            windows = { session.windows },
            toggleDrawer = navigation::toggleDrawer,
            launcher = actions::toggleLauncher,
            closeDrawers = navigation::closePanels,
            onCloseSlot = actions::closeSlot,
            onMoveSlotToWorkspace = actions::moveSlotToWorkspace,
            toggleInputMethod = inputMethod::toggleInputMethod,
            nextInputMethod = inputMethod::nextInputMethod,
            toggleOnScreenKeyboard = inputMethod::toggle,
            toggleShortcutSheet = navigation::toggleShortcuts,
            toggleControlCenter = navigation::toggleControlCenter,
            openSettings = navigation::toggleSettings,
            applets = session.applets,
            settings = session.settings,
            store = session.store.preferences,
            launcherHost = session.launcherHost,
            wallpaperHost = session.wallpaperHost,
            pluginHost = session.plugins,
        )
    }

@Composable
internal fun ShellBindings(
    session: ShellSession,
    navigation: ShellNavigationState,
    actions: ShellActions,
    keybinds: ShellKeybinds,
    inputMethod: ShellInputMethodHost,
    scope: ShellScope,
) {
    val portalPrompt by session.portal.dialogs.prompt.collectAsState()
    val overlayOwnsFocus = navigation.ownsKeyboardFocus || portalPrompt?.modal == true || session.portal.dialogState.ownsKeyboardFocus
    DisposableEffect(session, navigation, actions) {
        val scene = session.portal.bindScene {
            navigation.closePanels()
            session.drag.cancel()
        }
        val activations = session.portal.platform.subscribeActivationRequests(session.portal::requestActivation)
        onDispose {
            activations.close()
            scene.close()
        }
    }
    LaunchedEffect(session.portal, keybinds.host) {
        val initialized = try {
            session.settings.hydrate()
            keybinds.host.hydrate()
            Result.success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Result.failure(error)
        }
        session.portal.initialized(initialized)
        if (session.startPortalEagerly) {
            session.portal.start().exceptionOrNull()?.let { error ->
                System.err.println("Kons portal backend unavailable: ${error.message}")
            }
        }
    }
    LaunchedEffect(session.plugins.activeApplets) {
        val removed = session.applets.setDynamicApplets(session.plugins.activeApplets)
        for (applet in removed) {
            session.wm.removeApplets(applet)
            if (navigation.selectedTopbarApplet == applet) {
                navigation.selectedTopbarApplet = null
            }
        }
        keybinds.syncDynamicCatalog()
    }
    LaunchedEffect(session.plugins.activeLayouts) {
        session.layoutRegistry.setDynamicLayouts(session.plugins.activeLayouts)
        session.wm.reconcileAvailableLayouts()
        keybinds.syncDynamicCatalog()
    }
    LaunchedEffect(session.plugins.activeLaunchers) {
        session.launcherHost.setDynamicLaunchers(session.plugins.activeLaunchers)
        keybinds.syncDynamicCatalog()
    }
    LaunchedEffect(session.plugins.activeWallpapers) {
        session.wallpaperHost.setDynamicWallpapers(session.plugins.activeWallpapers)
        keybinds.syncDynamicCatalog()
    }
    LaunchedEffect(session.plugins.activeKeybinds) {
        keybinds.syncDynamicCatalog()
    }
    val portalWallpaperImage = session.settings.state.wallpaperKind.imagePath
    LaunchedEffect(portalWallpaperImage) {
        if (portalWallpaperImage != null && session.wallpaperHost.activeId != session.wallpaperHost.builtIn.id) {
            session.wallpaperHost.select(session.wallpaperHost.builtIn.id)
        }
    }
    val fullscreen = session.workspaceRender.fullscreenSlot
    LaunchedEffect(fullscreen) {
        if (fullscreen != null && navigation.panelOpen) navigation.closePanels()
    }
    LaunchedEffect(session.drag.isActive) {
        if (session.drag.isActive && navigation.selectedTopbarApplet != null) {
            navigation.selectedTopbarApplet = null
        }
        if (!session.drag.isActive && fullscreen != null && navigation.activeDrawer == ActiveDrawer.Top) {
            navigation.activeDrawer = ActiveDrawer.None
            session.drag.clearWorkspaceBounds()
        }
    }
    SideEffect { session.launches.reconcileSlots() }
    LaunchedEffect(overlayOwnsFocus) {
        session.focus.onOverlayStateChanged(overlayOwnsFocus, session.windows, actions.focusManager)
    }
    LaunchedEffect(session.wm.activeWorkspaceId) {
        session.focus.onWorkspaceChanged(session.wm.activeWorkspaceId, session.windows, actions.focusManager)
    }
    LaunchedEffect(session.windows) {
        session.focus.onWindowsChanged(session.windows, actions.focusManager)
    }
    LaunchedEffect(session.windows, session.portal.activationWindow) {
        val target = session.portal.activationWindow ?: return@LaunchedEffect
        val slot = session.wm.slotId(target) ?: return@LaunchedEffect
        if (session.wm.requestActivateSlot(slot)) session.portal.clearActivation()
    }
    val bindings = LocalKeyBindings.current
    val currentScope by rememberUpdatedState(scope)
    DisposableEffect(bindings, keybinds, inputMethod, session.portal) {
        val portalShortcuts = session.portal.globalShortcuts
        val capability = portalShortcuts.bind(
            keybinds.host,
            bindings::resolveKeysym,
            session.portal.platform::createActivationToken,
            bindings::timestampMillis,
            session.portal::prepareSessionDialog,
        )
        val held = HashMap<Long, MutableMap<Int, GlobalShortcutActivation>>()
        val registration = try {
            bindings.register(object : KeyBindingHandler {
                override fun onPress(event: KeyEvent, physical: KeyBindingEvent): Boolean {
                    if (session.portal.modalVisible) {
                        if (!session.portal.keyboardFocusReady) return true
                        val actionId = keybinds.matchActionId(event) ?: return false
                        val prompt = portalPrompt ?: return false
                        return modalAllowsInputMethodDispatch(prompt, actionId, inputMethod) &&
                            keybinds.dispatchMatched(actionId, currentScope)
                    }
                    val actionId = keybinds.matchActionId(event) ?: return false
                    if (!portalShortcuts.containsAction(actionId)) return keybinds.dispatchMatched(actionId, currentScope)
                    portalShortcuts.activate(actionId, physical)?.let { activation ->
                        held.getOrPut(physical.deviceId) { HashMap() }[physical.evdevCode] = activation
                    }
                    // A confirmed, committing reservation also owns its keys, but cannot activate.
                    return true
                }

                override fun onRelease(event: KeyEvent, physical: KeyBindingEvent) {
                    val device = held[physical.deviceId] ?: return
                    device.remove(physical.evdevCode)?.deactivate(physical.timestampMillis)
                    if (device.isEmpty()) held.remove(physical.deviceId)
                }
            })
        } catch (error: Throwable) {
            capability.close()
            throw error
        }
        onDispose {
            try { registration.close() } finally { capability.close() }
        }
    }
}
