package uk.yurin.kons.shell

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.runtime.LocalWlroots
import uk.yurin.kons.runtime.runCompose
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.window.LocalWindows
import uk.yurin.kons.window.WindowId
import uk.yurin.kons.window.WindowSlot
import uk.yurin.wlroots.WlrootsBackend
import uk.yurin.wlroots.WlrootsToplevel
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import uk.yurin.kons.shell.applets.BuiltInApplets
import uk.yurin.kons.shell.launcher.Launcher
import uk.yurin.kons.shell.launcher.LauncherState
import uk.yurin.kons.shell.layout.Layout
import uk.yurin.kons.shell.layout.LayoutKind
import uk.yurin.kons.shell.layout.bspRects
import uk.yurin.kons.shell.layout.gridRects
import uk.yurin.kons.shell.layout.niriRects
import uk.yurin.kons.shell.workspace.WindowManagerState
import uk.yurin.kons.shell.workspace.WorkspaceArea
import uk.yurin.kons.inputmethod.LocalInputMethodPlatform

/** Native configure/ack/commit acceptance entry; optional external client only. */
class WindowSizingSmokeTest {
    private class Host(
        val backend: WlrootsBackend,
        val windows: StateFlow<List<WindowSlot>>,
        val wm: WindowManagerState,
        val placed: SnapshotStateList<WindowId>,
    )

    private fun toplevel(host: Host, id: WindowId): WlrootsToplevel =
        host.backend.toplevels.value.single { it.id.value == id.value }

    @Test
    fun realConfigureAckCommitAcrossLayoutsAndWorkspaces() {
        val executable = System.getenv("KONS_SIZING_CLIENT")
        assumeTrue(!executable.isNullOrBlank(), "KONS_SIZING_CLIENT is not set")
        val ready = CompletableFuture<Host>()
        val failure = AtomicReference<Throwable?>()
        val clients = mutableListOf<Process>()
        val logDir = Files.createTempDirectory("kons-window-measure-smoke")
        val owner = Thread({
            try {
                runCompose {
                    val backend = LocalWlroots.current
                    val backendState by backend.state.collectAsState()
                    val windows = LocalWindows.current
                    val wm = remember { WindowManagerState() }
                    val placed = remember { mutableStateListOf<WindowId>() }
                    val applets = remember { AppletHost(BuiltInApplets, null) }
                    val scope = rememberCoroutineScope()
                    val shellScope = remember(scope, wm, windows) {
                        TestShellScope(scope, wm, windowsProvider = { windows.value })
                    }
                    val slots by windows.collectAsState()
                    LaunchedEffect(slots) { wm.sync(slots.map { it.id }) }
                    SideEffect { ready.complete(Host(backend, windows, wm, placed)) }
                    CompositionLocalProvider(LocalShellScope provides shellScope) {
                        TestInputMethodEnvironment(backendState.desktopBounds.width, backendState.desktopBounds.height,
                            LocalInputMethodPlatform.current, scope) {
                            MaterialTheme {
                                WorkspaceArea(
                                    wm = wm,
                                    previewMenuWindow = null,
                                    launcher = Launcher,
                                    launcherState = LauncherState(),
                                    applets = applets,
                                    modifier = Modifier.fillMaxSize(),
                                    onPlacedWindows = {
                                        placed.clear()
                                        placed.addAll(it)
                                    },
                                )
                            }
                        }
                    }
                }
            } catch (error: Throwable) {
                failure.set(error)
                ready.completeExceptionally(error)
            }
        }, "kons-sizing-owner")
        owner.start()
        var host: Host? = null
        try {
            host = ready.get(30, TimeUnit.SECONDS)
            val runtime = host
            fun <T> onOwner(block: () -> T): T = runBlocking { withContext(runtime.backend.dispatcher) { block() } }
            fun await(label: String, condition: () -> Boolean) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
                while (true) {
                    failure.get()?.let { throw AssertionError("Native failure during $label", it) }
                    if (onOwner(condition)) return
                    check(System.nanoTime() < deadline) { "Timed out: $label" }
                    Thread.sleep(20)
                }
            }
            await("socket and output") {
                runtime.backend.socketName != null && runtime.backend.desktopBounds.width > 0
            }
            val socket = onOwner { runtime.backend.socketName!! }
            val output = onOwner { runtime.backend.desktopBounds }
            val normalWidth = output.width - 16
            val normalHeight = output.height - 16
            println("SMOKE output=$output normalWidth=$normalWidth normalHeight=$normalHeight socket=$socket")

            fun launch(name: String, minW: Int, minH: Int, maxW: Int = 0, maxH: Int = 0, delay: Int = 0) {
                val log = logDir.resolve("$name.log")
                val process = ProcessBuilder(executable, "$minW", "$minH", "$maxW", "$maxH", "640", "480", "$delay")
                    .apply { environment()["WAYLAND_DISPLAY"] = socket }
                    .redirectErrorStream(true).redirectOutput(log.toFile()).start()
                clients += process
            }
            fun contentSize(id: WindowId): IntSize =
                toplevel(runtime, id).state.value.contentGeometry.let { IntSize(it.width, it.height) }
            fun settled(): Boolean = runtime.windows.value.all { slot ->
                val state = toplevel(runtime, slot.id).state.value
                state.sentConfigureSerial == state.ackedConfigureSerial &&
                    state.ackedConfigureSerial == state.committedConfigureSerial
            }
            fun logStage(label: String) = onOwner {
                println("SMOKE $label layout=${runtime.wm.layout} active=${runtime.wm.activeWorkspaceId}")
                for (slot in runtime.windows.value) {
                    println("SMOKE id=${slot.id} placed=${slot.id in runtime.placed} size=${contentSize(slot.id)} state=${toplevel(runtime, slot.id).state.value}")
                }
            }

            launch("A", 320, 240, delay = 250)
            await("A map and placement") {
                runtime.windows.value.size == 1 && runtime.windows.value[0].id in runtime.placed && settled()
            }
            launch("B", (normalWidth * .7).toInt(), 120)
            await("B map") {
                runtime.windows.value.size == 2 && runtime.windows.value[1].id in runtime.placed && settled()
            }
            launch("C", 0, 0, 500, 350)
            await("C map") {
                runtime.windows.value.size == 3 && runtime.windows.value[2].id in runtime.placed && settled()
            }
            val ids = onOwner { runtime.windows.value.map { it.id } }
            logStage("MainSub")

            fun firstOffer(kind: LayoutKind, area: DpSize): DpRect = when (kind) {
                LayoutKind.Bsp -> bspRects(3, Layout.Bsp(), area, 8.dp).first()
                LayoutKind.Niri -> niriRects(3, Layout.Niri(), area, 8.dp).first()
                LayoutKind.Grid -> gridRects(3, area, 8.dp).first()
                else -> error("Unexpected smoke mode")
            }
            for (kind in listOf(LayoutKind.Bsp, LayoutKind.Niri, LayoutKind.Grid)) {
                val offer = firstOffer(kind, DpSize(normalWidth.dp, normalHeight.dp))
                val expected = IntSize(
                    (offer.right - offer.left).value.roundToInt(),
                    (offer.bottom - offer.top).value.roundToInt(),
                )
                onOwner { runtime.wm.selectLayout(kind) }
                await("$kind configure commit") {
                    runtime.wm.layout.kind == kind && settled() &&
                        contentSize(ids[0]) == expected
                }
                logStage(kind.name)
            }

            onOwner { runtime.wm.minimize(ids[1]) }
            await("minimized leaves the placed frame") { ids[1] !in runtime.placed }
            onOwner { runtime.wm.restore(ids[1]) }
            await("restore") { ids[1] in runtime.placed && settled() }

            val firstWorkspace = onOwner { runtime.wm.activeWorkspaceId }
            val secondWorkspace = onOwner { runtime.wm.workspaces.first { it.id != firstWorkspace }.id }
            onOwner {
                runtime.wm.activate(secondWorkspace)
                runtime.wm.selectLayout(LayoutKind.Niri)
            }
            await("inactive workspace unplaces every window") { runtime.placed.isEmpty() }
            onOwner { runtime.wm.moveSlotToWorkspace(requireNotNull(runtime.wm.slotId(ids[2])), secondWorkspace) }
            await("move to independent Niri workspace") { ids[2] in runtime.placed && settled() }

            onOwner { runtime.wm.activate(firstWorkspace) }
            await("restore independent Grid workspace") {
                runtime.wm.layout is Layout.Grid && ids[0] in runtime.placed && settled()
            }
            onOwner { runtime.wm.setMaximized(requireNotNull(runtime.wm.slotId(ids[0])), true) }
            await("maximize") {
                contentSize(ids[0]) == IntSize(normalWidth, normalHeight) && settled()
            }
            onOwner { runtime.wm.setFullscreen(requireNotNull(runtime.wm.slotId(ids[0])), true) }
            await("fullscreen") {
                contentSize(ids[0]) == IntSize(output.width, output.height) && settled()
            }
            logStage("Fullscreen")
            onOwner { runtime.wm.setFullscreen(requireNotNull(runtime.wm.slotId(ids[0])), false) }
            await("exit fullscreen") {
                contentSize(ids[0]).width != output.width && settled()
            }
            assertTrue(ids.all { id -> runtime.windows.value.any { it.id == id } })
            assertEquals(3, ids.size)
            logStage("Final stable presentations")
        } finally {
            for (client in clients) {
                client.destroy()
                if (!client.waitFor(3, TimeUnit.SECONDS)) client.destroyForcibly()
            }
            host?.backend?.requestStop()
            owner.join(10000)
            check(!owner.isAlive) { "Owned compositor did not stop" }
        }
        failure.get()?.let { throw AssertionError("Native runtime failed", it) }
    }
}
