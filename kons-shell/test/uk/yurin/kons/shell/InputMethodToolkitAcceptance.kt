// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import uk.yurin.kons.inputmethod.ui.ImeTags

/**
 * Real-toolkit input-method acceptance. A GTK3 Entry/TextView and a Chromium
 * textarea type 拼音 through the physical seat and commit 你好 once each via
 * the real candidate UI. Fixture control channels only observe, focus and
 * barrier; every character arrives through the compositor's real input path,
 * and an abandoned composition must never land in the next real editor.
 */
internal fun runInputMethodToolkitAcceptance() = withNativeInputMethod("toolkit") { fixture ->
    fixture.success { session.inputMethod.setEnabled(listOf("keyboard-us", "pinyin")) }
    fixture.success { session.inputMethod.setCurrent("pinyin") }
    val gtk = exerciseGtkEditors(fixture)
    val browser = exerciseChromiumEditors(fixture)
    Files.writeString(fixture.artifacts.resolve("toolkit-acceptance.json"), buildJsonObject {
        put("status", "passed")
        put("gtk", gtk)
        put("chromium", browser)
    }.toString())
}

private const val GtkAppId = "uk.yurin.kons.InputMethodGtk"
private const val GtkTitle = "Kons GTK input-method acceptance"
private const val BrowserTitle = "Kons Chromium input-method acceptance"

/* ------------------------------- GTK3 ----------------------------------- */

private fun exerciseGtkEditors(fixture: NativeImeFixture): JsonObject {
    val host = fixture.host
    val script = fixtureFile(fixture, "gtk-client.py")
    val python = Path.of(System.getenv("KONS_IME_GTK_PYTHON") ?: "/usr/bin/python3")
    check(Files.isExecutable(python)) {
        "GTK acceptance needs a real Python interpreter; set KONS_IME_GTK_PYTHON: $python" }
    try {
        runPortalCommand(listOf(python.toString(), "-c",
            "import gi; gi.require_version('Gtk','3.0'); gi.require_version('Gdk','3.0');" +
                "from gi.repository import Gtk,Gdk,GLib"), System.getenv() + ("NO_AT_BRIDGE" to "1"))
    } catch (error: Throwable) {
        throw AssertionError("GTK acceptance needs Python GI bindings for Gtk 3.0/Gdk/GLib on $python", error)
    }
    // GTK must reach Kons through its real Wayland IM module; host IM routing
    // and portal fallbacks are explicitly forbidden by the fixture itself.
    val gtk = fixture.process(
        listOf(python.toString(), script.toString()),
        "gtk-client", mapOf(
            "GDK_BACKEND" to "wayland", "GTK_IM_MODULE" to "wayland",
            "GTK_USE_PORTAL" to "0", "GIO_USE_VFS" to "local", "NO_AT_BRIDGE" to "1"))
    val window = try {
        val ready = gtk.awaitJson("ready")
        assertEquals(GtkAppId, ready.field("appId"))
        assertTrue(ready.field("display").contains("Wayland"), "GTK must run on the Kons Wayland display")
        assertEquals("entry", ready.field("initialTarget"))
        host.await("the real GTK window maps") {
            session.windows.any { it.isMapped && (it.appId == GtkAppId || it.title.contains(GtkTitle)) }
        }
        host.onOwner { session.windows.first { it.isMapped && (it.appId == GtkAppId || it.title.contains(GtkTitle)) }.id }
    } catch (error: Throwable) {
        throw AssertionError("The real GTK Wayland client did not come up; see gtk-client.log", error)
    }
    val appId = host.onOwner { session.windows.first { it.id == window }.appId }
    host.focus(window)
    fixture.awaitEditable()
    try {
        val entryToken = host.onOwner { assertNotNull(session.inputMethod.uiState.value.target) }

        // Entry: one real composition commits exactly one 你好.
        typeNihaoWithPreedit(fixture)
        val entryTyping = gtkState(gtk, "entry-typing")
        assertTrue(entryTyping.editor("entry").field("preedit").isNotEmpty(),
            "The GTK Entry must display the real engine preedit")
        assertEquals("", entryTyping.editor("entry").field("text"))
        host.capture(fixture.artifacts.resolve("gtk-entry-preedit.png"))
        selectNihaoCandidate(fixture)
        val committed = awaitGtkState(gtk, "the GTK Entry commits one 你好") {
            it.editor("entry").field("text") == "你好"
        }
        assertEquals("", committed.editor("entry").field("preedit"))
        assertEquals(2, committed.editor("entry").getValue("cursorCodePoints").jsonPrimitive.int)
        assertEquals(6, committed.editor("entry").getValue("cursorBytes").jsonPrimitive.int)
        host.capture(fixture.artifacts.resolve("gtk-entry-committed.png"))

        // A second real composition is abandoned by a real focus switch; its
        // preedit must never land in the TextView, and the kept Entry text must
        // not gain the stale composition either.
        typeNihaoWithPreedit(fixture)
        assertTrue(gtkState(gtk, "entry-retype").editor("entry").field("preedit").isNotEmpty())
        gtkFocus(gtk, "textview", "switch-mid-composition")
        fixture.awaitEditable()
        host.await("the GTK TextView owns a fresh editing session") {
            session.inputMethod.uiState.value.target.let { it != null && it != entryToken }
        }
        host.await("the abandoned preedit and stale candidates are cleared") {
            session.inputMethod.uiState.value.candidates?.items.isNullOrEmpty() &&
                session.inputMethod.uiState.value.preedit?.text.isNullOrEmpty() &&
                tagNode(ImeTags.candidate(0)) == null
        }
        val switched = awaitGtkState(gtk, "the TextView replaces the abandoned composition") {
            it.field("focusedTarget") == "textview" && it.editor("textview").field("text") == ""
        }
        assertEquals("", switched.editor("textview").field("preedit"))
        assertEquals("你好", switched.editor("entry").field("text"))
        host.capture(fixture.artifacts.resolve("gtk-switch-cleared.png"))

        // TextView: the same physical composition commits once in the new target.
        typeNihaoWithPreedit(fixture)
        assertTrue(gtkState(gtk, "textview-typing").editor("textview").field("preedit").isNotEmpty())
        host.capture(fixture.artifacts.resolve("gtk-textview-preedit.png"))
        selectNihaoCandidate(fixture)
        val done = awaitGtkState(gtk, "the GTK TextView commits one 你好") {
            it.editor("textview").field("text") == "你好"
        }
        assertEquals("你好", done.editor("entry").field("text"))
        assertEquals("", done.editor("textview").field("preedit"))
        host.capture(fixture.artifacts.resolve("gtk-textview-committed.png"))

        gtk.send(buildJsonObject { put("op", "quit"); put("id", "bye") }.toString())
        gtk.awaitJson("final", "bye")
    } catch (error: Throwable) {
        host.capture(fixture.artifacts.resolve("gtk-failure.png"))
        throw error
    }

    // The client's own event log is the evidence that exactly one real commit
    // reached each editor and that no consumed key leaked as a raw event.
    val events = Files.readAllLines(fixture.artifacts.resolve("gtk-client.log.stdout"))
        .filter { it.isNotBlank() }.map { Json.parseToJsonElement(it).jsonObject }
    val insertions = events.filter { it.field("event") == "insert-text" }
    assertFalse(events.any { it.field("event") == "error" }, "The GTK client reported an error")
    assertFalse(events.any { it.field("event") == "key-press" || it.field("event") == "key-release" },
        "IM-consumed physical keys must never reach the GTK client")
    assertEquals(1, insertions.count { it.field("target") == "entry" },
        "The GTK Entry must see exactly one text insertion")
    assertEquals("你好", insertions.single { it.field("target") == "entry" }.field("text"))
    assertEquals(1, insertions.count { it.field("target") == "textview" },
        "The GTK TextView must see exactly one text insertion")
    assertEquals("你好", insertions.single { it.field("target") == "textview" }.field("text"))
    assertTrue(events.any {
        it.field("event") == "preedit-changed" && it.field("target") == "entry" &&
            it.field("text").isNotEmpty() }, "The Entry must emit a real non-empty preedit event")
    assertTrue(events.any {
        it.field("event") == "preedit-changed" && it.field("target") == "textview" &&
            it.field("text").isNotEmpty() }, "The TextView must emit a real non-empty preedit event")
    val rawKeys = events.count { it.field("event") == "key-press" || it.field("event") == "key-release" }
    return buildJsonObject {
        put("appId", appId)
        put("window", window.value)
        put("entry", "你好")
        put("textview", "你好")
        put("insertEvents", insertions.size)
        put("rawKeyEvents", rawKeys)
        put("events", events.size)
    }
}

/** One snapshot command's echoed actual widget state. */
private fun gtkState(gtk: PortalProcess, id: String): JsonObject {
    gtk.send(buildJsonObject { put("op", "snapshot"); put("id", id) }.toString())
    return gtk.awaitJson("snapshot", id).getValue("state").jsonObject
}

/** The focus op is the fixture's control channel; it never touches text. */
private fun gtkFocus(gtk: PortalProcess, target: String, id: String) {
    gtk.send(buildJsonObject { put("op", "focus"); put("target", target); put("id", id) }.toString())
    assertEquals(target, gtk.awaitJson("focused", id).field("target"))
}

private fun awaitGtkState(gtk: PortalProcess, label: String, matches: (JsonObject) -> Boolean): JsonObject {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
    var poll = 0
    while (true) {
        val state = gtkState(gtk, "poll-$label-${++poll}")
        if (matches(state)) return state
        check(System.nanoTime() < deadline) { "Timed out: $label; last=$state" }
        Thread.sleep(25)
    }
}

/* ------------------------------ Chromium -------------------------------- */

private fun exerciseChromiumEditors(fixture: NativeImeFixture): JsonObject {
    val host = fixture.host
    val html = fixtureFile(fixture, "browser.html")
    val executable = Path.of(System.getenv("KONS_IME_CHROMIUM") ?: "/usr/bin/chromium")
    check(Files.isExecutable(executable)) {
        "Chromium acceptance needs a real browser; set KONS_IME_CHROMIUM: $executable" }
    val cacheRoot = System.getenv("XDG_CACHE_HOME")?.let(Path::of)?.takeIf(Files::isDirectory) ?: fixture.artifacts
    val profile = Files.createTempDirectory(cacheRoot, "ime-chromium-",
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
    return ToolkitHttpPage(html).use { page ->
        // The owned profile and Wayland IME flags mirror the acceptance runner;
        // no host IM modules, portal daemons or background services are used.
        val command = listOf(
            executable.toString(), "--ozone-platform=wayland", "--enable-wayland-ime",
            "--wayland-text-input-version=3", "--user-data-dir=$profile", "--no-first-run",
            "--enable-automation", "--password-store=basic",
            "--no-default-browser-check", "--use-gl=angle", "--use-angle=gles",
            "--disable-features=Vulkan", "--disable-background-networking",
            "--disable-component-update", "--disable-sync", "--disable-session-crashed-bubble",
            "--enable-logging=stderr",
            "--remote-debugging-address=127.0.0.1", "--remote-debugging-port=0", page.url)
        ImeChromium(fixture, command, profile).use { chromium ->
            Files.writeString(fixture.artifacts.resolve("chromium-command.json"),
                JsonArray(command.map(::JsonPrimitive)).toString())
            ImeCdp.connect(chromium, page.url, fixture.artifacts).use { cdp ->
                Files.writeString(fixture.artifacts.resolve("chromium-version.json"),
                    cdp.call("Browser.getVersion").getValue("result").toString())
                val arguments = cdp.call("Browser.getBrowserCommandLine").getValue("result").jsonObject
                    .getValue("arguments").jsonArray.map { it.jsonPrimitive.content }
                Files.writeString(fixture.artifacts.resolve("chromium-observed-command.json"),
                    JsonArray(arguments.map(::JsonPrimitive)).toString())
                val forbidden = setOf("--no-sandbox", "--disable-setuid-sandbox", "--disable-gpu-sandbox",
                    "--disable-seccomp-filter-sandbox", "--disable-namespace-sandbox",
                    "--use-fake-ui-for-media-stream", "--use-fake-device-for-media-stream", "--headless")
                check(arguments.none { it.substringBefore('=') in forbidden } && listOf(
                    "--ozone-platform=wayland", "--enable-wayland-ime", "--wayland-text-input-version=3",
                    "--user-data-dir=$profile").all { it in arguments }) {
                    "The owned Chromium must keep its sandbox and the real Wayland IME flags: $arguments" }
                toolkitAwait("the page's real konsInputMethod fixture API") {
                    chromium.requireAlive()
                    cdp.evaluate("typeof window.konsInputMethod === 'object'")
                        .jsonPrimitive.boolean.takeIf { it }
                }
                assertTrue(page.requests.get() > 0, "Chromium must actually fetch the loopback fixture")
                host.await("Chromium maps a real Wayland window") {
                    session.windows.any { it.isMapped && it.title.contains(BrowserTitle) }
                }
                val window = host.onOwner {
                    session.windows.first { it.isMapped && it.title.contains(BrowserTitle) }.id
                }
                val appId = host.onOwner { session.windows.first { it.id == window }.appId }
                // ready fires inside requestAnimationFrame, so the mapped window comes first.
                toolkitAwait("the browser fixture's ready fact") {
                    chromium.requireAlive()
                    browserEvents(cdp).any { it.field("event") == "ready" }.takeIf { it }
                }
                host.focus(window)
                // DOM focus is the fixture's control channel, not text input.
                cdp.evaluate("window.konsInputMethod.focus('textarea')")
                fixture.awaitEditable()
                try {
                    val textareaToken = host.onOwner {
                        assertNotNull(session.inputMethod.uiState.value.target) }

                    // Textarea: real composition, one real commit.
                    typeNihaoWithPreedit(fixture)
                    val typing = browserBarrier(cdp, "textarea-typing")
                    val live = typing.editor("textarea")["composition"]
                    check(live is JsonObject && live.field("text").isNotEmpty()) {
                        "The textarea must carry a live DOM composition: $typing" }
                    assertEquals(live.field("text"), typing.editor("textarea").field("text"),
                        "A textarea exposes its active composition in value, without duplicated raw letters")
                    host.capture(fixture.artifacts.resolve("chromium-textarea-preedit.png"))
                    selectNihaoCandidate(fixture)
                    val committed = awaitBrowserState(cdp, chromium, "the textarea commits one 你好") {
                        it.editor("textarea").field("text") == "你好"
                    }
                    assertEquals(JsonNull, committed.editor("textarea")["composition"])
                    assertEquals(2, committed.editor("textarea").getValue("cursorUtf16").jsonPrimitive.int)
                    assertEquals(2, committed.editor("textarea").getValue("cursorCodePoints").jsonPrimitive.int)
                    assertEquals(6, committed.editor("textarea").getValue("cursorBytes").jsonPrimitive.int)
                    host.capture(fixture.artifacts.resolve("chromium-textarea-committed.png"))

                    // Chromium finalizes its own DOM composition on blur. The
                    // compositor must not send that old composition to the new textarea.
                    typeNihaoWithPreedit(fixture)
                    val beforeSwitch = browserSnapshot(cdp).editor("textarea")
                    check(beforeSwitch["composition"] is JsonObject) {
                        "The textarea must hold a live composition before the switch" }
                    cdp.evaluate("window.konsInputMethod.focus('secondary')")
                    fixture.awaitEditable()
                    host.await("the secondary textarea owns a fresh editing session") {
                        session.inputMethod.uiState.value.target.let { it != null && it != textareaToken }
                    }
                    host.await("stale candidates and preedit cleared for the new browser target") {
                        session.inputMethod.uiState.value.candidates?.items.isNullOrEmpty() &&
                            session.inputMethod.uiState.value.preedit?.text.isNullOrEmpty() &&
                            tagNode(ImeTags.candidate(0)) == null
                    }
                    val switched = browserBarrier(cdp, "browser-switch-cleared")
                    assertEquals("secondary", switched.field("focusedTarget"))
                    assertEquals("", switched.editor("secondary").field("text"))
                    assertEquals(JsonNull, switched.editor("secondary")["composition"])
                    assertEquals(beforeSwitch.field("text"), switched.editor("textarea").field("text"),
                        "Chromium's blur completion stays in its original textarea")
                    assertEquals(JsonNull, switched.editor("textarea")["composition"])
                    host.capture(fixture.artifacts.resolve("chromium-switch-cleared.png"))

                    typeNihaoWithPreedit(fixture)
                    check(browserSnapshot(cdp).editor("secondary")["composition"] is JsonObject) {
                        "The secondary textarea must carry its own live composition" }
                    host.capture(fixture.artifacts.resolve("chromium-secondary-preedit.png"))
                    selectNihaoCandidate(fixture)
                    awaitBrowserState(cdp, chromium, "the secondary textarea commits one 你好") {
                        it.editor("secondary").field("text") == "你好"
                    }
                    host.capture(fixture.artifacts.resolve("chromium-secondary-committed.png"))
                    val last = browserBarrier(cdp, "browser-final")
                    assertEquals(beforeSwitch.field("text"), last.editor("textarea").field("text"))
                    assertEquals("你好", last.editor("secondary").field("text"))
                    assertEquals("visible", last.field("visibilityState"))
                    assertTrue(last.getValue("documentFocused").jsonPrimitive.boolean)
                } catch (error: Throwable) {
                    host.capture(fixture.artifacts.resolve("chromium-failure.png"))
                    throw error
                }

                val events = cdp.evaluate("window.konsInputMethod.eventsSince(0)").jsonObject
                Files.writeString(fixture.artifacts.resolve("chromium-events.json"), events.toString())
                assertEquals(0, events.getValue("droppedEvents").jsonPrimitive.int)
                assertEquals(0, cdp.evaluate("window.konsInputMethod.snapshot()")
                    .jsonObject.getValue("reportFailures").jsonPrimitive.int)
                val facts = events.getValue("events").jsonArray.map { it.jsonObject }
                val ends = facts.filter { it.field("event") == "compositionend" }
                assertEquals(1, ends.count { it.field("target") == "textarea" && it.field("data") == "你好" },
                    "The textarea must record exactly one real 你好 composition commit")
                assertEquals(1, ends.count { it.field("target") == "secondary" && it.field("data") == "你好" },
                    "The secondary textarea must record exactly one real 你好 composition commit")
                assertFalse(facts.any { it.field("event") == "keydown" || it.field("event") == "keyup" },
                    "IM-consumed physical keys must never reach the page")
                assertFalse(facts.any {
                    it.field("event") in setOf("beforeinput", "input") &&
                        it.field("inputType") == "insertText" &&
                        it["isComposing"]?.jsonPrimitive?.boolean != true &&
                        it["data"]?.jsonPrimitive?.content?.matches(Regex("[nihoa]+")) == true },
                    "Raw nihao letters must never be inserted into either textarea")
                assertTrue(facts.any {
                    it.field("event") == "compositionstart" && it.field("target") == "textarea" },
                    "The textarea must record a real composition start")
                assertTrue(facts.any {
                    it.field("event") == "compositionstart" && it.field("target") == "secondary" },
                    "The secondary textarea must record a real composition start")
                assertTrue(facts.any {
                    it.field("event") == "input" && it.field("target") == "secondary" &&
                        it["data"]?.jsonPrimitive?.content == "你好" &&
                        it["isTrusted"]?.jsonPrimitive?.boolean == true },
                    "The secondary commit must arrive as a trusted input event")
                assertTrue(facts.filter { it.field("event") in setOf("beforeinput", "input") }
                    .all { it["isTrusted"]?.jsonPrimitive?.boolean == true },
                    "Text insertion must arrive through trusted native input events")
                val rawKeys = facts.count {
                    it.field("event") == "keydown" || it.field("event") == "keyup" }
                buildJsonObject {
                    put("title", BrowserTitle)
                    put("appId", appId)
                    put("window", window.value)
                    put("url", page.url)
                    put("textarea", browserSnapshot(cdp).editor("textarea").field("text"))
                    put("secondary", browserSnapshot(cdp).editor("secondary").field("text"))
                    put("events", facts.size)
                    put("rawKeyEvents", rawKeys)
                    put("pageRequests", page.requests.get())
                }
            }
        }
    }
}

/** Both browser snapshot entry points unwrap the same current-state object. */
private fun browserSnapshot(cdp: ImeCdp): JsonObject =
    cdp.evaluate("window.konsInputMethod.snapshot()").jsonObject.getValue("state").jsonObject

private fun browserBarrier(cdp: ImeCdp, id: String): JsonObject =
    cdp.evaluate("window.konsInputMethod.barrier(${JsonPrimitive(id)})")
        .jsonObject.getValue("state").jsonObject

private fun browserEvents(cdp: ImeCdp): List<JsonObject> =
    cdp.evaluate("window.konsInputMethod.eventsSince(0)").jsonObject
        .getValue("events").jsonArray.map { it.jsonObject }

private fun awaitBrowserState(cdp: ImeCdp, chromium: ImeChromium, label: String,
    matches: (JsonObject) -> Boolean): JsonObject {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
    while (true) {
        chromium.requireAlive()
        val snapshot = browserSnapshot(cdp)
        if (matches(snapshot)) return snapshot
        check(System.nanoTime() < deadline) { "Timed out: $label; last=$snapshot" }
        Thread.sleep(25)
    }
}

/** Only this fixture's unique-profile Chromium tree is ever owned or stopped. */
private class ImeChromium(fixture: NativeImeFixture, command: List<String>, val profile: Path) : AutoCloseable {
    val process: PortalProcess = fixture.process(command, "chromium", mapOf(
        "GTK_IM_MODULE" to "", "QT_IM_MODULE" to "", "QT_IM_MODULES" to "",
        "XMODIFIERS" to "", "CLUTTER_IM_MODULE" to "", "SDL_IM_MODULE" to "",
        "INPUT_METHOD" to "", "IMSETTINGS_MODULE" to "",
        "CHROMIUM_FLAGS" to "", "CHROME_FLAGS" to "", "CHROMIUM_USER_FLAGS" to "",
        "NO_AT_BRIDGE" to "1"))
    private val ownedChildren = ConcurrentHashMap<Long, ProcessHandle>()

    fun requireAlive() {
        snapshotChildren()
        check(process.isAlive) { "The owned Chromium exited; see chromium.log" }
    }

    private fun snapshotChildren() {
        ProcessHandle.of(process.pid).ifPresent { owner ->
            owner.descendants().use { stream -> stream.forEach { ownedChildren[it.pid()] = it } }
        }
    }

    override fun close() {
        snapshotChildren()
        var failure: Throwable? = null
        fun clean(action: () -> Unit) {
            try { action() } catch (error: Throwable) {
                failure?.addSuppressed(error) ?: run { failure = error }
            }
        }
        clean { process.close() }
        snapshotChildren()
        val children = ownedChildren.values.toList()
        for (child in children.asReversed()) clean { if (child.isAlive) child.destroy() }
        for (child in children.asReversed()) clean {
            if (child.isAlive) try {
                child.onExit().get(3, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                child.destroyForcibly()
                child.onExit().get(5, TimeUnit.SECONDS)
            }
        }
        clean { check(children.none { it.isAlive }) { "Owned Chromium render/GPU processes survived teardown" } }
        failure?.let { throw it }
    }
}

/** A bounded CDP transport reusing the toolkit pattern: observe/focus/barrier only. */
private class ImeCdp private constructor(private val client: HttpClient, private val transcript: Path) : AutoCloseable {
    private val writer = Files.newBufferedWriter(transcript)
    private val sequence = AtomicLong()
    private val pending = ConcurrentHashMap<Long, CompletableFuture<JsonObject>>()
    private val failure = AtomicReference<Throwable?>()
    private var socket: WebSocket? = null
    @Volatile private var closing = false

    private fun record(direction: String, value: String) = synchronized(writer) {
        writer.write("$direction $value")
        writer.newLine()
        writer.flush()
    }

    private fun failed(error: Throwable) {
        failure.compareAndSet(null, error)
        pending.values.forEach { it.completeExceptionally(error) }
    }

    private fun attach(endpoint: URI) {
        socket = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(30))
            .buildAsync(endpoint, object : WebSocket.Listener {
                private val text = StringBuilder()
                override fun onOpen(webSocket: WebSocket) { webSocket.request(1) }
                override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                    try {
                        text.append(data)
                        if (last) {
                            val raw = text.toString()
                            text.setLength(0)
                            record("<", raw)
                            val response = Json.parseToJsonElement(raw).jsonObject
                            response["id"]?.jsonPrimitive?.longOrNull?.let { pending.remove(it)?.complete(response) }
                        }
                    } catch (error: Throwable) {
                        failed(error)
                    }
                    webSocket.request(1)
                    return null
                }
                override fun onError(webSocket: WebSocket, error: Throwable) { failed(error) }
                override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
                    if (!closing) failed(IllegalStateException("CDP closed: $statusCode $reason; transcript=$transcript"))
                    return null
                }
            }).get(30, TimeUnit.SECONDS)
        call("Page.enable")
        call("Runtime.enable")
    }

    fun call(method: String, parameters: JsonObject = JsonObject(emptyMap())): JsonObject {
        failure.get()?.let { throw IllegalStateException("The owned CDP connection failed", it) }
        val id = sequence.incrementAndGet()
        val response = CompletableFuture<JsonObject>()
        pending[id] = response
        val request = buildJsonObject { put("id", id); put("method", method); put("params", parameters) }.toString()
        try {
            record(">", request)
            checkNotNull(socket).sendText(request, true).get(30, TimeUnit.SECONDS)
            return response.get(30, TimeUnit.SECONDS).also {
                check(it["error"] == null) { "CDP $method failed: $it" }
            }
        } finally {
            pending.remove(id)
        }
    }

    fun evaluate(expression: String): JsonElement {
        val result = call("Runtime.evaluate", buildJsonObject {
            put("expression", expression); put("returnByValue", true); put("awaitPromise", true)
        }).getValue("result").jsonObject
        check(result["exceptionDetails"] == null) { "Browser evaluation failed: $result" }
        return result.getValue("result").jsonObject["value"] ?: JsonNull
    }

    override fun close() {
        closing = true
        val connection = socket
        try {
            if (connection != null) {
                try { connection.sendClose(WebSocket.NORMAL_CLOSURE, "owned fixture complete").get(5, TimeUnit.SECONDS) }
                finally { connection.abort() }
            }
        } finally {
            failed(IllegalStateException("Owned CDP fixture closed"))
            client.close()
            synchronized(writer) { writer.close() }
        }
    }

    companion object {
        fun connect(chromium: ImeChromium, url: String, artifacts: Path): ImeCdp {
            val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
            var cdp: ImeCdp? = null
            try {
                val port = toolkitAwait("Chromium's owned DevToolsActivePort") {
                    chromium.requireAlive()
                    val path = chromium.profile.resolve("DevToolsActivePort")
                    if (!Files.isRegularFile(path)) null else Files.readAllLines(path)
                        .firstOrNull()?.toIntOrNull()?.takeIf { it in 1..65535 }
                }
                val target = toolkitAwait("the real input-method page's CDP target") {
                    chromium.requireAlive()
                    val response = try {
                        client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/json/list"))
                            .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString())
                    } catch (_: IOException) { return@toolkitAwait null }
                    check(response.statusCode() == 200) { "Owned Chromium target discovery failed: ${response.body()}" }
                    Json.parseToJsonElement(response.body()).jsonArray.map { it.jsonObject }.firstOrNull {
                        it["type"]?.jsonPrimitive?.content == "page" &&
                            it["url"]?.jsonPrimitive?.content == url &&
                            it["title"]?.jsonPrimitive?.content == BrowserTitle
                    }
                }
                val advertised = URI(target.getValue("webSocketDebuggerUrl").jsonPrimitive.content)
                check(advertised.scheme == "ws" && advertised.port == port &&
                    advertised.host in setOf("127.0.0.1", "localhost", "::1", "[::1]")) {
                    "Chromium advertised a non-loopback or unrelated debugger: $advertised" }
                val endpoint = URI("ws", null, "127.0.0.1", port, advertised.path, null, null)
                Files.writeString(artifacts.resolve("chromium-target.json"), target.toString())
                val connected = ImeCdp(client, artifacts.resolve("chromium-cdp.log")).also { cdp = it }
                connected.attach(endpoint)
                return connected
            } catch (error: Throwable) {
                try { cdp?.close() ?: client.close() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
                throw error
            }
        }
    }
}

/* ------------------------------ shared ---------------------------------- */

/** Physical nihao that must produce a real Pinyin preedit and candidate list. */
private fun typeNihaoWithPreedit(fixture: NativeImeFixture) {
    fixture.typeNihao()
    fixture.awaitNihao()
    fixture.host.await("a live engine preedit is visible") {
        session.inputMethod.uiState.value.preedit?.text?.isNotEmpty() == true
    }
}

/** A real touch tap on the tagged first candidate (你好) in the desktop popup. */
private fun selectNihaoCandidate(fixture: NativeImeFixture) {
    val host = fixture.host
    val index = host.onOwner {
        val candidates = assertNotNull(session.inputMethod.uiState.value.candidates)
        assertEquals("你好", candidates.items.first().text, "The live Pinyin engine must offer 你好 first")
        candidates.items.first().index
    }
    fixture.tapTag(ImeTags.candidate(index))
    host.await("the tapped candidate commits and clears preedit") {
        session.inputMethod.uiState.value.preedit?.text.isNullOrEmpty()
    }
}

private fun fixtureFile(fixture: NativeImeFixture, name: String): Path {
    val path = System.getenv("KONS_IME_FIXTURES")?.let { Path.of(it).resolve(name) }
        ?: fixture.repo.resolve("kons-shell/test/fixtures/inputmethod/$name")
    check(Files.isRegularFile(path)) { "Missing input-method fixture: $path" }
    return path
}

private fun JsonObject.field(name: String): String = getValue(name).jsonPrimitive.content

private fun JsonObject.editor(name: String): JsonObject =
    getValue("targets").jsonObject.getValue(name).jsonObject
