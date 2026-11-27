package uk.yurin.kons.shell.runtime

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.input.key.KeyEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import uk.yurin.kons.inputmethod.InputMethodAvailability
import uk.yurin.kons.portal.globalshortcuts.GlobalShortcutActivation
import uk.yurin.kons.runtime.KeyBindingEvent
import uk.yurin.kons.runtime.KeyBindingHandler
import uk.yurin.kons.runtime.LocalCompositorController
import uk.yurin.kons.runtime.LocalKeyBindings
import uk.yurin.kons.runtime.LocalWlroots
import uk.yurin.kons.scope.ShellScope
import uk.yurin.kons.shell.chrome.ActiveDrawer
import uk.yurin.kons.shell.chrome.ShellNavigationState
import uk.yurin.kons.shell.keybind.ShellKeybinds
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.shell.inputmethod.InputMethodOwner
import uk.yurin.kons.shell.inputmethod.ShellInputMethodHost
import uk.yurin.kons.shell.keybind.InputMethodActionIds
import uk.yurin.kons.system.SessionPowerEvent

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
            lockScreen = {
                navigation.closePanels()
                session.lockScreen.lock()
            },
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
    val compositorController = LocalCompositorController.current
    val wlroots = LocalWlroots.current
    val outputs by wlroots.outputs.collectAsState()
    val externalLockActive = compositorController?.externalLockActive?.collectAsState()?.value ?: false
    val isLocked = session.lockScreen.locked || externalLockActive
    val overlayOwnsFocus = isLocked || navigation.ownsKeyboardFocus || portalPrompt?.modal == true || session.portal.dialogState.ownsKeyboardFocus

    // Sync mouse/touchpad libinput preferences whenever settings change.
    val inputPrefs = session.settings.state.input
    LaunchedEffect(compositorController, inputPrefs) {
        compositorController?.applyInputConfig(inputPrefs.toInputDeviceConfig())
    }

    // Auto-apply persisted HiDPI / display settings when outputs are connected.
    val displayPrefs = session.settings.state.displays.outputs
    val appliedOutputs = remember { HashMap<String, uk.yurin.kons.shell.settings.DisplayOutputPreference>() }
    LaunchedEffect(compositorController, outputs, displayPrefs) {
        val controller = compositorController ?: return@LaunchedEffect
        for (output in outputs) {
            val outState = output.state.value
            if (!outState.isAlive) continue
            val saved = displayPrefs[outState.configKey] ?: displayPrefs[outState.name] ?: continue
            if (appliedOutputs[outState.configKey] == saved) continue
            if (controller.applyOutputConfig(output.id, saved.toOutputConfigRequest()).isSuccess) {
                appliedOutputs[outState.configKey] = saved
            }
        }
    }

    // Collect logind lock/unlock and PrepareForSleep events.
    LaunchedEffect(session.system, session.lockScreen) {
        session.system.sessionEvents.collect { event ->
            when (event) {
                SessionPowerEvent.LockRequested -> {
                    navigation.closePanels()
                    session.lockScreen.lock()
                }
                SessionPowerEvent.UnlockRequested -> {
                    session.lockScreen.unlockImmediate()
                }
                is SessionPowerEvent.PrepareForSleep -> {
                    if (event.starting) {
                        if (session.settings.state.lock.lockBeforeSleep && !isLocked) {
                            navigation.closePanels()
                            session.lockScreen.lock()
                            // Let the lock screen compose and present a frame before releasing sleep delay inhibitor.
                            runCatching { withFrameNanos { } }
                        }
                        event.onReadyForSleep()
                    }
                }
            }
        }
    }

    // Fallback to built-in lock screen if an external ext-session-lock-v1 client crashes while locked.
    val externalLockCrashCount = compositorController?.externalLockCrashCount?.collectAsState()?.value ?: 0L
    LaunchedEffect(externalLockCrashCount) {
        if (externalLockCrashCount > 0L) {
            navigation.closePanels()
            session.lockScreen.lock()
        }
    }

    // Idle auto-lock timer respecting Wayland idle-inhibit-v1.
    val autoLockMinutes = session.settings.state.lock.autoLockTimeoutMinutes
    LaunchedEffect(compositorController, autoLockMinutes, isLocked) {
        val controller = compositorController ?: return@LaunchedEffect
        if (autoLockMinutes <= 0 || isLocked) return@LaunchedEffect
        val timeoutNanos = autoLockMinutes.toLong() * 60_000_000_000L
        while (true) {
            delay(5_000L)
            if (session.lockScreen.locked || controller.externalLockActive.value) break
            if (controller.idleInhibited.value) continue
            val elapsed = System.nanoTime() - controller.lastActivityNanos.value
            if (elapsed >= timeoutNanos) {
                navigation.closePanels()
                session.lockScreen.lock()
                break
            }
        }
    }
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
                    val lockedNow = session.lockScreen.locked || (compositorController?.externalLockActive?.value == true)
                    if (lockedNow) {
                        val actionId = keybinds.matchActionId(event) ?: return false
                        val allowedWhileLocked = actionId in InputMethodActionIds ||
                            actionId.startsWith("audio.") ||
                            actionId.startsWith("uk.yurin.kons.shell.BrightnessState.")
                        if (!allowedWhileLocked) return true
                        return keybinds.dispatchMatched(actionId, currentScope)
                    }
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
