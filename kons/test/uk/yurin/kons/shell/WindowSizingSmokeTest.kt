package uk.yurin.kons.shell

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.*
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import uk.yurin.kons.runtime.CompositorRuntime
import uk.yurin.kons.window.*
import kotlin.math.roundToInt
import kotlin.test.*

/** Temporary native/GPU acceptance entry; removed after the actual run. */
class WindowSizingSmokeTest {
    @Test fun realConfigureAckCommitAcrossLayoutsAndWorkspaces() {
        val executable = System.getenv("KONS_SIZING_CLIENT")
        assumeTrue(!executable.isNullOrBlank(), "KONS_SIZING_CLIENT is not set")
        val ready = CompletableFuture<Pair<CompositorRuntime, WindowManagerState>>()
        val failure = AtomicReference<Throwable?>()
        val clients = mutableListOf<Process>()
        val owner = Thread({
            var runtime: CompositorRuntime? = null
            try {
                val wm = WindowManagerState()
                runtime = CompositorRuntime {
                    val windows by LocalWindows.current.collectAsState()
                    LaunchedEffect(windows) { wm.sync(windows.map { it.id }) }
                    MaterialTheme { WorkspaceArea(wm, null, Modifier.fillMaxSize()) }
                }
                ready.complete(runtime to wm)
                runtime.run()
                runtime.backend.failure?.let { throw it }
            } catch (error: Throwable) {
                failure.set(error); ready.completeExceptionally(error)
            } finally { runtime?.close() }
        }, "kons-sizing-owner")
        owner.start()
        var runtime: CompositorRuntime? = null
        try {
            val pair = ready.get(30, TimeUnit.SECONDS)
            runtime = pair.first
            val rt = pair.first
            val wm = pair.second
            fun <T> onOwner(block: () -> T): T = runBlocking { withContext(rt.backend.dispatcher) { block() } }
            fun await(label: String, condition: () -> Boolean) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
                while (true) {
                    failure.get()?.let { throw AssertionError("Native failure during $label", it) }
                    if (onOwner(condition)) return
                    check(System.nanoTime() < deadline) { "Timed out: $label" }
                    Thread.sleep(20)
                }
            }
            await("socket and output") { rt.backend.socketName != null && rt.backend.desktopBounds.width > 0 }
            val socket = onOwner { rt.backend.socketName!! }
            val output = onOwner { rt.backend.desktopBounds }
            val normalWidth = output.width - 16
            val normalHeight = output.height - 16
            println("SMOKE output=$output normalWidth=$normalWidth normalHeight=$normalHeight socket=$socket")
            fun launch(name: String, minW: Int, minH: Int, maxW: Int = 0, maxH: Int = 0, delay: Int = 0) {
                val log = File("/tmp/kons-window-measure-smoke/$name.log")
                val process = ProcessBuilder(executable, "$minW", "$minH", "$maxW", "$maxH", "640", "480", "$delay")
                    .apply { environment()["WAYLAND_DISPLAY"] = socket }
                    .redirectErrorStream(true).redirectOutput(log).start()
                clients += process
            }
            fun native(id: WindowId): NativeWindow {
                val top = rt.backend.toplevels.value.single { it.id.value == id.value }
                return rt.registry.windowForSurface(top.surface)!!
            }
            fun settled(): Boolean = rt.registry.windowSlots.value.all { slot ->
                val n = native(slot.id)
                val p = n.presentation
                if (p?.isPlaced != true) true else {
                    val s = n.toplevel.state.value
                    s.contentGeometry.width == p.size.width && s.contentGeometry.height == p.size.height &&
                        s.sentConfigureSerial == s.ackedConfigureSerial && s.ackedConfigureSerial == s.committedConfigureSerial
                }
            }
            fun logStage(label: String) = onOwner {
                println("SMOKE $label layout=${wm.layout} active=${wm.activeWorkspaceId}")
                for (slot in rt.registry.windowSlots.value) {
                    val n = native(slot.id)
                    println("SMOKE id=${slot.id} placed=${n.presentation?.isPlaced} size=${n.presentation?.size} desired=${n.desiredSize} state=${n.toplevel.state.value}")
                }
            }
            launch("A",320,240,delay=250)
            await("A map and placement") { rt.registry.windowSlots.value.size == 1 && native(rt.registry.windowSlots.value[0].id).presentation?.isPlaced == true && settled() }
            launch("B",(normalWidth * .7).toInt(),120)
            await("B map") { rt.registry.windowSlots.value.size == 2 && native(rt.registry.windowSlots.value[1].id).presentation?.isPlaced == true && settled() }
            launch("C",0,0,500,350)
            await("C map") { rt.registry.windowSlots.value.size == 3 && native(rt.registry.windowSlots.value[2].id).presentation?.isPlaced == true && settled() }
            val ids = onOwner { rt.registry.windowSlots.value.map { it.id } }
            val originalPresentations = onOwner { ids.associateWith { native(it).presentation } }
            logStage("MainSub")
            for (kind in listOf(LayoutKind.Bsp, LayoutKind.Niri, LayoutKind.Grid, LayoutKind.Float)) {
                val area = DpSize(normalWidth.dp, normalHeight.dp)
                val offer = when (kind) {
                    LayoutKind.Bsp -> bspRects(3, Layout.Bsp(), area, 8.dp).first()
                    LayoutKind.Niri -> niriRects(3, Layout.Niri(), area, 8.dp).first()
                    LayoutKind.Grid -> gridRects(3, area, 8.dp).first()
                    LayoutKind.Float -> defaultFloatRect(0, area)
                    else -> error("Unexpected smoke mode")
                }
                val expected = IntSize((offer.right - offer.left).value.roundToInt(), (offer.bottom - offer.top).value.roundToInt())
                onOwner { wm.selectLayout(kind); rt.invalidate() }
                await("$kind configure commit") {
                    wm.layout.kind == kind && ids.all { native(it).presentation?.isPlaced == true } && settled() &&
                        native(ids[0]).presentation?.size == expected &&
                        (kind != LayoutKind.Float || native(ids[2]).presentation!!.size.width <= 500)
                }
                logStage(kind.name)
            }
            val beforeMove = onOwner { native(ids[1]).presentation!!.coordinates!!.localToWindow(androidx.compose.ui.geometry.Offset.Zero) }
            onOwner {
                val p = native(ids[1]).presentation!!
                val pos = p.coordinates!!.localToWindow(androidx.compose.ui.geometry.Offset.Zero)
                val rect = DpRect((pos.x - 8).dp, (pos.y - 8).dp, (pos.x - 8 + p.size.width).dp, (pos.y - 8 + p.size.height).dp)
                wm.beginFloatMove(ids[1], rect)
                wm.dragFloat(ids[1], 25.dp, 20.dp, DpSize(normalWidth.dp, normalHeight.dp))
                wm.endFloatMove(); rt.invalidate()
            }
            await("float move") {
                native(ids[1]).presentation!!.coordinates!!.localToWindow(androidx.compose.ui.geometry.Offset.Zero) ==
                    beforeMove + androidx.compose.ui.geometry.Offset(25f,20f) && settled()
            }
            logStage("Float move")
            onOwner { wm.minimize(ids[1]); rt.invalidate() }
            await("minimized clears configure") { native(ids[1]).presentation?.isPlaced == false && native(ids[1]).desiredSize == null }
            onOwner { wm.restore(ids[1]); rt.invalidate() }
            await("restore") { native(ids[1]).presentation?.isPlaced == true && settled() }
            val firstWorkspace = onOwner { wm.activeWorkspaceId }
            val secondWorkspace = onOwner { wm.workspaces.first { it.id != firstWorkspace }.id }
            onOwner { wm.activate(secondWorkspace); wm.selectLayout(LayoutKind.Niri); rt.invalidate() }
            await("inactive unplaced") { ids.all { native(it).presentation?.isPlaced == false && native(it).desiredSize == null } }
            onOwner { wm.moveToWorkspace(ids[2],secondWorkspace); rt.invalidate() }
            await("move to independent Niri workspace") { native(ids[2]).presentation?.isPlaced == true && settled() }
            onOwner { wm.activate(firstWorkspace); rt.invalidate() }
            await("restore independent Float workspace") { wm.layout is Layout.Float && native(ids[0]).presentation?.isPlaced == true && settled() }
            onOwner { wm.setMaximized(ids[0],true); rt.invalidate() }
            await("maximize") { native(ids[0]).presentation?.size == IntSize(normalWidth, normalHeight) && settled() }
            onOwner { wm.setFullscreen(ids[0],true); rt.invalidate() }
            await("fullscreen") { native(ids[0]).presentation?.size == IntSize(output.width,output.height) && settled() }
            logStage("Fullscreen")
            onOwner { wm.setFullscreen(ids[0],false); rt.invalidate() }
            await("exit fullscreen") { native(ids[0]).presentation?.size?.width != output.width && settled() }
            onOwner { for (id in ids) assertSame(originalPresentations[id],native(id).presentation) }
            logStage("Final stable presentations")
        } finally {
            for (client in clients) { client.destroy(); if (!client.waitFor(3,TimeUnit.SECONDS)) client.destroyForcibly() }
            runtime?.backend?.requestStop()
            owner.join(10000)
            check(!owner.isAlive) { "Owned compositor did not stop" }
        }
        failure.get()?.let { throw AssertionError("Native runtime failed",it) }
    }
}
