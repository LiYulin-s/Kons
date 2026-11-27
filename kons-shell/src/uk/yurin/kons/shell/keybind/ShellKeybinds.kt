package uk.yurin.kons.shell.keybind

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.input.key.KeyEvent
import kotlinx.coroutines.CancellationException
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.keybind.BindingKey
import uk.yurin.kons.keybind.KeyChord
import uk.yurin.kons.keybind.KeyModifiers
import uk.yurin.kons.keybind.KeybindDispatcher
import uk.yurin.kons.keybind.KeybindEntry
import uk.yurin.kons.keybind.KeybindHost
import uk.yurin.kons.keybind.KeybindSpec
import uk.yurin.kons.keybind.keybinds
import uk.yurin.kons.keybind.modChords
import uk.yurin.kons.keybind.toEntry
import uk.yurin.kons.launcher.LauncherHost
import uk.yurin.kons.launcher.LauncherSpec
import uk.yurin.kons.layout.LayoutSpec
import uk.yurin.kons.layout.LayoutStateController
import uk.yurin.kons.layout.bindActiveLayoutKeybinds
import uk.yurin.kons.plugin.PluginHost
import uk.yurin.kons.preferences.PreferenceStore
import uk.yurin.kons.scope.ShellScope
import uk.yurin.kons.wallpaper.WallpaperHost
import uk.yurin.kons.wallpaper.WallpaperSpec
import uk.yurin.kons.window.WindowSlot
import uk.yurin.kons.shell.appearance.Wallpaper
import uk.yurin.kons.shell.appearance.WallpaperPreferences
import uk.yurin.kons.shell.chrome.ActiveDrawer
import uk.yurin.kons.shell.launcher.Launcher
import uk.yurin.kons.shell.launcher.LauncherState
import uk.yurin.kons.shell.layout.Layout
import uk.yurin.kons.shell.layout.LayoutKind
import uk.yurin.kons.shell.settings.SettingsHost
import uk.yurin.kons.shell.workspace.Direction
import uk.yurin.kons.shell.workspace.SlotId
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.shell.workspace.WorkspaceContent
import uk.yurin.kons.shell.workspace.WorkspaceId

/**
 * Every core shell command a key chord can trigger. [id] is persisted and must
 * stay stable; [label] is display-only. Component (applet and layout) keybinds
 * register alongside these in [KeybindHost].
 */
internal enum class ShellAction(val id: String, val label: String) {
    FocusLeft("focus.left", "Focus left"),
    FocusRight("focus.right", "Focus right"),
    FocusUp("focus.up", "Focus up"),
    FocusDown("focus.down", "Focus down"),

    MoveLeft("window.move.left", "Move slot left"),
    MoveRight("window.move.right", "Move slot right"),
    MoveUp("window.move.up", "Move slot up"),
    MoveDown("window.move.down", "Move slot down"),

    Workspace1("workspace.1", "Switch to workspace 1"),
    Workspace2("workspace.2", "Switch to workspace 2"),
    Workspace3("workspace.3", "Switch to workspace 3"),
    Workspace4("workspace.4", "Switch to workspace 4"),
    Workspace5("workspace.5", "Switch to workspace 5"),
    Workspace6("workspace.6", "Switch to workspace 6"),

    MoveToWorkspace1("window.workspace.1", "Send slot to workspace 1"),
    MoveToWorkspace2("window.workspace.2", "Send slot to workspace 2"),
    MoveToWorkspace3("window.workspace.3", "Send slot to workspace 3"),
    MoveToWorkspace4("window.workspace.4", "Send slot to workspace 4"),
    MoveToWorkspace5("window.workspace.5", "Send slot to workspace 5"),
    MoveToWorkspace6("window.workspace.6", "Send slot to workspace 6"),

    ToggleLauncher("launcher.toggle", "Toggle launcher"),
    ToggleWindowList("drawer.windows.toggle", "Toggle window list"),
    ToggleWorkspaceSheet("drawer.workspaces.toggle", "Toggle workspace sheet"),
    ToggleRightDrawer("drawer.control.toggle", "Toggle notifications"),
    ToggleControlCenter("drawer.controls.toggle", "Toggle control center"),
    OpenSettings("shell.settings.open", "Open settings"),
    ToggleShortcutSheet("shell.shortcuts.toggle", "Toggle shortcut help"),
    CloseDrawers("drawer.close", "Close drawers"),
    LockScreen("shell.lock_screen", "Lock screen"),

    PreviousLayout("layout.previous", "Previous layout"),
    NextLayout("layout.next", "Next layout"),

    ToggleFullscreen("window.fullscreen.toggle", "Toggle fullscreen"),
    ToggleMaximized("window.maximized.toggle", "Toggle maximize"),
    MinimizeWindow("window.minimize", "Minimize window"),
    CloseSlot("window.close", "Close slot"),

    ToggleInputMethod("input-method.toggle", "Toggle input method"),
    NextInputMethod("input-method.next", "Next input method"),
    ToggleOnScreenKeyboard("input-method.osk.toggle", "Toggle on-screen keyboard");

    companion object {
        fun workspaceAction(index: Int): ShellAction? = when (index) {
            0 -> Workspace1
            1 -> Workspace2
            2 -> Workspace3
            3 -> Workspace4
            4 -> Workspace5
            5 -> Workspace6
            else -> null
        }

        fun moveToWorkspaceAction(index: Int): ShellAction? = when (index) {
            0 -> MoveToWorkspace1
            1 -> MoveToWorkspace2
            2 -> MoveToWorkspace3
            3 -> MoveToWorkspace4
            4 -> MoveToWorkspace5
            5 -> MoveToWorkspace6
            else -> null
        }
    }
}

/** Display grouping for the shortcut editor; ids stay the persistence key. */
internal enum class ShellActionGroup(val label: String) {
    Focus("Focus movement"),
    Slots("Slot actions"),
    Workspaces("Workspaces"),
    Shell("Launcher & drawers"),
    Layouts("Layouts"),
    Input("Input methods"),
    Applets("Applets"),
}

internal val ShellAction.group: ShellActionGroup
    get() = when (this) {
        ShellAction.FocusLeft, ShellAction.FocusRight, ShellAction.FocusUp, ShellAction.FocusDown ->
            ShellActionGroup.Focus
        ShellAction.MoveLeft, ShellAction.MoveRight, ShellAction.MoveUp, ShellAction.MoveDown,
        ShellAction.ToggleFullscreen, ShellAction.ToggleMaximized, ShellAction.MinimizeWindow,
        ShellAction.CloseSlot,
        -> ShellActionGroup.Slots
        ShellAction.Workspace1, ShellAction.Workspace2, ShellAction.Workspace3,
        ShellAction.Workspace4, ShellAction.Workspace5, ShellAction.Workspace6,
        ShellAction.MoveToWorkspace1, ShellAction.MoveToWorkspace2, ShellAction.MoveToWorkspace3,
        ShellAction.MoveToWorkspace4, ShellAction.MoveToWorkspace5, ShellAction.MoveToWorkspace6,
        -> ShellActionGroup.Workspaces
        ShellAction.ToggleLauncher, ShellAction.ToggleWindowList, ShellAction.ToggleWorkspaceSheet,
        ShellAction.ToggleRightDrawer, ShellAction.ToggleControlCenter, ShellAction.OpenSettings,
        ShellAction.ToggleShortcutSheet, ShellAction.CloseDrawers, ShellAction.LockScreen,
        -> ShellActionGroup.Shell
        ShellAction.PreviousLayout, ShellAction.NextLayout -> ShellActionGroup.Layouts
        ShellAction.ToggleInputMethod, ShellAction.NextInputMethod, ShellAction.ToggleOnScreenKeyboard ->
            ShellActionGroup.Input
    }

private fun mod(key: BindingKey, shift: Boolean = false): List<KeyChord> =
    modChords(key, shift)

internal val DefaultShellKeybindings: Map<ShellAction, List<KeyChord>> = mapOf(
    ShellAction.FocusLeft to mod(BindingKey.DirectionLeft) + mod(BindingKey.H),
    ShellAction.FocusRight to mod(BindingKey.DirectionRight) + mod(BindingKey.L),
    ShellAction.FocusUp to mod(BindingKey.DirectionUp) + mod(BindingKey.K),
    ShellAction.FocusDown to mod(BindingKey.DirectionDown) + mod(BindingKey.J),

    ShellAction.MoveLeft to mod(BindingKey.DirectionLeft, shift = true) + mod(BindingKey.H, shift = true),
    ShellAction.MoveRight to mod(BindingKey.DirectionRight, shift = true),
    ShellAction.MoveUp to mod(BindingKey.DirectionUp, shift = true) + mod(BindingKey.K, shift = true),
    ShellAction.MoveDown to mod(BindingKey.DirectionDown, shift = true) + mod(BindingKey.J, shift = true),

    ShellAction.Workspace1 to mod(BindingKey.One),
    ShellAction.Workspace2 to mod(BindingKey.Two),
    ShellAction.Workspace3 to mod(BindingKey.Three),
    ShellAction.Workspace4 to mod(BindingKey.Four),
    ShellAction.Workspace5 to mod(BindingKey.Five),
    ShellAction.Workspace6 to mod(BindingKey.Six),

    ShellAction.MoveToWorkspace1 to mod(BindingKey.One, shift = true),
    ShellAction.MoveToWorkspace2 to mod(BindingKey.Two, shift = true),
    ShellAction.MoveToWorkspace3 to mod(BindingKey.Three, shift = true),
    ShellAction.MoveToWorkspace4 to mod(BindingKey.Four, shift = true),
    ShellAction.MoveToWorkspace5 to mod(BindingKey.Five, shift = true),
    ShellAction.MoveToWorkspace6 to mod(BindingKey.Six, shift = true),

    ShellAction.ToggleLauncher to mod(BindingKey.Spacebar) + mod(BindingKey.N, shift = true),
    ShellAction.ToggleWindowList to mod(BindingKey.W),
    ShellAction.ToggleWorkspaceSheet to mod(BindingKey.Tab),
    ShellAction.ToggleRightDrawer to mod(BindingKey.C),
    ShellAction.ToggleControlCenter to mod(BindingKey.C, shift = true),
    ShellAction.OpenSettings to mod(BindingKey.I),
    ShellAction.ToggleShortcutSheet to mod(BindingKey.Slash),
    ShellAction.CloseDrawers to mod(BindingKey.Escape),
    ShellAction.LockScreen to mod(BindingKey.L, shift = true) + listOf(KeyChord(BindingKey.ScreenSaver)),
    ShellAction.PreviousLayout to mod(BindingKey.Comma),
    ShellAction.NextLayout to mod(BindingKey.Period),

    ShellAction.ToggleFullscreen to mod(BindingKey.F),
    ShellAction.ToggleMaximized to mod(BindingKey.M),
    ShellAction.MinimizeWindow to mod(BindingKey.N),
    ShellAction.CloseSlot to mod(BindingKey.Q),

    ShellAction.ToggleInputMethod to listOf(KeyChord(BindingKey.Spacebar, KeyModifiers.Ctrl)),
    ShellAction.NextInputMethod to listOf(KeyChord(BindingKey.Spacebar, KeyModifiers.Ctrl or KeyModifiers.Shift)),
    ShellAction.ToggleOnScreenKeyboard to emptyList(),
)

/** The only actions that may dispatch through [KeybindHost] while a ready editable portal modal owns the text target. */
internal val InputMethodActions: Set<ShellAction> = setOf(
    ShellAction.ToggleInputMethod,
    ShellAction.NextInputMethod,
    ShellAction.ToggleOnScreenKeyboard,
)

internal val InputMethodActionIds: Set<String> = InputMethodActions.mapTo(LinkedHashSet()) { it.id }

/** Core metadata and handlers share the same public SDK command DSL. */
internal fun coreShellKeybinds(
    perform: suspend ShellScope.(ShellAction) -> Unit,
): List<KeybindSpec> = ShellActionGroup.entries.flatMap { group ->
    keybinds(group = group.label) {
        for (shellAction in ShellAction.entries) {
            if (shellAction.group != group) continue
            action(
                id = shellAction.id,
                label = shellAction.label,
                defaultChords = DefaultShellKeybindings.getValue(shellAction),
            ) {
                perform(shellAction)
            }
        }
    }
}

/**
 * One session's catalog and real command bindings. Activation and active-layout
 * handlers are cached from observable state and read synchronously at dispatch,
 * so disabling an applet releases its keys before the next composition.
 */
internal class ShellKeybinds(
    private val wm: WindowManagerState,
    private val windows: () -> List<WindowSlot>,
    private val toggleDrawer: (ActiveDrawer) -> Unit,
    private val launcher: () -> Unit,
    private val closeDrawers: () -> Unit,
    private val onCloseSlot: (SlotId) -> Unit,
    private val onMoveSlotToWorkspace: (SlotId, WorkspaceId) -> Boolean,
    private val toggleInputMethod: () -> Unit,
    private val nextInputMethod: () -> Unit,
    private val toggleOnScreenKeyboard: () -> Unit,
    private val applets: AppletHost,
    settings: SettingsHost,
    store: PreferenceStore?,
    private val toggleShortcutSheet: () -> Unit = {},
    private val launcherSpec: LauncherSpec<LauncherState> = Launcher,
    private val wallpaperSpec: WallpaperSpec<WallpaperPreferences> = Wallpaper,
    private val toggleControlCenter: () -> Unit = {},
    private val openSettings: () -> Unit = {},
    private val lockScreen: () -> Unit = {},
    private val launcherHost: LauncherHost<*>? = null,
    private val wallpaperHost: WallpaperHost<*>? = null,
    private val pluginHost: PluginHost? = null,
) {
    private val coreCommands = coreShellKeybinds { executeShellAction(it) }
    private val launcherCommands = launcherSpec.bindKeybinds(settings.launcherPreferences)
    private val wallpaperCommands = wallpaperSpec.bindKeybinds(settings.wallpaperPreferences)
    private val staticAppletIds = applets.registeredApplets.mapTo(HashSet()) { it.id }
    private val staticLayoutIds = LayoutKind.entries.mapTo(HashSet()) { it.id }

    val host = KeybindHost(
        entries = buildList {
            coreCommands.forEach { add(it.toEntry()) }
            for (applet in applets.registeredApplets) {
                applets.boundKeybinds(applet).forEach { add(it.toEntry(ownerId = applet.id)) }
            }
            for (kind in LayoutKind.entries) {
                for (command in kind.spec.bindKeybinds(layoutController(wm.activeWorkspaceId, kind))) {
                    add(command.toEntry(ownerId = kind.id, label = "${kind.label}: ${command.label}"))
                }
            }
            launcherCommands.forEach { add(it.toEntry(ownerId = launcherSpec.id)) }
            wallpaperCommands.forEach { add(it.toEntry(ownerId = wallpaperSpec.id)) }
        },
        store = store,
    )

    private val coreHandlers: Map<String, KeybindSpec> = buildMap {
        coreCommands.forEach { put(it.id, it) }
        launcherCommands.forEach { put(it.id, it) }
        wallpaperCommands.forEach { put(it.id, it) }
    }

    private data class LayoutBindingIdentity(val workspaceId: WorkspaceId, val layoutId: String)

    private val activeLayoutBinding by derivedStateOf(structuralEqualityPolicy()) {
        LayoutBindingIdentity(wm.activeWorkspaceId, wm.activeLayout.id)
    }
    private val handlers by derivedStateOf {
        val identity = activeLayoutBinding
        val activeSpec = wm.layoutRegistry.find(identity.layoutId) ?: wm.activeLayout.spec
        buildMap {
            putAll(coreHandlers)
            putAll(applets.keybinds)
            launcherHost?.keybinds?.let(::putAll)
            wallpaperHost?.keybinds?.let(::putAll)
            pluginHost?.activeKeybinds?.forEach { owned -> put(owned.spec.id, owned.spec) }
            for (command in bindLayoutCommands(identity.workspaceId, activeSpec)) {
                put(command.id, command)
            }
        }
    }
    private val enabledOwnerIds by derivedStateOf {
        buildSet {
            addAll(applets.enabledOwnerIds)
            add(launcherHost?.activeId ?: launcherSpec.id)
            add(wallpaperHost?.activeId ?: wallpaperSpec.id)
            pluginHost?.activeKeybinds?.forEach { add(it.ownerId) }
        }
    }
    private var dispatcherScope: ShellScope? = null
    private var dispatcher: KeybindDispatcher? = null

    /** Synchronizes plugin-provided component and standalone keybinds into [KeybindHost]. */
    fun syncDynamicCatalog(): List<String> {
        val dynamic = buildList<KeybindEntry> {
            for (applet in applets.registeredApplets) {
                if (applet.id in staticAppletIds) continue
                applets.boundKeybinds(applet).forEach { add(it.toEntry(ownerId = applet.id)) }
            }
            for (spec in wm.layoutRegistry.layouts) {
                if (spec.id in staticLayoutIds) continue
                for (command in bindLayoutCommands(wm.activeWorkspaceId, spec)) {
                    add(command.toEntry(ownerId = spec.id, label = "${spec.label}: ${command.label}"))
                }
            }
            launcherHost?.launchers?.forEach { spec ->
                if (spec.id != launcherSpec.id) {
                    launcherHost.boundKeybinds(spec).forEach { add(it.toEntry(ownerId = spec.id)) }
                }
            }
            wallpaperHost?.wallpapers?.forEach { spec ->
                if (spec.id != wallpaperSpec.id) {
                    wallpaperHost.boundKeybinds(spec).forEach { add(it.toEntry(ownerId = spec.id)) }
                }
            }
            pluginHost?.activeKeybinds?.forEach { owned ->
                add(owned.spec.toEntry(ownerId = owned.ownerId))
            }
        }
        return host.setDynamicEntries(dynamic)
    }

    fun matchActionId(event: KeyEvent): String? =
        host.matchActionId(event, enabledOwnerIds, activeLayoutBinding.layoutId)

    fun dispatchMatched(actionId: String, scope: ShellScope): Boolean {
        val currentDispatcher = if (dispatcherScope === scope) {
            checkNotNull(dispatcher)
        } else {
            KeybindDispatcher(scope) { handlers }.also {
                dispatcherScope = scope
                dispatcher = it
            }
        }
        return currentDispatcher.dispatchMatched(actionId)
    }

    private fun bindLayoutCommands(workspaceId: WorkspaceId, spec: LayoutSpec<*>): List<KeybindSpec> =
        spec.bindActiveLayoutKeybinds(
            readTarget = {
                if (wm.activeWorkspaceId != workspaceId) {
                    throw CancellationException("Layout command target is no longer active")
                }
                val active = wm.workspaces.firstOrNull { it.id == workspaceId }?.activeLayout
                if (active == null || active.id != spec.id) {
                    throw CancellationException("Layout command target is no longer active")
                }
                active
            },
            writeTarget = { next ->
                if (wm.activeWorkspaceId != workspaceId) {
                    throw CancellationException("Layout command target is no longer active")
                }
                wm.setActiveLayout(next)
            },
        )

    /** A suspended command must never drift into a different workspace or layout. */
    internal fun layoutController(
        workspaceId: WorkspaceId,
        kind: LayoutKind,
    ): LayoutStateController<Layout> = object : LayoutStateController<Layout> {
        override val state: Layout get() = targetLayout()

        override fun updateState(next: Layout) {
            targetLayout()
            if (next.kind != kind) throw CancellationException("Layout command changed its target kind")
            wm.setLayout(next)
        }

        private fun targetLayout(): Layout {
            if (wm.activeWorkspaceId != workspaceId) {
                throw CancellationException("Layout command target is no longer active")
            }
            val layout = wm.workspaces.firstOrNull { it.id == workspaceId }?.layout
            if (layout == null || layout.kind != kind) {
                throw CancellationException("Layout command target is no longer active")
            }
            return layout
        }
    }

    private fun executeShellAction(action: ShellAction) {
        when (action) {
            ShellAction.FocusLeft -> wm.focusNeighbor(Direction.Left)
            ShellAction.FocusRight -> wm.focusNeighbor(Direction.Right)
            ShellAction.FocusUp -> wm.focusNeighbor(Direction.Up)
            ShellAction.FocusDown -> wm.focusNeighbor(Direction.Down)

            ShellAction.MoveLeft -> wm.moveFocusedSlot(Direction.Left)
            ShellAction.MoveRight -> wm.moveFocusedSlot(Direction.Right)
            ShellAction.MoveUp -> wm.moveFocusedSlot(Direction.Up)
            ShellAction.MoveDown -> wm.moveFocusedSlot(Direction.Down)

            ShellAction.Workspace1 -> wm.activateWorkspaceIndex(0)
            ShellAction.Workspace2 -> wm.activateWorkspaceIndex(1)
            ShellAction.Workspace3 -> wm.activateWorkspaceIndex(2)
            ShellAction.Workspace4 -> wm.activateWorkspaceIndex(3)
            ShellAction.Workspace5 -> wm.activateWorkspaceIndex(4)
            ShellAction.Workspace6 -> wm.activateWorkspaceIndex(5)

            ShellAction.MoveToWorkspace1 -> moveToWorkspace(0)
            ShellAction.MoveToWorkspace2 -> moveToWorkspace(1)
            ShellAction.MoveToWorkspace3 -> moveToWorkspace(2)
            ShellAction.MoveToWorkspace4 -> moveToWorkspace(3)
            ShellAction.MoveToWorkspace5 -> moveToWorkspace(4)
            ShellAction.MoveToWorkspace6 -> moveToWorkspace(5)

            ShellAction.ToggleLauncher -> launcher()
            ShellAction.ToggleWindowList -> toggleDrawer(ActiveDrawer.Left)
            ShellAction.ToggleWorkspaceSheet -> toggleDrawer(ActiveDrawer.Top)
            ShellAction.ToggleRightDrawer -> toggleDrawer(ActiveDrawer.Right)
            ShellAction.ToggleControlCenter -> toggleControlCenter()
            ShellAction.OpenSettings -> openSettings()
            ShellAction.ToggleShortcutSheet -> toggleShortcutSheet()
            ShellAction.CloseDrawers -> closeDrawers()
            ShellAction.LockScreen -> lockScreen()
            ShellAction.PreviousLayout -> cycleLayout(-1)
            ShellAction.NextLayout -> cycleLayout(1)

            ShellAction.ToggleFullscreen ->
                wm.focusedSlot?.let { wm.setFullscreen(it, wm.fullscreenSlot != it) }
            ShellAction.ToggleMaximized ->
                wm.focusedSlot?.let { wm.setMaximized(it, wm.maximizedSlot != it) }
            ShellAction.MinimizeWindow -> focusedWindowContent()?.let { wm.minimize(it.id) }
            ShellAction.CloseSlot -> wm.focusedSlot?.let(onCloseSlot)

            // Switching is session-global and works without a text target.
            ShellAction.ToggleInputMethod -> toggleInputMethod()
            ShellAction.NextInputMethod -> nextInputMethod()
            ShellAction.ToggleOnScreenKeyboard -> toggleOnScreenKeyboard()
        }
    }

    private fun moveToWorkspace(index: Int) {
        val slot = wm.focusedSlot ?: return
        val workspace = wm.workspaces.getOrNull(index) ?: return
        onMoveSlotToWorkspace(slot, workspace.id)
    }

    /** Native-only capabilities adapt the public slot focus, never stale client focus. */
    private fun focusedWindowContent(): WindowSlot? {
        val id = wm.focusedSlot ?: return null
        if (wm.entry(id)?.content !is WorkspaceContent.Window) return null
        return windows().firstOrNull {
            it.isAlive && it.isMapped && wm.slotId(it.id) == id
        }
    }

    private fun cycleLayout(step: Int) {
        wm.cycleLayout(step)
    }
}
