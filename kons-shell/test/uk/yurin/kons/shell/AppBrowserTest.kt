package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.launcher.LauncherContext
import uk.yurin.kons.window.DragPhase
import uk.yurin.kons.shell.interaction.SlotActionsMenu
import uk.yurin.kons.shell.interaction.slotDragHandle
import uk.yurin.kons.shell.launcher.AppBrowser
import uk.yurin.kons.shell.launcher.Launcher
import uk.yurin.kons.shell.launcher.LauncherKind
import uk.yurin.kons.shell.launcher.LauncherState
import uk.yurin.kons.shell.launcher.ShellLaunchContent
import uk.yurin.kons.shell.launcher.ShellLaunchPhase
import uk.yurin.kons.shell.presentation.SlotFrame
import uk.yurin.kons.shell.settings.SettingsState
import uk.yurin.kons.shell.workspace.SlotId
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.shell.workspace.WorkspaceId

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class AppBrowserTest {
    private var time = 0L
    private val owner = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @AfterEach
    fun resetClock() {
        owner.cancel()
        SceneDispatcher.reset()
    }

    private fun ImageComposeScene.frame(deltaMillis: Long = 16) {
        Snapshot.sendApplyNotifications()
        time += deltaMillis
        SceneDispatcher.advanceTo(time)
        render(time * 1_000_000).close()
    }

    private fun app(
        id: String,
        name: String,
        keywords: List<String> = emptyList(),
        categories: List<String> = emptyList(),
    ) = DesktopApp(
        id = id,
        name = name,
        genericName = null,
        comment = null,
        icon = null,
        exec = id,
        workingDirectory = null,
        terminal = false,
        keywords = keywords,
        categories = categories,
        source = Path.of("/usr/share/applications/$id"),
    )

    private fun findText(node: SemanticsNode, text: String): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true) return node
        if (node.config.getOrNull(SemanticsProperties.EditableText)?.text == text) return node
        return node.children.firstNotNullOfOrNull { findText(it, text) }
    }

    private fun findAllText(node: SemanticsNode, text: String, out: MutableList<SemanticsNode> = mutableListOf()): List<SemanticsNode> {
        if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true) {
            out += node
        }
        node.children.forEach { findAllText(it, text, out) }
        return out
    }

    private fun findAllDescriptions(
        node: SemanticsNode,
        description: String,
        out: MutableList<SemanticsNode> = mutableListOf(),
    ): List<SemanticsNode> {
        if (node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(description) == true) {
            out += node
        }
        node.children.forEach { findAllDescriptions(it, description, out) }
        return out
    }

    private fun findToggle(node: SemanticsNode): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.ToggleableState) != null) return node
        return node.children.firstNotNullOfOrNull { findToggle(it) }
    }

    private val typedEventSource = java.awt.Canvas()

    private fun ImageComposeScene.pressAndReleaseKey(key: Key, utf16CodePoint: Int = 0) {
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown, codePoint = utf16CodePoint))
        if (utf16CodePoint > 0 && !Character.isISOControl(utf16CodePoint)) {
            val ch = utf16CodePoint.toChar()
            sendKeyEvent(
                KeyEvent(
                    key = Key.Unknown,
                    type = KeyEventType.Unknown,
                    codePoint = utf16CodePoint,
                    nativeEvent = java.awt.event.KeyEvent(
                        typedEventSource,
                        java.awt.event.KeyEvent.KEY_TYPED,
                        0L,
                        0,
                        java.awt.event.KeyEvent.VK_UNDEFINED,
                        ch,
                    ),
                ),
            )
        }
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp, codePoint = utf16CodePoint))
    }

    private fun ImageComposeScene.clickAt(point: Offset) {
        sendPointerEvent(PointerEventType.Press, point, button = PointerButton.Primary)
        sendPointerEvent(PointerEventType.Release, point, button = PointerButton.Primary)
    }

    private fun ImageComposeScene.pointerAt(type: PointerEventType, point: Offset, pressed: Boolean) {
        time += 10
        sendPointerEvent(
            type,
            point,
            timeMillis = time,
            buttons = PointerButtons(isPrimaryPressed = pressed),
            button = if (type == PointerEventType.Press || type == PointerEventType.Release) PointerButton.Primary else null,
        )
        frame()
    }

    private fun ImageComposeScene.description(label: String): SemanticsNode? =
        semanticsOwners.firstNotNullOfOrNull { findAllDescriptions(it.rootSemanticsNode, label).firstOrNull() }

    private fun ImageComposeScene.text(label: String): SemanticsNode? =
        semanticsOwners.firstNotNullOfOrNull { findText(it.rootSemanticsNode, label) }

    private fun ImageComposeScene.chooseSlotAction(title: String, label: String) {
        clickAt(requireNotNull(description("$title actions")).boundsInRoot.center)
        repeat(20) { frame() }
        clickAt(requireNotNull(text(label)).boundsInRoot.center)
        repeat(20) { frame() }
    }

    @Composable
    private fun ContentActions(wm: WindowManagerState, id: SlotId, title: String) {
        SlotActionsMenu(
            title = title,
            maximized = wm.maximizedSlot == id,
            fullscreen = wm.fullscreenSlot == id,
            workspaceId = requireNotNull(wm.workspaceOf(id)),
            workspaces = wm.workspaces,
            onMaximizedChange = { wm.setMaximized(id, it) },
            onFullscreenChange = { wm.setFullscreen(id, it) },
            onMoveToWorkspace = { wm.moveSlotToWorkspace(id, it) },
        )
    }

    private fun ImageComposeScene.rightClickAt(point: Offset) {
        sendPointerEvent(
            PointerEventType.Press,
            point,
            buttons = PointerButtons(isSecondaryPressed = true),
            button = PointerButton.Secondary,
        )
        sendPointerEvent(
            PointerEventType.Release,
            point,
            buttons = PointerButtons(),
            button = PointerButton.Secondary,
        )
    }

    @Test
    fun launcherConfiguratorControlsPresentationWhilePinActionsStayIndependent() {
        val apps = (1..6).map { app("app$it.desktop", "App $it") }
        var settings by mutableStateOf(SettingsState())
        var pinnedIds by mutableStateOf(listOf("app1.desktop"))
        val pinCalls = mutableListOf<String>()
        val unpinCalls = mutableListOf<String>()
        val selected = mutableListOf<DesktopApp>()
        var searchFocus: FocusRequester? = null

        fun pinnedApps() = pinnedIds.mapNotNull { id -> apps.firstOrNull { it.id == id } }

        val scene = testShellScene(480, 900, TestShellScope(owner)) {
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) {
                focus.requestFocus()
                searchFocus = focus
            }
            MaterialTheme {
                Column(Modifier.fillMaxSize()) {
                    Launcher.Configurator(
                        state = settings.launcher,
                        onSet = { next -> settings = settings.copy(launcher = next.normalized()) },
                    )
                    AppBrowser(
                        apps = apps,
                        pinnedApps = pinnedApps(),
                        iconLoader = null,
                        state = settings.launcher.normalized(),
                        searchFocusRequester = focus,
                        onSelect = { selected += it },
                        onDismiss = {},
                        onPinned = { target ->
                            pinCalls += target.id
                            pinnedIds = if (target.id in pinnedIds) pinnedIds else pinnedIds + target.id
                        },
                        onUnpinned = { target ->
                            unpinCalls += target.id
                            pinnedIds = pinnedIds - target.id
                        },
                        onMovePinned = { _, _ -> },
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                }
            }
        }
        try {
            scene.frame()
            fun findInScene(text: String): SemanticsNode? =
                scene.semanticsOwners.firstNotNullOfOrNull { findText(it.rootSemanticsNode, text) }
            fun findAllTexts(text: String): List<SemanticsNode> =
                scene.semanticsOwners.flatMap { findAllText(it.rootSemanticsNode, text) }
            fun findAllInScene(description: String): List<SemanticsNode> =
                scene.semanticsOwners.flatMap { findAllDescriptions(it.rootSemanticsNode, description) }
            fun row(name: String): Float = requireNotNull(findInScene(name)).boundsInRoot.top

            assertEquals(1, findAllInScene("App 1").size, "pinned strip renders its chip")

            // Hide the pinned strip through the real Configurator switch.
            val toggle = requireNotNull(
                scene.semanticsOwners.firstNotNullOfOrNull { findToggle(it.rootSemanticsNode) },
            )
            scene.clickAt(toggle.boundsInRoot.center)
            repeat(15) { scene.frame() }
            assertFalse(settings.launcher.showPinned)
            assertEquals(0, findAllInScene("App 1").size, "hidden strip removes its chip")
            assertEquals(listOf("app1.desktop"), pinnedIds, "hiding the strip must not change pins")
            val configAfterHide = settings.launcher

            // Grid density follows the configuration: five per row at 80dp, two at 160dp.
            settings = settings.copy(launcher = settings.launcher.copy(gridMinCellWidthDp = 80))
            repeat(40) { scene.frame() }
            assertEquals(row("App 1"), row("App 5"), 1f)
            assertTrue(row("App 6") > row("App 1"))
            assertTrue(findAllTexts("App 6").all { it.boundsInRoot.right <= 480f })

            settings = settings.copy(launcher = settings.launcher.copy(gridMinCellWidthDp = 160))
            repeat(40) { scene.frame() }
            assertEquals(row("App 1"), row("App 2"), 1f)
            assertTrue(row("App 3") > row("App 1"))
            assertTrue(findAllTexts("App 6").all { it.boundsInRoot.right <= 480f })
            val configBeforeActions = settings.launcher

            // Pin and unpin are independent actions, not launcher configuration.
            scene.rightClickAt(requireNotNull(findInScene("App 2")).boundsInRoot.center)
            scene.frame()
            scene.clickAt(requireNotNull(findInScene("Pin")).boundsInRoot.center)
            scene.frame()
            assertEquals(listOf("app2.desktop"), pinCalls)
            assertEquals(listOf("app1.desktop", "app2.desktop"), pinnedIds)
            assertEquals(configBeforeActions, settings.launcher)

            scene.rightClickAt(requireNotNull(findInScene("App 2")).boundsInRoot.center)
            scene.frame()
            assertNull(findInScene("Pin"), "a pinned tile offers Unpin")
            scene.clickAt(requireNotNull(findInScene("Unpin")).boundsInRoot.center)
            scene.frame()
            assertEquals(listOf("app2.desktop"), unpinCalls)
            assertEquals(listOf("app1.desktop"), pinnedIds)
            assertEquals(configBeforeActions, settings.launcher)
        } finally {
            scene.close()
        }
    }

    @Test
    fun densityChangesPreserveQueryAndSelection() {
        val apps = (1..6).map { app("app$it.desktop", "App $it") }
        var settings by mutableStateOf(SettingsState(launcher = LauncherState(gridMinCellWidthDp = 80)))
        val selected = mutableListOf<DesktopApp>()
        val scene = testShellScene(480, 800, TestShellScope(owner)) {
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) { focus.requestFocus() }
            MaterialTheme {
                Column(Modifier.fillMaxSize()) {
                    Launcher.Configurator(
                        state = settings.launcher,
                        onSet = { next -> settings = settings.copy(launcher = next.normalized()) },
                    )
                    AppBrowser(
                        apps = apps,
                        pinnedApps = emptyList(),
                        iconLoader = null,
                        state = settings.launcher.normalized(),
                        searchFocusRequester = focus,
                        onSelect = { selected += it },
                        onDismiss = {},
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                }
            }
        }
        try {
            scene.frame()
            fun findInScene(text: String): SemanticsNode? =
                scene.semanticsOwners.firstNotNullOfOrNull { findText(it.rootSemanticsNode, text) }

            scene.pressAndReleaseKey(Key.Six, '6'.code)
            scene.frame()
            assertNotNull(findInScene("6"), "search field received the query")
            assertNotNull(findInScene("App 6"))
            assertNull(findInScene("App 1"))
            scene.pressAndReleaseKey(Key.Enter)
            scene.frame()
            assertEquals(listOf("App 6"), selected.map { it.name })

            settings = settings.copy(launcher = settings.launcher.copy(gridMinCellWidthDp = 160))
            scene.frame()
            assertNotNull(findInScene("App 6"), "density changes preserve the query")
            assertNull(findInScene("App 1"))
            scene.pressAndReleaseKey(Key.Enter)
            scene.frame()
            assertEquals(2, selected.size, "density changes preserve the selection")
        } finally {
            scene.close()
        }
    }

    @Test
    fun externalListSelectionWithSameNameDifferentIdsAndSelectionResetWhenListChanges() {
        val termA = app("term.alpha.desktop", "Terminal", keywords = listOf("alpha"))
        val termB = app("term.beta.desktop", "Terminal", keywords = listOf("beta"))
        val browserApp = app("web.browser.desktop", "Browser", keywords = listOf("web"))

        var apps by mutableStateOf(listOf(termA, termB, browserApp))
        var pinned by mutableStateOf(listOf(browserApp))
        val selected = mutableListOf<DesktopApp>()

        val scene = testShellScene(640, 520, TestShellScope(owner)) {
            val searchFocus = remember { FocusRequester() }
            LaunchedEffect(Unit) { searchFocus.requestFocus() }
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    AppBrowser(
                        apps = apps,
                        pinnedApps = pinned,
                        iconLoader = null,
                        state = LauncherState(),
                        searchFocusRequester = searchFocus,
                        onSelect = { selected += it },
                        onDismiss = {},
                    )
                }
            }
        }
        try {
            scene.frame()
            // Move down to the second "Terminal" (termB) and press Enter: must return exact termB instance.
            scene.pressAndReleaseKey(Key.DirectionDown)
            scene.frame()
            scene.pressAndReleaseKey(Key.Enter)
            scene.frame()
            assertEquals(1, selected.size)
            assertSame(termB, selected.last())

            // Replace the external list so termB disappears; selection must reset to the first item (termA).
            apps = listOf(termA, browserApp)
            scene.frame()
            scene.pressAndReleaseKey(Key.Enter)
            scene.frame()
            assertEquals(2, selected.size)
            assertSame(termA, selected.last())

            // Clicking the second tile selects browserApp.
            val browserNode = assertNotNull(
                scene.semanticsOwners.firstNotNullOfOrNull { findText(it.rootSemanticsNode, "Browser") },
            )
            scene.clickAt(browserNode.boundsInRoot.center)
            scene.frame()
            assertEquals(3, selected.size)
            assertSame(browserApp, selected.last())
        } finally {
            scene.close()
        }
    }

    @Test
    fun emptyAppsAndUnmatchedQueryShowMessagesAndIgnoreEnterWhilePinUpdatesKeepQuery() {
        val editor = app("editor.desktop", "CodeEditor")
        val terminal = app("terminal.desktop", "Terminal")
        var apps by mutableStateOf<List<DesktopApp>>(emptyList())
        var pinned by mutableStateOf<List<DesktopApp>>(emptyList())
        val selected = mutableListOf<DesktopApp>()

        val scene = testShellScene(640, 520, TestShellScope(owner)) {
            val searchFocus = remember { FocusRequester() }
            LaunchedEffect(Unit) { searchFocus.requestFocus() }
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    AppBrowser(
                        apps = apps,
                        pinnedApps = pinned,
                        iconLoader = null,
                        state = LauncherState(),
                        searchFocusRequester = searchFocus,
                        onSelect = { selected += it },
                        onDismiss = {},
                        onPinned = { target -> pinned = if (target in pinned) pinned else pinned + target },
                        onUnpinned = { target -> pinned = pinned - target },
                        onMovePinned = { _, _ -> },
                    )
                }
            }
        }
        try {
            scene.frame()
            assertNotNull(
                scene.semanticsOwners.firstNotNullOfOrNull { findText(it.rootSemanticsNode, "No apps available") },
            )
            scene.pressAndReleaseKey(Key.Enter)
            scene.frame()
            assertTrue(selected.isEmpty(), "Enter on empty list must not select anything")

            apps = listOf(editor, terminal)
            scene.frame()
            assertNotNull(
                scene.semanticsOwners.firstNotNullOfOrNull { findText(it.rootSemanticsNode, "CodeEditor") },
            )

            // Type a query that matches only Terminal.
            scene.pressAndReleaseKey(Key.T, 't'.code)
            scene.pressAndReleaseKey(Key.E, 'e'.code)
            scene.pressAndReleaseKey(Key.R, 'r'.code)
            scene.frame()
            assertNull(
                scene.semanticsOwners.firstNotNullOfOrNull { findText(it.rootSemanticsNode, "CodeEditor") },
            )
            assertNotNull(
                scene.semanticsOwners.firstNotNullOfOrNull { findText(it.rootSemanticsNode, "Terminal") },
            )

            // Updating pinnedApps must not reset or alter the active search query.
            pinned = listOf(editor)
            scene.frame()
            assertNotNull(
                scene.semanticsOwners.firstNotNullOfOrNull { findText(it.rootSemanticsNode, "ter") },
                "pin updates must preserve the current search query",
            )
            scene.pressAndReleaseKey(Key.Enter)
            scene.frame()
            assertEquals(listOf(terminal), selected)

            // Type additional characters so nothing matches.
            scene.pressAndReleaseKey(Key.Z, 'z'.code)
            scene.frame()
            assertNotNull(
                scene.semanticsOwners.firstNotNullOfOrNull { findText(it.rootSemanticsNode, "No matching apps") },
            )
            scene.pressAndReleaseKey(Key.Enter)
            scene.frame()
            assertEquals(1, selected.size, "Enter with no matching apps must not emit selection")
        } finally {
            scene.close()
        }
    }

    @Test
    fun nullMenuSuppressesContextMenuAndNonNullMenuPrioritizesEscapeOverDismiss() {
        val app = app("editor.desktop", "CodeEditor")
        var menuEnabled by mutableStateOf(false)
        var pinned by mutableStateOf(false)
        var dismissed = 0

        val scene = testShellScene(640, 520, TestShellScope(owner)) {
            val searchFocus = remember { FocusRequester() }
            LaunchedEffect(Unit) { searchFocus.requestFocus() }
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    AppBrowser(
                        apps = listOf(app),
                        pinnedApps = emptyList(),
                        iconLoader = null,
                        state = LauncherState(),
                        searchFocusRequester = searchFocus,
                        onSelect = {},
                        onDismiss = { dismissed++ },
                        onPinned = if (menuEnabled) {
                            { _: DesktopApp -> pinned = true }
                        } else {
                            null
                        },
                        onUnpinned = if (menuEnabled) {
                            { _: DesktopApp -> pinned = false }
                        } else {
                            null
                        },
                        onMovePinned = if (menuEnabled) {
                            { _: DesktopApp, _: Int -> }
                        } else {
                            null
                        },
                    )
                }
            }
        }
        try {
            scene.frame()
            val tile = assertNotNull(
                scene.semanticsOwners.firstNotNullOfOrNull { findText(it.rootSemanticsNode, "CodeEditor") },
            )
            val center = tile.boundsInRoot.center

            // With menu == null, secondary click must not open a Pin context menu.
            scene.sendPointerEvent(
                PointerEventType.Press,
                center,
                buttons = PointerButtons(isSecondaryPressed = true),
                button = PointerButton.Secondary,
            )
            scene.sendPointerEvent(
                PointerEventType.Release,
                center,
                buttons = PointerButtons(),
                button = PointerButton.Secondary,
            )
            scene.frame()
            assertNull(scene.semanticsOwners.firstNotNullOfOrNull { findText(it.rootSemanticsNode, "Pin") })

            // Enable menu and right-click again: Pin menu appears.
            menuEnabled = true
            scene.frame()
            scene.sendPointerEvent(
                PointerEventType.Press,
                center,
                buttons = PointerButtons(isSecondaryPressed = true),
                button = PointerButton.Secondary,
            )
            scene.sendPointerEvent(
                PointerEventType.Release,
                center,
                buttons = PointerButtons(),
                button = PointerButton.Secondary,
            )
            scene.frame()
            assertNotNull(scene.semanticsOwners.firstNotNullOfOrNull { findText(it.rootSemanticsNode, "Pin") })

            // First Escape closes only the context menu; second Escape calls onDismiss.
            scene.pressAndReleaseKey(Key.Escape)
            repeat(10) { scene.frame() }
            assertNull(scene.semanticsOwners.firstNotNullOfOrNull { findText(it.rootSemanticsNode, "Pin") })
            assertEquals(0, dismissed)

            scene.pressAndReleaseKey(Key.Escape)
            scene.frame()
            assertEquals(1, dismissed)
        } finally {
            scene.close()
        }
    }

    @Test
    fun launcherSelectorSwitchesBetweenGridAndListPreservingKeyboardSelection() {
        val apps = (1..4).map { app("app$it.desktop", "App $it") }
        var launcherState by mutableStateOf(LauncherState(kind = LauncherKind.Grid, gridMinCellWidthDp = 120))
        val selected = mutableListOf<DesktopApp>()

        var searchFocus: FocusRequester? = null

        val scene = testShellScene(480, 760, TestShellScope(owner)) {
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) {
                focus.requestFocus()
                searchFocus = focus
            }
            MaterialTheme {
                Column(Modifier.fillMaxSize()) {
                    Launcher.Configurator(
                        state = launcherState,
                        onSet = { launcherState = it },
                    )
                    AppBrowser(
                        apps = apps,
                        pinnedApps = emptyList(),
                        iconLoader = null,
                        state = launcherState,
                        searchFocusRequester = focus,
                        onSelect = { selected += it },
                        onDismiss = {},
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                }
            }
        }
        try {
            scene.frame()
            fun findInScene(text: String): SemanticsNode? =
                scene.semanticsOwners.firstNotNullOfOrNull { findText(it.rootSemanticsNode, text) }

            // Grid mode puts App 1 and App 2 on the same row.
            assertEquals(
                requireNotNull(findInScene("App 1")).boundsInRoot.top,
                requireNotNull(findInScene("App 2")).boundsInRoot.top,
                1f,
            )

            // Select List mode through the segmented selector: App 2 now sits vertically below App 1.
            scene.clickAt(requireNotNull(findInScene("List")).boundsInRoot.center)
            repeat(15) { scene.frame() }
            assertEquals(LauncherKind.List, launcherState.kind)
            assertTrue(
                requireNotNull(findInScene("App 2")).boundsInRoot.top >
                    requireNotNull(findInScene("App 1")).boundsInRoot.bottom,
                "List mode stacks rows vertically",
            )

            // Re-focus search field and verify keyboard navigation selects App 2 in List mode.
            requireNotNull(searchFocus).requestFocus()
            scene.frame()
            scene.pressAndReleaseKey(Key.DirectionDown)
            scene.frame()
            scene.pressAndReleaseKey(Key.Enter)
            scene.frame()
            assertEquals(listOf("App 2"), selected.map { it.name })
        } finally {
            scene.close()
        }
    }

    @Test
    fun launcherContentInsideSharedFrameKeepsSearchSelectionAndEscape() {
        val wm = WindowManagerState(1)
        val id = requireNotNull(wm.placeLauncher())
        val apps = listOf(app("alpha.desktop", "Alpha"), app("beta.desktop", "Beta"))
        val selected = mutableListOf<DesktopApp>()
        var dismissed = 0
        val shellScope = TestShellScope(owner, wm, apps = apps, canEditPins = false)
        val scene = testShellScene(480, 520, shellScope) {
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) { focus.requestFocus() }
            MaterialTheme {
                if (wm.entry(id) != null) {
                    SlotFrame(focused = true, modifier = Modifier.fillMaxSize()) {
                        Launcher.Content(
                            state = LauncherState(),
                            context = LauncherContext(
                                searchFocusRequester = focus,
                                onSelect = { selected += it },
                                onDismiss = {
                                    dismissed++
                                    wm.removeSlot(id)
                                },
                            ),
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
        try {
            scene.frame()
            scene.pressAndReleaseKey(Key.DirectionDown)
            scene.frame()
            scene.pressAndReleaseKey(Key.Enter)
            scene.frame()
            assertSame(apps[1], selected.single())
            assertNotNull(wm.entry(id), "selection is reported to the launch adapter without dismissing the slot")

            scene.pressAndReleaseKey(Key.Escape)
            scene.frame()
            assertEquals(1, dismissed)
            assertNull(wm.entry(id))
        } finally {
            scene.close()
        }
    }

    @Test
    fun launcherSearchRowKeepsItsOwnDragCloseAndActionsWithoutLosingQueryPinsOrEscape() {
        val wm = WindowManagerState(2)
        val id = requireNotNull(wm.placeLauncher())
        val alpha = app("alpha.desktop", "Alpha")
        val beta = app("beta.desktop", "Beta")
        val shellScope = TestShellScope(owner, wm, apps = listOf(alpha, beta), pins = listOf(alpha))
        val selected = mutableListOf<DesktopApp>()
        val dragEvents = mutableListOf<Triple<DragPhase, Offset, Offset>>()
        val focus = FocusRequester()
        var dismissed = 0
        val scene = testShellScene(640, 520, shellScope) {
            LaunchedEffect(Unit) { focus.requestFocus() }
            MaterialTheme {
                if (wm.entry(id) != null) {
                    SlotFrame(focused = true, modifier = Modifier.fillMaxSize()) {
                        ShellLaunchContent(
                            slotId = id,
                            phase = ShellLaunchPhase.Browsing,
                            launcher = Launcher,
                            launcherState = LauncherState(),
                            searchFocusRequester = focus,
                            onSelect = { slot, app ->
                                assertEquals(id, slot)
                                selected += app
                            },
                            onDismiss = {
                                dismissed++
                                wm.removeSlot(it)
                            },
                            dragHandle = Modifier.slotDragHandle(
                                onFocus = { wm.focusSlot(id) },
                                onMove = { phase, delta, root -> dragEvents += Triple(phase, delta, root) },
                                onClickLabel = "Move launcher",
                                onClick = { focus.requestFocus() },
                            ),
                            actions = { ContentActions(wm, id, "Launcher") },
                        )
                    }
                }
            }
        }
        try {
            scene.frame()
            val move = requireNotNull(scene.description("Move launcher"))
            val search = requireNotNull(scene.description("Search apps"))
            val close = requireNotNull(scene.description("Close launcher"))
            assertNotNull(scene.description("Launcher actions"))
            assertNull(scene.description("Window actions for Launcher"))
            assertTrue(move.boundsInRoot.right <= search.boundsInRoot.left)
            assertTrue(search.boundsInRoot.right <= close.boundsInRoot.left)

            val start = move.boundsInRoot.center
            scene.pointerAt(PointerEventType.Press, start, true)
            scene.pointerAt(PointerEventType.Move, start + Offset(40f, 0f), true)
            scene.pointerAt(PointerEventType.Move, start + Offset(60f, 5f), true)
            scene.pointerAt(PointerEventType.Release, start + Offset(70f, 8f), false)
            assertEquals(
                listOf(DragPhase.Start, DragPhase.Update, DragPhase.Update, DragPhase.End),
                dragEvents.map { it.first },
            )
            assertEquals(start + Offset(70f, 8f), dragEvents[2].third)
            assertEquals(id, wm.focusedSlot)
            assertTrue(selected.isEmpty(), "dragging the apps icon must not select an application")
            assertEquals(0, dismissed)

            val pin = requireNotNull(scene.description("Alpha"))
            scene.clickAt(pin.boundsInRoot.center)
            scene.frame()
            assertEquals(listOf(alpha), selected, "the original pinned strip remains actionable")

            focus.requestFocus()
            scene.frame()
            scene.pressAndReleaseKey(Key.B, 'b'.code)
            scene.pressAndReleaseKey(Key.E, 'e'.code)
            scene.pressAndReleaseKey(Key.T, 't'.code)
            scene.pressAndReleaseKey(Key.A, 'a'.code)
            scene.frame()
            assertNotNull(scene.text("beta"))

            scene.chooseSlotAction("Launcher", "Maximize")
            assertEquals(id, wm.maximizedSlot)
            scene.chooseSlotAction("Launcher", "Restore")
            assertNull(wm.maximizedSlot)
            scene.chooseSlotAction("Launcher", "Fullscreen")
            assertEquals(id, wm.fullscreenSlot)
            scene.chooseSlotAction("Launcher", "Exit fullscreen")
            assertNull(wm.fullscreenSlot)
            assertEquals(listOf(alpha), shellScope.applications.pinned)
            assertNotNull(scene.text("beta"), "opening slot actions must not reset the launcher query")
            assertEquals(0, dismissed)

            focus.requestFocus()
            scene.frame()
            scene.pressAndReleaseKey(Key.Enter)
            scene.frame()
            assertEquals(listOf(alpha, beta), selected)
            scene.pressAndReleaseKey(Key.Escape)
            scene.frame()
            assertEquals(1, dismissed)
            assertNull(wm.entry(id))
        } finally {
            scene.close()
        }
    }

    @Test
    fun launchStatusOwnAppHeaderSharesDragModesAndMoveWhileCloseAndFailureDismissKeepTheirMeaning() {
        val app = app("delayed.desktop", "Delayed app")
        val cases: List<Pair<ShellLaunchPhase, String>> = listOf(
            ShellLaunchPhase.Launching(app) to "Close launcher",
            ShellLaunchPhase.Failed(app, "Launch failed") to "Close launcher",
            ShellLaunchPhase.Failed(app, "Launch failed") to "Dismiss",
        )
        for ((phase, dismissLabel) in cases) {
            val wm = WindowManagerState(2)
            val id = requireNotNull(wm.placeLauncher())
            val dismissed = mutableListOf<SlotId>()
            val dragEvents = mutableListOf<Triple<DragPhase, Offset, Offset>>()
            val scene = testShellScene(640, 520, TestShellScope(owner, wm, apps = listOf(app))) {
                val focus = remember { FocusRequester() }
                MaterialTheme {
                    if (wm.entry(id) != null) {
                        SlotFrame(focused = true, modifier = Modifier.fillMaxSize()) {
                            ShellLaunchContent(
                                slotId = id,
                                phase = phase,
                                launcher = Launcher,
                                launcherState = LauncherState(),
                                searchFocusRequester = focus,
                                onSelect = { _, _ -> error("Launch status cannot select another application") },
                                onDismiss = {
                                    dismissed += it
                                    wm.removeSlot(it)
                                },
                                dragHandle = Modifier.slotDragHandle(
                                    onFocus = { wm.focusSlot(id) },
                                    onMove = { dragPhase, delta, root -> dragEvents += Triple(dragPhase, delta, root) },
                                ),
                                actions = { ContentActions(wm, id, app.name) },
                            )
                        }
                    }
                }
            }
            try {
                scene.frame()
                val identity = requireNotNull(scene.description("Move ${app.name}"))
                assertNotNull(scene.text(app.name))
                assertNotNull(scene.description("Close launcher"))
                assertNotNull(scene.description("${app.name} actions"))
                assertNull(scene.description("Window actions for ${app.name}"))
                assertNull(scene.description("Window actions for Launcher"))
                assertNull(scene.description("Search apps"))
                assertEquals(phase is ShellLaunchPhase.Failed, scene.text("Launch failed") != null)
                assertEquals(phase is ShellLaunchPhase.Failed, scene.text("Dismiss") != null)

                val start = identity.boundsInRoot.center
                scene.pointerAt(PointerEventType.Press, start, true)
                scene.pointerAt(PointerEventType.Move, start + Offset(40f, 0f), true)
                scene.pointerAt(PointerEventType.Move, start + Offset(60f, 5f), true)
                scene.pointerAt(PointerEventType.Release, start + Offset(70f, 8f), false)
                assertEquals(
                    listOf(DragPhase.Start, DragPhase.Update, DragPhase.Update, DragPhase.End),
                    dragEvents.map { it.first },
                )
                assertEquals(start + Offset(70f, 8f), dragEvents[2].third)
                assertEquals(id, wm.focusedSlot)
                assertTrue(dismissed.isEmpty())

                scene.chooseSlotAction(app.name, "Maximize")
                assertEquals(id, wm.maximizedSlot)
                scene.chooseSlotAction(app.name, "Restore")
                assertNull(wm.maximizedSlot)
                scene.chooseSlotAction(app.name, "Fullscreen")
                assertEquals(id, wm.fullscreenSlot)
                scene.chooseSlotAction(app.name, "Exit fullscreen")
                assertNull(wm.fullscreenSlot)
                scene.chooseSlotAction(app.name, "Fullscreen")
                scene.chooseSlotAction(app.name, "Move to Workspace 2")
                assertEquals(WorkspaceId(2), wm.workspaceOf(id))
                assertEquals(id, wm.fullscreenSlot)

                val dismiss = requireNotNull(
                    if (dismissLabel == "Dismiss") scene.text(dismissLabel) else scene.description(dismissLabel),
                )
                scene.clickAt(dismiss.boundsInRoot.center)
                scene.frame()
                assertEquals(listOf(id), dismissed)
                assertNull(wm.entry(id))
                assertNull(wm.fullscreenSlot)
            } finally {
                scene.close()
            }
        }
    }

    @Test
    fun categoryFilterChipsAndSearchClearButtonFilterResultsWithoutDismissingLauncher() {
        val browser = app("firefox.desktop", "Firefox", categories = listOf("Network", "WebBrowser"))
        val ide = app("idea.desktop", "IntelliJ IDEA", categories = listOf("Development", "IDE"))
        val player = app("mpv.desktop", "MPV Player", categories = listOf("AudioVideo", "Player"))
        var dismissed = 0
        val selected = mutableListOf<DesktopApp>()
        val focus = FocusRequester()
        val scene = testShellScene(640, 560, TestShellScope(owner)) {
            LaunchedEffect(Unit) { focus.requestFocus() }
            MaterialTheme {
                AppBrowser(
                    apps = listOf(browser, ide, player),
                    pinnedApps = listOf(browser),
                    iconLoader = null,
                    state = LauncherState(),
                    searchFocusRequester = focus,
                    onSelect = { selected += it },
                    onDismiss = { dismissed++ },
                )
            }
        }
        try {
            scene.frame()
            assertNotNull(scene.text("Pinned"))
            assertNotNull(scene.text("All apps"))
            assertNotNull(scene.text("Internet"))
            assertNotNull(scene.text("Development"))
            assertNotNull(scene.text("Media"))

            // Selecting Development category filters to IntelliJ IDEA and hides Pinned dock.
            scene.clickAt(requireNotNull(scene.text("Development")).boundsInRoot.center)
            repeat(15) { scene.frame() }
            assertNotNull(scene.text("IntelliJ IDEA"))
            assertNull(scene.text("Firefox"))
            assertNull(scene.text("MPV Player"))

            // Returning to All restores all apps.
            scene.clickAt(requireNotNull(scene.text("All")).boundsInRoot.center)
            repeat(15) { scene.frame() }
            assertNotNull(scene.text("Firefox"))
            assertNotNull(scene.text("IntelliJ IDEA"))

            // Typing a query shows the Clear search button; clicking it clears the query without dismissing.
            focus.requestFocus()
            scene.frame()
            scene.pressAndReleaseKey(Key.M, 'm'.code)
            scene.pressAndReleaseKey(Key.P, 'p'.code)
            scene.frame()
            assertNotNull(scene.text("MPV Player"))
            assertNull(scene.text("IntelliJ IDEA"))
            val clearBtn = requireNotNull(scene.description("Clear search"))
            scene.clickAt(clearBtn.boundsInRoot.center)
            repeat(10) { scene.frame() }
            assertEquals(0, dismissed, "Clear search must only clear the query, not dismiss the launcher")
            assertNotNull(scene.text("IntelliJ IDEA"))
            assertNotNull(scene.text("Firefox"))
        } finally {
            scene.close()
        }
    }

    @Test
    fun gridAllows2ArrowNavigationAcrossRowsReturnsToSearchAndRedirectsTyping() {
        val apps = (0..7).map { i -> app("app$i.desktop", if (i == 1) "Finder" else "App $i") }
        val selected = mutableListOf<DesktopApp>()
        val searchFocus = FocusRequester()
        val scene = testShellScene(500, 560, TestShellScope(owner)) {
            LaunchedEffect(Unit) { searchFocus.requestFocus() }
            MaterialTheme {
                AppBrowser(
                    apps = apps,
                    pinnedApps = emptyList(),
                    iconLoader = null,
                    state = LauncherState(kind = LauncherKind.Grid, gridMinCellWidthDp = 112),
                    searchFocusRequester = searchFocus,
                    onSelect = { selected += it },
                    onDismiss = {},
                )
            }
        }
        try {
            scene.frame()
            fun focusedNode(): SemanticsNode? = scene.semanticsOwners.firstNotNullOfOrNull { owner ->
                fun search(node: SemanticsNode): SemanticsNode? {
                    if (node.config.getOrNull(SemanticsProperties.Focused) == true) return node
                    return node.children.firstNotNullOfOrNull(::search)
                }
                search(owner.rootSemanticsNode)
            }
            fun searchEditableText(): String? = scene.semanticsOwners.firstNotNullOfOrNull { owner ->
                findAllDescriptions(owner.rootSemanticsNode, "Search apps")
                    .firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.EditableText)?.text }
            }

            // Empty query: Right from Search jumps immediately horizontally across Row 0 (index 0 -> 1).
            scene.pressAndReleaseKey(Key.DirectionRight)
            scene.frame()
            assertNotNull(findText(requireNotNull(focusedNode()), "Finder"))

            // Down jumps to Row 1 (1 -> 5), Left moves 5 -> 4, Up jumps to 0, Up from Row 0 returns to Search.
            scene.pressAndReleaseKey(Key.DirectionDown)
            scene.frame()
            assertNotNull(findText(requireNotNull(focusedNode()), "App 5"))
            scene.pressAndReleaseKey(Key.DirectionLeft)
            scene.frame()
            assertNotNull(findText(requireNotNull(focusedNode()), "App 4"))
            scene.pressAndReleaseKey(Key.DirectionUp)
            scene.frame()
            assertNotNull(findText(requireNotNull(focusedNode()), "App 0"))
            scene.pressAndReleaseKey(Key.DirectionUp)
            scene.frame()
            assertTrue(
                requireNotNull(focusedNode()).config.getOrNull(SemanticsProperties.ContentDescription)
                    ?.contains("Search apps") == true,
                "Up from Row 0 returns focus to Search field",
            )

            // Non-empty query keeps Left/Right for caret movement, while Down enters Grid and unlocks 2D arrows.
            scene.pressAndReleaseKey(Key.A, 'a'.code)
            scene.frame()
            assertEquals("a", searchEditableText())
            scene.pressAndReleaseKey(Key.DirectionLeft)
            scene.frame()
            assertTrue(
                requireNotNull(focusedNode()).config.getOrNull(SemanticsProperties.ContentDescription)
                    ?.contains("Search apps") == true,
                "Left stays inside Search field when query is non-empty",
            )
            scene.pressAndReleaseKey(Key.DirectionDown)
            scene.frame()
            assertNotNull(findText(requireNotNull(focusedNode()), "App 5"))
            scene.pressAndReleaseKey(Key.DirectionRight)
            scene.frame()
            assertNotNull(findText(requireNotNull(focusedNode()), "App 6"))

            // Typing while focused on a Grid item returns to Search without inserting duplicate characters;
            // Backspace while focused on a Grid item clears and returns to Search.
            scene.pressAndReleaseKey(Key.Backspace)
            scene.frame()
            assertEquals("", searchEditableText())
            assertTrue(
                requireNotNull(focusedNode()).config.getOrNull(SemanticsProperties.ContentDescription)
                    ?.contains("Search apps") == true,
            )

            scene.pressAndReleaseKey(Key.DirectionDown)
            scene.frame()
            assertNotNull(findText(requireNotNull(focusedNode()), "App 6"))
            scene.pressAndReleaseKey(Key.F, 'f'.code)
            scene.frame()
            scene.pressAndReleaseKey(Key.I, 'i'.code)
            scene.frame()
            assertEquals("fi", searchEditableText(), "Type-to-search must insert each key once without AWT double-typing")
            scene.pressAndReleaseKey(Key.Enter)
            scene.frame()
            assertEquals(listOf("Finder"), selected.map { it.name })
        } finally {
            scene.close()
        }
    }
}
