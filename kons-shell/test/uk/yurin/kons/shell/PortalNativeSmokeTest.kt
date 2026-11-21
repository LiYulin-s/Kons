package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.reflect.InvocationTargetException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import uk.yurin.kons.portal.backend.PortalBackendState
import uk.yurin.kons.runtime.ComposeSceneHost
import uk.yurin.kons.runtime.LocalGraphics
import uk.yurin.kons.runtime.LocalWlroots
import uk.yurin.kons.runtime.captureDesktop
import uk.yurin.kons.runtime.encodePng
import uk.yurin.kons.runtime.runCompose
import uk.yurin.kons.shell.preview.ShellPreview
import uk.yurin.kons.shell.runtime.ShellSession
import uk.yurin.kons.shell.runtime.rememberShellSession
import uk.yurin.kons.window.WindowId
import uk.yurin.skiko.wlroots.WlrootsGraphics
import uk.yurin.wlroots.WlrootsBackend
import uk.yurin.wlroots.ffm.generated.WlrootsNative as C
import uk.yurin.wlroots.ffm.generated.*

/** Explicitly opted-in real EGL/Wayland/input/D-Bus scenario; regular suites record a skip. */
class PortalNativeSmokeTest {
    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    @Test
    fun authorizationWaitsForInputAndUsesRealForeignParentsAndActivation() {
        assumeTrue(System.getenv("KONS_PORTAL_NATIVE_SMOKE") == "1")
        check(System.getenv("WLR_BACKENDS") in setOf("headless", "wayland")) { "Select an isolated headless or nested Wayland backend" }
        val repo = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("gradlew")) }
        val artifacts = Files.createDirectories(repo.resolve("build/native-smoke/portals"))
        val executable = compilePortalClient(repo, artifacts)
        val ready = CompletableFuture<NativePortalHost>()
        val failure = AtomicReference<Throwable?>()
        val draws = AtomicLong()
        val owner = thread(name = "kons-portal-native-owner") {
            try {
                runCompose {
                    val backend = LocalWlroots.current
                    val graphics = assertNotNull(LocalGraphics.current)
                    val session = rememberShellSession()
                    SideEffect { ready.complete(NativePortalHost(backend, graphics, session, draws, failure)) }
                    Box(Modifier.fillMaxSize().drawWithContent { drawContent(); draws.incrementAndGet() }) {
                        KonsShell(ShellPreview.None, session)
                    }
                }
            } catch (error: Throwable) {
                failure.compareAndSet(null, error)
                ready.completeExceptionally(error)
            }
        }
        var host: NativePortalHost? = null
        var devices: NativePortalDevices? = null
        val processes = ArrayList<PortalProcess>()
        var activationObservation: AutoCloseable? = null
        try {
            val native = ready.get(30, TimeUnit.SECONDS)
            host = native
            native.await("backend exports and idle input") {
                session.portal.backend.state.value == PortalBackendState.Running && session.portal.platform.canPresentPortalModal.value
            }
            devices = native.onOwner { NativePortalDevices(backend) }
            val input = devices
            val environment = HashMap(System.getenv()).apply {
                put("WAYLAND_DISPLAY", assertNotNull(native.backend.socketName))
                remove("DISPLAY")
                remove("XDG_ACTIVATION_TOKEN")
                remove("DESKTOP_STARTUP_ID")
            }
            val a = PortalProcess(listOf(executable.toString(), "uk.yurin.kons.PortalSmokeA"), environment, artifacts.resolve("client-a.log"))
                .also(processes::add)
            var foreignHandle = a.awaitLine { it.startsWith("HANDLE ") }.removePrefix("HANDLE ")
            a.awaitLine { it.startsWith("READY ") }
            val b = PortalProcess(listOf(executable.toString(), "uk.yurin.kons.PortalSmokeB"), environment, artifacts.resolve("client-b.log"))
                .also(processes::add)
            b.awaitLine { it.startsWith("READY ") }
            native.await("two real mapped clients") { session.windows.size == 2 }
            val aId = native.onOwner { session.windows.single { it.appId == "uk.yurin.kons.PortalSmokeA" }.id }
            val bId = native.onOwner { session.windows.single { it.appId == "uk.yurin.kons.PortalSmokeB" }.id }
            native.onOwner {
                assertEquals(aId, session.portal.platform.resolveParent("wayland:$foreignHandle"))
                assertNull(session.portal.platform.resolveParent("wayland:missing"))
                assertNull(session.portal.platform.resolveParent("x11:12345"))
            }
            val activations = ArrayList<WindowId>()
            activationObservation = native.onOwner { session.portal.platform.subscribeActivationRequests { activations += it } }
            native.focus(aId)
            a.command("sync")
            a.awaitLine { it.startsWith("INPUT ") }
            a.command("token valid")
            val valid = a.awaitLine { it.startsWith("TOKEN valid ") }.removePrefix("TOKEN valid ")
            b.command("activate $valid")
            native.await("activation delivered through placed-frame focus") { session.windows.single { it.id == bId }.isFocused }
            native.onOwner { assertEquals(listOf(bId), activations) }
            native.focus(aId)
            b.command("activate $valid")
            native.onOwner { assertEquals(listOf(bId), activations, "Activation tokens are single-use") }
            for (mode in listOf("no-seat", "no-source", "bad-serial")) {
                a.command("token $mode")
                val token = a.awaitLine { it.startsWith("TOKEN $mode ") }.removePrefix("TOKEN $mode ")
                b.command("activate $token")
                native.onOwner { assertEquals(listOf(bId), activations, "Rejected source mode: $mode") }
            }
            b.command("unmap")
            native.await("unmapped activation target") { session.windows.none { it.id == bId } }
            native.focus(aId)
            a.command("token valid")
            val deferred = a.awaitLine { it.startsWith("TOKEN valid ") }.removePrefix("TOKEN valid ")
            b.command("activate $deferred")
            native.await("unmapped target retained as identity") { session.portal.activationWindow == bId }
            b.command("map")
            native.await("remapped target receives normal placement focus") { session.windows.any { it.id == bId && it.isFocused } }
            a.command("unexport")
            native.onOwner { assertNull(session.portal.platform.resolveParent("wayland:$foreignHandle")) }
            a.command("export")
            foreignHandle = a.awaitLine { it.startsWith("HANDLE ") }.removePrefix("HANDLE ")
            native.onOwner { assertEquals(aId, session.portal.platform.resolveParent("wayland:$foreignHandle")) }

            val wire = PortalProcess(listOf("/usr/bin/python", repo.resolve("kons-shell/test/fixtures/portal/access-client.py").toString()), environment,
                artifacts.resolve("access-client.log")).also(processes::add)
            wire.awaitJson("ready")
            fun request(id: String) {
                wire.send(buildJsonObject { put("op", "access"); put("id", id); put("parent", "wayland:$foreignHandle") }.toString())
                wire.awaitJson("sent", id)
            }
            fun response(id: String, expected: Int) {
                assertEquals(expected, wire.awaitJson("response", id).getValue("response").jsonPrimitive.int)
            }
            for (kind in listOf("keyboard", "pointer", "touch")) {
                val id = "${kind}_grab"
                native.onOwner { input.startGrab(kind) }
                try {
                    request(id)
                    native.onOwner {
                        assertFalse(session.portal.platform.canPresentPortalModal.value)
                        assertNull(session.portal.dialogs.prompt.value, "Native $kind grab must retain input ownership")
                    }
                } finally {
                    native.onOwner { input.endGrab() }
                }
                native.await("$kind grab released before consent") { session.portal.modalVisible }
                wire.send(buildJsonObject { put("op", "close"); put("id", id) }.toString())
                wire.awaitJson("closed", id)
                response(id, 1)
            }
            native.focus(aId)
            native.onOwner { input.key(30, true) }
            request("held_key_cancel")
            native.onOwner {
                assertFalse(session.portal.platform.canPresentPortalModal.value)
                assertNull(session.portal.dialogs.prompt.value, "Held key must keep consent noninteractive")
            }
            wire.send(buildJsonObject { put("op", "close"); put("id", "held_key_cancel") }.toString())
            wire.awaitJson("closed", "held_key_cancel")
            response("held_key_cancel", 1)
            native.onOwner { input.key(30, false) }
            native.await("key release clears presentation barrier") { session.portal.platform.canPresentPortalModal.value }
            native.onOwner { assertNull(session.portal.dialogs.prompt.value) }

            native.onOwner { input.move(Offset(10f, 120f)); input.button(true) }
            request("held_pointer")
            native.onOwner {
                assertFalse(session.portal.platform.canPresentPortalModal.value)
                assertNull(session.portal.dialogs.prompt.value)
            }
            native.onOwner { input.button(false) }
            native.await("modal after actual pointer release") { session.portal.modalVisible && session.portal.dialogState.ownsKeyboardFocus }
            native.capture(artifacts.resolve("native-access.png"))
            native.clickTag("portal-grant", input)
            response("held_pointer", 0)
            native.await("focus returns after consent removal") {
                session.portal.dialogs.prompt.value == null && session.windows.any { it.id == aId && it.isFocused }
            }

            request("escape")
            native.await("escape dialog keyboard focus") {
                session.portal.modalVisible && session.portal.keyboardFocusReady
            }
            native.onOwner { input.key(1, true) }
            native.onOwner { input.key(1, false) }
            response("escape", 1)
            native.await("native input recovers after Escape") { session.portal.platform.canPresentPortalModal.value }

            native.onOwner { input.key(30, true) }
            request("destroyed_parent")
            native.onOwner { assertNull(session.portal.dialogs.prompt.value) }
            a.command("destroy-source")
            response("destroyed_parent", 1)
            native.onOwner { input.key(30, false) }
            native.await("parent destruction cancels queued work") { session.portal.dialogs.prompt.value == null && session.windows.none { it.id == aId } }
            native.onOwner { assertNull(session.portal.platform.resolveParent("wayland:$foreignHandle")) }
            native.capture(artifacts.resolve("native-after-cancellation.png"))
            Files.writeString(artifacts.resolve("step2-results.txt"),
                "PASS foreign parent identity and destruction\nPASS valid, replayed and invalid-source activation\nPASS activation before remap\nPASS held key/pointer consent gating\nPASS wire Close, user approval and Escape\nPASS placed-frame focus restoration\n")
        } finally {
            processes.asReversed().forEach { it.close() }
            host?.let { native ->
                try {
                    native.onOwner { activationObservation?.close(); devices?.close() }
                } finally {
                    native.backend.requestStop()
                }
            }
            owner.join(45_000)
            assertFalse(owner.isAlive, "Native compositor and owned D-Bus services must finish teardown")
        }
        failure.get()?.let { throw AssertionError("Native portal scenario failed", it) }
    }

}

internal class NativePortalHost(
    val backend: WlrootsBackend,
    private val graphics: WlrootsGraphics,
    val session: ShellSession,
    private val draws: AtomicLong,
    private val failure: AtomicReference<Throwable?>,
) {
    fun <T> onOwner(block: NativePortalHost.() -> T): T {
        val result = CompletableFuture<T>()
        backend.dispatcher.dispatch(EmptyCoroutineContext, Runnable {
            try { result.complete(block()) } catch (error: Throwable) { result.completeExceptionally(error) }
        })
        return result.get(30, TimeUnit.SECONDS)
    }

    fun await(label: String, condition: NativePortalHost.() -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (!onOwner(condition)) {
            failure.get()?.let { throw AssertionError("Compositor failed during $label", it) }
            check(System.nanoTime() < deadline) {
                onOwner {
                    "Timed out: $label; focused=${session.wm.focusedSlot}; request=${session.wm.slotFocusRequest}; " +
                        "overlay=${session.portal.ownsFocus}; pendingActivation=${session.portal.activationWindow}; " +
                        "windows=${session.windows.map { Triple(it.id, it.isMapped, it.isFocused) }}; frames=${draws.get()}"
                }
            }
            Thread.sleep(10)
        }
    }

    fun focus(id: WindowId) {
        await("window $id activation accepted after workspace reconciliation") {
            session.wm.slotId(id)?.let(session.wm::requestActivateSlot) == true
        }
        await("window $id placement-confirmed focus") {
            session.wm.slotFocusRequest == null && session.windows.any { it.id == id && it.isFocused }
        }
    }

    fun capture(path: Path) {
        awaitRecording()
        val bytes = onOwner { assertNotNull(encodePng(assertNotNull(graphics.captureDesktop()))) }
        Files.write(path, bytes)
    }

    fun awaitRecording() {
        val recorded = CompletableFuture<Unit>()
        val ticket = onOwner {
            graphics.requestCapture(needsDesktop = true, afterNextRecording = true) { result ->
                if (result.isSuccess) recorded.complete(Unit)
                else recorded.completeExceptionally(checkNotNull(result.exceptionOrNull()))
            }
        }
        try {
            recorded.get(30, TimeUnit.SECONDS)
        } finally {
            onOwner { ticket.close() }
        }
    }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    fun semanticsNode(unmerged: Boolean = false, matches: (SemanticsNode) -> Boolean): SemanticsNode? {
        val host = callReflect(backend.events, "getHost") as ComposeSceneHost
        host.beforeInput()
        val sceneOwner = fieldReflect(host.scene, "mainOwner")!!
        val semantics = callReflect(sceneOwner, "getSemanticsOwner") as SemanticsOwner
        val root = if (unmerged) semantics.unmergedRootSemanticsNode else semantics.rootSemanticsNode
        fun find(node: SemanticsNode): SemanticsNode? =
            if (matches(node)) node else node.children.firstNotNullOfOrNull(::find)
        return find(root)
    }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    fun tagNode(tag: String, unmerged: Boolean = false): SemanticsNode? =
        semanticsNode(unmerged) { it.config.getOrNull(SemanticsProperties.TestTag) == tag }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    fun clickTag(tag: String, input: NativePortalDevices) {
        var point: Offset? = null
        await("interactive $tag") {
            point = tagNode(tag)?.boundsInWindow?.takeIf { it.width > 1f && it.height > 1f }?.center
            point != null
        }
        onOwner { input.move(assertNotNull(point)); input.button(true) }
        onOwner { input.button(false) }
    }

    /** Finds controls through semantics, but reveals and activates them only with real wlr input. */
    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    fun revealAndClickTag(
        tag: String,
        input: NativePortalDevices,
        horizontalFraction: Float = 0.5f,
        viewportTag: String = "portal-dialog-scroll",
    ) {
        var lastBounds: Rect? = null
        var stableFrames = 0
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (System.nanoTime() < deadline) {
            val target = onOwner {
                val node = tagNode(tag)
                val viewport = tagNode(viewportTag)
                val bounds = node?.boundsInWindow
                if (node != null && bounds != null && bounds.width > 1f && bounds.height > 1f &&
                    bounds.height >= minOf(node.size.height.toFloat(), viewport?.boundsInWindow?.height ?: Float.MAX_VALUE) - 0.5f &&
                    node.config.getOrNull(SemanticsProperties.Disabled) == null
                ) {
                    Triple(bounds, Offset.Zero, 0.0)
                } else if (viewport == null || node?.config?.getOrNull(SemanticsProperties.Disabled) != null) {
                    Triple(null, Offset.Zero, 0.0)
                } else {
                    val scroll = viewport
                    val scrollBounds = scroll.boundsInWindow
                    val nominalCenter = node?.let { it.positionInRoot.y + it.size.height / 2f }
                    Triple(null, scrollBounds.center, if (nominalCenter != null && nominalCenter < scrollBounds.center.y) -1.0 else 1.0)
                }
            }
            val bounds = target.first
            if (bounds != null) {
                stableFrames = if (bounds == lastBounds) stableFrames + 1 else 0
                if (stableFrames >= 2) {
                    val pressed = onOwner {
                        if (tagNode(tag)?.boundsInWindow != bounds) false else {
                            input.move(Offset(bounds.left + bounds.width * horizontalFraction, bounds.center.y))
                            input.button(true)
                            true
                        }
                    }
                    if (pressed) {
                        onOwner { input.button(false) }
                        return
                    }
                }
                lastBounds = bounds
            } else {
                stableFrames = 0
                lastBounds = null
                if (target.third != 0.0) onOwner { input.move(target.second); input.scroll(target.third) }
            }
            awaitRecording()
        }
        error("Could not reveal an enabled $tag using native pointer scrolling")
    }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    fun clickFile(path: Path, input: NativePortalDevices) {
        var tag: String? = null
        await("file row $path") {
            tag = semanticsNode {
                it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("portal-file-row-") == true &&
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(path.toString()) == true
            }?.config?.getOrNull(SemanticsProperties.TestTag)
            tag != null
        }
        revealAndClickTag(assertNotNull(tag), input, horizontalFraction = 0.35f)
    }
}

internal class NativePortalDevices(private val backend: WlrootsBackend) : AutoCloseable {
    private val arena = Arena.ofShared()
    private val keyboard = wlr_keyboard.allocate(arena)
    private val pointer = wlr_pointer.allocate(arena)
    private val touch = wlr_touch.allocate(arena)
    private val keyEvent = wlr_keyboard_key_event.allocate(arena)
    private val buttonEvent = wlr_pointer_button_event.allocate(arena)
    private val motionEvent = wlr_pointer_motion_absolute_event.allocate(arena)
    private val axisEvent = wlr_pointer_axis_event.allocate(arena)
    private val touchDownEvent = wlr_touch_down_event.allocate(arena)
    private val touchMotionEvent = wlr_touch_motion_event.allocate(arena)
    private val touchUpEvent = wlr_touch_up_event.allocate(arena)
    private val touchCancelEvent = wlr_touch_cancel_event.allocate(arena)
    private val touchPoints = HashSet<Int>()
    private var keyboardAttached = true
    private var touchAttached = true
    private var closed = false
    private var activeGrab: String? = null
    init {
        backend.assertThread()
        val name = arena.allocateFrom("Kons portal smoke input")
        val keyboardImpl = wlr_keyboard_impl.allocate(arena)
        wlr_keyboard_impl.name(keyboardImpl, name)
        C.wlr_keyboard_init(keyboard, keyboardImpl, name)
        val pointerImpl = wlr_pointer_impl.allocate(arena)
        wlr_pointer_impl.name(pointerImpl, name)
        C.wlr_pointer_init(pointer, pointerImpl, name)
        val touchImpl = wlr_touch_impl.allocate(arena)
        wlr_touch_impl.name(touchImpl, name)
        C.wlr_touch_init(touch, touchImpl, name)
        val signal = wlr_backend.events.new_input(wlr_backend.events(backend.backend))
        C.wl_signal_emit_mutable(signal, wlr_keyboard.base(keyboard))
        C.wl_signal_emit_mutable(signal, wlr_pointer.base(pointer))
        C.wl_signal_emit_mutable(signal, wlr_touch.base(touch))
    }
    fun key(code: Int, pressed: Boolean) {
        check(!closed && keyboardAttached) { "Fixture keyboard is detached" }
        wlr_keyboard_key_event.time_msec(keyEvent, (System.nanoTime() / 1_000_000).toInt())
        wlr_keyboard_key_event.keycode(keyEvent, code)
        wlr_keyboard_key_event.state(keyEvent, if (pressed) C.WL_KEYBOARD_KEY_STATE_PRESSED() else C.WL_KEYBOARD_KEY_STATE_RELEASED())
        wlr_keyboard_key_event.update_state(keyEvent, true)
        C.wlr_keyboard_notify_key(keyboard, keyEvent)
    }
    fun move(position: Offset) {
        val bounds = backend.desktopBounds
        wlr_pointer_motion_absolute_event.pointer(motionEvent, pointer)
        wlr_pointer_motion_absolute_event.time_msec(motionEvent, (System.nanoTime() / 1_000_000).toInt())
        wlr_pointer_motion_absolute_event.x(motionEvent, position.x.toDouble() / bounds.width)
        wlr_pointer_motion_absolute_event.y(motionEvent, position.y.toDouble() / bounds.height)
        C.wl_signal_emit_mutable(wlr_pointer.events.motion_absolute(wlr_pointer.events(pointer)), motionEvent)
        frame()
    }
    fun button(pressed: Boolean) {
        wlr_pointer_button_event.pointer(buttonEvent, pointer)
        wlr_pointer_button_event.time_msec(buttonEvent, (System.nanoTime() / 1_000_000).toInt())
        wlr_pointer_button_event.button(buttonEvent, 0x110)
        wlr_pointer_button_event.state(buttonEvent, if (pressed) C.WL_POINTER_BUTTON_STATE_PRESSED() else C.WL_POINTER_BUTTON_STATE_RELEASED())
        C.wlr_pointer_notify_button(pointer, buttonEvent)
        frame()
    }
    fun scroll(amount: Double) {
        wlr_pointer_axis_event.pointer(axisEvent, pointer)
        wlr_pointer_axis_event.time_msec(axisEvent, (System.nanoTime() / 1_000_000).toInt())
        wlr_pointer_axis_event.source(axisEvent, C.WL_POINTER_AXIS_SOURCE_WHEEL())
        wlr_pointer_axis_event.orientation(axisEvent, C.WL_POINTER_AXIS_VERTICAL_SCROLL())
        wlr_pointer_axis_event.relative_direction(axisEvent, C.WL_POINTER_AXIS_RELATIVE_DIRECTION_IDENTICAL())
        wlr_pointer_axis_event.delta(axisEvent, amount)
        wlr_pointer_axis_event.delta_discrete(axisEvent, if (amount > 0) 120 else -120)
        C.wl_signal_emit_mutable(wlr_pointer.events.axis(wlr_pointer.events(pointer)), axisEvent)
        frame()
    }
    private fun frame() = C.wl_signal_emit_mutable(wlr_pointer.events.frame(wlr_pointer.events(pointer)), pointer)
    /** Positions use desktop-scene coordinates, like [move], not layout-global coordinates. */
    fun touchDown(id: Int, position: Offset) {
        checkTouchPosition(position)
        check(touchPoints.add(id)) { "Touch $id is already down" }
        val bounds = backend.desktopBounds
        wlr_touch_down_event.touch(touchDownEvent, touch)
        wlr_touch_down_event.time_msec(touchDownEvent, (System.nanoTime() / 1_000_000).toInt())
        wlr_touch_down_event.touch_id(touchDownEvent, id)
        wlr_touch_down_event.x(touchDownEvent, position.x.toDouble() / bounds.width)
        wlr_touch_down_event.y(touchDownEvent, position.y.toDouble() / bounds.height)
        C.wl_signal_emit_mutable(wlr_touch.events.down(wlr_touch.events(touch)), touchDownEvent)
        touchFrame()
    }
    fun touchMotion(id: Int, position: Offset) {
        checkTouchPosition(position)
        check(id in touchPoints) { "Touch $id is not down" }
        val bounds = backend.desktopBounds
        wlr_touch_motion_event.touch(touchMotionEvent, touch)
        wlr_touch_motion_event.time_msec(touchMotionEvent, (System.nanoTime() / 1_000_000).toInt())
        wlr_touch_motion_event.touch_id(touchMotionEvent, id)
        wlr_touch_motion_event.x(touchMotionEvent, position.x.toDouble() / bounds.width)
        wlr_touch_motion_event.y(touchMotionEvent, position.y.toDouble() / bounds.height)
        C.wl_signal_emit_mutable(wlr_touch.events.motion(wlr_touch.events(touch)), touchMotionEvent)
        touchFrame()
    }
    fun touchUp(id: Int) {
        backend.assertThread()
        check(!closed && touchAttached)
        check(touchPoints.remove(id)) { "Touch $id is not down" }
        wlr_touch_up_event.touch(touchUpEvent, touch)
        wlr_touch_up_event.time_msec(touchUpEvent, (System.nanoTime() / 1_000_000).toInt())
        wlr_touch_up_event.touch_id(touchUpEvent, id)
        C.wl_signal_emit_mutable(wlr_touch.events.up(wlr_touch.events(touch)), touchUpEvent)
        touchFrame()
    }
    fun touchCancel(id: Int) {
        backend.assertThread()
        check(!closed && touchAttached)
        check(touchPoints.remove(id)) { "Touch $id is not down" }
        wlr_touch_cancel_event.touch(touchCancelEvent, touch)
        wlr_touch_cancel_event.time_msec(touchCancelEvent, (System.nanoTime() / 1_000_000).toInt())
        wlr_touch_cancel_event.touch_id(touchCancelEvent, id)
        C.wl_signal_emit_mutable(wlr_touch.events.cancel(wlr_touch.events(touch)), touchCancelEvent)
        touchFrame()
    }
    private fun touchFrame() = C.wl_signal_emit_mutable(wlr_touch.events.frame(wlr_touch.events(touch)), touch)
    private fun checkTouchPosition(position: Offset) {
        backend.assertThread()
        check(!closed && touchAttached) { "Fixture touch device is detached" }
        val bounds = backend.desktopBounds
        require(bounds.width > 0 && bounds.height > 0 && position.x.isFinite() && position.y.isFinite())
        require(position.x >= 0 && position.x <= bounds.width && position.y >= 0 && position.y <= bounds.height)
    }
    /** Emits real device destruction, removing its keyboard capability and all held-key leases. */
    fun detachKeyboard() {
        backend.assertThread()
        check(activeGrab != "keyboard") { "End the keyboard grab before detaching the keyboard" }
        if (!keyboardAttached) return
        keyboardAttached = false
        C.wlr_keyboard_finish(keyboard)
    }
    fun detachTouch() {
        backend.assertThread()
        check(activeGrab != "touch") { "End the touch grab before detaching the touch device" }
        if (!touchAttached) return
        while (touchPoints.isNotEmpty()) touchCancel(touchPoints.first())
        touchAttached = false
        C.wlr_touch_finish(touch)
    }
    fun startGrab(kind: String) {
        check(activeGrab == null)
        val seat = backend.seat.handle
        when (kind) {
            "keyboard" -> {
                val grab = wlr_seat_keyboard_grab.allocate(arena)
                val defaults = wlr_seat_keyboard_state.default_grab(wlr_seat.keyboard_state(seat))
                val callbacks = wlr_keyboard_grab_interface.allocate(arena)
                callbacks.copyFrom(wlr_seat_keyboard_grab.interface_(defaults).reinterpret(callbacks.byteSize()))
                wlr_seat_keyboard_grab.interface_(grab, callbacks)
                C.wlr_seat_keyboard_start_grab(seat, grab)
                check(C.wlr_seat_keyboard_has_grab(seat))
            }
            "pointer" -> {
                val grab = wlr_seat_pointer_grab.allocate(arena)
                val defaults = wlr_seat_pointer_state.default_grab(wlr_seat.pointer_state(seat))
                val callbacks = wlr_pointer_grab_interface.allocate(arena)
                callbacks.copyFrom(wlr_seat_pointer_grab.interface_(defaults).reinterpret(callbacks.byteSize()))
                wlr_seat_pointer_grab.interface_(grab, callbacks)
                C.wlr_seat_pointer_start_grab(seat, grab)
                check(C.wlr_seat_pointer_has_grab(seat))
            }
            "touch" -> {
                val grab = wlr_seat_touch_grab.allocate(arena)
                val defaults = wlr_seat_touch_state.default_grab(wlr_seat.touch_state(seat))
                val callbacks = wlr_touch_grab_interface.allocate(arena)
                callbacks.copyFrom(wlr_seat_touch_grab.interface_(defaults).reinterpret(callbacks.byteSize()))
                wlr_seat_touch_grab.interface_(grab, callbacks)
                C.wlr_seat_touch_start_grab(seat, grab)
                check(C.wlr_seat_touch_has_grab(seat))
            }
            else -> error("Unknown grab type")
        }
        activeGrab = kind
    }
    fun endGrab() {
        val seat = backend.seat.handle
        when (activeGrab) {
            "keyboard" -> C.wlr_seat_keyboard_end_grab(seat)
            "pointer" -> C.wlr_seat_pointer_end_grab(seat)
            "touch" -> C.wlr_seat_touch_end_grab(seat)
        }
        activeGrab = null
    }
    override fun close() {
        backend.assertThread()
        if (closed) return
        endGrab()
        detachTouch()
        C.wlr_pointer_finish(pointer)
        detachKeyboard()
        closed = true
        arena.close()
    }
}

internal class PortalProcess(command: List<String>, environment: Map<String, String>, private val log: Path) : AutoCloseable {
    private val process = ProcessBuilder(command).apply {
        environment().clear(); environment().putAll(environment)
        redirectError(log.toFile())
    }.start()
    val pid: Long get() = process.pid()
    val isAlive: Boolean get() = process.isAlive
    private val lines = LinkedBlockingQueue<String>()
    private val pending = ArrayList<String>()
    private val input = process.outputStream.bufferedWriter()
    private val reader = thread(isDaemon = true, name = "portal-fixture-output") {
        try {
            Files.newBufferedWriter(log.resolveSibling("${log.fileName}.stdout")).use { transcript ->
                process.inputStream.bufferedReader().useLines { output ->
                    output.forEach { line ->
                        transcript.write(line); transcript.newLine(); transcript.flush()
                        lines.put(line)
                    }
                }
            }
        } finally {
            lines.put("\u0000EXIT")
        }
    }
    fun send(value: String) { input.write(value); input.newLine(); input.flush() }
    fun command(value: String) { send(value); awaitLine { it == "DONE $value" } }
    fun awaitLine(matches: (String) -> Boolean): String {
        val existing = pending.indexOfFirst(matches)
        if (existing >= 0) return pending.removeAt(existing)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (true) {
            val line = lines.poll((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
                ?: error("Fixture timeout (alive=${process.isAlive}): ${Files.readString(log)}; pending=$pending")
            check(line != "\u0000EXIT") { "Fixture exited: ${Files.readString(log)}; pending=$pending" }
            if (matches(line)) return line
            pending += line
        }
    }
    fun awaitJson(event: String, id: String? = null): JsonObject = Json.parseToJsonElement(awaitLine { line ->
        val value = Json.parseToJsonElement(line).jsonObject
        check(value["event"]?.jsonPrimitive?.content != "error") { "Fixture D-Bus failure: $line" }
        value["event"]?.jsonPrimitive?.content == event && (id == null || value["id"]?.jsonPrimitive?.content == id)
    }).jsonObject
    override fun close() {
        try { input.close() } finally {
            process.destroy()
            var exited = process.waitFor(5, TimeUnit.SECONDS)
            if (!exited) {
                process.destroyForcibly()
                exited = process.waitFor(5, TimeUnit.SECONDS)
            }
            reader.join(5_000)
            process.inputStream.close()
            process.errorStream.close()
            reader.join(5_000)
            check(exited && !reader.isAlive) { "Owned fixture process or output reader did not stop: $log" }
        }
    }
}

internal fun compilePortalClient(repo: Path, artifacts: Path): Path {
    val build = Files.createDirectories(artifacts.resolve("xdg-client"))
    val protocols = listOf(
        "xdg-shell" to Path.of("/usr/share/wayland-protocols/stable/xdg-shell/xdg-shell.xml"),
        "xdg-foreign-unstable-v2" to Path.of("/usr/share/wayland-protocols/unstable/xdg-foreign/xdg-foreign-unstable-v2.xml"),
        "xdg-activation-v1" to Path.of("/usr/share/wayland-protocols/staging/xdg-activation/xdg-activation-v1.xml"),
        "text-input-unstable-v3" to Path.of("/usr/share/wayland-protocols/unstable/text-input/text-input-unstable-v3.xml"),
    )
    for ((name, xml) in protocols) {
        runPortalCommand(listOf("wayland-scanner", "client-header", xml.toString(), build.resolve("$name-client-protocol.h").toString()))
        runPortalCommand(listOf("wayland-scanner", "private-code", xml.toString(), build.resolve("$name-protocol.c").toString()))
    }
    val flags = runPortalCommand(listOf("pkg-config", "--cflags", "--libs", "wayland-client", "xkbcommon")).trim().split(Regex("\\s+"))
    val executable = build.resolve("xdg-desktop-client")
    runPortalCommand(listOf("cc", "-std=c11", "-Wall", "-Wextra", "-Werror", "-I$build",
        repo.resolve("wlroots/src/test/c/xdg-desktop-client.c").toString()) +
        protocols.map { build.resolve("${it.first}-protocol.c").toString() } + flags + listOf("-o", executable.toString()))
    return executable
}

internal fun runPortalCommand(command: List<String>, environment: Map<String, String> = System.getenv()): String {
    val process = ProcessBuilder(command).apply {
        environment().clear(); environment().putAll(environment)
        redirectErrorStream(true)
    }.start()
    val output = CompletableFuture.supplyAsync { process.inputStream.bufferedReader().readText() }
    try {
        check(process.waitFor(30, TimeUnit.SECONDS)) { "${command.joinToString(" ")} timed out" }
        val text = output.get(5, TimeUnit.SECONDS)
        check(process.exitValue() == 0) { "${command.joinToString(" ")} failed: $text" }
        return text
    } finally {
        if (process.isAlive) {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
        process.outputStream.close()
        process.inputStream.close()
        process.errorStream.close()
    }
}

private fun fieldReflect(target: Any, name: String): Any? = target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)
private fun callReflect(target: Any, name: String): Any? {
    val method = (target.javaClass.declaredMethods.asList() + target.javaClass.methods).first { it.name == name && it.parameterCount == 0 }
    method.isAccessible = true
    return try { method.invoke(target) } catch (error: InvocationTargetException) { throw error.targetException }
}
