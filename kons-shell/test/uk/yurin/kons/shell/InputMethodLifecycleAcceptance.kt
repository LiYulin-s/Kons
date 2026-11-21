// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class)

package uk.yurin.kons.shell

import androidx.compose.ui.geometry.Offset
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import uk.yurin.kons.inputmethod.InputMethodAvailability

/** The actual helper is paused briefly, so focus changes race real queued work rather than a mock. */
internal fun runInputMethodLifecycleAcceptance() {
    for (transition in listOf("focus", "destroy", "workspace", "popup")) {
        withNativeInputMethod("lifecycle-$transition") { fixture ->
            val host = fixture.host
            val a = fixture.client("uk.yurin.kons.ImeLifecycleA", "client-a")
            val b = fixture.client("uk.yurin.kons.ImeLifecycleB", "client-b")
            val windowA = fixture.window("uk.yurin.kons.ImeLifecycleA")
            val windowB = fixture.window("uk.yurin.kons.ImeLifecycleB")
            b.command("im-surrounding 0 8 8 73656e74696e656c")
            host.await("both clients are reconciled into workspace slots") {
                session.wm.slotId(windowA) != null && session.wm.slotId(windowB) != null
            }
            val workspace = host.onOwner { session.wm.workspaces[1].id }
            if (transition == "workspace") host.onOwner {
                assertTrue(session.wm.moveSlotToWorkspace(assertNotNull(session.wm.slotId(windowB)), workspace))
            }
            host.focus(windowA)
            a.command("sync")
            a.command("im-enable 0")
            fixture.awaitEditable()
            fixture.success { session.inputMethod.setCurrent("pinyin") }
            val slotTag = host.onOwner { "workspace-slot-${assertNotNull(session.wm.slotId(windowA)).value}" }
            host.await("source window placement settles") {
                val node = tagNode(slotTag) ?: return@await false
                node.boundsInWindow.width == node.size.width.toFloat() && node.boundsInWindow.height == node.size.height.toFloat()
            }
            if (transition == "popup") {
                a.command("popup on")
                host.await("source popup is mapped") {
                    session.windows.single { it.id == windowA }.surfaces.count { it.isMapped } == 2
                }
                val popup = host.onOwner {
                    session.windows.single { it.id == windowA }.surfaces.single {
                        it.isMapped && it.size.width == 48 && it.size.height == 32
                    }
                }
                val point = host.onOwner {
                    val root = session.windows.single { it.id == windowA }.surfaces.single {
                        it.isMapped && it.size.width == 160 && it.size.height == 96
                    }
                    val slot = assertNotNull(tagNode(slotTag)).boundsInWindow
                    Offset(slot.left - root.x + popup.x + 24f, slot.top - root.y + popup.y + 16f)
                }
                host.onOwner { fixture.devices.move(point); fixture.devices.button(true) }
                host.onOwner { fixture.devices.button(false) }
                host.await("the queued input source is the popup leaf") {
                    backend.seat.state.value.keyboardFocusedSurfaceId == popup.id
                }
                a.command("sync")
                a.command("im-switch 0")
                fixture.awaitEditable()
            }
            fixture.success { session.inputMethod.refreshMethods() }
            val old = host.onOwner { assertNotNull(session.inputMethod.uiState.value.target) }
            OwnedInputHelper.open(fixture).use { helper ->
                helper.pause()
                try {
                    host.onOwner { fixture.devices.key(49, true); fixture.devices.key(49, false) }
                    host.await("released physical key still has pending IM delivery") {
                        !session.portal.platform.canPresentPortalModal.value
                    }
                    when (transition) {
                        "destroy" -> a.command("destroy-source")
                        "popup" -> a.command("popup off")
                        "workspace" -> host.onOwner { session.wm.activate(workspace) }
                    }
                    host.focus(windowB)
                    b.command("sync")
                    b.command("im-enable 0")
                    host.await("new editor owns the session before helper resumes") {
                        session.inputMethod.uiState.value.target?.let { it != old } == true
                    }
                } finally { helper.resume() }
                fixture.success { session.inputMethod.refreshMethods() }
                host.await("old pending delivery is resolved") { session.portal.platform.canPresentPortalModal.value }
                val fresh = host.onOwner {
                    assertEquals(InputMethodAvailability.Ready, session.inputMethod.uiState.value.availability)
                    assertNotNull(session.inputMethod.uiState.value.target)
                }
                assertTrue(fresh != old)
                val state = fixture.state(b, 0)
                assertEquals("sentinel", state.getValue("value").jsonPrimitive.content)
                assertEquals("", state.getValue("preedit").jsonPrimitive.content)
                if (transition != "destroy") assertEquals("", fixture.value(a, 0))
                val oldLog = Files.readString(fixture.artifacts.resolve("client-a.log.stdout"))
                val newLog = Files.readString(fixture.artifacts.resolve("client-b.log.stdout"))
                assertFalse(oldLog.lineSequence().any { it.startsWith("KEY 49 ") })
                assertFalse(newLog.lineSequence().any { it.startsWith("KEY 49 ") }, "No old press or orphan release reaches B")
                fixture.typeNihao()
                fixture.awaitNihao()
                fixture.selectFirstCandidate()
                assertEquals("sentinel你好", fixture.value(b, 0))
                host.capture(fixture.artifacts.resolve("new-editor-continues.png"))
                Files.writeString(fixture.artifacts.resolve("lifecycle.json"), buildJsonObject {
                    put("transition", transition)
                    put("oldContextId", old.contextId)
                    put("newContextId", fresh.contextId)
                    put("newEditorValue", fixture.value(b, 0))
                }.toString())
            }
        }
    }
}

/** Linux pidfds bind the signals to the owned child even if its numeric PID is later reused. */
private class OwnedInputHelper private constructor(private val process: ProcessHandle, private val fd: Int) : AutoCloseable {
    private var stopped = false

    fun pause() {
        signal(19)
        stopped = true
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
        while (true) {
            check(process.isAlive) { "Owned helper exited before its pending-input scenario" }
            val status = Files.readString(Path.of("/proc/${process.pid()}/status"))
            if (status.lineSequence().any { it.startsWith("State:") && it.substringAfter(':').trimStart().startsWith("T") }) return
            check(System.nanoTime() < deadline) { "Owned helper did not stop" }
            Thread.sleep(2)
        }
    }

    fun resume() {
        if (!stopped) return
        if (process.isAlive) signal(18)
        stopped = false
    }

    private fun signal(number: Int) {
        val result = send.invokeExact(fd, number, MemorySegment.NULL, 0) as Int
        check(result == 0) { "Could not signal the owned helper through its pidfd" }
    }

    override fun close() {
        try { resume() } finally { closeFd.invokeExact(fd) as Int }
    }

    companion object {
        private val linker = Linker.nativeLinker()
        private val lookup = linker.defaultLookup()
        private val openFd = linker.downcallHandle(lookup.find("pidfd_open").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT))
        private val send = linker.downcallHandle(lookup.find("pidfd_send_signal").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT))
        private val closeFd = linker.downcallHandle(lookup.find("close").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT))

        fun open(fixture: NativeImeFixture): OwnedInputHelper {
            val process = ProcessHandle.current().descendants().use { descendants ->
                descendants.filter {
                    it.pid() !in fixture.originalDescendants && it.info().command().orElse("").endsWith("/kons-fcitx5")
                }.toList().single()
            }
            val start = process.info().startInstant().orElseThrow()
            val fd = openFd.invokeExact(process.pid().toInt(), 0) as Int
            check(fd >= 0) { "pidfd_open failed for the owned helper" }
            if (!process.isAlive || process.info().startInstant().orElse(null) != start) {
                closeFd.invokeExact(fd) as Int
                error("Helper identity changed while opening its pidfd")
            }
            return OwnedInputHelper(process, fd)
        }
    }
}
