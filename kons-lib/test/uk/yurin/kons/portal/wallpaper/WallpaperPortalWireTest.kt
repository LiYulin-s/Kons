package uk.yurin.kons.portal.wallpaper

import java.io.StringReader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Data
import org.jetbrains.skia.Surface
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.w3c.dom.Element
import org.xml.sax.InputSource
import uk.yurin.kons.dbus.DbusFailure
import uk.yurin.kons.preferences.PreferenceStore
import uk.yurin.kons.portal.backend.PortalBackendService
import uk.yurin.kons.portal.dialog.PortalDecision
import uk.yurin.kons.portal.dialog.PortalDialogHost
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.portal.support.PortalBusClient
import uk.yurin.kons.portal.support.PortalWireMessage
import uk.yurin.kons.portal.support.PrivatePortalBus
import uk.yurin.kons.portal.support.PrivatePortalClients

class WallpaperPortalWireTest {
    @TempDir lateinit var temporary: Path

    @Test
    fun realWireHasOnlyUnsignedResponseAndNoPreviewHintCanSkipConsent() = runBlocking {
        withTimeout(30_000) {
            val bus = PrivatePortalBus.start()
            val clients = bus.own(PrivatePortalClients.start(bus))
            val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            val ownerJob = SupervisorJob()
            val owner = CoroutineScope(dispatcher + ownerJob)
            val persistenceJob = SupervisorJob()
            val preferences = PreferenceStore(CoroutineScope(Dispatchers.IO + persistenceJob), temporary.resolve("wallpaper.preferences_pb").toFile())
            val dialogs = PortalDialogHost(owner)
            val applied = AtomicInteger()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val source = temporary.resolve("原 图.no-extension")
            Surface.makeRasterN32Premul(12, 8).use { surface ->
                surface.canvas.clear(0xff226688.toInt())
                surface.makeImageSnapshot().use { image ->
                    assertNotNull(image.encodeToData()).use { Files.write(source, it.bytes) }
                }
            }
            val capability = WallpaperPortalCapabilities(
                prepare = { uri -> withContext(Dispatchers.IO) {
                    val path = Path.of(java.net.URI(uri))
                    val encoded = Files.readAllBytes(path)
                    Data.makeFromBytes(encoded).use { data -> Codec.makeFromData(data).use { codec ->
                        codec.readPixels().use { pixels ->
                            PortalWallpaperImage(path.fileName.toString(), encoded, pixels.width, pixels.height, codec.encodedImageFormat.name.lowercase())
                        }
                    } }
                } },
                apply = {
                    withContext(NonCancellable) {
                        entered.complete(Unit)
                        release.await()
                        preferences.writeRaw(mapOf("settings" to "committed", "wallpaper.mesh" to source.toString(), "launcher.default" to "unchanged"))
                        applied.incrementAndGet()
                        Result.success(Unit)
                    }
                },
            )
            val backend = withContext(dispatcher) {
                PortalBackendService(owner, dialogs, wallpaper = capability, connectionFactory = bus::connect)
            }
            fun set(handle: String, target: String = "background", caller: PortalBusClient = clients.frontend, preview: Boolean = false) = caller.command("call") {
                put("path", PortalBackendService.OBJECT_PATH)
                put("interface", "org.freedesktop.impl.portal.Wallpaper")
                put("member", "SetWallpaperURI")
                put("signature", "osssa{sv}")
                put("args", buildJsonArray {
                    add(handle); add("org.example.Wallpaper"); add(""); add(source.toUri().toASCIIString())
                    add(buildJsonObject { put("show-preview", preview); put("set-on", target) })
                })
            }
            suspend fun awaitPrompt(handle: String): PortalPrompt.Wallpaper = withContext(dispatcher) {
                assertIs<PortalPrompt.Wallpaper>(dialogs.prompt.first { it?.identity?.handle == handle })
            }
            suspend fun close(handle: String) {
                clients.frontend.command("call") {
                    put("path", handle); put("interface", "org.freedesktop.impl.portal.Request"); put("member", "Close")
                }.await()
            }
            fun response(reply: PortalWireMessage, expected: UInt) {
                assertEquals("u", reply.signature)
                assertEquals(1, reply.values.size)
                assertEquals(expected, reply.values.single().jsonPrimitive.content.toUInt())
            }
            try {
                assertEquals(1u, clients.frontend.requestName("org.freedesktop.portal.Desktop"))
                assertTrue(withContext(dispatcher) { backend.start() }.isSuccess)
                val introspection = clients.observer.command("call") {
                    put("path", PortalBackendService.OBJECT_PATH)
                    put("interface", "org.freedesktop.DBus.Introspectable"); put("member", "Introspect")
                }.await().values.single().jsonPrimitive.content
                val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(InputSource(StringReader(introspection)))
                val interfaces = document.getElementsByTagName("interface")
                val wallpaper = (0 until interfaces.length).map { interfaces.item(it) as Element }
                    .single { it.getAttribute("name") == "org.freedesktop.impl.portal.Wallpaper" }
                assertEquals(0, wallpaper.getElementsByTagName("property").length, "Wallpaper does not declare a version property")
                val args = wallpaper.getElementsByTagName("arg")
                val output = (0 until args.length).map { args.item(it) as Element }.filter { it.getAttribute("direction") == "out" }
                assertEquals(listOf("u"), output.map { it.getAttribute("type") })
                assertEquals(listOf("response"), output.map { it.getAttribute("name") })

                val denied = kotlin.test.assertFailsWith<DbusFailure> { set(path("stranger"), caller = clients.stranger).await() }
                assertEquals("org.freedesktop.DBus.Error.AccessDenied", denied.name)
                val cancelledHandle = path("cancelled")
                val cancelled = set(cancelledHandle)
                val pending = awaitPrompt(cancelledHandle)
                assertEquals(PortalWallpaperTarget.Background, pending.target)
                assertEquals(12, pending.image.width)
                assertFalse(cancelled.isCompleted, "show-preview=false still waits for user consent")
                assertEquals(0, applied.get())
                assertTrue(preferences.strings().isEmpty())
                close(cancelledHandle)
                response(cancelled.await(), 1u)
                assertEquals(0, applied.get())

                for (target in listOf("lockscreen", "both")) {
                    val handle = path(target)
                    val request = set(handle, target)
                    assertEquals(target, awaitPrompt(handle).target.wireName)
                    withContext(dispatcher) { dialogs.complete(handle, PortalDecision.Wallpaper) }
                    response(request.await(), 2u)
                    assertEquals(0, applied.get(), "unsupported targets cannot silently change the background")
                }
                val acceptedHandle = path("accepted")
                val accepted = set(acceptedHandle)
                awaitPrompt(acceptedHandle)
                withContext(dispatcher) { dialogs.complete(acceptedHandle, PortalDecision.Wallpaper) }
                entered.await()
                assertFalse(accepted.isCompleted, "a user click is not resource completion")
                release.complete(Unit)
                response(accepted.await(), 0u)
                assertEquals(1, applied.get())
                assertEquals("committed", preferences.raw("settings"))
                withContext(dispatcher) { assertNull(dialogs.prompt.value) }
            } finally {
                release.complete(Unit)
                withContext(dispatcher) { backend.close() }
                backend.awaitClosed()
                ownerJob.cancelAndJoin()
                persistenceJob.cancelAndJoin()
                dispatcher.close()
                bus.close()
            }
        }
    }

    private fun path(name: String) = "/org/freedesktop/portal/desktop/request/wallpaper/$name"
}
