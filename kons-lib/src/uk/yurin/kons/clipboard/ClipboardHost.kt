package uk.yurin.kons.clipboard

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.skia.Image
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface
import uk.yurin.kons.scope.ClipboardControls
import uk.yurin.kons.scope.ClipboardItem
import uk.yurin.kons.scope.ClipboardItemKind
import uk.yurin.kons.scope.ClipboardState

/** Runtime policy for [ClipboardHost], updated reactively from applet preferences. */
data class ClipboardConfig(
    val maxItems: Int = 50,
    val ignoreSensitive: Boolean = true,
    val persistToDisk: Boolean = false,
    val keepAfterClientExit: Boolean = true,
    val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
    val maxItemBytes: Int = DEFAULT_MAX_ITEM_BYTES,
) {
    companion object {
        const val DEFAULT_MAX_TOTAL_BYTES: Long = 64L * 1024 * 1024
        const val DEFAULT_MAX_ITEM_BYTES: Int = 16 * 1024 * 1024
    }
}

/**
 * Session clipboard history host supporting text + image payloads, SHA-256
 * deduplication, pin preservation, sensitive-hint filtering, bounded memory
 * budgets, off-thread Skia thumbnails, and optional disk persistence.
 */
class ClipboardHost(
    parentScope: CoroutineScope,
    private val platform: ClipboardPlatform? = null,
    private val storageDir: Path? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) : ClipboardControls, AutoCloseable {
    private val job = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + job)
    private val ioMutex = Mutex()
    private val lock = Any()
    private val closed = AtomicBoolean(false)

    private var subscription: AutoCloseable? = null
    private var config: ClipboardConfig = ClipboardConfig()
    private var hydratedFromDisk = false
    private var nextId = 1L
    private var activeId: Long? = null
    private var paused = false

    private val records = ArrayList<EntryRecord>()
    private val thumbnails = HashMap<Long, ImageBitmap>()

    private val _state = MutableStateFlow(ClipboardState())
    override val state: StateFlow<ClipboardState> = _state.asStateFlow()

    fun start() {
        if (closed.get()) return
        platform?.setKeepAfterClientExit(config.keepAfterClientExit)
        if (subscription == null && platform != null) {
            subscription = platform.subscribe { capture ->
                ingestCapture(capture)
            }
        }
    }

    fun updateConfig(next: ClipboardConfig) {
        val prevPersist: Boolean
        val needsEviction: Boolean
        synchronized(lock) {
            prevPersist = config.persistToDisk
            needsEviction = next.maxItems < config.maxItems || next.maxTotalBytes < config.maxTotalBytes
            config = next
            if (needsEviction) {
                evictLocked()
                publishLocked()
            }
        }
        platform?.setKeepAfterClientExit(next.keepAfterClientExit)
        if (next.persistToDisk && !prevPersist && !hydratedFromDisk) {
            hydrateFromDiskAsync()
        } else if (next.persistToDisk && needsEviction) {
            schedulePersist()
        }
    }

    /** Manually ingests a captured Wayland selection event (also used directly in unit tests). */
    fun ingestCapture(capture: ClipboardCapture): Long? {
        if (closed.get()) return null
        val snapshotConfig: ClipboardConfig
        synchronized(lock) {
            if (paused) return null
            snapshotConfig = config
        }
        if (capture.bytes.isEmpty() || capture.bytes.size > snapshotConfig.maxItemBytes) return null
        if (capture.isSensitive && snapshotConfig.ignoreSensitive) return null

        val mime = capture.primaryMime.trim().ifEmpty { "text/plain;charset=utf-8" }
        val isImage = mime.startsWith("image/", ignoreCase = true)
        val kind = if (isImage) ClipboardItemKind.Image else ClipboardItemKind.Text
        val textPreview = if (isImage) {
            imageFormatLabel(mime)
        } else {
            val decoded = capture.bytes.toString(Charsets.UTF_8)
            if (decoded.isBlank()) return null
            buildTextPreview(decoded)
        }
        val sha = sha256Hex(capture.bytes)
        val now = clock()
        val id: Long
        val needsThumbnail: Boolean

        synchronized(lock) {
            if (paused) return null
            val existingIndex = records.indexOfFirst { it.sha256 == sha && it.kind == kind }
            if (existingIndex >= 0) {
                val existing = records[existingIndex]
                val updated = existing.copy(timestampMillis = now, mimeType = mime)
                records[existingIndex] = updated
                id = updated.id
                activeId = id
                needsThumbnail = kind == ClipboardItemKind.Image && !thumbnails.containsKey(id)
            } else {
                id = nextId++
                records += EntryRecord(
                    id = id,
                    sha256 = sha,
                    kind = kind,
                    mimeType = mime,
                    textPreview = textPreview,
                    bytes = capture.bytes.copyOf(),
                    timestampMillis = now,
                    pinned = false,
                    imageWidth = 0,
                    imageHeight = 0,
                )
                activeId = id
                evictLocked()
                needsThumbnail = kind == ClipboardItemKind.Image && records.any { it.id == id }
            }
            publishLocked()
        }

        if (needsThumbnail) {
            decodeThumbnailAsync(id, capture.bytes.copyOf())
        }
        if (snapshotConfig.persistToDisk) {
            schedulePersist()
        }
        return id
    }

    override fun copyText(text: String) {
        if (closed.get() || text.isEmpty()) return
        val bytes = text.toByteArray(Charsets.UTF_8)
        val offers = buildOffers(ClipboardItemKind.Text, "text/plain;charset=utf-8", bytes)
        platform?.publishSelection(offers)
        val capture = ClipboardCapture(
            mimeTypes = offers.keys.toList(),
            primaryMime = "text/plain;charset=utf-8",
            bytes = bytes,
            isSensitive = false,
        )
        // Record even if automatic capture is paused, since this was an explicit user action.
        val prevPaused: Boolean
        synchronized(lock) {
            prevPaused = paused
            paused = false
        }
        try {
            ingestCapture(capture)
        } finally {
            synchronized(lock) {
                paused = prevPaused
                publishLocked()
            }
        }
    }

    override fun select(id: Long): Boolean {
        if (closed.get()) return false
        val offers: Map<String, ByteArray>
        val shouldPersist: Boolean
        synchronized(lock) {
            val idx = records.indexOfFirst { it.id == id }
            if (idx < 0) return false
            val record = records[idx]
            val updated = record.copy(timestampMillis = clock())
            records[idx] = updated
            activeId = id
            offers = buildOffers(updated.kind, updated.mimeType, updated.bytes)
            shouldPersist = config.persistToDisk
            publishLocked()
        }
        platform?.publishSelection(offers)
        if (shouldPersist) schedulePersist()
        return true
    }

    override fun togglePin(id: Long) {
        if (closed.get()) return
        val shouldPersist: Boolean
        synchronized(lock) {
            val idx = records.indexOfFirst { it.id == id }
            if (idx < 0) return
            val record = records[idx]
            records[idx] = record.copy(pinned = !record.pinned)
            evictLocked()
            shouldPersist = config.persistToDisk
            publishLocked()
        }
        if (shouldPersist) schedulePersist()
    }

    override fun remove(id: Long) {
        if (closed.get()) return
        val shouldPersist: Boolean
        synchronized(lock) {
            val removed = records.removeIf { it.id == id }
            if (!removed) return
            thumbnails.remove(id)
            if (activeId == id) activeId = null
            shouldPersist = config.persistToDisk
            publishLocked()
        }
        if (shouldPersist) schedulePersist()
    }

    override fun clearUnpinned() {
        if (closed.get()) return
        val shouldPersist: Boolean
        synchronized(lock) {
            val removedIds = records.filterNot { it.pinned }.map { it.id }.toSet()
            if (removedIds.isEmpty()) return
            records.removeAll { it.id in removedIds }
            removedIds.forEach(thumbnails::remove)
            if (activeId in removedIds) activeId = null
            shouldPersist = config.persistToDisk
            publishLocked()
        }
        if (shouldPersist) schedulePersist()
    }

    override fun clearAll() {
        if (closed.get()) return
        val shouldPersist: Boolean
        synchronized(lock) {
            records.clear()
            thumbnails.clear()
            activeId = null
            shouldPersist = config.persistToDisk
            publishLocked()
        }
        platform?.clearSelection()
        if (shouldPersist) schedulePersist()
    }

    override fun setPaused(paused: Boolean) {
        if (closed.get()) return
        synchronized(lock) {
            if (this.paused == paused) return
            this.paused = paused
            publishLocked()
        }
    }

    override fun thumbnail(id: Long): ImageBitmap? = synchronized(lock) { thumbnails[id] }

    /** Suspends until any queued persistence / thumbnail work completes (useful in tests). */
    suspend fun flushIo() {
        ioMutex.withLock { }
    }

    /** Synchronously hydrates persisted entries on the IO dispatcher if persistence is enabled. */
    suspend fun hydrateFromDisk() {
        val dir = storageDir ?: return
        ioMutex.withLock {
            val manifestPath = dir.resolve(MANIFEST_NAME)
            val blobsDir = dir.resolve(BLOBS_DIR)
            if (!Files.isRegularFile(manifestPath)) {
                hydratedFromDisk = true
                return
            }
            val parsed = runCatching {
                json.decodeFromString<PersistedHistory>(Files.readString(manifestPath))
            }.getOrNull() ?: return
            val loaded = ArrayList<Pair<EntryRecord, Boolean>>()
            for (meta in parsed.entries) {
                if (meta.sha256.isBlank() || !meta.sha256.all { it in '0'..'9' || it in 'a'..'f' }) continue
                val blob = blobsDir.resolve("${meta.sha256}.bin")
                if (!Files.isRegularFile(blob)) continue
                val bytes = runCatching { Files.readAllBytes(blob) }.getOrNull() ?: continue
                if (bytes.isEmpty() || bytes.size > config.maxItemBytes) continue
                loaded += EntryRecord(
                    id = 0L,
                    sha256 = meta.sha256,
                    kind = meta.kind,
                    mimeType = meta.mimeType,
                    textPreview = meta.textPreview,
                    bytes = bytes,
                    timestampMillis = meta.timestampMillis,
                    pinned = meta.pinned,
                    imageWidth = meta.imageWidth,
                    imageHeight = meta.imageHeight,
                ) to (meta.kind == ClipboardItemKind.Image)
            }
            val toDecode = ArrayList<Pair<Long, ByteArray>>()
            synchronized(lock) {
                hydratedFromDisk = true
                val existingHashes = records.mapTo(HashSet()) { it.sha256 to it.kind }
                for ((record, isImage) in loaded) {
                    if ((record.sha256 to record.kind) in existingHashes) continue
                    val assignedId = nextId++
                    records += record.copy(id = assignedId)
                    existingHashes += record.sha256 to record.kind
                    if (isImage) toDecode += assignedId to record.bytes
                }
                evictLocked()
                publishLocked()
            }
            for ((id, bytes) in toDecode) {
                decodeThumbnailNow(id, bytes)
            }
        }
    }

    private fun hydrateFromDiskAsync() {
        scope.launch(Dispatchers.IO) {
            try {
                hydrateFromDisk()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Corrupt disk state must never crash the session.
            }
        }
    }

    private fun schedulePersist() {
        val dir = storageDir ?: return
        scope.launch(Dispatchers.IO) {
            try {
                persistSnapshot(dir)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Best-effort disk persistence.
            }
        }
    }

    private suspend fun persistSnapshot(dir: Path) {
        ioMutex.withLock {
            val snapshot: List<EntryRecord>
            synchronized(lock) {
                if (!config.persistToDisk) return
                snapshot = records.toList()
            }
            val blobsDir = dir.resolve(BLOBS_DIR)
            Files.createDirectories(blobsDir)
            val keptFiles = HashSet<String>(snapshot.size)
            val metas = snapshot.map { rec ->
                val filename = "${rec.sha256}.bin"
                keptFiles += filename
                val target = blobsDir.resolve(filename)
                if (!Files.exists(target)) {
                    val tmp = Files.createTempFile(blobsDir, ".clip-", ".tmp")
                    try {
                        Files.write(tmp, rec.bytes)
                        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    } finally {
                        Files.deleteIfExists(tmp)
                    }
                }
                PersistedEntry(
                    sha256 = rec.sha256,
                    kind = rec.kind,
                    mimeType = rec.mimeType,
                    textPreview = rec.textPreview,
                    byteSize = rec.bytes.size,
                    timestampMillis = rec.timestampMillis,
                    pinned = rec.pinned,
                    imageWidth = rec.imageWidth,
                    imageHeight = rec.imageHeight,
                )
            }
            val manifestTarget = dir.resolve(MANIFEST_NAME)
            val tmpManifest = Files.createTempFile(dir, ".history-", ".tmp")
            try {
                Files.writeString(tmpManifest, json.encodeToString(PersistedHistory(metas)))
                Files.move(tmpManifest, manifestTarget, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(tmpManifest)
            }
            Files.list(blobsDir).use { stream ->
                stream.forEach { file ->
                    val name = file.fileName.toString()
                    if (name.endsWith(".bin") && name !in keptFiles) {
                        runCatching { Files.deleteIfExists(file) }
                    }
                }
            }
        }
    }

    private fun decodeThumbnailAsync(id: Long, bytes: ByteArray) {
        scope.launch(Dispatchers.IO) {
            try {
                decodeThumbnailNow(id, bytes)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Invalid image bytes degrade cleanly to metadata-only row.
            }
        }
    }

    private fun decodeThumbnailNow(id: Long, bytes: ByteArray) {
        val decoded = decodeDownscaledImage(bytes, THUMBNAIL_MAX_PX) ?: return
        synchronized(lock) {
            val idx = records.indexOfFirst { it.id == id }
            if (idx < 0) return
            val existing = records[idx]
            records[idx] = existing.copy(
                imageWidth = decoded.originalWidth,
                imageHeight = decoded.originalHeight,
            )
            thumbnails[id] = decoded.thumbnail
            publishLocked()
        }
    }

    private fun evictLocked() {
        val maxCount = config.maxItems.coerceAtLeast(1)
        val maxBytes = config.maxTotalBytes.coerceAtLeast(1024L)

        fun totalBytes(): Long = records.sumOf { it.bytes.size.toLong() }

        // Evict oldest unpinned entries first until within both count and byte budgets.
        while (records.size > maxCount || totalBytes() > maxBytes) {
            val victim = records
                .withIndex()
                .filter { !it.value.pinned }
                .minWithOrNull(compareBy<IndexedValue<EntryRecord>> { it.value.timestampMillis }.thenBy { it.value.id })
                ?: break
            val removed = records.removeAt(victim.index)
            thumbnails.remove(removed.id)
            if (activeId == removed.id) activeId = null
        }
        // Hard safety cap even if all entries are pinned and exceed total byte budget.
        while (totalBytes() > maxBytes && records.size > 1) {
            val victim = records
                .withIndex()
                .minWithOrNull(compareBy<IndexedValue<EntryRecord>> { it.value.timestampMillis }.thenBy { it.value.id })
                ?: break
            val removed = records.removeAt(victim.index)
            thumbnails.remove(removed.id)
            if (activeId == removed.id) activeId = null
        }
    }

    private fun publishLocked() {
        val sorted = records
            .sortedWith(
                compareByDescending<EntryRecord> { it.pinned }
                    .thenByDescending { it.timestampMillis }
                    .thenByDescending { it.id },
            )
            .map { rec ->
                ClipboardItem(
                    id = rec.id,
                    kind = rec.kind,
                    mimeType = rec.mimeType,
                    textPreview = rec.textPreview,
                    byteSize = rec.bytes.size,
                    timestampMillis = rec.timestampMillis,
                    pinned = rec.pinned,
                    imageWidth = rec.imageWidth,
                    imageHeight = rec.imageHeight,
                )
            }
        _state.value = ClipboardState(
            items = sorted,
            activeItemId = activeId,
            paused = paused,
        )
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        subscription?.close()
        subscription = null
        scope.cancel()
        synchronized(lock) {
            thumbnails.clear()
        }
    }

    suspend fun awaitClosed() {
        job.join()
    }

    private data class EntryRecord(
        val id: Long,
        val sha256: String,
        val kind: ClipboardItemKind,
        val mimeType: String,
        val textPreview: String,
        val bytes: ByteArray,
        val timestampMillis: Long,
        val pinned: Boolean,
        val imageWidth: Int,
        val imageHeight: Int,
    )

    @Serializable
    private data class PersistedEntry(
        val sha256: String,
        val kind: ClipboardItemKind,
        val mimeType: String,
        val textPreview: String,
        val byteSize: Int,
        val timestampMillis: Long,
        val pinned: Boolean = false,
        val imageWidth: Int = 0,
        val imageHeight: Int = 0,
    )

    @Serializable
    private data class PersistedHistory(
        val entries: List<PersistedEntry> = emptyList(),
    )

    private data class DecodedThumbnail(
        val originalWidth: Int,
        val originalHeight: Int,
        val thumbnail: ImageBitmap,
    )

    companion object {
        private const val MANIFEST_NAME = "history.json"
        private const val BLOBS_DIR = "blobs"
        private const val THUMBNAIL_MAX_PX = 320
        private const val MAX_PREVIEW_CHARS = 240
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        private fun buildOffers(kind: ClipboardItemKind, mimeType: String, bytes: ByteArray): Map<String, ByteArray> =
            when (kind) {
                ClipboardItemKind.Image -> linkedMapOf(mimeType to bytes)
                ClipboardItemKind.Text -> linkedMapOf(
                    "text/plain;charset=utf-8" to bytes,
                    "UTF8_STRING" to bytes,
                    "text/plain" to bytes,
                )
            }

        private fun buildTextPreview(raw: String): String {
            val normalized = raw
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .trim()
            return if (normalized.length <= MAX_PREVIEW_CHARS) {
                normalized
            } else {
                normalized.take(MAX_PREVIEW_CHARS) + "…"
            }
        }

        private fun imageFormatLabel(mime: String): String =
            mime.substringAfter('/', "image").substringBefore(';').uppercase() + " image"

        private fun sha256Hex(bytes: ByteArray): String =
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

        private fun decodeDownscaledImage(bytes: ByteArray, maxDim: Int): DecodedThumbnail? = runCatching {
            Image.makeFromEncoded(bytes).use { image ->
                val origW = image.width
                val origH = image.height
                if (origW <= 0 || origH <= 0) return null
                val scale = minOf(1f, maxDim.toFloat() / maxOf(origW, origH).toFloat())
                val targetW = (origW * scale).roundToInt().coerceAtLeast(1)
                val targetH = (origH * scale).roundToInt().coerceAtLeast(1)
                val bitmap = if (targetW == origW && targetH == origH) {
                    image.toComposeImageBitmap()
                } else {
                    Surface.makeRasterN32Premul(targetW, targetH).use { surface ->
                        Paint().use { paint ->
                            paint.isAntiAlias = true
                            surface.canvas.drawImageRect(
                                image = image,
                                src = Rect.makeWH(origW.toFloat(), origH.toFloat()),
                                dst = Rect.makeWH(targetW.toFloat(), targetH.toFloat()),
                                samplingMode = SamplingMode.LINEAR,
                                paint = paint,
                                strict = false,
                            )
                        }
                        surface.makeImageSnapshot().use { it.toComposeImageBitmap() }
                    }
                }
                DecodedThumbnail(origW, origH, bitmap)
            }
        }.getOrNull()
    }
}
