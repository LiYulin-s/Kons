package uk.yurin.kons.pipewire

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import kotlinx.coroutines.CompletableDeferred
import uk.yurin.kons.capture.CaptureFrame
import uk.yurin.kons.pipewire.generated.PipeWireNative as Native
import uk.yurin.kons.pipewire.generated.pw_buffer
import uk.yurin.kons.pipewire.generated.pw_stream_events
import uk.yurin.kons.pipewire.generated.pw_time
import uk.yurin.kons.pipewire.generated.spa_buffer
import uk.yurin.kons.pipewire.generated.spa_chunk
import uk.yurin.kons.pipewire.generated.spa_data
import uk.yurin.kons.pipewire.generated.spa_dict
import uk.yurin.kons.pipewire.generated.spa_hook
import uk.yurin.kons.pipewire.generated.spa_meta
import uk.yurin.kons.pipewire.generated.spa_meta_header
import uk.yurin.wlroots.RendererLostException

internal data class PipeWireNode(val id: UInt, val serial: ULong)

/** All methods and callbacks except notification closures require the generation's lock. */
internal class PipeWireProducerStream(
    private val generation: PipeWireProducerGeneration,
    core: MemorySegment,
    name: String,
    private var width: Int,
    private var height: Int,
    private val onTerminal: (Throwable) -> Unit,
    private val onActivity: (Boolean) -> Unit,
) {
    private val arena = Arena.ofShared()
    private var stream = MemorySegment.NULL
    private var connected = false
    private var closed = false
    private var terminal = false
    private var paused = false
    private var state = Native.PW_STREAM_STATE_UNCONNECTED()
    private var negotiated: RawVideoFormat? = null
    private var formatGeneration = 1L
    private var demand = false
    private var sequence = 0L
    private var lastTimestamp = Long.MIN_VALUE
    private val buffers = ArrayList<Buffer>(3)
    private val timing = arena.allocate(pw_time.layout())
    val ready = CompletableDeferred<PipeWireNode>()
    var nodeIdLocked: Int = Native.PW_ID_ANY()
        private set

    init {
        try {
            val properties = PipeWireAbi.requirePointer(Native.pw_properties_new_dict(arena.allocate(spa_dict.layout())), "stream properties")
            fun property(key: String, value: String) {
                PipeWireAbi.check(Native.pw_properties_set(properties, arena.allocateFrom(key), arena.allocateFrom(value)), "setting $key")
            }
            try {
                property("media.class", "Video/Source")
                property("media.type", "Video")
                property("media.category", "Capture")
                property("media.role", "Screen")
                property("node.name", name)
                property("node.rate", "1/30")
                property("node.latency", "1/30")
            } catch (error: Throwable) {
                Native.pw_properties_free(properties)
                throw error
            }
            stream = PipeWireAbi.requirePointer(Native.pw_stream_new(core, arena.allocateFrom("Kons screen capture"), properties), "video stream")
            installEvents()
        } catch (error: Throwable) {
            if (stream.address() != 0L) Native.pw_stream_destroy(stream)
            arena.close()
            throw error
        }
    }

    private fun installEvents() {
        val events = arena.allocate(pw_stream_events.layout())
        pw_stream_events.version(events, Native.PW_VERSION_STREAM_EVENTS())
        pw_stream_events.state_changed(events, callback("onState", PipeWireAbi.pointer, PipeWireAbi.int, PipeWireAbi.int, PipeWireAbi.pointer))
        pw_stream_events.param_changed(events, callback("onParam", PipeWireAbi.pointer, PipeWireAbi.int, PipeWireAbi.pointer))
        pw_stream_events.add_buffer(events, callback("onAddBuffer", PipeWireAbi.pointer, PipeWireAbi.pointer))
        pw_stream_events.remove_buffer(events, callback("onRemoveBuffer", PipeWireAbi.pointer, PipeWireAbi.pointer))
        pw_stream_events.process(events, callback("onProcess", PipeWireAbi.pointer))
        pw_stream_events.trigger_done(events, callback("onProcess", PipeWireAbi.pointer))
        Native.pw_stream_add_listener(stream, arena.allocate(spa_hook.layout()), events, MemorySegment.NULL)
    }

    private fun callback(name: String, vararg arguments: java.lang.foreign.MemoryLayout): MemorySegment =
        PipeWireAbi.callback(arena, this, name, FunctionDescriptor.ofVoid(*arguments))

    fun connectLocked() {
        Arena.ofConfined().use { scratch ->
            val params = scratch.allocate(ValueLayout.ADDRESS)
            params.set(ValueLayout.ADDRESS, 0, SpaPodCodec.format(scratch, width, height))
            connected = true
            PipeWireAbi.check(Native.pw_stream_connect(stream, Native.PW_DIRECTION_OUTPUT(), Native.PW_ID_ANY(),
                Native.PW_STREAM_FLAG_DRIVER() or Native.PW_STREAM_FLAG_MAP_BUFFERS(), params, 1), "video stream connect")
        }
    }

    fun resize(width: Int, height: Int) {
        generation.lock()
        try {
            if (closed || terminal || !generation.usable || (this.width == width && this.height == height)) return
            require(width > 0 && height > 0)
            this.width = width
            this.height = height
            formatGeneration++
            negotiated = null
            Arena.ofConfined().use { scratch ->
                val params = scratch.allocate(ValueLayout.ADDRESS)
                params.set(ValueLayout.ADDRESS, 0, SpaPodCodec.format(scratch, width, height))
                PipeWireAbi.check(Native.pw_stream_update_params(stream, params, 1), "video resize negotiation")
            }
        } finally { generation.unlock() }
    }

    /** Fixed clock drives progress even when process/trigger_done never arrives. */
    fun clockTick(allowCapture: Boolean): Long {
        generation.lock()
        try {
            if (closed || terminal || !generation.usable || state != Native.PW_STREAM_STATE_STREAMING()) return -1
            demand = true
            val format = negotiated
            val hasBuffer = Native.pw_stream_get_time_n(stream, timing, pw_time.sizeof()) >= 0 &&
                pw_time.avail_buffers(timing) > 0
            if (allowCapture && demand && format != null && hasBuffer && hasBuffersLocked(format.width, format.height)) {
                demand = false
                return formatGeneration
            }
            // A filled buffer triggers its own graph cycle. Retry the graph only when
            // backpressured or waiting for the one in-flight owner capture.
            PipeWireAbi.check(Native.pw_stream_trigger_process(stream), "video graph progress trigger")
            return -1
        } finally { generation.unlock() }
    }

    /** The frame was drawn on the owner before entering this lock; no EGL draw runs here. */
    fun writeFrame(frame: CaptureFrame, expectedFormatGeneration: Long) {
        generation.lock()
        var dequeued = MemorySegment.NULL
        var queued = false
        try {
            val format = negotiated ?: return
            if (closed || terminal || !generation.usable || state != Native.PW_STREAM_STATE_STREAMING() ||
                formatGeneration != expectedFormatGeneration || !frame.isCurrent() ||
                frame.size.width != format.width || frame.size.height != format.height) return
            dequeued = Native.pw_stream_dequeue_buffer(stream)
            if (dequeued.address() == 0L) return
            val buffer = findBufferLocked(dequeued.address()) ?: throw PipeWireException("PipeWire dequeued an unknown video buffer")
            // A resize can deliver the new format before removal of the old mappings.
            // Return those old buffers untouched instead of ending the source or writing
            // new geometry into an old allocation.
            if (buffer.width != format.width || buffer.height != format.height) return
            val data = buffer.data
            if (spa_data.type(data) != Native.SPA_DATA_MemFd() ||
                spa_data.flags(data) and Native.SPA_DATA_FLAG_WRITABLE() == 0) {
                throw PipeWireException("PipeWire did not provide writable MemFd video memory")
            }
            val memory = PipeWireAbi.requirePointer(spa_data.data(data), "mapped video buffer")
            val capacity = spa_data.maxsize(data).toUInt().toLong()
            val advertisedStride = spa_chunk.stride(buffer.chunk)
            val stride = if (advertisedStride == 0) format.stride else advertisedStride
            val size = Math.multiplyExact(stride.toLong(), format.height.toLong())
            if (stride < format.stride || size > capacity || size > Int.MAX_VALUE) {
                throw PipeWireException("PipeWire video buffer has invalid capacity or stride")
            }
            if (!buffer.contains(frame, stride, memory.address()) && !frame.readPixelsInto(memory.reinterpret(capacity), stride)) {
                throw PipeWireException("GPU video readback failed")
            }
            buffer.record(frame, stride, memory.address())
            spa_chunk.offset(buffer.chunk, 0)
            spa_chunk.size(buffer.chunk, size.toInt())
            spa_chunk.stride(buffer.chunk, stride)
            spa_chunk.flags(buffer.chunk, 0)
            val timestamp = maxOf(frame.frameTimeNanos, lastTimestamp + 1)
            lastTimestamp = timestamp
            spa_meta_header.flags(buffer.header, 0)
            spa_meta_header.offset(buffer.header, 0)
            spa_meta_header.pts(buffer.header, timestamp)
            spa_meta_header.dts_offset(buffer.header, 0)
            spa_meta_header.seq(buffer.header, sequence++)
            pw_buffer.size(buffer.native, 1)
            PipeWireAbi.check(Native.pw_stream_queue_buffer(stream, dequeued), "queue video buffer")
            queued = true
            PipeWireAbi.check(Native.pw_stream_trigger_process(stream), "submit video graph trigger")
        } catch (fatal: RendererLostException) {
            throw fatal
        } catch (error: Exception) {
            failLocked(error)
        } finally {
            // Resize/remove/close cannot invalidate the mapping while this lock is held.
            // Every unsuccessful dequeue is returned before any teardown is allowed.
            if (dequeued.address() != 0L && !queued) {
                val result = Native.pw_stream_return_buffer(stream, dequeued)
                if (result < 0) failLocked(PipeWireException("Returning a video buffer failed ($result)"))
            }
            generation.unlock()
        }
    }

    fun tryReadyLocked() {
        if (!paused || closed || terminal || !generation.usable) return
        nodeIdLocked = Native.pw_stream_get_node_id(stream)
        if (nodeIdLocked == Native.PW_ID_ANY()) return
        val serial = generation.serialLocked(nodeIdLocked) ?: return
        ready.complete(PipeWireNode(nodeIdLocked.toUInt(), serial))
    }

    fun generationFailedLocked(error: Throwable) = failLocked(error)

    fun failLocked(error: Throwable) {
        if (closed || terminal) return
        terminal = true
        ready.completeExceptionally(error)
        // The supplied closures only enqueue owner work. Never wait for owner or EGL here.
        try {
            onActivity(false)
            onTerminal(error)
        } catch (notificationError: Throwable) {
            if (notificationError !== error) error.addSuppressed(notificationError)
            generation.failLocked(error)
        }
    }

    fun closeLocked() {
        if (closed) return
        closed = true
        ready.completeExceptionally(PipeWireException("Video stream closed"))
        if (connected) Native.pw_stream_disconnect(stream)
        Native.pw_stream_destroy(stream)
        stream = MemorySegment.NULL
        buffers.clear()
        // closeLocked is owner/teardown code, never an upcall; destroy has returned.
        arena.close()
    }

    private inline fun guard(action: () -> Unit) {
        if (closed || terminal) return
        try { action() } catch (error: Throwable) { failLocked(error) }
    }

    @Suppress("UNUSED_PARAMETER")
    fun onState(data: MemorySegment, old: Int, current: Int, error: MemorySegment) = guard {
        state = current
        when (current) {
            Native.PW_STREAM_STATE_ERROR() -> failLocked(PipeWireException("Video stream error: ${PipeWireAbi.string(error).orEmpty()}"))
            Native.PW_STREAM_STATE_UNCONNECTED() -> if (connected) failLocked(PipeWireException("Video stream disconnected"))
            Native.PW_STREAM_STATE_PAUSED() -> {
                paused = true
                onActivity(false)
                tryReadyLocked()
            }
            Native.PW_STREAM_STATE_STREAMING() -> {
                demand = true
                tryReadyLocked()
                onActivity(true)
            }
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun onParam(data: MemorySegment, id: Int, parameter: MemorySegment) = guard {
        if (id == Native.SPA_PARAM_Format()) {
            formatGeneration++
            negotiated = null
            if (parameter.address() != 0L) {
                val format = SpaPodCodec.parseFormat(parameter) ?: throw PipeWireException("Unsupported negotiated video format")
                // A resize can race the previous format reply. Never write old geometry.
                if (format.width == width && format.height == height) {
                    negotiated = format
                    Arena.ofConfined().use { scratch ->
                        val params = scratch.allocate(ValueLayout.ADDRESS, 2)
                        params.setAtIndex(ValueLayout.ADDRESS, 0, SpaPodCodec.buffers(scratch, width, height))
                        params.setAtIndex(ValueLayout.ADDRESS, 1, SpaPodCodec.headerMeta(scratch))
                        PipeWireAbi.check(Native.pw_stream_update_params(stream, params, 2), "video buffer negotiation")
                    }
                }
            }
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun onAddBuffer(data: MemorySegment, pointer: MemorySegment) = guard {
        if (findBufferLocked(pointer.address()) != null) throw PipeWireException("PipeWire added a duplicate video buffer")
        buffers.add(Buffer(pointer, negotiated?.width ?: 0, negotiated?.height ?: 0))
        demand = true
    }

    @Suppress("UNUSED_PARAMETER")
    fun onRemoveBuffer(data: MemorySegment, pointer: MemorySegment) = guard {
        for (index in buffers.indices) if (buffers[index].native.address() == pointer.address()) {
            buffers.removeAt(index)
            break
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun onProcess(data: MemorySegment) = guard { demand = true }

    private fun findBufferLocked(address: Long): Buffer? {
        for (index in buffers.indices) {
            val buffer = buffers[index]
            if (buffer.native.address() == address) return buffer
        }
        return null
    }

    private fun hasBuffersLocked(width: Int, height: Int): Boolean {
        for (index in buffers.indices) {
            val buffer = buffers[index]
            if (buffer.width == width && buffer.height == height) return true
        }
        return false
    }

    private class Buffer(pointer: MemorySegment, val width: Int, val height: Int) {
        val native = pointer.reinterpret(pw_buffer.sizeof())
        private val buffer = PipeWireAbi.requirePointer(pw_buffer.buffer(native), "SPA video buffer").reinterpret(spa_buffer.sizeof())
        val data: MemorySegment
        val chunk: MemorySegment
        val header: MemorySegment
        private var sourceGeneration = Long.MIN_VALUE
        private var sizeGeneration = Long.MIN_VALUE
        private var allocationGeneration = Long.MIN_VALUE
        private var contentGeneration = Long.MIN_VALUE
        private var stride = 0
        private var memoryAddress = 0L

        init {
            if (spa_buffer.n_datas(buffer) != 1) throw PipeWireException("Expected one BGRA video buffer plane")
            data = PipeWireAbi.requirePointer(spa_buffer.datas(buffer), "video plane").reinterpret(spa_data.sizeof())
            chunk = PipeWireAbi.requirePointer(spa_data.chunk(data), "video chunk").reinterpret(spa_chunk.sizeof())
            val count = spa_buffer.n_metas(buffer).toUInt().toLong()
            if (count > 1024) throw PipeWireException("Invalid video metadata count")
            val metas = PipeWireAbi.requirePointer(spa_buffer.metas(buffer), "video metadata")
                .reinterpret(count * spa_meta.sizeof())
            var found = MemorySegment.NULL
            for (index in 0 until count) {
                val meta = metas.asSlice(index * spa_meta.sizeof(), spa_meta.sizeof())
                if (spa_meta.type(meta) == Native.SPA_META_Header() && spa_meta.size(meta).toUInt().toLong() >= spa_meta_header.sizeof()) {
                    found = PipeWireAbi.requirePointer(spa_meta.data(meta), "video Header").reinterpret(spa_meta_header.sizeof())
                    break
                }
            }
            header = PipeWireAbi.requirePointer(found, "video Header metadata")
        }

        fun contains(frame: CaptureFrame, stride: Int, memoryAddress: Long): Boolean =
            sourceGeneration == frame.sourceGeneration && sizeGeneration == frame.sizeGeneration &&
                allocationGeneration == frame.allocationGeneration && contentGeneration == frame.contentGeneration &&
                this.stride == stride && this.memoryAddress == memoryAddress

        fun record(frame: CaptureFrame, stride: Int, memoryAddress: Long) {
            sourceGeneration = frame.sourceGeneration
            sizeGeneration = frame.sizeGeneration
            allocationGeneration = frame.allocationGeneration
            contentGeneration = frame.contentGeneration
            this.stride = stride
            this.memoryAddress = memoryAddress
        }
    }
}
