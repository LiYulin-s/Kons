package uk.yurin.wlroots

import java.lang.foreign.MemorySegment
import uk.yurin.wlroots.ffm.SignalListener
import uk.yurin.wlroots.ffm.generated.wlr_surface

/** Assigns identities independently of allocator addresses, which wlroots may reuse. */
internal class SurfaceIds(private val backend: WlrootsBackend) : AutoCloseable {
    private class Entry(val id: SurfaceId) {
        lateinit var listener: SignalListener
        var destroyed = false
    }
    private val entries = HashMap<Long, Entry>()
    private var nextId = 1L
    private var closed = false

    fun get(surface: MemorySegment): SurfaceId {
        backend.assertThread()
        check(!closed) { "Surface identity registry is closed" }
        require(surface.address() != 0L) { "A NULL surface has no identity" }
        val address = surface.address()
        entries[address]?.let { return it.id }
        val entry = Entry(SurfaceId(nextId++))
        entry.listener = SignalListener.attach(
            wlr_surface.events.destroy(wlr_surface.events(surface)),
            backend::requestStop, backend.dispatcher::defer,
        ) {
            entry.destroyed = true
            entry.listener.close()
            // Other destroy listeners may still read the old seat focus.
            // Keep its identity until the native destruction stack returns.
            backend.dispatcher.defer {
                if (entries[address] === entry) entries.remove(address)
            }
        }
        entries[address] = entry
        return entry.id
    }

    fun created(surface: MemorySegment) {
        backend.assertThread()
        val previous = entries[surface.address()] ?: return
        check(previous.destroyed) { "A live wl_surface address was reused" }
        // A client can create a new surface in the same dispatch batch.
        entries.remove(surface.address())
    }

    override fun close() {
        backend.assertThread()
        if (closed) return
        closed = true
        for (entry in entries.values) entry.listener.close()
        entries.clear()
    }
}
