package uk.yurin.kons.shell

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextField
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.DpRect
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.launcher.LauncherContext
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.window.LocalWindows
import uk.yurin.kons.window.WindowHandle
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.WindowSlot
import uk.yurin.kons.window.WindowSurface
import uk.yurin.kons.window.WindowState
import uk.yurin.kons.window.windowSlot
import uk.yurin.wlroots.DecorationMode
import uk.yurin.kons.shell.applets.BuiltInApplets
import uk.yurin.kons.shell.applets.brightness.BrightnessApplet
import uk.yurin.kons.shell.chrome.TopBar
import uk.yurin.kons.shell.interaction.ShellDragPayload
import uk.yurin.kons.shell.interaction.ShellDragState
import uk.yurin.kons.shell.launcher.AppBrowser
import uk.yurin.kons.shell.launcher.Launcher
import uk.yurin.kons.shell.launcher.LauncherState
import uk.yurin.kons.shell.launcher.ShellLaunchCoordinator
import uk.yurin.kons.shell.launcher.ShellLaunchPhase
import uk.yurin.kons.shell.layout.LayoutKind
import uk.yurin.kons.shell.workspace.ShellFocusController
import uk.yurin.kons.shell.workspace.SlotId
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.shell.workspace.WorkspaceArea

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class LauncherTest {
    private var time = 0L
    private lateinit var scope: CoroutineScope

    @BeforeEach
    fun setUp() {
        time = 0L
        SceneDispatcher.reset()
        scope = CoroutineScope(SceneDispatcher + Job())
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        SceneDispatcher.reset()
    }

    private fun ImageComposeScene.frame(deltaMillis: Long = 16) {
        Snapshot.sendApplyNotifications()
        time += deltaMillis
        SceneDispatcher.advanceTo(time)
        render(time * 1_000_000).close()
    }

    private fun app(id: String, name: String) = DesktopApp(
        id = id,
        name = name,
        genericName = null,
        comment = null,
        icon = null,
        exec = id,
        workingDirectory = null,
        terminal = false,
        keywords = emptyList(),
        categories = emptyList(),
        source = Path.of("/usr/share/applications/$id"),
    )

    private fun findText(node: SemanticsNode, text: String): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true) return node
        return node.children.firstNotNullOfOrNull { findText(it, text) }
    }

    private fun findDescription(node: SemanticsNode, description: String): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(description) == true) return node
        return node.children.firstNotNullOfOrNull { findDescription(it, description) }
    }

    private fun findTag(node: SemanticsNode, tag: String): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.TestTag) == tag) return node
        return node.children.firstNotNullOfOrNull { findTag(it, tag) }
    }

    private fun ImageComposeScene.slotNode(id: SlotId): SemanticsNode = assertNotNull(
        semanticsOwners.firstNotNullOfOrNull { findTag(it.rootSemanticsNode, "workspace-slot-${id.value}") },
    )

    private fun ImageComposeScene.pressAndReleaseKey(key: Key, codePoint: Int = 0) {
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown, codePoint = codePoint))
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp, codePoint = codePoint))
    }

    private fun ImageComposeScene.clickAt(point: Offset) {
        sendPointerEvent(PointerEventType.Press, point, button = PointerButton.Primary)
        sendPointerEvent(PointerEventType.Release, point, button = PointerButton.Primary)
    }

    private fun collectSlotHandles(node: SemanticsNode): List<SemanticsNode> = buildList {
        fun collect(current: SemanticsNode) {
            if (current.config.getOrNull(SemanticsProperties.ContentDescription)?.any {
                    it.startsWith("Window actions for ") || (it.startsWith("Move ") && !it.startsWith("Move to "))
                } == true
            ) add(current)
            current.children.forEach(::collect)
        }
        collect(node)
    }

    private class FakeWindowHandle(
        override val id: WindowId,
        override val title: String = "Window ${id.value}",
        override val appId: String? = "app.${id.value}",
    ) : WindowHandle {
        override val decoration: DecorationMode = DecorationMode.None
        override var isFocused: Boolean by mutableStateOf(false)
        override val isAlive: Boolean = true
        override val isMapped: Boolean = true
        override val minSize: IntSize = IntSize.Zero
        override val maxSize: IntSize = IntSize.Zero
        override val contentGeometry: IntRect = IntRect(0, 0, 640, 480)
        override val surfaces: List<WindowSurface> = emptyList()
        val focusRequester = FocusRequester()
        var focusRequests: Int = 0
        var compositions: Int = 0
        var disposes: Int = 0
        var presentationState: WindowState? = null
        var placed = false

        override fun requestFocus(): Boolean {
            if (!placed) return false
            focusRequests++
            isFocused = true
            runCatching { focusRequester.requestFocus() }
            return true
        }

        override fun requestClose(): Boolean = true
    }

    private fun fakeWindowSlot(handle: FakeWindowHandle): WindowSlot = windowSlot(handle) { state, _ ->
        SideEffect { handle.presentationState = state }
        DisposableEffect(handle.id) {
            handle.compositions++
            onDispose { handle.disposes++; handle.placed = false }
        }
        Modifier
            .onPlaced { handle.placed = it.size.width > 0 && it.size.height > 0 }
            .focusRequester(handle.focusRequester)
            .onFocusChanged { state -> handle.isFocused = state.hasFocus }
            .focusable()
    }

    @Test
    fun everyMountedLauncherReadsTheSharedConfiguration() {
        val konsole = app("konsole.desktop", "Konsole")
        var state by mutableStateOf(LauncherState(showPinned = true))
        val firstFocus = FocusRequester()
        val secondFocus = FocusRequester()
        val shell = TestShellScope(scope, apps = listOf(konsole), pins = listOf(konsole))
        val scene = testShellScene(700, 300, shell) {
            MaterialTheme {
                Row(Modifier.fillMaxSize()) {
                    Launcher.Content(
                        state = state,
                        context = LauncherContext(searchFocusRequester = firstFocus),
                        scope = shell,
                        modifier = Modifier.width(350.dp).fillMaxHeight(),
                    )
                    Launcher.Content(
                        state = state,
                        context = LauncherContext(searchFocusRequester = secondFocus),
                        scope = shell,
                        modifier = Modifier.width(350.dp).fillMaxHeight(),
                    )
                }
            }
        }
        try {
            scene.frame()
            val root = scene.semanticsOwners.single().rootSemanticsNode
            assertEquals(2, findAllDescriptions(root, "Konsole").size, "both launchers show their pinned chip")

            state = state.copy(showPinned = false)
            repeat(15) { scene.frame() }
            val updated = scene.semanticsOwners.single().rootSemanticsNode
            assertEquals(0, findAllDescriptions(updated, "Konsole").size, "both launchers hide the pinned strip")
        } finally {
            scene.close()
        }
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

    @Test
    fun disposingBrowserDoesNotClearSiblingFocusAndUnfocusedLauncherNeverSwallowsClientEscape() {
        val konsole = app("konsole.desktop", "Konsole")
        var showLauncher by mutableStateOf(true)
        var clientFocused by mutableStateOf(false)
        var clientEscapes = 0
        var launcherDismissed = 0
        val clientFocusRequester = FocusRequester()
        val searchFocusRequester = FocusRequester()
        val shell = TestShellScope(scope, apps = listOf(konsole))

        val scene = testShellScene(800, 500, shell) {
            MaterialTheme {
                Row(Modifier.fillMaxSize()) {
                    if (showLauncher) {
                        Launcher.Content(
                            state = LauncherState(),
                            context = LauncherContext(
                                searchFocusRequester = searchFocusRequester,
                                onDismiss = { launcherDismissed++ },
                            ),
                            scope = shell,
                            modifier = Modifier.width(400.dp).fillMaxHeight(),
                        )
                    }
                    TextField(
                        value = "client",
                        onValueChange = {},
                        modifier = Modifier
                            .width(400.dp)
                            .fillMaxHeight()
                            .focusRequester(clientFocusRequester)
                            .onFocusChanged { clientFocused = it.isFocused }
                            .onPreviewKeyEvent { event ->
                                if (event.key == Key.Escape && event.type == KeyEventType.KeyDown) {
                                    clientEscapes++
                                    true
                                } else {
                                    false
                                }
                            },
                    )
                }
            }
        }
        try {
            scene.frame()
            searchFocusRequester.requestFocus()
            scene.frame()
            assertFalse(clientFocused)

            // Move focus to sibling client B while launcher A is still mounted.
            clientFocusRequester.requestFocus()
            scene.frame()
            assertTrue(clientFocused)

            // Pressing Escape while client B holds focus must reach client B, not the unfocused launcher.
            scene.pressAndReleaseKey(Key.Escape)
            scene.frame()
            assertEquals(1, clientEscapes)
            assertEquals(0, launcherDismissed)

            // Disposing launcher A must not clear client B's focus.
            showLauncher = false
            scene.frame()
            assertTrue(clientFocused, "disposing AppBrowser must not clear sibling focus")
        } finally {
            scene.close()
        }
    }

    @Test
    fun collapsedTopBarScrimDoesNotBlockPointerInputOnLauncherOrUnderlyingControls() {
        val konsole = app("konsole.desktop", "Konsole")
        val wm = WindowManagerState(2)
        val applets = AppletHost(BuiltInApplets)
        val drag = ShellDragState()
        var expanded by mutableStateOf(false)
        var selectedApp: DesktopApp? = null
        var dismissed = 0
        var underlyingClicks = 0
        val searchFocus = FocusRequester()
        val shell = TestShellScope(scope, wm = wm, apps = listOf(konsole))

        val scene = testShellScene(900, 600, shell) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    Row(Modifier.fillMaxSize()) {
                        Launcher.Content(
                            state = LauncherState(),
                            context = LauncherContext(
                                searchFocusRequester = searchFocus,
                                onSelect = { selectedApp = it },
                                onDismiss = { dismissed++ },
                            ),
                            scope = shell,
                            modifier = Modifier.width(600.dp).fillMaxHeight(),
                        )
                        Box(
                            Modifier
                                .width(300.dp)
                                .fillMaxHeight()
                                .clickable { underlyingClicks++ },
                        )
                    }
                    TopBar(
                        expanded = expanded,
                        wm = wm,
                        windows = emptyList(),
                        applets = applets,
                        drag = drag,
                        reduceTransparency = false,
                        onExpandedChange = { expanded = it },
                        onLauncher = {},
                        onExit = {},
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        try {
            scene.frame()
            // 1. Collapsed state: clicking app tile, close button, and underlying control all hit.
            val tile = assertNotNull(
                scene.semanticsOwners.firstNotNullOfOrNull { findText(it.rootSemanticsNode, "Konsole") },
            )
            scene.clickAt(tile.boundsInRoot.center)
            scene.frame()
            assertEquals(konsole, selectedApp)

            searchFocus.requestFocus()
            scene.pressAndReleaseKey(Key.Escape)
            scene.frame()
            assertEquals(1, dismissed)

            scene.clickAt(Offset(750f, 300f))
            scene.frame()
            assertEquals(1, underlyingClicks)

            // 2. Expanded state: outside click dismisses topbar without passing through.
            expanded = true
            scene.frame(350)
            scene.clickAt(Offset(750f, 550f))
            scene.frame(16)
            assertFalse(expanded, "outside click while expanded closes drawer")
            assertEquals(1, underlyingClicks, "outside click on expanded scrim must not pass through")

            // 3. During collapse animation (alpha > 0, expanded == false): clicks reach underlying control!
            scene.clickAt(Offset(750f, 550f))
            scene.frame(16)
            assertEquals(2, underlyingClicks, "closing scrim animation must not intercept pointer hits")

            // 4. After animation settles to 0: clicks still reach underlying control.
            scene.frame(300)
            scene.clickAt(Offset(750f, 550f))
            scene.frame(16)
            assertEquals(3, underlyingClicks)
        } finally {
            scene.close()
        }
    }

    @Test
    fun shellLaunchSlotEscapeAcrossBrowsingLaunchingAndFailedAndWorkspaceSlotLifecycle() {
        val konsole = app("konsole.desktop", "Konsole")
        val w1Handle = FakeWindowHandle(WindowId(1))
        val w1Slot = fakeWindowSlot(w1Handle)
        val windowsFlow = MutableStateFlow(listOf(w1Slot))
        val wm = WindowManagerState(2)
        val applets = AppletHost(BuiltInApplets)
        val gate = CompletableDeferred<Result<Unit>>()
        val coordinator = ShellLaunchCoordinator(
            wm = wm,
            scope = scope,
            launchApp = { gate.await() },
            timeoutMillis = 15_000,
        )
        val focusController = ShellFocusController(wm, coordinator)
        var postExitClicks = 0

        val scene = testInputMethodScene(900, 600) {
            val focusManager = LocalFocusManager.current
            val windows = windowsFlow.value
            LaunchedEffect(windows) {
                focusController.onWindowsChanged(windows, focusManager)
            }
            CompositionLocalProvider(
                LocalWindows provides windowsFlow,
                LocalShellScope provides remember {
                    TestShellScope(scope, wm = wm, windowsProvider = { windowsFlow.value }, apps = listOf(konsole))
                },
            ) {
                MaterialTheme {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .clickable { postExitClicks++ },
                    ) {
                        WorkspaceArea(
                            wm = wm,
                            applets = applets,
                            previewMenuWindow = null,
                            launcher = Launcher,
                            launcherState = LauncherState(),
                            modifier = Modifier.fillMaxSize(),
                            launches = coordinator.states,
                            onPickApp = { instance, chosen -> coordinator.start(instance, chosen) },
                            onDismissLaunch = { instance ->
                                focusController.dismissLauncher(instance, windowsFlow.value, focusManager)
                            },
                        )
                    }
                }
            }
        }
        try {
            scene.frame()
            scene.frame()
            assertEquals(1, w1Handle.compositions, "existing window is composed once")
            assertEquals(0, w1Handle.disposes)
            w1Handle.requestFocus()
            scene.frame()

            // Raise launcher alongside w1: w1 must stay placed & never dispose across entry frames.
            val firstId = assertNotNull(focusController.toggleLauncher(windowsFlow.value))
            repeat(15) {
                scene.frame(16)
                assertEquals(1, w1Handle.compositions)
                assertEquals(0, w1Handle.disposes, "inserting launcher must never unplace/dispose existing window")
            }
            assertEquals(firstId, wm.focusedSlot)

            // Enter switches Browsing -> Launching without replacing the common slot focus root.
            scene.pressAndReleaseKey(Key.Enter)
            scene.frame()
            assertEquals(ShellLaunchPhase.Launching(konsole), coordinator.states[firstId])
            assertEquals(firstId, wm.focusedSlot)

            // Press Escape while in Launching phase: dismisses slot and restores focus to w1.
            val focusBeforeDismiss = w1Handle.focusRequests
            scene.pressAndReleaseKey(Key.Escape)
            scene.frame()
            scene.frame()
            assertNull(wm.activeLauncher())
            assertTrue(w1Handle.focusRequests > focusBeforeDismiss, "dismissing focused launcher restores w1 focus")
            assertEquals(0, w1Handle.disposes, "removing launcher must never dispose existing window")

            // During the 180ms exit overlay, clicking where the launcher was hits the underlying Box (no ghost input).
            val clicksBefore = postExitClicks
            scene.clickAt(Offset(700f, 300f))
            scene.frame(50)
            assertEquals(clicksBefore + 1, postExitClicks, "exit overlay must not intercept pointer clicks")
            scene.frame(200)

            // Raise launcher again, start, let it fail, and press Escape on Failed phase.
            gate.complete(Result.failure(IllegalStateException("Crash on start")))
            val secondId = assertNotNull(focusController.toggleLauncher(windowsFlow.value))
            scene.frame()
            scene.frame()
            scene.pressAndReleaseKey(Key.Enter)
            scene.frame()
            assertEquals(
                ShellLaunchPhase.Failed(konsole, "Crash on start"),
                coordinator.states[secondId],
            )
            scene.pressAndReleaseKey(Key.Escape)
            scene.frame()
            assertNull(wm.activeLauncher())
        } finally {
            scene.close()
        }
    }

    @Test
    fun windowHandleDragSwapsWithAnAppletSlot() {
        val wm = WindowManagerState(1)
        val applets = AppletHost(BuiltInApplets)
        val handle = FakeWindowHandle(WindowId(1))
        wm.sync(listOf(handle.id))
        val applet = assertNotNull(wm.addApplet(BrightnessApplet))
        val windowsFlow = MutableStateFlow(listOf(fakeWindowSlot(handle)))
        val scene = testInputMethodScene(800, 600) {
            CompositionLocalProvider(
                LocalWindows provides windowsFlow,
                LocalShellScope provides remember { TestShellScope(scope, wm = wm, windowsProvider = { windowsFlow.value }) },
            ) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        WorkspaceArea(
                            wm = wm,
                            previewMenuWindow = null,
                            launcher = Launcher,
                            launcherState = LauncherState(),
                            modifier = Modifier.fillMaxSize(),
                            applets = applets,
                        )
                    }
                }
            }
        }
        try {
            repeat(10) { scene.frame() }
            val root = scene.semanticsOwners.single().rootSemanticsNode
            val grip = mutableListOf<SemanticsNode>()
            fun collect(node: SemanticsNode) {
                if (node.config.getOrNull(SemanticsProperties.StateDescription) == "Collapsed") grip += node
                node.children.forEach(::collect)
            }
            collect(root)
            val gripNode = requireNotNull(grip.firstOrNull()) { "window grip is exposed" }
            val start = gripNode.boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, start, button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Move, Offset(start.x + 20f, start.y), button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Move, Offset(start.x + 80f, start.y), button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Release, Offset(start.x + 80f, start.y), button = PointerButton.Primary)
            scene.frame()
            assertEquals(
                listOf(applet, assertNotNull(wm.slotId(handle.id))),
                wm.activeSlots(),
                "dragging the window handle toward an applet swaps the slots",
            )
        } finally {
            scene.close()
        }
    }

    @Test
    fun appletHeaderDragSwapsWithAWindowSlotHorizontally() {
        val wm = WindowManagerState(1)
        val applets = AppletHost(BuiltInApplets)
        val handle = FakeWindowHandle(WindowId(1))
        wm.sync(listOf(handle.id))
        val window = assertNotNull(wm.addApplet(BrightnessApplet))
        // window is the mapped slot; the applet follows it in slot order.
        val windowsFlow = MutableStateFlow(listOf(fakeWindowSlot(handle)))
        val scene = testInputMethodScene(800, 600) {
            CompositionLocalProvider(
                LocalWindows provides windowsFlow,
                LocalShellScope provides remember { TestShellScope(scope, wm = wm, windowsProvider = { windowsFlow.value }) },
            ) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        WorkspaceArea(
                            wm = wm,
                            previewMenuWindow = null,
                            launcher = Launcher,
                            launcherState = LauncherState(),
                            modifier = Modifier.fillMaxSize(),
                            applets = applets,
                        )
                    }
                }
            }
        }
        try {
            repeat(10) { scene.frame() }
            val root = scene.semanticsOwners.single().rootSemanticsNode
            val headers = collectSlotHandles(root)
            val start = headers[1].boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, start, button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Move, Offset(start.x - 20f, start.y), button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Move, Offset(start.x - 80f, start.y), button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Release, Offset(start.x - 80f, start.y), button = PointerButton.Primary)
            scene.frame()
            assertEquals(
                listOf(window, assertNotNull(wm.slotId(handle.id))),
                wm.activeSlots(),
                "dragging the applet header toward a window swaps the slots",
            )
        } finally {
            scene.close()
        }
    }

    @Test
    fun appletInstancesInsideWorkspaceAreaRespondToHeaderClickAndDrag() {
        val wm = WindowManagerState(1)
        val applets = AppletHost(BuiltInApplets)
        val handle = FakeWindowHandle(WindowId(1))
        wm.sync(listOf(handle.id))
        val window = fakeWindowSlot(handle)
        val first = assertNotNull(wm.addApplet(BrightnessApplet))
        val second = assertNotNull(wm.addApplet(BrightnessApplet))
        var opened = 0
        val windowsFlow = MutableStateFlow(listOf(window))
        val scene = testInputMethodScene(800, 600) {
            CompositionLocalProvider(
                LocalWindows provides windowsFlow,
                LocalShellScope provides remember { TestShellScope(scope, wm = wm, windowsProvider = { windowsFlow.value }) },
            ) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        WorkspaceArea(
                            wm = wm,
                            previewMenuWindow = null,
                            launcher = Launcher,
                            launcherState = LauncherState(),
                            modifier = Modifier.fillMaxSize(),
                            applets = applets,
                            onOpenApplets = { opened++ },
                        )
                    }
                }
            }
        }
        try {
            repeat(10) { scene.frame() }
            val root = scene.semanticsOwners.single().rootSemanticsNode
            val headers = collectSlotHandles(root)
            val start = headers[1].boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, start, button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Move, Offset(start.x, start.y + 20f), button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Move, Offset(start.x, start.y + 70f), button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Release, Offset(start.x, start.y + 70f), button = PointerButton.Primary)
            scene.frame()
            assertEquals(
                listOf(assertNotNull(wm.slotId(handle.id)), second, first),
                wm.activeSlots(),
                "the applet header drag reorders the slot list",
            )
            assertEquals(first, wm.focusedSlot)
            repeat(30) { scene.frame() }
            val firstGrip = scene.semanticsOwners.flatMap { collectSlotHandles(it.rootSemanticsNode) }[2]
            scene.clickAt(firstGrip.boundsInRoot.center)
            scene.frame()
            assertEquals(1, opened)
            val configure = assertNotNull(findDescription(scene.slotNode(first), "Configure Brightness"))
            scene.clickAt(configure.boundsInRoot.center)
            scene.frame()
            assertEquals(2, opened)
            assertEquals(first, wm.focusedSlot)
        } finally {
            scene.close()
        }
    }

    @Test
    fun fullscreenLauncherReplacementKeepsSlotAndFloatGeometryWithoutRemountingNeighbors() {
        val existing = FakeWindowHandle(WindowId(41))
        val mapped = FakeWindowHandle(WindowId(42))
        val windows = MutableStateFlow(listOf(fakeWindowSlot(existing)))
        val wm = WindowManagerState(2)
        val applets = AppletHost(BuiltInApplets)
        val gate = CompletableDeferred<Result<Unit>>()
        val coordinator = ShellLaunchCoordinator(wm, scope, { gate.await() })
        val focusController = ShellFocusController(wm, coordinator)
        val chosen = app("slot-smoke.desktop", "Slot smoke")
        var placedWindows = emptyList<WindowId>()
        val scene = testInputMethodScene(900, 600) {
            val focusManager = LocalFocusManager.current
            val inventory by windows.collectAsState()
            LaunchedEffect(inventory) {
                focusController.onWindowsChanged(inventory, focusManager)
            }
            CompositionLocalProvider(
                LocalWindows provides windows,
                LocalShellScope provides remember {
                    TestShellScope(scope, wm = wm, windowsProvider = { windows.value }, apps = listOf(chosen))
                },
            ) {
                MaterialTheme {
                    WorkspaceArea(
                        wm, null, Launcher, LauncherState(),
                        applets = applets,
                        modifier = Modifier.fillMaxSize(), launches = coordinator.states,
                        onPickApp = coordinator::start,
                        onDismissLaunch = { focusController.dismissLauncher(it, windows.value, focusManager) },
                        onPlacedWindows = { placedWindows = it },
                    )
                }
            }
        }
        try {
            repeat(3) { scene.frame() }
            wm.selectLayout(LayoutKind.Grid)
            val id = assertNotNull(focusController.toggleLauncher(windows.value))
            repeat(20) { scene.frame() }
            wm.setFullscreen(id, true)
            repeat(20) { scene.frame() }
            scene.pressAndReleaseKey(Key.Enter)
            scene.frame()
            assertEquals(ShellLaunchPhase.Launching(chosen), coordinator.states[id])
            assertEquals(id, wm.fullscreenSlot)
            windows.value = windows.value + fakeWindowSlot(mapped)
            repeat(25) { scene.frame() }
            assertEquals(id, wm.slotId(mapped.id))
            assertEquals(id, wm.fullscreenSlot)
            assertEquals(id, wm.focusedSlot)
            assertEquals(true, mapped.presentationState?.configuration?.fullscreen)
            assertEquals(listOf(mapped.id), placedWindows, "native placement output changes even when the SlotId does not")
            assertTrue(mapped.isFocused, "replacement focus must wait for the native leaf, not the old launcher placement")
            assertEquals(1, existing.compositions)
            assertEquals(0, existing.disposes)
            assertEquals(1, mapped.compositions)
            assertTrue(coordinator.states.isEmpty())
            wm.setFullscreen(id, false)
            repeat(20) { scene.frame() }
            assertEquals(false, mapped.presentationState?.configuration?.fullscreen)
        } finally {
            scene.close()
        }
        assertEquals(1, existing.disposes)
        assertEquals(1, mapped.disposes)
    }

    @Test
    fun launcherUsesTheCommonHandleForReorderAndWorkspaceHandoff() {
        val wm = WindowManagerState(2)
        val applets = AppletHost(BuiltInApplets)
        val applet = assertNotNull(wm.addApplet(BrightnessApplet))
        val coordinator = ShellLaunchCoordinator(wm, scope, { Result.success(Unit) })
        val id = assertNotNull(coordinator.toggle())
        val drag = ShellDragState()
        val scene = testInputMethodScene(800, 600) {
            CompositionLocalProvider(
                LocalWindows provides MutableStateFlow(emptyList<WindowSlot>()),
                LocalShellScope provides remember { TestShellScope(scope, wm = wm) },
            ) {
                MaterialTheme {
                    WorkspaceArea(
                        wm, null, Launcher, LauncherState(), modifier = Modifier.fillMaxSize(),
                        drag = drag, applets = applets, launches = coordinator.states,
                        onPickApp = coordinator::start, onDismissLaunch = coordinator::dismiss,
                    )
                }
            }
        }
        try {
            repeat(25) { scene.frame() }
            val grip = collectSlotHandles(scene.semanticsOwners.single().rootSemanticsNode)[1]
            var start = grip.boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, start, button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Move, start + Offset(-20f, 0f), button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Move, start + Offset(-80f, 0f), button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Release, start + Offset(-80f, 0f), button = PointerButton.Primary)
            repeat(30) { scene.frame() }
            assertEquals(listOf(id, applet), wm.activeSlots())

            val target = wm.workspaces[1].id
            drag.setWorkspaceBounds(mapOf(target to androidx.compose.ui.geometry.Rect(0f, 0f, 800f, 40f)))
            start = scene.semanticsOwners.flatMap { collectSlotHandles(it.rootSemanticsNode) }[0].boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, start, button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Move, start + Offset(0f, 20f), button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Move, Offset(start.x, 2f), button = PointerButton.Primary)
            assertEquals(ShellDragPayload.Slot(id), drag.payload)
            scene.sendPointerEvent(PointerEventType.Release, Offset(start.x, 2f), button = PointerButton.Primary)
            repeat(3) { scene.frame() }
            assertEquals(target, wm.workspaceOf(id))
            assertEquals(listOf(applet), wm.activeSlots())
            assertFalse(drag.isActive)
        } finally {
            scene.close()
        }
    }

    @Test
    fun lazyLauncherContentAcceptsTiledAndNiriOffersAcrossEveryLaunchPhase() {
        for (kind in listOf(LayoutKind.MainSub, LayoutKind.Niri)) {
            val wm = WindowManagerState(1)
            wm.setWindowGap(0.dp)
            wm.selectLayout(kind)
            val applets = AppletHost(BuiltInApplets)
            val applet = assertNotNull(wm.addApplet(BrightnessApplet))
            val gate = CompletableDeferred<Result<Unit>>()
            val coordinator = ShellLaunchCoordinator(wm, scope, { gate.await() })
            val id = assertNotNull(coordinator.toggle())
            val chosen = app("lazy.desktop", "Lazy content")
            val inventory = MutableStateFlow(emptyList<WindowSlot>())
            val scene = testInputMethodScene(900, 600) {
                CompositionLocalProvider(
                    LocalWindows provides inventory,
                    LocalShellScope provides remember { TestShellScope(scope, wm = wm, apps = listOf(chosen)) },
                ) {
                    MaterialTheme {
                        WorkspaceArea(
                            wm, null, Launcher, LauncherState(), modifier = Modifier.fillMaxSize(),
                            applets = applets, launches = coordinator.states,
                            onPickApp = coordinator::start, onDismissLaunch = coordinator::dismiss,
                        )
                    }
                }
            }
            try {
                for (stage in 0..2) {
                    if (stage == 1) coordinator.start(id, chosen)
                    if (stage == 2) gate.complete(Result.failure(IllegalStateException("real failure state")))
                    repeat(25) { scene.frame() }
                    assertEquals(listOf(applet, id), wm.activeSlots())
                    val bounds = scene.slotNode(id).boundsInRoot
                    val rects = wm.layout.suggestedSlotRects(
                        wm.layout, 2, wm.viewport, 0.dp,
                    )
                    val expected = rects[1]
                    assertEquals(expected.left.value, bounds.left, 1f)
                    assertEquals(expected.top.value, bounds.top, 1f)
                    assertEquals(expected.right.value, bounds.right, 1f)
                    assertEquals(expected.bottom.value, bounds.bottom, 1f)
                    if (stage == 2) {
                        assertNotNull(scene.semanticsOwners.firstNotNullOfOrNull {
                            findText(it.rootSemanticsNode, "real failure state")
                        })
                    }
                }
            } finally {
                coordinator.dismiss(id)
                scene.close()
            }
        }
    }

    @Test
    fun losingTheFocusedWindowHandsKeyboardFocusToTheSuccessorSlot() {
        val first = FakeWindowHandle(WindowId(83))
        val second = FakeWindowHandle(WindowId(84))
        val wm = WindowManagerState(1)
        val applets = AppletHost(BuiltInApplets)
        wm.sync(listOf(first.id, second.id))
        val firstId = assertNotNull(wm.slotId(first.id))
        val secondId = assertNotNull(wm.slotId(second.id))
        val inventory = MutableStateFlow(listOf(fakeWindowSlot(first), fakeWindowSlot(second)))
        val scene = testInputMethodScene(900, 600) {
            CompositionLocalProvider(
                LocalWindows provides inventory,
                LocalShellScope provides remember { TestShellScope(scope, wm = wm, windowsProvider = { inventory.value }) },
            ) {
                MaterialTheme {
                    WorkspaceArea(wm, null, Launcher, LauncherState(), applets = applets, modifier = Modifier.fillMaxSize())
                }
            }
        }
        try {
            repeat(3) { scene.frame() }
            assertTrue(wm.requestActivateSlot(firstId))
            repeat(25) { scene.frame() }
            assertEquals(firstId, wm.focusedSlot)
            val previousRequests = second.focusRequests

            // The focused client disappears without an explicit focus request: the WM falls back
            // to the successor slot and the tiled focus owner must also own keyboard focus.
            wm.sync(listOf(second.id))
            assertEquals(secondId, wm.focusedSlot)
            assertNull(wm.slotFocusRequest)
            repeat(25) { scene.frame() }
            assertTrue(second.focusRequests > previousRequests)
        } finally {
            scene.close()
        }
    }

    @Test
    fun explicitActivationReplacesAnotherSlotsExclusivePresentationBeforeNativeFocus() {
        for (fullscreen in listOf(false, true)) {
            val first = FakeWindowHandle(WindowId(81))
            val second = FakeWindowHandle(WindowId(82))
            val wm = WindowManagerState(1)
            val applets = AppletHost(BuiltInApplets)
            wm.sync(listOf(first.id, second.id))
            val firstId = assertNotNull(wm.slotId(first.id))
            val secondId = assertNotNull(wm.slotId(second.id))
            val inventory = MutableStateFlow(listOf(fakeWindowSlot(first), fakeWindowSlot(second)))
            var placed = emptyList<WindowId>()
            val scene = testInputMethodScene(900, 600) {
                CompositionLocalProvider(
                    LocalWindows provides inventory,
                    LocalShellScope provides remember { TestShellScope(scope, wm = wm, windowsProvider = { inventory.value }) },
                ) {
                    MaterialTheme {
                        WorkspaceArea(
                            wm, null, Launcher, LauncherState(),
                            applets = applets,
                            modifier = Modifier.fillMaxSize(),
                            onPlacedWindows = { placed = it },
                        )
                    }
                }
            }
            try {
                repeat(3) { scene.frame() }
                wm.requestActivateSlot(firstId)
                if (fullscreen) wm.setFullscreen(firstId, true) else wm.setMaximized(firstId, true)
                repeat(25) { scene.frame() }
                assertEquals(listOf(first.id), placed)
                val previousRequests = second.focusRequests
                assertTrue(wm.requestActivateSlot(secondId))
                repeat(25) { scene.frame() }
                assertNull(wm.fullscreenSlot)
                assertNull(wm.maximizedSlot)
                assertEquals(setOf(first.id, second.id), placed.toSet())
                assertEquals(secondId, wm.focusedSlot)
                assertTrue(second.focusRequests > previousRequests)
                assertTrue(second.isFocused)
                assertEquals(1, first.compositions)
                assertEquals(1, second.compositions)
                assertEquals(0, first.disposes)
                assertEquals(0, second.disposes)
            } finally {
                scene.close()
            }
        }
    }

    @Test
    fun anExistingContentHandleUsesTiledReorderAfterTheLayoutChanges() {
        val wm = WindowManagerState(1)
        val first = assertNotNull(wm.addApplet(BrightnessApplet))
        val second = assertNotNull(wm.addApplet(BrightnessApplet))
        val applets = AppletHost(BuiltInApplets)
        val inventory = MutableStateFlow(emptyList<WindowSlot>())
        val scene = testInputMethodScene(900, 600) {
            CompositionLocalProvider(
                LocalWindows provides inventory,
                LocalShellScope provides remember { TestShellScope(scope, wm = wm) },
            ) {
                MaterialTheme {
                    WorkspaceArea(
                        wm, null, Launcher, LauncherState(), applets = applets,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        try {
            repeat(25) { scene.frame() }
            wm.selectLayout(LayoutKind.Grid)
            repeat(25) { scene.frame() }
            val handle = assertNotNull(findDescription(scene.slotNode(first), "Move Brightness"))
            val start = handle.boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, start, button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Move, start + Offset(20f, 0f), button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Move, start + Offset(80f, 0f), button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Release, start + Offset(80f, 0f), button = PointerButton.Primary)
            scene.frame()
            assertEquals(listOf(second, first), wm.activeSlots())
        } finally {
            scene.close()
        }
    }
}
