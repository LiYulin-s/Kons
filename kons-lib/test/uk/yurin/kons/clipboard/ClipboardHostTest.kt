package uk.yurin.kons.clipboard

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Color4f
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Surface
import org.junit.jupiter.api.io.TempDir
import uk.yurin.kons.scope.ClipboardItemKind

private class FakeClipboardPlatform : ClipboardPlatform {
    var listener: ((ClipboardCapture) -> Unit)? = null
    val published = mutableListOf<Map<String, ByteArray>>()
    var clearedCount = 0
    var keepOnExit = true

    override fun subscribe(listener: (ClipboardCapture) -> Unit): AutoCloseable {
        this.listener = listener
        return AutoCloseable { if (this.listener === listener) this.listener = null }
    }

    override fun publishSelection(offers: Map<String, ByteArray>) {
        published += offers
    }

    override fun clearSelection() {
        clearedCount++
    }

    override fun setKeepAfterClientExit(enabled: Boolean) {
        keepOnExit = enabled
    }
}

class ClipboardHostTest {
    @TempDir
    lateinit var tempDir: Path

    private fun samplePngBytes(width: Int = 64, height: Int = 48): ByteArray {
        return Surface.makeRasterN32Premul(width, height).use { surface ->
            Paint().use { paint ->
                paint.color4f = Color4f(0.2f, 0.7f, 0.9f, 1f)
                surface.canvas.drawPaint(paint)
            }
            surface.makeImageSnapshot().use { img ->
                img.encodeToData(EncodedImageFormat.PNG)!!.use { it.bytes }
            }
        }
    }

    @Test
    fun recordsTextDeduplicatesPinsAndProtectsSensitiveOffers() = runBlocking {
        val job = SupervisorJob()
        val scope = CoroutineScope(Dispatchers.Default + job)
        var now = 1_000L
        val platform = FakeClipboardPlatform()
        val host = ClipboardHost(scope, platform = platform, clock = { now })
        host.start()
        try {
            val id1 = assertNotNull(
                host.ingestCapture(
                    ClipboardCapture(
                        mimeTypes = listOf("text/plain;charset=utf-8"),
                        primaryMime = "text/plain;charset=utf-8",
                        bytes = "hello world".toByteArray(),
                        isSensitive = false,
                    ),
                ),
            )
            now += 100L
            // Sensitive password manager copy must be ignored by default.
            val secretId = host.ingestCapture(
                ClipboardCapture(
                    mimeTypes = listOf("text/plain;charset=utf-8", "x-kde-passwordManagerHint"),
                    primaryMime = "text/plain;charset=utf-8",
                    bytes = "super-secret-password".toByteArray(),
                    isSensitive = true,
                ),
            )
            assertNull(secretId)
            assertEquals(1, host.state.value.items.size)

            now += 100L
            val id2 = assertNotNull(
                host.ingestCapture(
                    ClipboardCapture(
                        mimeTypes = listOf("text/plain"),
                        primaryMime = "text/plain",
                        bytes = "second clip".toByteArray(),
                        isSensitive = false,
                    ),
                ),
            )
            assertEquals(listOf(id2, id1), host.state.value.items.map { it.id })

            // Pin id1 so it stays at top and survives clearUnpinned.
            host.togglePin(id1)
            assertEquals(listOf(id1, id2), host.state.value.items.map { it.id })
            assertTrue(host.state.value.items.first().pinned)

            // Re-copying id1 deduplicates and preserves pin.
            now += 100L
            val dupId = host.ingestCapture(
                ClipboardCapture(
                    mimeTypes = listOf("text/plain;charset=utf-8"),
                    primaryMime = "text/plain;charset=utf-8",
                    bytes = "hello world".toByteArray(),
                    isSensitive = false,
                ),
            )
            assertEquals(id1, dupId)
            assertEquals(2, host.state.value.items.size)

            // Selecting id2 re-publishes it to the Wayland clipboard.
            assertTrue(host.select(id2))
            assertEquals(1, platform.published.size)
            assertEquals("second clip", platform.published.last()["text/plain;charset=utf-8"]?.decodeToString())

            host.clearUnpinned()
            assertEquals(listOf(id1), host.state.value.items.map { it.id })

            host.clearAll()
            assertTrue(host.state.value.items.isEmpty())
            assertEquals(1, platform.clearedCount)
        } finally {
            host.close()
            host.awaitClosed()
            job.cancelAndJoin()
        }
    }

    @Test
    fun capturesImagesDecodesThumbnailAndPersistsAcrossRestart() = runBlocking {
        val job = SupervisorJob()
        val scope = CoroutineScope(Dispatchers.Default + job)
        val storage = tempDir.resolve("clipboard")
        val png = samplePngBytes(640, 480)
        val host1 = ClipboardHost(scope, storageDir = storage)
        try {
            host1.updateConfig(ClipboardConfig(maxItems = 20, persistToDisk = true))
            val imgId = assertNotNull(
                host1.ingestCapture(
                    ClipboardCapture(
                        mimeTypes = listOf("image/png"),
                        primaryMime = "image/png",
                        bytes = png,
                        isSensitive = false,
                    ),
                ),
            )
            // Wait briefly for IO thumbnail decode & persistence.
            var waited = 0
            while (host1.thumbnail(imgId) == null && waited < 100) {
                kotlinx.coroutines.delay(15)
                waited++
            }
            host1.flushIo()
            val item = host1.state.value.items.single()
            assertEquals(ClipboardItemKind.Image, item.kind)
            assertEquals(640, item.imageWidth)
            assertEquals(480, item.imageHeight)
            val thumb = assertNotNull(host1.thumbnail(imgId))
            assertTrue(thumb.width <= 320 && thumb.height <= 320)
        } finally {
            host1.close()
            host1.awaitClosed()
        }

        val host2 = ClipboardHost(scope, storageDir = storage)
        try {
            host2.updateConfig(ClipboardConfig(maxItems = 20, persistToDisk = true))
            host2.hydrateFromDisk()
            assertEquals(1, host2.state.value.items.size)
            val restored = host2.state.value.items.single()
            assertEquals(ClipboardItemKind.Image, restored.kind)
            assertEquals(640, restored.imageWidth)
            assertNotNull(host2.thumbnail(restored.id))
        } finally {
            host2.close()
            host2.awaitClosed()
            job.cancelAndJoin()
        }
    }

    @Test
    fun enforcesMaxItemsWhilePreservingPinnedEntries() = runBlocking {
        val job = SupervisorJob()
        val scope = CoroutineScope(Dispatchers.Default + job)
        var now = 100L
        val host = ClipboardHost(scope, clock = { now++ })
        try {
            host.updateConfig(ClipboardConfig(maxItems = 3))
            val pinnedId = assertNotNull(
                host.ingestCapture(ClipboardCapture(listOf("text/plain"), "text/plain", "keep me".toByteArray(), false)),
            )
            host.togglePin(pinnedId)
            for (i in 1..5) {
                host.ingestCapture(ClipboardCapture(listOf("text/plain"), "text/plain", "clip-$i".toByteArray(), false))
            }
            val items = host.state.value.items
            assertEquals(3, items.size)
            assertTrue(items.any { it.id == pinnedId && it.pinned })
            assertFalse(items.any { it.textPreview == "clip-1" })
        } finally {
            host.close()
            host.awaitClosed()
            job.cancelAndJoin()
        }
    }
}
