package uk.yurin.wlroots

import java.io.ByteArrayOutputStream
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import uk.yurin.wlroots.ffm.SignalListener
import uk.yurin.wlroots.ffm.allocateCString
import uk.yurin.wlroots.ffm.cStringOrNull
import uk.yurin.wlroots.ffm.generated.WlrootsNative
import uk.yurin.wlroots.ffm.generated.pollfd
import uk.yurin.wlroots.ffm.generated.wl_array
import uk.yurin.wlroots.ffm.generated.wlr_data_source
import uk.yurin.wlroots.ffm.generated.wlr_data_source_impl
import uk.yurin.wlroots.ffm.generated.wlr_seat
import uk.yurin.wlroots.ffm.isNullAddress

/** Captured selection payload read asynchronously from a Wayland client data source. */
data class ClipboardCaptureEvent(
    val mimeTypes: List<String>,
    val primaryMime: String,
    val bytes: ByteArray,
    val isSensitive: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ClipboardCaptureEvent) return false
        return mimeTypes == other.mimeTypes &&
            primaryMime == other.primaryMime &&
            bytes.contentEquals(other.bytes) &&
            isSensitive == other.isSensitive
    }

    override fun hashCode(): Int {
        var result = mimeTypes.hashCode()
        result = 31 * result + primaryMime.hashCode()
        result = 31 * result + bytes.contentHashCode()
        result = 31 * result + isSensitive.hashCode()
        return result
    }
}

/**
 * Backend-owned native Wayland clipboard bridge.
 *
 * Observes `wlr_seat.events.set_selection`, asynchronously reads the best offered
 * MIME payload over a non-blocking pipe so the compositor loop never stalls,
 * publishes compositor-owned `wlr_data_source` instances for history re-selection,
 * and optionally preserves the latest non-sensitive selection when its source
 * client exits.
 */
class WlrootsClipboard internal constructor(
    private val backend: WlrootsBackend,
    private val seatPtr: MemorySegment,
) : AutoCloseable {
    private val implArena = Arena.ofShared()
    private val implStruct: MemorySegment = implArena.allocate(wlr_data_source_impl.layout())
    private val activeSources = ConcurrentHashMap<Long, CompositorDataSource>()
    private val ioExecutor: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "kons-clipboard-io").apply { isDaemon = true }
    }

    private var setSelectionListener: SignalListener? = null
    private var sourceDestroyListener: SignalListener? = null
    private var closed = false

    private val captureGeneration = AtomicLong(0L)
    private var observedClientSourceAddr: Long = 0L
    private var lastClientSourceAddr: Long = 0L
    private var lastClientOffers: Map<String, ByteArray>? = null
    private var lastClientSensitive: Boolean = false
    private var exitedClientSourceAddr: Long = 0L

    @Volatile
    var keepAfterClientExit: Boolean = true

    @Volatile
    var captureListener: ((ClipboardCaptureEvent) -> Unit)? = null

    init {
        backend.assertThread()
        val sendStub = wlr_data_source_impl.send.allocate(
            wlr_data_source_impl.send.Function { sourcePtr, mimePtr, fd ->
                handleSourceSend(sourcePtr, mimePtr, fd)
            },
            implArena,
        )
        val destroyStub = wlr_data_source_impl.destroy.allocate(
            wlr_data_source_impl.destroy.Function { sourcePtr ->
                handleSourceDestroy(sourcePtr)
            },
            implArena,
        )
        wlr_data_source_impl.send(implStruct, sendStub)
        wlr_data_source_impl.accept(implStruct, MemorySegment.NULL)
        wlr_data_source_impl.destroy(implStruct, destroyStub)
        wlr_data_source_impl.dnd_drop(implStruct, MemorySegment.NULL)
        wlr_data_source_impl.dnd_finish(implStruct, MemorySegment.NULL)
        wlr_data_source_impl.dnd_action(implStruct, MemorySegment.NULL)

        val seatEvents = wlr_seat.events(seatPtr)
        setSelectionListener = attach(wlr_seat.events.set_selection(seatEvents)) {
            handleSetSelection()
        }
    }

    /** Publishes a compositor-owned clipboard selection offering [offers] (MIME type -> bytes). */
    fun publishSelection(offers: Map<String, ByteArray>): Boolean {
        backend.assertThread()
        if (closed || offers.isEmpty()) return false
        val sourceArena = Arena.ofShared()
        var committed = false
        try {
            val sourcePtr = sourceArena.allocate(wlr_data_source.layout())
            WlrootsNative.wlr_data_source_init(sourcePtr, implStruct)
            val mimeArray = wlr_data_source.mime_types(sourcePtr)
            for (mime in offers.keys) {
                if (mime.isBlank() || '\u0000' in mime) continue
                val dup = Arena.ofConfined().use { tmp ->
                    WlrootsNative.strdup(tmp.allocateCString(mime))
                }
                if (dup.isNullAddress()) continue
                val slot = WlrootsNative.wl_array_add(mimeArray, ValueLayout.ADDRESS.byteSize())
                if (slot.isNullAddress()) {
                    WlrootsNative.free(dup)
                    continue
                }
                slot.reinterpret(ValueLayout.ADDRESS.byteSize()).set(ValueLayout.ADDRESS, 0L, dup)
            }
            val addr = sourcePtr.address()
            activeSources[addr] = CompositorDataSource(sourceArena, offers)
            committed = true
            val serial = WlrootsNative.wl_display_next_serial(backend.display)
            WlrootsNative.wlr_seat_set_selection(seatPtr, sourcePtr, serial)
            return true
        } finally {
            if (!committed) {
                sourceArena.close()
            }
        }
    }

    /** Clears the current seat selection. */
    fun clearSelection() {
        backend.assertThread()
        if (closed) return
        lastClientOffers = null
        lastClientSourceAddr = 0L
        exitedClientSourceAddr = 0L
        captureGeneration.incrementAndGet()
        val serial = WlrootsNative.wl_display_next_serial(backend.display)
        WlrootsNative.wlr_seat_set_selection(seatPtr, MemorySegment.NULL, serial)
    }

    private fun handleSetSelection() {
        if (closed) return
        sourceDestroyListener?.close()
        sourceDestroyListener = null

        val source = wlr_seat.selection_source(seatPtr)
        if (source.isNullAddress()) {
            val shouldPersist = keepAfterClientExit &&
                !lastClientSensitive &&
                exitedClientSourceAddr != 0L &&
                exitedClientSourceAddr == lastClientSourceAddr
            val offersToPersist = if (shouldPersist) lastClientOffers else null
            observedClientSourceAddr = 0L
            exitedClientSourceAddr = 0L
            if (offersToPersist != null && offersToPersist.isNotEmpty()) {
                backend.dispatcher.defer {
                    if (!closed && wlr_seat.selection_source(seatPtr).isNullAddress()) {
                        publishSelection(offersToPersist)
                    }
                }
            }
            return
        }

        val sourceAddr = source.address()
        exitedClientSourceAddr = 0L
        if (activeSources.containsKey(sourceAddr)) {
            observedClientSourceAddr = 0L
            return
        }

        observedClientSourceAddr = sourceAddr
        val mimes = readMimeTypes(source)
        if (mimes.isEmpty()) return

        val sensitive = isSensitiveOffer(mimes)
        val primaryMime = selectPreferredMime(mimes) ?: return
        val maxBytes = if (primaryMime.startsWith("image/")) MAX_IMAGE_BYTES else MAX_TEXT_BYTES

        // Watch for client exit while this selection is active so we can persist non-sensitive payloads.
        val sourceEvents = wlr_data_source.events(source)
        sourceDestroyListener = attach(wlr_data_source.events.destroy(sourceEvents)) {
            if (observedClientSourceAddr == sourceAddr) {
                exitedClientSourceAddr = sourceAddr
            }
        }

        val fds = Arena.ofConfined().use { tmp ->
            val pipeArr = tmp.allocate(ValueLayout.JAVA_INT, 2)
            val rc = WlrootsNative.pipe2(
                pipeArr,
                WlrootsNative.O_CLOEXEC() or WlrootsNative.O_NONBLOCK(),
            )
            if (rc != 0) return
            intArrayOf(
                pipeArr.getAtIndex(ValueLayout.JAVA_INT, 0),
                pipeArr.getAtIndex(ValueLayout.JAVA_INT, 1),
            )
        }
        val readFd = fds[0]
        val writeFd = fds[1]

        val generation = captureGeneration.incrementAndGet()
        try {
            Arena.ofConfined().use { tmp ->
                WlrootsNative.wlr_data_source_send(source, tmp.allocateCString(primaryMime), writeFd)
            }
            WlrootsNative.wl_display_flush_clients(backend.display)
        } catch (_: Throwable) {
            WlrootsNative.close(readFd)
            return
        }

        ioExecutor.execute {
            val payload = readPipeWithTimeout(readFd, maxBytes, READ_TIMEOUT_MS)
            if (payload == null || payload.isEmpty()) return@execute
            if (closed || captureGeneration.get() != generation) return@execute
            val offers = buildReplayOffers(primaryMime, payload)
            backend.dispatcher.defer {
                if (closed || captureGeneration.get() != generation) return@defer
                lastClientSourceAddr = sourceAddr
                lastClientOffers = offers
                lastClientSensitive = sensitive
                captureListener?.invoke(
                    ClipboardCaptureEvent(
                        mimeTypes = mimes,
                        primaryMime = primaryMime,
                        bytes = payload,
                        isSensitive = sensitive,
                    ),
                )
            }
        }
    }

    private fun handleSourceSend(sourcePtr: MemorySegment, mimePtr: MemorySegment, fd: Int) {
        val entry = activeSources[sourcePtr.address()]
        val mime = mimePtr.cStringOrNull()
        val payload = if (entry != null && mime != null) {
            entry.offers[mime] ?: entry.offers.values.firstOrNull()
        } else {
            null
        }
        if (closed || payload == null) {
            WlrootsNative.close(fd)
            return
        }
        ioExecutor.execute {
            writeAllAndClose(fd, payload)
        }
    }

    private fun handleSourceDestroy(sourcePtr: MemorySegment) {
        val removed = activeSources.remove(sourcePtr.address()) ?: return
        backend.dispatcher.defer {
            removed.arena.close()
        }
    }

    private fun readMimeTypes(source: MemorySegment): List<String> {
        val mimeArray = wlr_data_source.mime_types(source)
        val sizeBytes = wl_array.size(mimeArray)
        val dataPtr = wl_array.data(mimeArray)
        val ptrSize = ValueLayout.ADDRESS.byteSize()
        if (sizeBytes <= 0L || dataPtr.isNullAddress()) return emptyList()
        val count = (sizeBytes / ptrSize).toInt().coerceAtMost(MAX_MIME_OFFERS)
        if (count <= 0) return emptyList()
        val slice = dataPtr.reinterpret(count.toLong() * ptrSize)
        val result = ArrayList<String>(count)
        for (i in 0 until count) {
            val strPtr = slice.get(ValueLayout.ADDRESS, i.toLong() * ptrSize)
            strPtr.cStringOrNull()?.takeIf { it.isNotEmpty() }?.let(result::add)
        }
        return result
    }

    private fun attach(signal: MemorySegment, handler: (MemorySegment) -> Unit): SignalListener =
        SignalListener.attach(
            signal,
            onError = backend::requestStop,
            deferClose = backend.dispatcher::defer,
            onEvent = handler,
        )

    override fun close() {
        backend.assertThread()
        if (closed) return
        closed = true
        captureListener = null
        setSelectionListener?.close()
        setSelectionListener = null
        sourceDestroyListener?.close()
        sourceDestroyListener = null

        val currentSource = wlr_seat.selection_source(seatPtr)
        if (!currentSource.isNullAddress() && activeSources.containsKey(currentSource.address())) {
            WlrootsNative.wlr_seat_set_selection(
                seatPtr,
                MemorySegment.NULL,
                WlrootsNative.wl_display_next_serial(backend.display),
            )
        }
        for (source in activeSources.values.toList()) {
            source.arena.close()
        }
        activeSources.clear()
        ioExecutor.shutdownNow()
        backend.dispatcher.defer {
            implArena.close()
        }
    }

    private class CompositorDataSource(
        val arena: Arena,
        val offers: Map<String, ByteArray>,
    )

    companion object {
        internal const val MAX_TEXT_BYTES = 2 * 1024 * 1024
        internal const val MAX_IMAGE_BYTES = 16 * 1024 * 1024
        private const val MAX_MIME_OFFERS = 128
        private const val READ_TIMEOUT_MS = 2_000L
        private const val WRITE_TIMEOUT_MS = 2_000L
        private const val IO_CHUNK_SIZE = 16_384

        private val IMAGE_MIME_PRIORITY = listOf(
            "image/png",
            "image/jpeg",
            "image/webp",
            "image/bmp",
        )

        private val TEXT_MIME_PRIORITY = listOf(
            "text/plain;charset=utf-8",
            "UTF8_STRING",
            "text/plain",
            "text/uri-list",
        )

        private val SENSITIVE_MIMES = setOf(
            "x-kde-passwordmanagerhint",
            "application/x-password",
            "x-kde-password",
        )

        internal fun isSensitiveOffer(mimes: List<String>): Boolean =
            mimes.any { it.lowercase() in SENSITIVE_MIMES }

        internal fun selectPreferredMime(mimes: List<String>): String? {
            for (candidate in IMAGE_MIME_PRIORITY) {
                if (mimes.any { it.equals(candidate, ignoreCase = true) }) return candidate
            }
            for (candidate in TEXT_MIME_PRIORITY) {
                if (mimes.any { it.equals(candidate, ignoreCase = true) }) return candidate
            }
            return mimes.firstOrNull { it.startsWith("text/", ignoreCase = true) }
        }

        internal fun buildReplayOffers(primaryMime: String, bytes: ByteArray): Map<String, ByteArray> {
            val lower = primaryMime.lowercase()
            return if (lower.startsWith("image/")) {
                linkedMapOf(primaryMime to bytes)
            } else {
                linkedMapOf(
                    "text/plain;charset=utf-8" to bytes,
                    "UTF8_STRING" to bytes,
                    "text/plain" to bytes,
                )
            }
        }

        private fun readPipeWithTimeout(fd: Int, maxBytes: Int, timeoutMs: Long): ByteArray? {
            return try {
                Arena.ofConfined().use { arena ->
                    val pfd = arena.allocate(pollfd.layout())
                    pollfd.fd(pfd, fd)
                    pollfd.events(pfd, WlrootsNative.POLLIN().toShort())
                    val buf = arena.allocate(IO_CHUNK_SIZE.toLong())
                    val out = ByteArrayOutputStream()
                    val deadline = System.nanoTime() + timeoutMs * 1_000_000L

                    while (true) {
                        val remainingMs = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
                        if (remainingMs <= 0) return@use null
                        val ready = WlrootsNative.poll(pfd, 1L, remainingMs)
                        if (ready < 0) continue
                        if (ready == 0) return@use null
                        val revents = pollfd.revents(pfd).toInt()
                        if ((revents and WlrootsNative.POLLERR()) != 0) return@use null

                        val n = WlrootsNative.read(fd, buf, IO_CHUNK_SIZE.toLong())
                        if (n > 0L) {
                            val count = n.toInt()
                            if (out.size() + count > maxBytes) return@use null
                            val chunk = ByteArray(count)
                            MemorySegment.copy(buf, ValueLayout.JAVA_BYTE, 0L, chunk, 0, count)
                            out.write(chunk)
                        } else if (n == 0L) {
                            return@use out.toByteArray()
                        } else if ((revents and WlrootsNative.POLLHUP()) != 0) {
                            return@use out.toByteArray()
                        }
                    }
                    @Suppress("UNREACHABLE_CODE")
                    null
                }
            } catch (_: Throwable) {
                null
            } finally {
                WlrootsNative.close(fd)
            }
        }

        private fun writeAllAndClose(fd: Int, payload: ByteArray) {
            try {
                Arena.ofConfined().use { arena ->
                    val pfd = arena.allocate(pollfd.layout())
                    pollfd.fd(pfd, fd)
                    pollfd.events(pfd, WlrootsNative.POLLOUT().toShort())
                    val buf = arena.allocate(payload.size.toLong().coerceAtLeast(1L))
                    if (payload.isNotEmpty()) {
                        MemorySegment.copy(payload, 0, buf, ValueLayout.JAVA_BYTE, 0L, payload.size)
                    }
                    var offset = 0L
                    val total = payload.size.toLong()
                    val deadline = System.nanoTime() + WRITE_TIMEOUT_MS * 1_000_000L
                    while (offset < total) {
                        val remainingMs = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
                        if (remainingMs <= 0) break
                        val ready = WlrootsNative.poll(pfd, 1L, remainingMs)
                        if (ready <= 0) break
                        val revents = pollfd.revents(pfd).toInt()
                        if ((revents and (WlrootsNative.POLLERR() or WlrootsNative.POLLHUP())) != 0) break
                        val slice = buf.asSlice(offset, total - offset)
                        val written = WlrootsNative.write(fd, slice, total - offset)
                        if (written > 0L) {
                            offset += written
                        } else if (written == 0L) {
                            break
                        }
                    }
                }
            } catch (_: Throwable) {
                // Broken pipe or closed reader is expected if client cancels paste.
            } finally {
                WlrootsNative.close(fd)
            }
        }
    }
}
