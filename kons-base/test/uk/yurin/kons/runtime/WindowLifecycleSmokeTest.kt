package uk.yurin.kons.runtime

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import uk.yurin.kons.window.LocalWindows
import uk.yurin.kons.window.WindowConfiguration
import uk.yurin.kons.window.WindowState
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Native lifecycle acceptance: an unplaced presentation must drop a pending
 * configure instead of sending it, and a later placement must send a fresh one.
 * The owned runtime may use its own internals here; shell tests must not.
 */
class WindowLifecycleSmokeTest {
    @Test
    fun unplacingDropsPendingConfigureAndRestoringSendsANewOne() {
        val executable = System.getenv("KONS_SIZING_CLIENT")
        assumeTrue(!executable.isNullOrBlank(), "KONS_SIZING_CLIENT is not set")
        val ready = CompletableFuture<CompositorRuntime>()
        val failure = AtomicReference<Throwable?>()
        var client: Process? = null
        val logDir = Files.createTempDirectory("kons-window-lifecycle-smoke")
        val size = mutableStateOf(IntSize(640, 480))
        val visible = mutableStateOf(true)
        val owner = Thread({
            var runtime: CompositorRuntime? = null
            try {
                runtime = CompositorRuntime {
                    val slots by LocalWindows.current.collectAsState()
                    Box(Modifier.fillMaxSize()) {
                        if (visible.value) {
                            slots.forEach { slot ->
                                slot(
                                    Modifier.size(size.value.width.dp, size.value.height.dp),
                                    WindowState.Default,
                                    null,
                                )
                            }
                        }
                    }
                }
                ready.complete(runtime)
                runtime.run()
            } catch (error: Throwable) {
                failure.set(error)
                ready.completeExceptionally(error)
            } finally {
                runtime?.close()
            }
        }, "kons-lifecycle-owner")
        owner.start()
        var runtime: CompositorRuntime? = null
        try {
            runtime = ready.get(30, TimeUnit.SECONDS)
            val rt = runtime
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
            val log = logDir.resolve("client.log")
            client = ProcessBuilder(executable, "320", "240", "0", "0", "640", "480", "0")
                .apply { environment()["WAYLAND_DISPLAY"] = socket }
                .redirectErrorStream(true).redirectOutput(log.toFile()).start()

            fun settled(): Boolean {
                val top = rt.backend.toplevels.value.singleOrNull() ?: return false
                val state = top.state.value
                return state.sentConfigureSerial == state.ackedConfigureSerial &&
                    state.ackedConfigureSerial == state.committedConfigureSerial
            }
            await("client maps and commits") {
                val native = rt.registry.windowSlots.value.singleOrNull()?.let { slot ->
                    rt.backend.toplevels.value.singleOrNull()?.let { rt.registry.windowForSurface(it.surface) }
                }
                native?.presentation?.isPlaced == true && settled() &&
                    native.toplevel.state.value.contentGeometry.let { it.width == 640 && it.height == 480 }
            }

            onOwner {
                val top = rt.backend.toplevels.value.single()
                val native = requireNotNull(rt.registry.windowForSurface(top.surface))
                val presentation = requireNotNull(native.presentation)
                val before = top.state.value.sentConfigureSerial
                // Queue a different configure, then unplace before the flush: nothing may be sent.
                rt.updatePresentation(native, presentation, IntSize(500, 400), WindowConfiguration.Default)
                rt.unplacePresentation(native, presentation)
                rt.flushConfigurations()
                assertEquals(before, top.state.value.sentConfigureSerial, "an unplaced window must not receive a pending configure")
            }

            onOwner { visible.value = false }
            await("hidden window is unplaced") { !visible.value || rt.registry.windowSlots.value.all { rt.registry.windowForSurface(rt.backend.toplevels.value.single().surface)?.presentation?.isPlaced == false } }

            onOwner {
                size.value = IntSize(420, 320)
                visible.value = true
            }
            await("restored window commits the new size") {
                val top = rt.backend.toplevels.value.single()
                val native = requireNotNull(rt.registry.windowForSurface(top.surface))
                native.presentation?.isPlaced == true && settled() &&
                    top.state.value.contentGeometry.let { it.width == 420 && it.height == 320 }
            }
            assertTrue(rt.backend.toplevels.value.single().state.value.isMapped)
        } finally {
            client?.let {
                it.destroy()
                if (!it.waitFor(3, TimeUnit.SECONDS)) it.destroyForcibly()
            }
            runtime?.backend?.requestStop()
            owner.join(10000)
            check(!owner.isAlive) { "Owned compositor did not stop" }
        }
        failure.get()?.let { throw AssertionError("Native runtime failed", it) }
    }
}
