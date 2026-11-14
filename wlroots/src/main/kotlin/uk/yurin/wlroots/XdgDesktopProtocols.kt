package uk.yurin.wlroots

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import uk.yurin.wlroots.ffm.SignalListener
import uk.yurin.wlroots.ffm.allocateCString
import uk.yurin.wlroots.ffm.cStringOrNull
import uk.yurin.wlroots.ffm.isNullAddress
import uk.yurin.wlroots.ffm.generated.WlrootsNative
import uk.yurin.wlroots.ffm.generated.wlr_seat
import uk.yurin.wlroots.ffm.generated.wlr_surface
import uk.yurin.wlroots.ffm.generated.wlr_xdg_activation_token_v1
import uk.yurin.wlroots.ffm.generated.wlr_xdg_activation_v1
import uk.yurin.wlroots.ffm.generated.wlr_xdg_activation_v1_request_activate_event
import uk.yurin.wlroots.ffm.generated.wlr_xdg_foreign_exported
import uk.yurin.wlroots.ffm.generated.wlr_xdg_foreign_registry
import uk.yurin.wlroots.ffm.generated.wlr_xdg_popup

/**
 * Backend-owned xdg-foreign v2 and xdg-activation globals. The managers are
 * display-owned in wlroots 0.21 and have no public destroy command. [close]
 * detaches Kotlin upcalls and revokes locally issued tokens before the backend
 * destroys the seat, then wl_display_destroy releases the native managers.
 */
internal class XdgDesktopProtocols(
    private val backend: WlrootsBackend,
    private val findToplevel: (MemorySegment) -> ToplevelId?,
    private val onActivationRequested: (ToplevelId) -> Unit,
) : AutoCloseable {
    private var registry = MemorySegment.NULL
    private var activation = MemorySegment.NULL
    private val seat = backend.seat.handle
    private var closed = false
    private var registryDestroyListener: SignalListener? = null
    private var activationDestroyListener: SignalListener? = null
    private var activationRequestListener: SignalListener? = null
    private var seatDestroyListener: SignalListener? = null

    private class TrustedToken(val handle: MemorySegment) {
        var destroyListener: SignalListener? = null
    }

    private val trustedTokens = LinkedHashMap<Long, TrustedToken>()

    init {
        backend.assertThread()
        try {
            registry = WlrootsNative.wlr_xdg_foreign_registry_create(backend.display).also {
                check(!it.isNullAddress()) { "wlr_xdg_foreign_registry_create() failed" }
            }
            check(!WlrootsNative.wlr_xdg_foreign_v2_create(backend.display, registry).isNullAddress()) {
                "wlr_xdg_foreign_v2_create() failed"
            }
            registryDestroyListener = attach(
                wlr_xdg_foreign_registry.events.destroy(wlr_xdg_foreign_registry.events(registry)),
            ) { close() }

            activation = WlrootsNative.wlr_xdg_activation_v1_create(backend.display).also {
                check(!it.isNullAddress()) { "wlr_xdg_activation_v1_create() failed" }
            }
            // Keep wlroots' real single-use token pool and native 30-second
            // timer. add_token() deliberately isn't part of our binding surface:
            // imported strings don't acquire authorization by being presented.
            val activationEvents = wlr_xdg_activation_v1.events(activation)
            activationDestroyListener = attach(
                wlr_xdg_activation_v1.events.destroy(activationEvents),
            ) { close() }
            activationRequestListener = attach(
                wlr_xdg_activation_v1.events.request_activate(activationEvents),
            ) { handleActivationRequest(it) }
            seatDestroyListener = attach(wlr_seat.events.destroy(wlr_seat.events(seat))) { close() }
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    fun resolveForeignToplevel(handle: String): ToplevelId? {
        backend.assertThread()
        if (closed || registry.isNullAddress() || handle.isEmpty() ||
            handle.length >= WlrootsNative.WLR_XDG_FOREIGN_HANDLE_SIZE() || '\u0000' in handle
        ) return null
        return Arena.ofConfined().use { arena ->
            val exported = WlrootsNative.wlr_xdg_foreign_registry_find_by_handle(
                registry,
                arena.allocateCString(handle),
            )
            if (exported.isNullAddress()) null
            else findToplevel(wlr_xdg_foreign_exported.toplevel(exported))
        }
    }

    /** Privileged, synchronous trusted-action API; never exposed to Wayland/D-Bus clients. */
    fun createActivationToken(appId: String): String? {
        backend.assertThread()
        if (closed || activation.isNullAddress() || '\u0000' in appId) return null
        val token = WlrootsNative.wlr_xdg_activation_token_v1_create(activation)
        if (token.isNullAddress()) return null
        var retained = false
        try {
            wlr_xdg_activation_token_v1.seat(token, seat)
            wlr_xdg_activation_token_v1.serial(token, WlrootsNative.wl_display_get_serial(backend.display))
            // The initiating UI is inside the compositor, not a client surface.
            // Native token destruction owns app_id, so it must be a libc copy,
            // never an Arena string whose lifetime ends when this method returns.
            if (appId.isNotEmpty()) {
                val appIdCopy = Arena.ofConfined().use { arena ->
                    WlrootsNative.strdup(arena.allocateCString(appId))
                }
                if (appIdCopy.isNullAddress()) return null
                wlr_xdg_activation_token_v1.app_id(token, appIdCopy)
            }
            val name = WlrootsNative.wlr_xdg_activation_token_v1_get_name(token).cStringOrNull()
                ?: return null
            val record = TrustedToken(token)
            trustedTokens[token.address()] = record
            record.destroyListener = attach(
                wlr_xdg_activation_token_v1.events.destroy(wlr_xdg_activation_token_v1.events(token)),
            ) {
                trustedTokens.remove(token.address())?.destroyListener?.close()
            }
            retained = true
            return name
        } finally {
            if (!retained) {
                trustedTokens.remove(token.address())?.destroyListener?.close()
                WlrootsNative.wlr_xdg_activation_token_v1_destroy(token)
            }
        }
    }

    private fun handleActivationRequest(event: MemorySegment) {
        if (closed || event.isNullAddress() ||
            wlr_xdg_activation_v1_request_activate_event.activation(event).address() != activation.address()
        ) return
        val token = wlr_xdg_activation_v1_request_activate_event.token(event)
        if (token.isNullAddress() ||
            wlr_xdg_activation_token_v1.activation(token).address() != activation.address() ||
            wlr_xdg_activation_token_v1.seat(token).address() != seat.address()
        ) return
        if (!trustedTokens.containsKey(token.address()) && !hasValidClientSource(token)) return
        val surface = wlr_xdg_activation_v1_request_activate_event.surface(event)
        if (surface.isNullAddress()) return
        val toplevel = WlrootsNative.wlr_xdg_toplevel_try_from_wlr_surface(surface)
        if (toplevel.isNullAddress()) return
        val id = findToplevel(toplevel) ?: return
        // Do not focus here, and do not destroy event.token: wlroots consumes
        // the token immediately after request_activate returns, even on denial.
        // An unmapped target is allowed; the host waits for normal placement.
        onActivationRequested(id)
    }

    private fun hasValidClientSource(token: MemorySegment): Boolean {
        val source = wlr_xdg_activation_token_v1.surface(token)
        if (source.isNullAddress() || !wlr_surface.mapped(source) || managedSource(source) == null) return false
        val client = WlrootsNative.wl_resource_get_client(wlr_surface.resource(source))
        val seatClient = WlrootsNative.wlr_seat_client_for_wl_client(seat, client)
        if (seatClient.isNullAddress()) return false
        // At commit, wlroots checked that this serial was issued to the
        // requesting client and that its source had keyboard OR pointer focus.
        // Seat and source are optional in the protocol; Kons requires both.
        // Do not recheck focus at activation: launching can legitimately change
        // it. wlroots clears source/seat on destruction and expires tokens using
        // its timer; its serial ringset validates provenance, not wall-clock age.
        return WlrootsNative.wlr_seat_client_validate_event_serial(
            seatClient,
            wlr_xdg_activation_token_v1.serial(token),
        )
    }

    /** Resolve a live source's subsurface/popup ancestry without exposing a pointer. */
    private fun managedSource(surface: MemorySegment): ToplevelId? {
        var root = WlrootsNative.wlr_surface_get_root_surface(surface)
        while (!root.isNullAddress()) {
            val top = WlrootsNative.wlr_xdg_toplevel_try_from_wlr_surface(root)
            if (!top.isNullAddress()) return findToplevel(top)
            val popup = WlrootsNative.wlr_xdg_popup_try_from_wlr_surface(root)
            if (popup.isNullAddress()) return null
            val parent = wlr_xdg_popup.parent(popup)
            if (parent.isNullAddress()) return null
            root = WlrootsNative.wlr_surface_get_root_surface(parent)
        }
        return null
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
        activationRequestListener?.close()
        activationRequestListener = null
        activationDestroyListener?.close()
        activationDestroyListener = null
        registryDestroyListener?.close()
        registryDestroyListener = null
        seatDestroyListener?.close()
        seatDestroyListener = null
        // Locally assigned seat pointers have no wlroots seat_destroy listener.
        // Revoke them while both seat and activation manager are still alive.
        for (record in trustedTokens.values.toList()) {
            WlrootsNative.wlr_xdg_activation_token_v1_destroy(record.handle)
        }
        trustedTokens.clear()
        activation = MemorySegment.NULL
        registry = MemorySegment.NULL
    }
}
