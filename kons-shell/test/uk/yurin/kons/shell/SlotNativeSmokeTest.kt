@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import java.lang.foreign.Arena
import java.lang.reflect.InvocationTargetException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import uk.yurin.kons.runtime.ComposeSceneHost
import uk.yurin.kons.runtime.KeyBindings
import uk.yurin.kons.runtime.LocalKeyBindings
import uk.yurin.kons.runtime.LocalWlroots
import uk.yurin.kons.runtime.runCompose
import uk.yurin.kons.window.LocalWindows
import uk.yurin.kons.window.WindowHandle
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.WindowSlot
import uk.yurin.wlroots.ToplevelState
import uk.yurin.wlroots.WlrootsBackend
import uk.yurin.wlroots.WlrootsToplevel
import uk.yurin.wlroots.ffm.generated.WlrootsNative as C
import uk.yurin.wlroots.ffm.generated.wlr_pointer_button_event
import uk.yurin.wlroots.ffm.generated.wlr_pointer_motion_absolute_event
import uk.yurin.wlroots.ffm.generated.wlr_cursor
import uk.yurin.kons.shell.applets.brightness.BrightnessApplet
import uk.yurin.kons.shell.chrome.TopBar
import uk.yurin.kons.shell.chrome.TopBarHeight
import uk.yurin.kons.shell.layout.LayoutKind
import uk.yurin.kons.shell.preview.ShellPreview
import uk.yurin.kons.shell.runtime.rememberShellSession
import uk.yurin.kons.shell.workspace.SlotId
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.shell.workspace.WorkspaceContent
import uk.yurin.kons.shell.workspace.workspaceRenderRecord

/** Opt-in native acceptance harness requiring real launcher/client fixtures. */
class SlotNativeSmokeTest {
    private data class UiNode(
        val id: Int,
        val text: List<String>,
        val descriptions: List<String>,
        val clickLabel: String?,
        val tag: String?,
        val focused: Boolean,
        val selected: Boolean,
        val editable: String?,
        val progress: Boolean,
        val bounds: Rect,
    )

    private class NativeHost(
        val backend: WlrootsBackend,
        val windows: StateFlow<List<WindowSlot>>,
        val bindings: KeyBindings,
        val layer: GraphicsLayer,
        val draws: AtomicLong,
    ) {
        lateinit var wm: WindowManagerState
        private val ownerThread = Thread.currentThread()
        val captureEpoch = mutableIntStateOf(0)
        val composeHost: ComposeSceneHost by lazy { call(backend.events, "getHost") as ComposeSceneHost }
        val scene: ComposeScene get() = composeHost.scene
        private val input: Any by lazy { call(backend.events, "getInput")!! }
        private val dispatchPress by lazy {
            bindings.javaClass.declaredMethods.single { it.name.startsWith("dispatchPress") && it.parameterCount == 2 }
                .apply { isAccessible = true }
        }
        private val dispatchHeld by lazy {
            bindings.javaClass.declaredMethods.single { it.name.startsWith("dispatchHeld") && it.parameterCount == 2 }
                .apply { isAccessible = true }
        }
        private val unboxKey = KeyEvent::class.java.getDeclaredMethod("unbox-impl").apply { isAccessible = true }
        private var syntheticKeyCode = 0

        fun <T> onOwner(block: () -> T): T {
            if (Thread.currentThread() === ownerThread) return block()
            val result = CompletableFuture<T>()
            backend.dispatcher.dispatch(EmptyCoroutineContext, Runnable {
                try { result.complete(block()) } catch (failure: Throwable) { result.completeExceptionally(failure) }
            })
            return result.get(10, TimeUnit.SECONDS)
        }

        fun hasShellBindings(): Boolean = ::wm.isInitialized

        fun roots(): List<SemanticsNode> {
            composeHost.beforeInput()
            val owners = ArrayList<Any>()
            owners += field(scene, "mainOwner")!!
            for (attached in field(scene, "layers") as List<*>) owners += call(attached!!, "getOwner")!!
            return owners.map { (call(it, "getSemanticsOwner") as SemanticsOwner).rootSemanticsNode }
        }

        fun semanticNodes(): List<SemanticsNode> {
            val result = ArrayList<SemanticsNode>()
            fun visit(node: SemanticsNode) {
                result += node
                node.children.forEach(::visit)
            }
            roots().forEach(::visit)
            return result
        }

        fun nodes(): List<UiNode> = semanticNodes().map { node ->
            val config = node.config
            UiNode(
                id = node.id,
                text = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text },
                descriptions = config.getOrNull(SemanticsProperties.ContentDescription).orEmpty(),
                clickLabel = config.getOrNull(SemanticsActions.OnClick)?.label,
                tag = config.getOrNull(SemanticsProperties.TestTag),
                focused = config.getOrNull(SemanticsProperties.Focused) == true,
                selected = config.getOrNull(SemanticsProperties.Selected) == true,
                editable = config.getOrNull(SemanticsProperties.EditableText)?.text,
                progress = config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) != null,
                bounds = node.boundsInWindow,
            )
        }

        fun hasText(text: String): Boolean = nodes().any { node -> node.text.any { text in it } }
        fun searchFocused(): Boolean = nodes().any { it.editable != null && it.focused }
        fun topbarVisible(): Boolean = nodes().any { it.tag == "topbar-surface" }

        fun grip(title: String): SemanticsNode = semanticNodes().single { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.any {
                it == "Window actions for $title" || it == "Move $title" ||
                    (title == "Launcher" && it == "Move launcher")
            } == true
        }

        fun slotBounds(id: SlotId): Rect =
            nodes().single { it.tag == "workspace-slot-${id.value}" }.bounds

        fun visibleGripCount(): Int = nodes().count { node ->
            node.descriptions.any {
                it.startsWith("Window actions for ") || (it.startsWith("Move ") && !it.startsWith("Move to "))
            } && node.bounds.width > 0 && node.bounds.height > 0
        }

        fun key(key: Key, mod: Boolean = false, shift: Boolean = false): Boolean {
            composeHost.beforeInput()
            println("NATIVE_KEY key=$key mod=$mod shift=$shift before=${wm.layout.kind}")
            val physical = uk.yurin.kons.runtime.KeyBindingEvent(Long.MAX_VALUE, ++syntheticKeyCode, bindings.timestampMillis())
            val down = KeyEvent(key, KeyEventType.KeyDown, isMetaPressed = mod, isShiftPressed = shift, nativeEvent = physical)
            val handled = dispatchPress.invoke(bindings, unboxKey.invoke(down), physical) as Boolean
            if (!handled) scene.sendKeyEvent(down)
            val released = physical.copy(timestampMillis = bindings.timestampMillis())
            val up = KeyEvent(key, KeyEventType.KeyUp, isMetaPressed = mod, isShiftPressed = shift, nativeEvent = released)
            if (!(dispatchHeld.invoke(bindings, unboxKey.invoke(up), released) as Boolean)) scene.sendKeyEvent(up)
            println("NATIVE_KEY after=${wm.layout.kind}")
            return handled
        }

        fun setQuery(query: String) {
            check(searchFocused()) { "Launcher search does not own actual Compose focus" }
            val search = semanticNodes().single { it.config.getOrNull(SemanticsProperties.EditableText) != null }
            val set = requireNotNull(search.config.getOrNull(SemanticsActions.SetText)?.action)
            check(set(AnnotatedString(query))) { "Real search SetText action rejected input" }
        }

        fun move(position: Offset) {
            val output = backend.desktopBounds
            Arena.ofConfined().use { arena ->
                val event = wlr_pointer_motion_absolute_event.allocate(arena)
                wlr_pointer_motion_absolute_event.time_msec(event, nativeTime())
                wlr_pointer_motion_absolute_event.x(event, (position.x / output.width).toDouble())
                wlr_pointer_motion_absolute_event.y(event, (position.y / output.height).toDouble())
                call(input, "handlePointerMotionAbsolute", event)
                call(input, "handlePointerFrame")
                println("NATIVE_MOVE wanted=$position actual=${wlr_cursor.x(backend.cursor)},${wlr_cursor.y(backend.cursor)} layout=${wm.layout.kind} focus=${wm.focusedSlot}")
            }
        }

        fun button(pressed: Boolean, secondary: Boolean = false) {
            Arena.ofConfined().use { arena ->
                val event = wlr_pointer_button_event.allocate(arena)
                wlr_pointer_button_event.time_msec(event, nativeTime())
                // Linux evdev BTN_LEFT / BTN_RIGHT, the same codes as SeatInputRouter receives.
                wlr_pointer_button_event.button(event, if (secondary) 0x111 else 0x110)
                wlr_pointer_button_event.state(event, if (pressed) C.WL_POINTER_BUTTON_STATE_PRESSED() else C.WL_POINTER_BUTTON_STATE_RELEASED())
                call(input, "handlePointerButton", event)
                call(input, "handlePointerFrame")
                println("NATIVE_BUTTON pressed=$pressed layout=${wm.layout.kind} focus=${wm.focusedSlot} capture=${field(input, "pointerCapture")}")
            }
        }

        fun requestFrame() {
            captureEpoch.intValue++
            call(backend.events, "invalidate")
        }

        fun toplevel(id: WindowId): WlrootsToplevel = backend.toplevels.value.single { it.id.value == id.value }
        fun state(id: WindowId): ToplevelState = toplevel(id).state.value
        fun slot(id: WindowId): WindowSlot = windows.value.single { it.id == id }

        fun nativeAdapter(id: WindowId): Any {
            val slot = slot(id)
            return slot.javaClass.declaredFields.first { WindowHandle::class.java.isAssignableFrom(it.type) }
                .apply { isAccessible = true }.get(slot)
        }

        fun presentation(id: WindowId): Any? = field(nativeAdapter(id), "presentation")
        fun placed(id: WindowId): Boolean = presentation(id)?.let { field(it, "isPlaced") as Boolean } == true
        fun coordinates(id: WindowId): LayoutCoordinates = field(requireNotNull(presentation(id)), "coordinates") as LayoutCoordinates
        fun nativeBounds(id: WindowId): Rect {
            val coordinates = coordinates(id)
            return Rect(
                coordinates.localToWindow(Offset.Zero),
                coordinates.localToWindow(Offset(coordinates.size.width.toFloat(), coordinates.size.height.toFloat())),
            )
        }

        fun settled(id: WindowId): Boolean {
            val state = state(id)
            return placed(id) && state.sentConfigureSerial != 0 && state.sentConfigureSerial == state.ackedConfigureSerial &&
                state.ackedConfigureSerial == state.committedConfigureSerial
        }

        fun png(): ByteArray {
            val graphics = call(backend.events, "getGraphics")!!
            val gpu = field(graphics, "gpu")!!
            val capture: () -> ByteArray = {
                val bitmap = runBlocking { layer.toImageBitmap() }.asSkiaBitmap()
                try {
                    Image.makeFromBitmap(bitmap).use { image ->
                        requireNotNull(image.encodeToData(EncodedImageFormat.PNG)).use { it.bytes }
                    }
                } finally { bitmap.close() }
            }
            @Suppress("UNCHECKED_CAST")
            return call(gpu, "withCurrent", capture) as ByteArray
        }

        fun diagnostic(): String = buildString {
            appendLine("socket=${backend.socketName} output=${backend.desktopBounds} seat=${backend.seat.state.value} draws=${draws.get()}")
            if (hasShellBindings()) {
                appendLine("workspace=${wm.activeWorkspaceId} layout=${wm.layout} focus=${wm.focusedSlot} pending=${wm.slotFocusRequest}")
                appendLine("maximized=${wm.maximizedSlot} fullscreen=${wm.fullscreenSlot}")
                for (workspace in wm.workspaces) appendLine("$workspace")
            }
            for (window in windows.value) {
                appendLine("native=${window.id} focused=${window.isFocused} placed=${placed(window.id)} state=${state(window.id)}")
                if (placed(window.id)) appendLine("actualBounds=${nativeBounds(window.id)} measured=${coordinates(window.id).size}")
                for (surface in window.surfaces) appendLine("surface=${surface.id} mapped=${surface.isMapped} alive=${surface.isAlive} position=${surface.x},${surface.y} size=${surface.size}")
            }
            for (node in nodes()) appendLine(node)
        }
    }

    @Test
    fun realKonsShellSlotsAcrossNativeLaunchModesAndInput() {
        assumeTrue(System.getenv("KONS_SLOT_NATIVE_SMOKE") == "1", "Opt in with KONS_SLOT_NATIVE_SMOKE=1 and isolated XDG_DATA_HOME/XDG_CONFIG_HOME")
        val dataHome = Path.of(requireNotNull(System.getenv("XDG_DATA_HOME"))).toAbsolutePath()
        val configHome = Path.of(requireNotNull(System.getenv("XDG_CONFIG_HOME"))).toAbsolutePath()
        check(dataHome != Path.of(System.getProperty("user.home"), ".local/share")) { "Native smoke must not use user applications" }
        check(configHome != Path.of(System.getProperty("user.home"), ".config")) { "Native smoke must not persist user shell settings" }
        for (fixture in listOf("kons-slot-delayed.desktop", "kons-slot-failure.desktop")) {
            check(Files.isRegularFile(dataHome.resolve("applications").resolve(fixture))) { "Missing isolated real launcher fixture: $fixture" }
        }
        check(Files.isExecutable(Path.of("/usr/bin/konsole")))
        val repo = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("gradlew")) }
        val artifacts = Files.createDirectories(repo.resolve("build/slot-smoke"))
        val ready = CompletableFuture<NativeHost>()
        val failure = AtomicReference<Throwable?>()
        val clients = ArrayList<Process>()
        val childrenBefore = ProcessHandle.current().descendants().use { it.map(ProcessHandle::pid).toList().toSet() }
        val owner = Thread({
            try {
                runCompose {
                    val backend = LocalWlroots.current
                    val windows = LocalWindows.current
                    val bindings = LocalKeyBindings.current
                    val graphics = LocalGraphicsContext.current
                    val layer = remember(graphics) { graphics.createGraphicsLayer() }
                    val draws = remember { AtomicLong() }
                    val session = rememberShellSession()
                    val host = remember(backend, windows, bindings, layer) { NativeHost(backend, windows, bindings, layer, draws) }
                    DisposableEffect(graphics, layer) { onDispose { graphics.releaseGraphicsLayer(layer) } }
                    SideEffect {
                        host.wm = session.wm
                        ready.complete(host)
                    }
                    Box(Modifier.fillMaxSize().drawWithContent {
                        host.captureEpoch.intValue
                        layer.record {
                            this@drawWithContent.drawContent()
                        }
                        drawLayer(layer)
                        draws.incrementAndGet()
                    }) {
                        KonsShell(ShellPreview.None, session)
                    }
                }
            } catch (error: Throwable) {
                failure.set(error)
                ready.completeExceptionally(error)
            }
        }, "kons-slot-native-smoke-owner")
        owner.start()
        var host: NativeHost? = null
        try {
            val runtime = ready.get(30, TimeUnit.SECONDS)
            host = runtime
            fun <T> onOwner(block: NativeHost.() -> T): T = runtime.onOwner { runtime.block() }
            fun await(label: String, timeoutSeconds: Long = 15, condition: NativeHost.() -> Boolean) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
                while (true) {
                    failure.get()?.let { throw AssertionError("Native runtime failed during $label", it) }
                    runtime.backend.failure?.let { throw AssertionError("Backend failed during $label", it) }
                    if (onOwner(condition)) return
                    if (System.nanoTime() >= deadline) {
                        Files.writeString(artifacts.resolve("timeout.txt"), "$label\n${onOwner { diagnostic() }}")
                        error("Timed out: $label; native diagnostics: ${artifacts.resolve("timeout.txt")}")
                    }
                    Thread.sleep(15)
                }
            }
            fun repaint() {
                val before = runtime.draws.get()
                onOwner { requestFrame() }
                await("a newly drawn real root frame") { draws.get() > before }
            }
            fun capture(name: String) {
                repaint()
                Files.write(artifacts.resolve("$name.png"), onOwner { png() })
                Files.writeString(artifacts.resolve("$name.txt"), onOwner { diagnostic() })
                println("SLOT_NATIVE_SMOKE capture=$name path=${artifacts.resolve("$name.png")}")
            }
            fun shortcut(key: Key, shift: Boolean = false) {
                assertTrue(onOwner { key(key, mod = true, shift = shift) }, "Real shell binding did not consume $key")
            }
            fun press(key: Key) { onOwner { key(key) } }
            fun click(point: Offset, secondary: Boolean = false) {
                onOwner { move(point); button(true, secondary) }
                Thread.sleep(20)
                onOwner { button(false, secondary) }
                repaint()
            }
            fun stablePoint(label: String, matches: (UiNode) -> Boolean): Offset {
                var previous: Rect? = null
                var stableSince = 0L
                await("visible, stationary pointer target $label") {
                    val target = nodes().singleOrNull {
                        matches(it) && it.bounds.width > 0 && it.bounds.height > 0
                    }?.bounds
                    if (target != previous) {
                        previous = target
                        stableSince = System.nanoTime()
                    }
                    target != null && System.nanoTime() - stableSince >= TimeUnit.MILLISECONDS.toNanos(50)
                }
                return requireNotNull(previous).center
            }
            fun clickDescription(description: String) {
                click(stablePoint(description) { description in it.descriptions })
            }
            fun clickText(text: String) {
                click(stablePoint(text) { text in it.text })
            }
            fun clickLabel(label: String) {
                click(stablePoint(label) { it.clickLabel == label })
            }
            fun boundsNear(actual: Rect, expected: Rect): Boolean =
                abs(actual.left - expected.left) < 2f && abs(actual.top - expected.top) < 2f &&
                    abs(actual.right - expected.right) < 2f && abs(actual.bottom - expected.bottom) < 2f
            fun outputRect(): Rect = onOwner { Rect(0f, 0f, backend.desktopBounds.width.toFloat(), backend.desktopBounds.height.toFloat()) }
            fun normalRect(): Rect = onOwner {
                val gap = wm.windowGap.value
                Rect(gap, TopBarHeight.value + gap, backend.desktopBounds.width - gap, backend.desktopBounds.height - gap)
            }
            fun expectSlotMode(id: SlotId, title: String, fullscreen: Boolean) {
                val expected = if (fullscreen) outputRect() else normalRect()
                await("$title actual ${if (fullscreen) "fullscreen" else "maximized"} geometry and shell chrome") {
                    (if (fullscreen) wm.fullscreenSlot == id else wm.maximizedSlot == id) &&
                        workspaceRenderRecord(wm).slots == listOf(id) && visibleGripCount() == 1 &&
                        boundsNear(slotBounds(id), expected) && topbarVisible() != fullscreen &&
                        (if (fullscreen) nodes().none {
                            it.tag == "notification-shade-surface" || it.tag == "topbar-notifications-button" ||
                                it.clickLabel == "Open window list" || it.clickLabel == "Open notifications"
                        } else true)
                }
                assertEquals(id, onOwner { wm.focusedSlot })
                assertTrue(onOwner { windows.value.none { it.isFocused } }, "A non-native slot must not leave stale native focus")
                assertEquals(null, onOwner { backend.seat.state.value.keyboardFocusedSurfaceId })
            }
            fun expectNativeMode(id: WindowId, fullscreen: Boolean, maximized: Boolean) {
                val expected = if (fullscreen) outputRect() else if (maximized) normalRect() else null
                await("native $id committed mode flags and actual placement") {
                    val state = state(id)
                    settled(id) && state.ackedFullscreen == fullscreen && state.ackedMaximized == maximized &&
                        (expected == null || (state.contentGeometry.width == expected.width.roundToInt() &&
                            state.contentGeometry.height == expected.height.roundToInt() && boundsNear(nativeBounds(id), expected)))
                }
            }
            fun openLauncher(): SlotId {
                shortcut(Key.Spacebar)
                await("real Mod+Space launcher and placed search focus") {
                    wm.activeLauncher() != null && wm.focusedSlot == wm.activeLauncher() && searchFocused()
                }
                return onOwner { requireNotNull(wm.activeLauncher()) }
            }
            fun selectFixture(name: String) {
                onOwner { setQuery(name) }
                await("query resolves real desktop fixture $name") { hasText(name) && nodes().any { it.editable == name && it.focused } }
                press(Key.Enter)
                await("real launch status for $name") { hasText(name) && nodes().none { it.editable != null } }
            }
            fun launching(name: String): Boolean = onOwner { hasText(name) && nodes().any { it.progress } && nodes().none { it.editable != null } }
            fun selectLayout(kind: LayoutKind) {
                repeat(LayoutKind.entries.size) {
                    if (onOwner { wm.layout.kind == kind }) return
                    shortcut(Key.Period)
                    Thread.sleep(30)
                }
                error("Real layout shortcuts did not reach $kind")
            }
            fun withdrawPointer() { onOwner { move(Offset(backend.desktopBounds.width - 2f, backend.desktopBounds.height - 2f)) } }

            await("native output, KonsShell bindings and initial topbar") {
                backend.socketName != null && backend.desktopBounds.width > 0 && hasShellBindings() && topbarVisible() && draws.get() > 0
            }
            val firstWorkspace = onOwner { wm.activeWorkspaceId }
            val secondWorkspace = onOwner { wm.workspaces.first { it.id != firstWorkspace }.id }
            val socket = onOwner { requireNotNull(backend.socketName) }
            clients += ProcessBuilder("/usr/bin/konsole", "--separate", "--builtin-profile", "-e", "/bin/sh")
                .apply {
                    environment()["WAYLAND_DISPLAY"] = socket
                    environment()["QT_QPA_PLATFORM"] = "wayland"
                    environment().remove("DISPLAY")
                }.redirectErrorStream(true).redirectOutput(artifacts.resolve("baseline-konsole.log").toFile()).start()
            await("real baseline Konsole configure/ack/commit") { windows.value.size == 1 && settled(windows.value.single().id) }
            val baseline = onOwner { windows.value.single().id }
            val baselinePresentation = onOwner { assertNotNull(presentation(baseline)) }
            capture("01-normal-native")

            val launcher = openLauncher()
            val initialOrder = onOwner { wm.activeSlots() }
            shortcut(Key.M)
            expectSlotMode(launcher, "Launcher", fullscreen = false)
            capture("02-launcher-maximized")
            shortcut(Key.F)
            expectSlotMode(launcher, "Launcher", fullscreen = true)
            capture("03-launcher-fullscreen")
            shortcut(Key.F)
            await("launcher returns to mixed workspace") { wm.fullscreenSlot == null && workspaceRenderRecord(wm).slots == initialOrder && topbarVisible() }

            for (kind in LayoutKind.entries) {
                selectLayout(kind)
                await("$kind keeps the actual launcher focus and native presentation") { wm.layout.kind == kind && searchFocused() && settled(baseline) }
                Thread.sleep(350)
                assertSame(baselinePresentation, onOwner { presentation(baseline) })
                capture("04-layout-${kind.name.lowercase()}")
            }
            selectLayout(LayoutKind.MainSub)
            shortcut(Key.DirectionLeft, shift = true)
            await("mixed slot reorder from actual key binding") { wm.activeSlots() == initialOrder.reversed() && wm.focusedSlot == launcher }
            shortcut(Key.DirectionRight, shift = true)
            await("reverse mixed slot reorder") { wm.activeSlots() == initialOrder }
            shortcut(Key.Two, shift = true)
            await("public move shortcut sends launcher to another workspace") { wm.workspaceOf(launcher) == secondWorkspace }
            shortcut(Key.Two)
            await("launcher focus follows explicit workspace activation") { wm.activeWorkspaceId == secondWorkspace && wm.focusedSlot == launcher && searchFocused() }
            shortcut(Key.One, shift = true)
            shortcut(Key.One)
            await("return restores committed shell focus") {
                wm.activeWorkspaceId == firstWorkspace && wm.focusedSlot == launcher && searchFocused()
            }
            withdrawPointer()
            shortcut(Key.F)
            expectSlotMode(launcher, "Launcher", fullscreen = true)
            val replacementOrder = onOwner { wm.activeSlots() }
            selectFixture("Slot Delayed Smoke")
            await("real two-second launch splash") { hasText("Slot Delayed Smoke") && nodes().any { it.progress } }
            assertTrue(launching("Slot Delayed Smoke"))
            Thread.sleep(90)
            capture("05-splash-transition")
            expectSlotMode(launcher, "Slot Delayed Smoke", fullscreen = true)
            shortcut(Key.M)
            expectSlotMode(launcher, "Slot Delayed Smoke", fullscreen = false)
            capture("06-splash-maximized")
            shortcut(Key.F)
            expectSlotMode(launcher, "Slot Delayed Smoke", fullscreen = true)
            capture("07-splash-fullscreen")
            await("same slot becomes a real mapped Konsole") { wm.entry(launcher)?.content is WorkspaceContent.Window && windows.value.size == 2 }
            val mapped = onOwner { (wm.entry(launcher)!!.content as WorkspaceContent.Window).windowId }
            capture("08-mapped-transition")
            Thread.sleep(90)
            capture("09-mapped-transition-090ms")
            expectNativeMode(mapped, fullscreen = true, maximized = false)
            await("replacement owns actual native keyboard focus") {
                wm.focusedSlot == launcher && slot(mapped).isFocused && backend.seat.state.value.keyboardFocusedSurfaceId == toplevel(mapped).surfaceId
            }
            assertEquals(replacementOrder, onOwner { wm.activeSlots() })
            val mappedPresentation = onOwner { assertNotNull(presentation(mapped)) }
            Thread.sleep(250)
            capture("10-mapped-fullscreen-final")
            shortcut(Key.F)
            expectNativeMode(mapped, fullscreen = false, maximized = false)
            shortcut(Key.M)
            expectNativeMode(mapped, fullscreen = false, maximized = true)
            capture("11-mapped-maximized")
            shortcut(Key.M)
            expectNativeMode(mapped, fullscreen = false, maximized = false)
            assertSame(mappedPresentation, onOwner { presentation(mapped) })

            val surfaceIds = onOwner { slot(mapped).surfaces.filter { it.isMapped }.map { it.id }.toSet() }
            val nativeCenter = onOwner { nativeBounds(mapped).center }
            click(nativeCenter, secondary = true)
            await("real Konsole context popup surface") { slot(mapped).surfaces.any { it.isMapped && it.id !in surfaceIds } }
            capture("12-native-popup")
            val popupPoint = onOwner {
                val popup = slot(mapped).surfaces.first { it.isMapped && it.id !in surfaceIds }
                coordinates(mapped).localToWindow(Offset(popup.x + popup.size.width / 2f, popup.y + popup.size.height / 2f))
            }
            onOwner { move(popupPoint) }
            await("actual native pointer targets popup coordinates") { backend.seat.state.value.pointerFocusedSurfaceId !in surfaceIds && backend.seat.state.value.pointerFocusedSurfaceId != null }
            click(Offset(backendWidth(runtime) - 2f, backendHeight(runtime) - 2f))
            await("outside native click dismisses popup") { slot(mapped).surfaces.none { it.isMapped && it.id !in surfaceIds } }
            assertSame(mappedPresentation, onOwner { presentation(mapped) })

            val failed = openLauncher()
            shortcut(Key.F)
            expectSlotMode(failed, "Launcher", fullscreen = true)
            selectFixture("Slot Failure Smoke")
            await("real stderr failure is visible") { hasText("slot-smoke-failure") && hasText("Dismiss") && wm.entry(failed)?.content == WorkspaceContent.Launcher }
            expectSlotMode(failed, "Slot Failure Smoke", fullscreen = true)
            capture("13-real-launch-failure")
            clickDescription("Slot Failure Smoke actions")
            await("failure content's own menu opens") { hasText("Maximize") }
            clickText("Maximize")
            expectSlotMode(failed, "Slot Failure Smoke", fullscreen = false)
            await("content mode menu has finished closing before the next pointer sequence") {
                nodes().none { "Move to Workspace 1" in it.text }
            }
            val dismissPoint = onOwner { nodes().single { "Dismiss" in it.text && it.bounds.width > 0 }.bounds.center }
            click(dismissPoint)
            await("failure Dismiss removes only its launcher slot") { wm.entry(failed) == null && windows.value.size == 2 }

            shortcut(Key.W)
            await("real applet gallery is open") { nodes().any { it.clickLabel == "Place Brightness in the active workspace" } }
            clickLabel("Place Brightness in the active workspace")
            await("gallery creates a real applet slot") { wm.workspaces.flatMap { it.slots }.any { it.content == WorkspaceContent.Applet(BrightnessApplet) } }
            val applet = onOwner { wm.workspaces.flatMap { it.slots }.single { it.content == WorkspaceContent.Applet(BrightnessApplet) }.id }
            shortcut(Key.Escape)
            await("gallery overlay is closed") { nodes().none { it.clickLabel == "Place Brightness in the active workspace" } }
            clickDescription("Configure Brightness")
            await("Configure opens the actual Applets page") { nodes().any { "Applets" in it.text && it.selected } }
            shortcut(Key.Escape)
            await("applet focus returns after configuration overlay") { wm.focusedSlot == applet && nodes().none { "Applets" in it.text && it.selected } }
            shortcut(Key.F)
            expectSlotMode(applet, "Brightness", fullscreen = true)
            assertTrue(onOwner { hasText("Night light") }, "Actual Brightness FullView must remain visible in fullscreen")
            capture("14-applet-fullscreen")
            clickDescription("Configure Brightness")
            await("fullscreen Configure exits fullscreen and opens visible Applets controls") {
                wm.fullscreenSlot == null && topbarVisible() && nodes().any { "Applets" in it.text && it.selected }
            }
            capture("14b-fullscreen-applet-configure")
            shortcut(Key.Escape)
            await("configured applet regains focus") {
                wm.focusedSlot == applet && nodes().none { "Applets" in it.text && it.selected }
            }
            shortcut(Key.M)
            expectSlotMode(applet, "Brightness", fullscreen = false)
            capture("15-applet-maximized")
            shortcut(Key.F)
            expectSlotMode(applet, "Brightness", fullscreen = true)

            fun beginTopHandoff() {
                val grip = onOwner { grip("Brightness").boundsInWindow.center }
                onOwner { move(grip); button(true) }
                onOwner { move(grip + Offset(0f, 40f)) }
                Thread.sleep(20)
                onOwner { move(Offset(grip.x, 5f)) }
                await("fullscreen handle opens only the workspace drop sheet") { topbarVisible() && wm.fullscreenSlot == applet }
                Thread.sleep(350)
                assertTrue(onOwner { boundsNear(slotBounds(applet), outputRect()) }, "The temporary sheet must not restore TopBar inset")
            }
            beginTopHandoff()
            capture("16-fullscreen-workspace-sheet")
            onOwner { scene.cancelPointerInput(); button(false) }
            await("cancel clears the drag-opened fullscreen sheet") { !topbarVisible() && wm.fullscreenSlot == applet }
            beginTopHandoff()
            val target = onOwner { nodes().single { it.tag == "workspace-indicator-${secondWorkspace.value}" }.bounds.center }
            onOwner { move(target) }
            Thread.sleep(30)
            onOwner { button(false) }
            await("fullscreen drop moves the applet and closes the sheet") {
                wm.workspaceOf(applet) == secondWorkspace && wm.fullscreenSlot == applet &&
                    nodes().none { "Collapse workspaces" in it.descriptions }
            }
            shortcut(Key.Two)
            expectSlotMode(applet, "Brightness", fullscreen = true)
            shortcut(Key.F)
            clickDescription("Brightness actions")
            await("applet workspace menu reopens") { nodes().any { "Move to Workspace 1" in it.descriptions } }
            clickDescription("Move to Workspace 1")
            shortcut(Key.One)
            await("menu move returns the same applet id") { wm.workspaceOf(applet) == firstWorkspace && wm.activeWorkspaceId == firstWorkspace }
            clickDescription("Remove Brightness")
            await("applet Close does not close a stale native target") { wm.entry(applet) == null && windows.value.size == 2 }
            assertSame(mappedPresentation, onOwner { presentation(mapped) })
            assertSame(baselinePresentation, onOwner { presentation(baseline) })

            shortcut(Key.Two)
            val background = openLauncher()
            shortcut(Key.M)
            expectSlotMode(background, "Launcher", fullscreen = false)
            val backgroundOrder = onOwner { wm.activeSlots() }
            selectFixture("Slot Delayed Smoke")
            await("background launch has a real splash") { nodes().any { it.progress } && hasText("Slot Delayed Smoke") }
            shortcut(Key.One)
            await("foreground workspace focus is settled before background map") {
                wm.activeWorkspaceId == firstWorkspace && wm.focusedSlot != null && windows.value.any { it.isFocused }
            }
            val foregroundFocus = onOwner { wm.focusedSlot }
            val foregroundSeat = onOwner { backend.seat.state.value.keyboardFocusedSurfaceId }
            await("background real application maps without activation") { wm.entry(background)?.content is WorkspaceContent.Window && windows.value.size == 3 }
            val backgroundWindow = onOwner { (wm.entry(background)!!.content as WorkspaceContent.Window).windowId }
            assertEquals(firstWorkspace, onOwner { wm.activeWorkspaceId })
            assertEquals(foregroundFocus, onOwner { wm.focusedSlot })
            assertEquals(foregroundSeat, onOwner { backend.seat.state.value.keyboardFocusedSurfaceId })
            assertFalse(onOwner { placed(backgroundWindow) }, "Background inventory must not make its native subtree interactive")
            capture("17-background-map-keeps-foreground")
            shortcut(Key.Two)
            expectNativeMode(backgroundWindow, fullscreen = false, maximized = true)
            assertEquals(backgroundOrder, onOwner { wm.activeSlots() })
            assertEquals(background, onOwner { wm.maximizedSlot })
            val backgroundPresentation = onOwner { assertNotNull(presentation(backgroundWindow)) }
            capture("18-maximized-launch-replacement")
            shortcut(Key.One)
            await("workspace switch unplaces background native presentation") { !placed(backgroundWindow) }
            shortcut(Key.Two)
            expectNativeMode(backgroundWindow, fullscreen = false, maximized = true)
            assertSame(backgroundPresentation, onOwner { presentation(backgroundWindow) })
            shortcut(Key.M)
            expectNativeMode(backgroundWindow, fullscreen = false, maximized = false)
            shortcut(Key.One)
            await("final native workspace restored") { wm.activeWorkspaceId == firstWorkspace && placed(baseline) && placed(mapped) }
            capture("19-final-normal-native")
            Files.writeString(artifacts.resolve("summary.txt"), "Real KonsShell / wlroots native smoke completed.\n" + onOwner { diagnostic() })
        } catch (error: Throwable) {
            val runtime = host
            if (runtime != null && runtime.backend.failure == null && failure.get() == null) {
                runCatching { Files.writeString(artifacts.resolve("failure.txt"), runtime.onOwner { runtime.diagnostic() }) }
                runCatching { Files.write(artifacts.resolve("failure.png"), runtime.onOwner { runtime.png() }) }
            }
            throw error
        } finally {
            host?.let { runtime ->
                runCatching { runtime.onOwner { runtime.windows.value.forEach { it.requestClose() } } }
            }
            for (process in clients) {
                process.destroy()
                if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly()
            }
            val owned = ProcessHandle.current().descendants().use { stream -> stream.filter { it.pid() !in childrenBefore }.toList() }
            for (process in owned.asReversed()) process.destroy()
            host?.let { runtime ->
                // Dispose the shell while its owner event loop can still process cancellation continuations.
                runCatching {
                    runtime.onOwner {
                        runtime.composeHost.scene.setContent {}
                        runtime.requestFrame()
                    }
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                    while (runtime.onOwner { runtime.hasShellBindings() || runtime.scene.hasPendingDraw } &&
                        System.nanoTime() < deadline
                    ) Thread.sleep(10)
                }
            }
            host?.backend?.requestStop()
            owner.join(10000)
            if (owner.isAlive) error("Owned native smoke compositor did not stop")
            for (process in owned.asReversed()) if (process.isAlive) process.destroyForcibly()
        }
        failure.get()?.let { throw AssertionError("Real compositor failed", it) }
    }

    private fun backendWidth(host: NativeHost): Int = host.onOwner { host.backend.desktopBounds.width }
    private fun backendHeight(host: NativeHost): Int = host.onOwner { host.backend.desktopBounds.height }

    companion object {
        private fun nativeTime(): Int = (System.nanoTime() / 1_000_000L).toInt()

        private fun field(target: Any, name: String): Any? = target.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.get(target)

        private fun call(target: Any, name: String, vararg args: Any?): Any? {
            val method = target.javaClass.declaredMethods.firstOrNull { it.name == name && it.parameterCount == args.size }
                ?: target.javaClass.methods.single { it.name == name && it.parameterCount == args.size }
            method.isAccessible = true
            return try { method.invoke(target, *args) } catch (error: InvocationTargetException) { throw error.targetException }
        }
    }
}
