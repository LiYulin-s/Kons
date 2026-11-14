package uk.yurin.kons.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import java.lang.foreign.Arena
import java.lang.foreign.ValueLayout
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.jetbrains.skia.EncodedImageFormat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import uk.yurin.kons.capture.CaptureCursorMode
import uk.yurin.kons.capture.CaptureFrame
import uk.yurin.kons.capture.CaptureSelection
import uk.yurin.kons.capture.CaptureService
import uk.yurin.kons.capture.CaptureSource
import uk.yurin.kons.capture.CaptureTarget
import uk.yurin.kons.capture.LocalCaptureService
import uk.yurin.kons.runtime.LocalGraphics
import uk.yurin.kons.runtime.LocalWlroots
import uk.yurin.kons.runtime.runCompose
import uk.yurin.kons.window.LocalWindows
import uk.yurin.kons.window.WindowState
import uk.yurin.skiko.wlroots.WlrootsGraphics
import uk.yurin.wlroots.WlrootsBackend
import uk.yurin.wlroots.WlrootsOutput
import uk.yurin.wlroots.ffm.generated.WlrootsNative as C
import uk.yurin.wlroots.ffm.generated.wlr_output
import uk.yurin.wlroots.ffm.generated.wlr_output_state

/** Real EGL/native-surface tests. No bus mock, raster fallback, or fake capture source participates. */
@OptIn(InternalComposeUiApi::class)
class PortalCaptureNativeSmokeTest {
    @Test
    fun uprightGpuPixelsNativeSurfaceTreesAndCursorLifetimes() {
        assumeTrue(System.getenv("KONS_PORTAL_NATIVE_SMOKE") == "1")
        check(System.getenv("WLR_BACKENDS") in setOf("headless", "wayland")) { "Use the isolated native portal runner" }
        val repo = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("gradlew")) }
        val artifacts = Files.createTempDirectory(Files.createDirectories(repo.resolve("build/native-smoke/portals/capture")), "run-")
        val client = compilePortalClient(repo, artifacts)
        val visibleWindows = mutableStateOf(true)
        val authorizationOverlay = mutableStateOf(false)
        val windowOrigin = mutableStateOf(IntOffset(64, 64))
        val ready = CompletableFuture<CaptureNativeHost>()
        val failure = AtomicReference<Throwable?>()
        val owner = thread(name = "kons-capture-native-owner") {
            try {
                runCompose {
                    val backend = LocalWlroots.current
                    val graphics = assertNotNull(LocalGraphics.current)
                    val capture = LocalCaptureService.current
                    val scope = rememberCoroutineScope()
                    val windows by LocalWindows.current.collectAsState()
                    val outputs by backend.outputs.collectAsState()
                    val snapshots = outputs.map { it.state.collectAsState().value }
                    SideEffect { ready.complete(CaptureNativeHost(backend, graphics, capture, scope, failure)) }
                    Box(Modifier.fillMaxSize().drawBehind {
                        val desktop = backend.desktopBounds
                        for ((index, output) in snapshots.withIndex()) {
                            if (!output.isAlive || !output.enabled) continue
                            val bounds = output.bounds
                            val x = (bounds.left - desktop.left).toFloat()
                            val y = (bounds.top - desktop.top).toFloat()
                            val halfWidth = bounds.width / 2f
                            val halfHeight = bounds.height / 2f
                            drawRect(if (index == 0) Color.Red else Color.Cyan, Offset(x, y), Size(halfWidth, halfHeight))
                            drawRect(Color.Green, Offset(x + halfWidth, y), Size(halfWidth, halfHeight))
                            drawRect(Color.Blue, Offset(x, y + halfHeight), Size(halfWidth, halfHeight))
                            drawRect(Color.White, Offset(x + halfWidth, y + halfHeight), Size(halfWidth, halfHeight))
                        }
                    }) {
                        if (visibleWindows.value) {
                            for (window in windows) {
                                window(Modifier.offset(windowOrigin.value.x.dp, windowOrigin.value.y.dp).size(160.dp, 96.dp), WindowState.Default)
                            }
                        }
                        if (authorizationOverlay.value) Box(Modifier.fillMaxSize().background(Color.Magenta).pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) awaitPointerEvent(PointerEventPass.Main).changes.forEach { it.consume() }
                            }
                        })
                    }
                }
            } catch (error: Throwable) {
                failure.compareAndSet(null, error)
                ready.completeExceptionally(error)
            }
        }
        var host: CaptureNativeHost? = null
        var input: NativePortalDevices? = null
        val processes = ArrayList<PortalProcess>()
        val targets = ArrayList<CaptureTarget>()
        try {
            val native = ready.get(30, TimeUnit.SECONDS).also { host = it }
            native.await("native output inventory") { capture.inventory.value.sources.any { it.source is CaptureSource.Monitor } }
            val outputs = native.onOwner { backend.outputs.value.toList() }
            assertTrue(outputs.isNotEmpty())
            val monitorTargets = native.onOwner {
                outputs.map { output ->
                    capture.createTarget(scope, CaptureSelection.Source(CaptureSource.Monitor(output.id))).also(targets::add)
                }
            }
            for ((index, target) in monitorTargets.withIndex()) {
                val first = native.pixels(target, true, artifacts.resolve("monitor-$index.png"))
                first.assertQuadrants(if (index == 0) RED else CYAN)
                val second = native.pixels(target)
                assertEquals(first.allocationGeneration, second.allocationGeneration, "Static target must reuse its GPU allocation")
                assertEquals(first.contentGeneration, second.contentGeneration, "Static pixels should retain their content generation")
            }
            var cancelledCallbacks = 0
            native.onOwner {
                val queued = monitorTargets.first().requestFrame(true) { cancelledCallbacks++ }
                queued.close()
            }
            native.pixels(monitorTargets.first(), true)
            assertEquals(0, native.onOwner { cancelledCallbacks }, "Cancelled queued capture must not execute a late callback")
            val firstOutput = outputs.first()
            // The same authoritative output transform is used by presentation and capture.
            for (transform in 0..7) {
                native.onOwner { configure(firstOutput, transform, if (transform % 2 == 0) 1f else 2f) }
                val captured = native.pixels(monitorTargets.first(), true, artifacts.resolve("monitor-transform-$transform.png"))
                captured.assertQuadrants(RED)
                assertEquals(native.onOwner { firstOutput.state.value.bounds.let { IntSize(it.width, it.height) } }, captured.size)
            }
            native.onOwner { configure(firstOutput, 0, 1f) }
            val monitor = native.pixels(monitorTargets.first(), true)
            val bounds = native.onOwner { firstOutput.state.value.bounds }
            val area = IntRect(bounds.left + 8, bounds.top + 8, bounds.left + 40, bounds.top + 32)
            val areaTarget = native.onOwner { capture.createTarget(scope, CaptureSelection.Area(area)).also(targets::add) }
            assertTrue(native.pixels(areaTarget).pixels.all { it == RED })
            val desktop = native.onOwner { capture.createTarget(scope, CaptureSelection.Desktop).also(targets::add) }
            val whole = native.pixels(desktop, true, artifacts.resolve("desktop.png"))
            for ((index, output) in outputs.withIndex()) {
                val box = native.onOwner { output.state.value.bounds }
                val desktopBounds = native.onOwner { capture.inventory.value.desktopBounds }
                assertEquals(if (index == 0) RED else CYAN,
                    whole.color(box.left - desktopBounds.left + 8, box.top - desktopBounds.top + 8))
            }
            // UI removal must pass through a new normal recording, never a synchronous re-entry.
            native.onOwner { authorizationOverlay.value = true }
            assertEquals(MAGENTA, native.pixels(areaTarget, true).color(2, 2))
            native.onOwner { authorizationOverlay.value = false }
            assertEquals(RED, native.pixels(areaTarget, true, artifacts.resolve("post-dialog-barrier.png")).color(2, 2))
            assertEquals(monitor.size, native.pixels(monitorTargets.first()).size)

            input = native.onOwner { NativePortalDevices(backend) }
            val environment = HashMap(System.getenv()).apply {
                put("WAYLAND_DISPLAY", assertNotNull(native.backend.socketName)); remove("DISPLAY")
                remove("XDG_ACTIVATION_TOKEN"); remove("DESKTOP_STARTUP_ID")
            }
            val a = PortalProcess(listOf(client.toString(), "uk.yurin.kons.CaptureA"), environment, artifacts.resolve("window-a.log"))
                .also(processes::add)
            a.awaitLine { it == "READY uk.yurin.kons.CaptureA" }
            a.command("pattern")
            a.command("subsurface on")
            a.awaitLine { it == "SUBSURFACE -24 24 48 32" }
            a.command("popup on")
            val popup = a.awaitLine { it.startsWith("POPUP ") }.split(' ').drop(1).map(String::toInt)
            native.await("native window surface-tree source") {
                capture.inventory.value.sources.any { it.appId == "uk.yurin.kons.CaptureA" && it.logicalBounds.left == -24 && it.size.width > 160 }
            }
            val sourceA = native.onOwner { assertNotNull(capture.inventory.value.sources.single { it.appId == "uk.yurin.kons.CaptureA" }.source) }
            val windowA = native.onOwner { capture.createTarget(scope, CaptureSelection.Source(sourceA)).also(targets::add) }
            val tree = native.pixels(windowA, false, artifacts.resolve("window-tree.png"))
            tree.assertWindowPattern()
            assertEquals(YELLOW, tree.color(-12 - tree.bounds.left, 40 - tree.bounds.top), "Subsurface outside client geometry must be captured")
            assertEquals(MAGENTA, tree.color(popup[0] + popup[2] / 2 - tree.bounds.left, popup[1] + popup[3] / 2 - tree.bounds.top),
                "Popup pixels must be captured, not a desktop crop")
            val b = PortalProcess(listOf(client.toString(), "uk.yurin.kons.CaptureB"), environment, artifacts.resolve("window-b.log"))
                .also(processes::add)
            b.awaitLine { it == "READY uk.yurin.kons.CaptureB" }
            b.command("color ff00ffff")
            native.await("occluding native window") { capture.inventory.value.sources.any { it.appId == "uk.yurin.kons.CaptureB" } }
            assertEquals(CYAN, native.pixels(monitorTargets.first(), true, artifacts.resolve("occluded-desktop.png")).color(144, 112))
            native.pixels(windowA, false, artifacts.resolve("occluded-window-source.png")).assertWindowPattern()
            val sourceB = native.onOwner { assertNotNull(capture.inventory.value.sources.single { it.appId == "uk.yurin.kons.CaptureB" }.source) }
            val windowB = native.onOwner { capture.createTarget(scope, CaptureSelection.Source(sourceB)).also(targets::add) }
            native.pixels(windowB)
            b.command("unmap")
            native.await("source unmap closes its owned target") { windowB.state.value.closed }
            assertTrue(native.onOwner { windowB.state.value.failure != null })

            val device = assertNotNull(input)
            native.onOwner { device.move(Offset(104f, 136f)) }
            a.command("sync")
            a.awaitLine { it.startsWith("INPUT ") }
            val baselineLocks = native.onOwner { outputs.map { wlr_output.software_cursor_locks(it.handle) } }
            val embeddedMonitor = native.onOwner {
                capture.createTarget(scope, CaptureSelection.Source(CaptureSource.Monitor(firstOutput.id)), CaptureCursorMode.Embedded).also(targets::add)
            }
            val embeddedWindow = native.onOwner { capture.createTarget(scope, CaptureSelection.Source(sourceA), CaptureCursorMode.Embedded).also(targets::add) }
            native.onOwner {
                for ((index, output) in outputs.withIndex()) assertEquals(baselineLocks[index] + 1, wlr_output.software_cursor_locks(output.handle))
            }
            a.command("cursor red")
            a.awaitLine { it == "CURSOR red" }
            val hidden = native.pixels(monitorTargets.first())
            val embedded = native.pixels(embeddedMonitor, false, artifacts.resolve("embedded-monitor-red.png"))
            assertEquals(RED, embedded.color(102, 135))
            assertEquals(BLUE, hidden.color(102, 135), "Hidden source must not contain the ordinary cursor")
            val embeddedTree = native.pixels(embeddedWindow, false, artifacts.resolve("embedded-window-red.png"))
            assertEquals(RED, embeddedTree.color(102 - 64 - embeddedTree.bounds.left, 135 - 64 - embeddedTree.bounds.top))
            for (transform in 0..7) {
                native.onOwner {
                    configure(firstOutput, transform, 2f)
                    device.move(Offset(104f, 136f))
                }
                a.command("cursor red")
                a.awaitLine { it == "CURSOR red" }
                val cursorFrame = native.pixels(embeddedMonitor, true, artifacts.resolve("cursor-transform-$transform.png"))
                assertEquals(RED, cursorFrame.color(102, 135), "Cursor hotspot/orientation must normalize exactly once")
                assertEquals(BLUE, cursorFrame.color(100, 135), "Cursor must not grow after output scale normalization")
                val windowCursorFrame = native.pixels(embeddedWindow)
                assertEquals(RED, windowCursorFrame.color(38 - windowCursorFrame.bounds.left, 71 - windowCursorFrame.bounds.top))
            }
            if (outputs.size > 1) {
                val edge = native.onOwner {
                    configure(firstOutput, 1, 2f)
                    firstOutput.state.value.bounds.right.also { windowOrigin.value = IntOffset(it - 80, 64) }
                }
                native.pixels(desktop, true)
                native.onOwner { device.move(Offset(edge - 1f, 136f)) }
                a.command("cursor red")
                a.awaitLine { it == "CURSOR red" }
                val neighbor = outputs[1]
                val neighborBounds = native.onOwner { neighbor.state.value.bounds }
                assertEquals(edge, neighborBounds.left, "Private outputs must be adjacent for boundary verification")
                val neighborTarget = native.onOwner {
                    capture.createTarget(scope, CaptureSelection.Source(CaptureSource.Monitor(neighbor.id)), CaptureCursorMode.Embedded).also(targets::add)
                }
                assertEquals(RED, native.pixels(embeddedMonitor, false, artifacts.resolve("cursor-boundary-left.png")).color(
                    edge - native.onOwner { firstOutput.state.value.bounds.left } - 2, 135))
                assertEquals(RED, native.pixels(neighborTarget, false, artifacts.resolve("cursor-boundary-right.png")).color(2, 135 - neighborBounds.top))
                val boundaryTree = native.pixels(embeddedWindow, false, artifacts.resolve("cursor-boundary-window.png"))
                assertEquals(RED, boundaryTree.color(78 - boundaryTree.bounds.left, 71 - boundaryTree.bounds.top))
                assertEquals(RED, boundaryTree.color(82 - boundaryTree.bounds.left, 71 - boundaryTree.bounds.top),
                    "Window capture must composite both differently transformed output cursor fragments")
                native.onOwner { neighborTarget.close() }
            }
            native.onOwner {
                configure(firstOutput, 0, 1f)
                windowOrigin.value = IntOffset(64, 64)
            }
            native.pixels(desktop, true)
            native.onOwner { device.move(Offset(104f, 136f)) }
            a.command("cursor green")
            a.awaitLine { it == "CURSOR green" }
            val changed = native.pixels(embeddedMonitor, false, artifacts.resolve("embedded-monitor-green.png"))
            assertEquals(GREEN, changed.color(102, 135), "Cursor image-only changes must invalidate cached capture content")
            assertTrue(changed.contentGeneration > embedded.contentGeneration)
            a.command("cursor hidden")
            a.awaitLine { it == "CURSOR hidden" }
            val noCursor = native.pixels(embeddedMonitor, false, artifacts.resolve("embedded-monitor-hidden.png"))
            assertEquals(native.pixels(monitorTargets.first()).color(102, 135), noCursor.color(102, 135), "Client NULL cursor must stay hidden")
            b.command("map")
            native.await("remapped cursor-owner window") { capture.inventory.value.sources.any { it.appId == "uk.yurin.kons.CaptureB" } }
            native.onOwner { device.move(Offset(32f, 32f)) }
            assertEquals(CYAN, native.pixels(desktop, true).color(104, 136), "The remapped upper sibling must be visibly placed before its input is tested")
            native.onOwner { device.move(Offset(104f, 136f)) }
            b.command("sync")
            b.command("cursor red")
            b.awaitLine { it == "CURSOR red" }
            assertEquals(RED, native.pixels(embeddedMonitor).color(102, 135))
            val otherOwner = native.pixels(embeddedWindow, false, artifacts.resolve("window-cursor-owned-by-other-client.png"))
            assertEquals(BLUE, otherOwner.color(38 - otherOwner.bounds.left, 71 - otherOwner.bounds.top),
                "A window source must not acquire another client's cursor merely from desktop position")
            fun buttons(log: String) = Files.readAllLines(artifacts.resolve("$log.log.stdout")).filter { it.startsWith("BUTTON ") }
            native.onOwner { device.button(true); device.button(false) }
            b.command("sync")
            assertEquals(listOf("BUTTON 272 1", "BUTTON 272 0"), buttons("window-b"))
            assertTrue(buttons("window-a").isEmpty(), "The lower native sibling must not receive the upper sibling's pair")
            b.command("cursor hidden")
            b.awaitLine { it == "CURSOR hidden" }
            b.command("input-hole on")
            native.onOwner { device.move(Offset(32f, 32f)) }
            native.pixels(desktop, true)
            native.onOwner { device.move(Offset(104f, 136f)) }
            a.command("sync")
            a.command("cursor green")
            a.awaitLine { it == "CURSOR green" }
            assertEquals(GREEN, native.pixels(embeddedWindow).color(38 - otherOwner.bounds.left, 71 - otherOwner.bounds.top),
                "An upper native input-region hole must let the lower sibling own the real pointer")
            native.onOwner { device.button(true); device.button(false) }
            a.command("sync")
            assertEquals(listOf("BUTTON 272 1", "BUTTON 272 0"), buttons("window-a"))
            native.onOwner { authorizationOverlay.value = true; device.move(Offset(32f, 32f)) }
            native.pixels(desktop, true)
            native.onOwner { device.move(Offset(104f, 136f)) }
            val consumedByCompose = native.pixels(embeddedWindow)
            assertEquals(BLUE, consumedByCompose.color(38 - consumedByCompose.bounds.left, 71 - consumedByCompose.bounds.top),
                "An upper Compose consumer must retain input priority over native siblings")
            native.onOwner { device.button(true); device.button(false) }
            a.command("sync"); b.command("sync")
            assertEquals(2, buttons("window-a").size)
            assertEquals(2, buttons("window-b").size)
            native.onOwner { authorizationOverlay.value = false }
            b.command("input-hole off")
            b.command("unmap")
            native.onOwner { device.move(Offset(32f, 32f)) }
            native.pixels(desktop, true)
            native.onOwner { device.move(Offset(104f, 136f)) }
            a.command("sync")
            a.command("cursor hidden")
            a.awaitLine { it == "CURSOR hidden" }
            native.onOwner {
                embeddedMonitor.close()
                assertEquals(baselineLocks[0] + 1, wlr_output.software_cursor_locks(firstOutput.handle), "Other embedded source retains the shared native lock")
                embeddedWindow.close()
                for ((index, output) in outputs.withIndex()) assertEquals(baselineLocks[index], wlr_output.software_cursor_locks(output.handle))
            }

            // Off-workspace clients have no WindowSlot presentation. Only capture may advance them.
            native.onOwner { visibleWindows.value = false }
            native.pixels(desktop, true)
            a.command("animate on")
            a.command("frames")
            var frames = a.awaitLine { it.startsWith("FRAMES ") }.removePrefix("FRAMES ").toLong()
            repeat(6) {
                native.pixels(windowA, false, if (it == 5) artifacts.resolve("off-workspace-animation.png") else null)
                a.command("frames")
                val advanced = a.awaitLine { it.startsWith("FRAMES ") }.removePrefix("FRAMES ").toLong()
                assertEquals(frames + 1, advanced, "Each successful capture batch sends one frame_done despite normal multi-output presentation")
                frames = advanced
            }
            a.command("animate off")
            val ownedScope = CoroutineScope(native.scope.coroutineContext + Job(native.scope.coroutineContext[Job]))
            val scopeTarget = native.onOwner { capture.createTarget(ownedScope, CaptureSelection.Source(sourceA)) }
            ownedScope.cancel()
            native.await("scope cancellation closes GPU target") { scopeTarget.state.value.closed }

            if (System.getenv("WLR_BACKENDS") == "headless") {
                val survivingWindow = native.onOwner {
                    capture.createTarget(scope, CaptureSelection.Source(sourceA), CaptureCursorMode.Embedded).also(targets::add)
                }
                native.pixels(survivingWindow)
                // Only this compositor's headless outputs are destroyed, never a host output.
                native.onOwner { for (output in backend.outputs.value.toList()) C.wlr_output_destroy(output.handle) }
                native.await("empty desktop and closed monitor sources") {
                    backend.outputs.value.isEmpty() && capture.inventory.value.desktopBounds.size == IntSize.Zero && monitorTargets.all { it.state.value.closed }
                }
                native.pixels(survivingWindow, false, artifacts.resolve("window-without-desktop.png")).assertWindowPattern()
                assertFalse(native.onOwner { survivingWindow.state.value.closed }, "Window demand must run with no output-ready list, desktop bounds or Picture")
                native.onOwner { survivingWindow.close() }
            }
            a.command("unmap")
            native.await("window source close") { windowA.state.value.closed }
            Files.writeString(artifacts.resolve("capture-checks.txt"),
                "PASS monitor/desktop/area actual RGB pixels\nPASS all eight output transforms and scale\nPASS target allocation/content reuse\n" +
                    "PASS post-dialog normal recording barrier\nPASS native window tree, subsurface, popup and occlusion\n" +
                    "PASS Hidden/Embedded cursor image changes and NULL hide\nPASS software cursor lock refcounts\n" +
                    "PASS off-workspace frame_done and scope/source close\n" +
                    if (System.getenv("WLR_BACKENDS") == "headless") "PASS window-only capture without outputs/desktop/Picture\n" else "NOT RUN no-output branch (headless required)\n")
        } catch (error: Throwable) {
            Files.writeString(artifacts.resolve("capture-failure.txt"), error.stackTraceToString())
            throw error
        } finally {
            var cleanupFailure: Throwable? = null
            fun clean(action: () -> Unit) {
                try { action() } catch (error: Throwable) {
                    val previous = cleanupFailure
                    if (previous == null) cleanupFailure = error else previous.addSuppressed(error)
                }
            }
            processes.asReversed().forEach { process -> clean { process.close() } }
            host?.let { native ->
                clean {
                    native.onOwner {
                        targets.forEach { target -> clean { target.close() } }
                        clean { input?.close() }
                    }
                }
                native.backend.requestStop()
            }
            clean { owner.join(15_000); check(!owner.isAlive) { "Owned capture compositor did not stop" } }
            cleanupFailure?.let { throw it }
        }
        failure.get()?.let { throw AssertionError("Native capture compositor failed", it) }
    }

    private fun configure(output: WlrootsOutput, transform: Int, scale: Float) {
        Arena.ofConfined().use { arena ->
            val state = wlr_output_state.allocate(arena)
            C.wlr_output_state_init(state)
            try {
                C.wlr_output_state_set_transform(state, transform)
                C.wlr_output_state_set_scale(state, scale)
                check(C.wlr_output_commit_state(output.handle, state)) { "Native output rejected transform=$transform scale=$scale" }
            } finally { C.wlr_output_state_finish(state) }
        }
    }
}

private class CaptureNativeHost(
    val backend: WlrootsBackend,
    val graphics: WlrootsGraphics,
    val capture: CaptureService,
    val scope: CoroutineScope,
    private val failure: AtomicReference<Throwable?>,
) {
    fun <T> onOwner(action: CaptureNativeHost.() -> T): T {
        val result = CompletableFuture<T>()
        backend.dispatcher.dispatch(EmptyCoroutineContext, Runnable {
            try { result.complete(action()) } catch (error: Throwable) { result.completeExceptionally(error) }
        })
        return result.get(30, TimeUnit.SECONDS)
    }

    fun await(label: String, condition: CaptureNativeHost.() -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (!onOwner(condition)) {
            failure.get()?.let { throw AssertionError("Compositor failed during $label", it) }
            check(System.nanoTime() < deadline) { "Timed out: $label" }
            Thread.sleep(10)
        }
    }

    fun pixels(target: CaptureTarget, barrier: Boolean = false, path: Path? = null): CapturePixels {
        val result = CompletableFuture<CapturePixels>()
        onOwner {
            target.requestFrame(barrier) { outcome ->
                try {
                    val frame = outcome.getOrThrow()
                    check(frame.isCurrent())
                    val stride = frame.size.width * 4 + 16 // Exercise caller-owned padded rows, not a tight Bitmap.
                    val pixels = IntArray(frame.size.width * frame.size.height)
                    Arena.ofConfined().use { arena ->
                        val destination = arena.allocate(stride.toLong() * frame.size.height, 8)
                        assertTrue(frame.readPixelsInto(destination, stride))
                        for (y in 0 until frame.size.height) for (x in 0 until frame.size.width) {
                            pixels[y * frame.size.width + x] = destination.get(ValueLayout.JAVA_INT_UNALIGNED, y.toLong() * stride + x * 4L)
                        }
                    }
                    if (path != null) {
                        assertNotNull(frame.snapshotImage()).use { image ->
                            assertNotNull(image.peekPixels(), "One-shot snapshots must own CPU pixels").use { pixmap ->
                                val x = frame.size.width / 2
                                val y = frame.size.height / 2
                                assertEquals(pixels[y * frame.size.width + x], pixmap.getColor(x, y))
                            }
                            assertNotNull(image.encodeToData(EncodedImageFormat.PNG)).use { data -> Files.write(path, data.bytes) }
                        }
                    }
                    result.complete(CapturePixels(frame, pixels))
                } catch (error: Throwable) { result.completeExceptionally(error) }
            }
        }
        return result.get(30, TimeUnit.SECONDS)
    }
}

private class CapturePixels(frame: CaptureFrame, val pixels: IntArray) {
    val size = frame.size
    val bounds = frame.logicalBounds
    val allocationGeneration = frame.allocationGeneration
    val contentGeneration = frame.contentGeneration
    fun color(x: Int, y: Int): Int = pixels[y * size.width + x]
    fun assertQuadrants(topLeft: Int) {
        assertEquals(topLeft, color(8, 8))
        assertEquals(GREEN, color(size.width - 9, 8))
        assertEquals(BLUE, color(8, size.height - 9))
        assertEquals(WHITE, color(size.width - 9, size.height - 9))
    }
    fun assertWindowPattern() {
        assertEquals(RED, color(40 - bounds.left, 20 - bounds.top))
        assertEquals(GREEN, color(120 - bounds.left, 20 - bounds.top))
        assertEquals(BLUE, color(40 - bounds.left, 72 - bounds.top))
        assertEquals(WHITE, color(120 - bounds.left, 72 - bounds.top))
    }
}

private const val RED = -0x10000
private const val GREEN = -0xff0100
private const val BLUE = -0xffff01
private const val WHITE = -0x1
private const val CYAN = -0xff0001
private const val YELLOW = -0x100
private const val MAGENTA = -0xff01
