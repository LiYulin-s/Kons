package uk.yurin.kons.shell

import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Serves only the existing media page, never the repository or a user's files. */
internal class ToolkitHttpPage(fixture: Path) : AutoCloseable {
    private val html = Files.readAllBytes(fixture)
    private val executor = Executors.newSingleThreadExecutor { task -> Thread(task, "portal-toolkit-http").apply { isDaemon = true } }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val requests = AtomicInteger()
    val url: String get() = "http://127.0.0.1:${server.address.port}/browser.html"

    init {
        server.executor = executor
        server.createContext("/") { exchange ->
            exchange.use {
                if (it.requestMethod == "GET" && it.requestURI.rawPath == "/browser.html") {
                    requests.incrementAndGet()
                    it.responseHeaders.set("Content-Type", "text/html; charset=utf-8")
                    it.responseHeaders.set("Cache-Control", "no-store")
                    it.sendResponseHeaders(200, html.size.toLong())
                    it.responseBody.use { body -> body.write(html) }
                } else {
                    it.sendResponseHeaders(404, -1)
                }
            }
        }
        server.start()
    }

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
        check(executor.awaitTermination(5, TimeUnit.SECONDS)) { "The owned loopback page server did not stop" }
    }
}

/** The fresh profile prevents Chromium's process-singleton from contacting a host browser. */
internal class ToolkitChromium(private val profile: Path, url: String, environment: Map<String, String>, artifacts: Path) : AutoCloseable {
    val command = listOf(
        "/usr/bin/chromium", "--ozone-platform=wayland", "--user-data-dir=$profile", "--no-first-run",
        // Keep the GPU path native, but do not select Vulkan: Ozone Wayland rejects it.
        "--use-gl=angle", "--use-angle=gles", "--disable-features=Vulkan", "--enable-automation",
        "--enable-logging=stderr", "--vmodule=desktop_media_*=1,base_capturer_pipewire=1,screencast_portal=1",
        "--remote-debugging-address=127.0.0.1", "--remote-debugging-port=0", url,
    )
    private val log = artifacts.resolve("chromium.log")
    private val process = ProcessBuilder(command).apply {
        environment().clear()
        environment().putAll(environment)
        redirectError(log.toFile())
        redirectOutput(artifacts.resolve("chromium.stdout").toFile())
    }.start()
    val pid: Long get() = process.pid()
    val isAlive: Boolean get() = process.isAlive
    private val ownedChildren = ConcurrentHashMap<Long, ProcessHandle>()

    fun requireAlive() {
        process.descendants().use { descendants -> descendants.forEach { ownedChildren[it.pid()] = it } }
        check(isAlive) { "The sandbox-enabled Chromium process exited; see $log: ${Files.readString(log)}" }
    }

    fun observedArguments(cdp: ToolkitCdp): List<String> {
        requireAlive()
        val arguments = cdp.call("Browser.getBrowserCommandLine").getValue("result").jsonObject
            .getValue("arguments").jsonArray.map { it.jsonPrimitive.content }
        val forbidden = setOf("--no-sandbox", "--disable-setuid-sandbox", "--disable-gpu-sandbox",
            "--disable-seccomp-filter-sandbox", "--disable-namespace-sandbox", "--use-fake-device-for-media-stream",
            "--use-fake-ui-for-media-stream", "--auto-select-desktop-capture-source", "--auto-select-screen-capture-source",
            "--auto-select-window-capture-source-by-title", "--auto-select-tab-capture-source-by-title",
            "--auto-accept-this-tab-capture", "--headless")
        check(arguments.none { it.substringBefore('=') in forbidden } &&
            listOf("--user-data-dir=$profile", "--ozone-platform=wayland", "--use-gl=angle", "--use-angle=gles").all { it in arguments }) {
            "The actual Chromium command must retain its sandbox, real media/UI and owned Wayland/GLES profile: $arguments"
        }
        return arguments
    }

    override fun close() {
        var failure: Throwable? = null
        fun clean(action: () -> Unit) {
            try { action() } catch (error: Throwable) {
                val previous = failure
                if (previous == null) failure = error else previous.addSuppressed(error)
            }
        }
        // Snapshot before stopping the browser: only our unique-profile descendants are owned.
        process.descendants().use { descendants -> descendants.forEach { ownedChildren[it.pid()] = it } }
        val descendants = ownedChildren.values.toList()
        clean { process.outputStream.close() }
        clean { process.destroy() }
        clean {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                check(process.waitFor(5, TimeUnit.SECONDS)) { "Owned Chromium process did not exit" }
            }
        }
        for (child in descendants.asReversed()) clean { if (child.isAlive) child.destroy() }
        for (child in descendants.asReversed()) clean {
            if (child.isAlive) {
                try { child.onExit().get(3, TimeUnit.SECONDS) } catch (_: java.util.concurrent.TimeoutException) {
                    child.destroyForcibly()
                    child.onExit().get(5, TimeUnit.SECONDS)
                }
            }
        }
        clean { process.inputStream.close() }
        clean { process.errorStream.close() }
        clean { check(descendants.none { it.isAlive }) { "Owned Chromium renderer/GPU processes survived teardown" } }
        failure?.let { throw it }
    }
}

/** A bounded CDP request transport using only JDK HTTP/WebSocket, not a test browser dependency. */
internal class ToolkitCdp private constructor(private val client: HttpClient, private val transcript: Path) : AutoCloseable {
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
        socket = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(30)).buildAsync(endpoint, object : WebSocket.Listener {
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
        call("Log.enable")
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

    /** Input.dispatchMouseEvent supplies genuine browser user activation, not a permission override. */
    fun click(selector: String) {
        val position = evaluate("""
            (() => {
              const element = document.querySelector(${JsonPrimitive(selector)});
              if (!element || element.disabled) throw new Error("Missing or disabled browser control");
              element.scrollIntoView({block: "center"});
              const bounds = element.getBoundingClientRect();
              if (bounds.width <= 0 || bounds.height <= 0) throw new Error("Browser control has no hit area");
              return {x: bounds.x + bounds.width / 2, y: bounds.y + bounds.height / 2};
            })()
        """.trimIndent()).jsonObject
        for (type in listOf("mousePressed", "mouseReleased")) call("Input.dispatchMouseEvent", buildJsonObject {
            put("type", type); put("x", position.getValue("x").jsonPrimitive.double); put("y", position.getValue("y").jsonPrimitive.double)
            put("button", "left"); put("buttons", if (type == "mousePressed") 1 else 0); put("clickCount", 1)
        })
    }

    fun screenshot(path: Path) {
        val encoded = call("Page.captureScreenshot", buildJsonObject { put("format", "png"); put("fromSurface", true) })
            .getValue("result").jsonObject.getValue("data").jsonPrimitive.content
        writeToolkitPng(path, encoded)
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
        fun connect(chromium: ToolkitChromium, profile: Path, url: String, artifacts: Path): ToolkitCdp {
            val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
            var cdp: ToolkitCdp? = null
            try {
                val port = toolkitAwait("Chromium's private DevToolsActivePort") {
                    chromium.requireAlive()
                    val path = profile.resolve("DevToolsActivePort")
                    if (!Files.isRegularFile(path)) null else Files.readAllLines(path).firstOrNull()?.toIntOrNull()?.takeIf { it in 1..65535 }
                }
                val target = toolkitAwait("the real loopback media page's CDP target") {
                    chromium.requireAlive()
                    val response = try {
                        client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/json/list")).timeout(Duration.ofSeconds(10)).GET().build(),
                            HttpResponse.BodyHandlers.ofString())
                    } catch (_: IOException) { return@toolkitAwait null }
                    check(response.statusCode() == 200) { "Private Chromium target discovery failed: ${response.body()}" }
                    Json.parseToJsonElement(response.body()).jsonArray.map { it.jsonObject }.firstOrNull {
                        it["type"]?.jsonPrimitive?.content == "page" && it["url"]?.jsonPrimitive?.content == url &&
                            it["title"]?.jsonPrimitive?.content == "Kons portal media verification"
                    }
                }
                val advertised = URI(target.getValue("webSocketDebuggerUrl").jsonPrimitive.content)
                check(advertised.scheme == "ws" && advertised.port == port && advertised.host in setOf("127.0.0.1", "localhost", "::1", "[::1]")) {
                    "Chromium advertised a non-loopback or unrelated debugger: $advertised"
                }
                val endpoint = URI("ws", null, "127.0.0.1", port, advertised.path, null, null)
                Files.writeString(artifacts.resolve("chromium-target.json"), target.toString())
                val connected = ToolkitCdp(client, artifacts.resolve("chromium-cdp.log")).also { cdp = it }
                connected.attach(endpoint)
                return connected
            } catch (error: Throwable) {
                try { cdp?.close() ?: client.close() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
                throw error
            }
        }
    }
}

internal fun writeToolkitPng(path: Path, encoded: String) {
    val bytes = Base64.getDecoder().decode(encoded)
    check(bytes.size >= 24 && bytes.copyOfRange(0, 8).contentEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10))) {
        "The actual browser did not produce PNG evidence for $path"
    }
    Files.write(path, bytes)
}

internal fun <T : Any> toolkitAwait(label: String, observe: () -> T?): T {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
    while (true) {
        observe()?.let { return it }
        check(System.nanoTime() < deadline) { "Timed out waiting for $label" }
        Thread.sleep(20)
    }
}
