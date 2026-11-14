package uk.yurin.wlroots

import java.lang.foreign.MemorySegment
import kotlinx.coroutines.flow.StateFlow
import uk.yurin.wlroots.ffm.SignalListener
import uk.yurin.wlroots.ffm.cStringOrNull
import uk.yurin.wlroots.ffm.isNullAddress
import uk.yurin.wlroots.ffm.generated.*

/** `WLR_EDGE_TOP | WLR_EDGE_BOTTOM | WLR_EDGE_LEFT | WLR_EDGE_RIGHT`. */
private const val TiledEdges = 15

/**
 * Decoration negotiation state of one xdg-toplevel.
 *
 * This is the native protocol view. [None] means that no decoration object is
 * attached or that the negotiated mode has not been committed yet; a host that
 * decorates windows itself must only add chrome for [ServerSide].
 */
public enum class DecorationMode { None, ClientSide, ServerSide }

/**
 * One absolute configure request for an xdg-toplevel.
 *
 * Every flag states the desired value, not a delta: a flag that equals the last
 * value sent to this client is not sent again, while an omitted flag defaults
 * to `false` and therefore clears that state.
 */
public data class ToplevelConfigure(
    /** Positive configure size in xdg window-geometry units. */
    public val size: NativeSize,
    public val maximized: Boolean = false,
    public val fullscreen: Boolean = false,
    public val resizing: Boolean = false,
    /**
     * Declares the client as tiled so it may fill the offered box instead of
     * shrinking to its preferred size. This is a layout-mode declaration, not
     * a size guarantee: the compositor's own measurement still decides the
     * actual configure size.
     */
    public val tiled: Boolean = false,
)

/**
 * Copied state of one xdg-toplevel. Never contains native handles: safe to
 * observe from another thread through [WlrootsToplevel.state].
 *
 * `sentConfigureSerial` is the serial of the most recent configure sent to
 * the client, `ackedConfigureSerial` the serial of the most recent ack, and
 * `committedConfigureSerial` the serial recorded in the surface state the
 * client actually committed; the three are deliberately distinct.
 */
public data class ToplevelState(
    public val title: String = "",
    public val appId: String? = null,
    public val isMapped: Boolean = false,
    public val isAlive: Boolean = true,
    public val isInitialized: Boolean = false,
    public val minSize: NativeSize = NativeSize.Zero,
    /** A zero component means that dimension is unconstrained by the client. */
    public val maxSize: NativeSize = NativeSize.Zero,
    public val contentGeometry: NativeRect = NativeRect.Empty,
    public val requestedMaximized: Boolean = false,
    public val requestedFullscreen: Boolean = false,
    public val requestedMinimized: Boolean = false,
    /** Output id of the requested fullscreen output, or null when the client left it compositor-chosen. */
    public val requestedFullscreenOutputId: OutputId? = null,
    /** State the client acknowledged through its most recent configure ack. */
    public val ackedMaximized: Boolean = false,
    public val ackedFullscreen: Boolean = false,
    public val ackedResizing: Boolean = false,
    public val ackedActivated: Boolean = false,
    /** Serial of the most recent configure sent to the client. */
    public val sentConfigureSerial: Int = 0,
    /** Serial of the most recent configure the client acknowledged. */
    public val ackedConfigureSerial: Int = 0,
    /** Configure serial recorded in the surface state the client actually committed. */
    public val committedConfigureSerial: Int = 0,
    public val decorationMode: DecorationMode = DecorationMode.None,
)

/** A single edge or corner derived from the xdg_toplevel resize request's edge bitmask. */
public enum class ToplevelResizeEdge { Top, Bottom, Left, Right, TopLeft, TopRight, BottomLeft, BottomRight }

/**
 * Typed xdg-toplevel requests. A host answers them synchronously through
 * [WlrootsToplevel.onRequest]; it never needs to install native listeners of
 * its own.
 */
public sealed interface ToplevelRequest {
    public data class Maximize(public val maximized: Boolean) : ToplevelRequest

    public data class Fullscreen(
        public val fullscreen: Boolean,
        /** Output id selected by the client, or null when it left the choice to the compositor. */
        public val outputId: OutputId?,
    ) : ToplevelRequest

    public data object Minimize : ToplevelRequest

    /**
     * The client asked to start an interactive move.
     *
     * [seatClient] is a borrowed `wlr_seat_client*` owned by wlroots and is
     * valid only until the callback returns. Validate the serial and bind the
     * grab during the callback; never retain the segment in a flow, snapshot
     * or other long-lived structure.
     */
    public class Move(
        public val seatClient: MemorySegment,
        public val serial: Int,
    ) : ToplevelRequest

    /**
     * The client asked to start an interactive resize.
     *
     * [seatClient] follows the same callback-lifetime rule as [Move.seatClient].
     */
    public class Resize(
        public val seatClient: MemorySegment,
        public val serial: Int,
        public val edge: ToplevelResizeEdge,
    ) : ToplevelRequest
}

/**
 * Returns true when the handler will answer the request itself. Returning
 * false (or having no handler) lets [WlrootsToplevel] send a protocol-required
 * configure reply with the current state; for [ToplevelRequest.Move] and
 * [ToplevelRequest.Resize] the return value is ignored because those requests
 * need no configure.
 */
public typealias ToplevelRequestHandler = (ToplevelRequest) -> Boolean

/**
 * Backend-owned view of one xdg-toplevel.
 *
 * [WlrootsBackend] creates the wrapper on the compositor thread before it
 * publishes the toplevel. A host may observe [state] through a StateFlow from
 * any thread, or register a synchronous owner-thread observer with
 * [observeState] for immediate projection into a UI tree. Commands are
 * owner-thread checked and fail before touching native memory once the
 * toplevel is gone.
 *
 * The wrapper owns the root initial configure and the xdg-decoration
 * negotiation; neither depends on a flow collector being present. It never
 * destroys the client's native toplevel, and [close] only asks the client to
 * close itself.
 */
public class WlrootsToplevel internal constructor(
    private val backend: WlrootsBackend,
    public val id: ToplevelId,
    handle: MemorySegment,
    private val onDestroyed: (WlrootsToplevel) -> Unit,
) {
    private val toplevelPtr: MemorySegment
    private val xdgSurfacePtr: MemorySegment
    private val surfacePtr: MemorySegment
    /** Stable root-surface identity, matching the focus ids published by WlrootsSeat. */
    public val surfaceId: SurfaceId
    private val stateHolder: NativeState<ToplevelState>

    private val listeners = ArrayList<SignalListener>()
    private val decorationListeners = ArrayList<SignalListener>()
    private var decorationPtr: MemorySegment = MemorySegment.NULL
    private var negotiationRequested: Boolean = false
    private var initialConfigureSent: Boolean = false
    private var configureReplyPending: Boolean = false
    private var disposed: Boolean = false

    private var sentConfigureSerial: Int = 0
    private var ackedConfigureSerial: Int = 0
    // Strings are converted only from their protocol change events, never on
    // ordinary commits.
    private var cachedTitle: String = ""
    private var cachedAppId: String? = null

    private var sentSize: NativeSize? = null
    private var sentMaximized: Boolean? = null
    private var sentFullscreen: Boolean? = null
    private var sentResizing: Boolean? = null
    private var sentTiled: Boolean? = null
    private var sentActivated: Boolean? = null

    private var requestHandler: ToplevelRequestHandler? = null

    init {
        backend.assertThread()
        require(!handle.isNullAddress()) {
            "WlrootsToplevel(id=$id) requires a non-NULL wlr_xdg_toplevel pointer"
        }
        toplevelPtr = handle
        xdgSurfacePtr = wlr_xdg_toplevel.base(toplevelPtr)
        check(!xdgSurfacePtr.isNullAddress()) {
            "wlr_xdg_toplevel.base() returned NULL for WlrootsToplevel(id=$id)"
        }
        surfacePtr = wlr_xdg_surface.surface(xdgSurfacePtr)
        check(!surfacePtr.isNullAddress()) {
            "wlr_xdg_surface.surface() returned NULL for WlrootsToplevel(id=$id)"
        }
        surfaceId = backend.surfaceId(surfacePtr)

        cachedTitle = wlr_xdg_toplevel.title(toplevelPtr).cStringOrNull().orEmpty()
        cachedAppId = wlr_xdg_toplevel.app_id(toplevelPtr).cStringOrNull()

        stateHolder = NativeState(
            readState(),
            { backend.assertThread() },
            { failure -> backend.requestStop(failure) },
        )

        attachToplevelListeners()
        attachXdgSurfaceListeners()
        attachSurfaceListeners()
    }

    /** Latest copied state. Collecting this flow never performs native work. */
    public val state: StateFlow<ToplevelState> get() = stateHolder.flow

    /**
     * Registers a synchronous owner-thread observer and immediately replays the
     * current state. The returned handle must be closed on the owner thread.
     */
    public fun observeState(listener: (ToplevelState) -> Unit): AutoCloseable =
        stateHolder.observe(listener)

    /** Owner-checked native escape hatch. Fails after the toplevel is destroyed. */
    public val handle: MemorySegment
        get() {
            assertUsable()
            return toplevelPtr
        }

    /** Owner-checked `wlr_xdg_surface*` escape hatch. */
    public val xdgSurface: MemorySegment
        get() {
            assertUsable()
            return xdgSurfacePtr
        }

    /** Owner-checked root `wlr_surface*` escape hatch. */
    public val surface: MemorySegment
        get() {
            assertUsable()
            return surfacePtr
        }

    /**
     * Synchronous request callback. It runs on the compositor thread while the
     * native event is dispatched. No native segment is placed in [state].
     */
    public var onRequest: ToplevelRequestHandler?
        get() = requestHandler
        set(value) {
            backend.assertThread()
            requestHandler = value
        }

    /**
     * Asks the client to close. This only sends `xdg_toplevel.close`: it does
     * not destroy the native role, does not publish a terminal state, does not
     * remove the wrapper from any inventory and does not request a configure.
     * A client may ignore the request, so the toplevel remains observable
     * until wlroots actually destroys it.
     *
     * Returns false when the toplevel is already gone or has not initialized.
     */
    public fun close(): Boolean {
        backend.assertThread()
        if (disposed || !wlr_xdg_surface.initialized(xdgSurfacePtr)) return false
        WlrootsNative.wlr_xdg_toplevel_send_close(toplevelPtr)
        return true
    }

    /**
     * Releases this wrapper after native teardown or backend shutdown:
     * publishes a terminal snapshot, closes every listener and notifies
     * [onDestroyed] exactly once. It never sends a protocol close and never
     * destroys the client's native toplevel. Must run on the compositor thread.
     */
    internal fun dispose() {
        backend.assertThread()
        if (disposed) return
        disposed = true
        val last = stateHolder.value
        stateHolder.update(last.copy(isAlive = false, isMapped = false))
        stateHolder.clearObservers()
        for (listener in listeners) listener.close()
        listeners.clear()
        closeDecorationListeners()
        decorationPtr = MemorySegment.NULL
        requestHandler = null
        try {
            onDestroyed(this)
        } catch (failure: Throwable) {
            backend.requestStop(failure)
        }
    }

    /**
     * Applies one configure. The size and each flag are only sent when they
     * differ from the values this wrapper last sent. Returns the last configure
     * serial produced, or 0 when nothing was sent.
     */
    public fun configure(configure: ToplevelConfigure): Int {
        assertUsable()
        require(!configure.size.isEmpty) {
            "Toplevel configure size must be positive, got ${configure.size.width}x${configure.size.height}"
        }
        if (!wlr_xdg_surface.initialized(xdgSurfacePtr)) return 0

        var serial = 0
        if (configure.size != sentSize) {
            serial = WlrootsNative.wlr_xdg_toplevel_set_size(
                toplevelPtr,
                configure.size.width,
                configure.size.height,
            )
            sentSize = configure.size
        }
        if (configure.maximized != sentMaximized) {
            serial = WlrootsNative.wlr_xdg_toplevel_set_maximized(toplevelPtr, configure.maximized)
            sentMaximized = configure.maximized
        }
        if (configure.fullscreen != sentFullscreen) {
            serial = WlrootsNative.wlr_xdg_toplevel_set_fullscreen(toplevelPtr, configure.fullscreen)
            sentFullscreen = configure.fullscreen
        }
        if (configure.resizing != sentResizing) {
            serial = WlrootsNative.wlr_xdg_toplevel_set_resizing(toplevelPtr, configure.resizing)
            sentResizing = configure.resizing
        }
        if (configure.tiled != sentTiled) {
            serial = WlrootsNative.wlr_xdg_toplevel_set_tiled(
                toplevelPtr,
                if (configure.tiled) TiledEdges else 0,
            )
            sentTiled = configure.tiled
        }
        return serial
    }

    /**
     * Requests activation/deactivation for this toplevel. Returns the configure
     * serial, or 0 when the value is unchanged or the toplevel cannot be
     * configured yet.
     */
    public fun setActivated(activated: Boolean): Int {
        assertUsable()
        if (!wlr_xdg_surface.initialized(xdgSurfacePtr)) return 0
        if (sentActivated == activated) return 0
        sentActivated = activated
        return WlrootsNative.wlr_xdg_toplevel_set_activated(toplevelPtr, activated)
    }

    /**
     * Schedules a configure that repeats the current state. This is the
     * protocol-safe reply to a request the host declines.
     */
    public fun scheduleConfigure(): Int {
        assertUsable()
        if (!wlr_xdg_surface.initialized(xdgSurfacePtr)) return 0
        return WlrootsNative.wlr_xdg_surface_schedule_configure(xdgSurfacePtr)
    }

    /**
     * Attaches the xdg-decoration object that belongs to this toplevel. The
     * backend calls this from the decoration manager's new-toplevel event,
     * possibly before the toplevel's first commit; the wrapper then negotiates
     * server-side decoration without requiring any state observer.
     */
    internal fun attachDecoration(decoration: MemorySegment) {
        backend.assertThread()
        check(!disposed) { "Cannot attach a decoration to a disposed WlrootsToplevel(id=$id)" }
        if (decoration.isNullAddress()) return
        if (!decorationPtr.isNullAddress() && decorationPtr.address() == decoration.address()) return

        closeDecorationListeners()
        decorationPtr = decoration
        negotiationRequested = false

        val events = wlr_xdg_toplevel_decoration_v1.events(decoration)
        decorationListeners.add(
            listener(wlr_xdg_toplevel_decoration_v1.events.request_mode(events)) {
                // A client may ask to change modes after the initial negotiation.
                negotiationRequested = false
                negotiateDecoration()
                refresh()
            },
        )
        decorationListeners.add(
            listener(wlr_xdg_toplevel_decoration_v1.events.destroy(events)) {
                closeDecorationListeners()
                decorationPtr = MemorySegment.NULL
                negotiationRequested = false
                refresh()
            },
        )

        negotiateDecoration()
        refresh()
    }

    private fun attachToplevelListeners() {
        val events = wlr_xdg_toplevel.events(toplevelPtr)
        listeners.add(listener(wlr_xdg_toplevel.events.destroy(events)) { dispose() })
        listeners.add(
            listener(wlr_xdg_toplevel.events.set_title(events)) {
                cachedTitle = wlr_xdg_toplevel.title(toplevelPtr).cStringOrNull().orEmpty()
                refresh()
            },
        )
        listeners.add(
            listener(wlr_xdg_toplevel.events.set_app_id(events)) {
                cachedAppId = wlr_xdg_toplevel.app_id(toplevelPtr).cStringOrNull()
                refresh()
            },
        )
        listeners.add(
            listener(wlr_xdg_toplevel.events.request_maximize(events)) {
                val requested = wlr_xdg_toplevel.requested(toplevelPtr)
                dispatchRequest(
                    ToplevelRequest.Maximize(wlr_xdg_toplevel_requested.maximized(requested)),
                )
                refresh()
            },
        )
        listeners.add(
            listener(wlr_xdg_toplevel.events.request_fullscreen(events)) {
                val requested = wlr_xdg_toplevel.requested(toplevelPtr)
                dispatchRequest(
                    ToplevelRequest.Fullscreen(
                        fullscreen = wlr_xdg_toplevel_requested.fullscreen(requested),
                        outputId = resolveOutputId(
                            wlr_xdg_toplevel_requested.fullscreen_output(requested),
                        ),
                    ),
                )
                refresh()
            },
        )
        listeners.add(
            listener(wlr_xdg_toplevel.events.request_minimize(events)) {
                dispatchRequest(ToplevelRequest.Minimize)
                refresh()
            },
        )
        listeners.add(
            listener(wlr_xdg_toplevel.events.request_move(events)) { event ->
                dispatchRequest(
                    ToplevelRequest.Move(
                        seatClient = wlr_xdg_toplevel_move_event.seat(event),
                        serial = wlr_xdg_toplevel_move_event.serial(event),
                    ),
                )
            },
        )
        listeners.add(
            listener(wlr_xdg_toplevel.events.request_resize(events)) { event ->
                val edge = resizeEdge(wlr_xdg_toplevel_resize_event.edges(event))
                if (edge != null) {
                    dispatchRequest(
                        ToplevelRequest.Resize(
                            seatClient = wlr_xdg_toplevel_resize_event.seat(event),
                            serial = wlr_xdg_toplevel_resize_event.serial(event),
                            edge = edge,
                        ),
                    )
                }
            },
        )
    }

    private fun attachXdgSurfaceListeners() {
        val events = wlr_xdg_surface.events(xdgSurfacePtr)
        listeners.add(
            listener(wlr_xdg_surface.events.configure(events)) { event ->
                sentConfigureSerial = wlr_xdg_surface_configure.serial(event)
                refresh()
            },
        )
        listeners.add(
            listener(wlr_xdg_surface.events.ack_configure(events)) { event ->
                ackedConfigureSerial = wlr_xdg_surface_configure.serial(event)
                refresh()
            },
        )
    }

    private fun attachSurfaceListeners() {
        val events = wlr_surface.events(surfacePtr)
        listeners.add(listener(wlr_surface.events.commit(events)) { refresh() })
        listeners.add(listener(wlr_surface.events.map(events)) { refresh() })
        listeners.add(
            listener(wlr_surface.events.unmap(events)) {
                // wlroots resets the xdg-surface on unmap: the next commit is a
                // new initial commit and needs a fresh initial configure. The
                // client's configure state is gone, so our send dedup must be
                // reset as well or a remap would never receive its configure.
                resetProtocolNegotiation()
                // During the unmap signal wlroots has not cleared initialized yet.
                // Publishing membership must not consume the next initial configure.
                publishStateIfChanged()
            },
        )
        listeners.add(listener(wlr_surface.events.destroy(events)) { dispose() })
    }

    private fun resetProtocolNegotiation() {
        // wlroots resets the xdg-toplevel role object on unmap: title, app_id
        // and configure state are freed, and the next commit is a new initial
        // commit. Mirror that reset so a remap neither keeps stale metadata nor
        // suppresses the new initial configure.
        cachedTitle = ""
        cachedAppId = null
        sentConfigureSerial = 0
        ackedConfigureSerial = 0
        initialConfigureSent = false
        negotiationRequested = false
        sentSize = null
        sentMaximized = null
        sentFullscreen = null
        sentResizing = null
        sentTiled = null
        sentActivated = null
    }

    private fun dispatchRequest(request: ToplevelRequest) {
        val handler = requestHandler
        val consumed = try {
            handler != null && handler(request)
        } catch (failure: Throwable) {
            backend.requestStop(failure)
            return
        }
        if (consumed) return
        when (request) {
            is ToplevelRequest.Maximize -> replyToStateRequest()
            is ToplevelRequest.Fullscreen -> replyToStateRequest()
            is ToplevelRequest.Minimize -> replyToStateRequest()
            is ToplevelRequest.Move, is ToplevelRequest.Resize -> Unit
        }
    }

    /**
     * xdg-shell requires a configure for every maximize/fullscreen/minimize
     * request, even when the compositor declines it. A host that returned true
     * is responsible for sending its own configure after layout.
     */
    private fun replyToStateRequest() {
        if (!wlr_xdg_surface.initialized(xdgSurfacePtr)) {
            configureReplyPending = true
            return
        }
        backend.dispatcher.defer(
            Runnable {
                if (!disposed) scheduleConfigure()
            },
        )
    }

    private fun refresh() {
        if (disposed) return
        val initialized = wlr_xdg_surface.initialized(xdgSurfacePtr)
        if (initialized && !initialConfigureSent) {
            // The client's initial commit has been processed. Let it choose
            // its own initial size; waiting for a Compose layout would leave an
            // uninitialized toplevel unable to map.
            initialConfigureSent = true
            WlrootsNative.wlr_xdg_toplevel_set_size(toplevelPtr, 0, 0)
        }
        if (initialized) negotiateDecoration()
        publishStateIfChanged()
        if (disposed) return
        if (initialized && configureReplyPending) {
            configureReplyPending = false
            replyToStateRequest()
        }
    }

    /**
     * Ordinary commits arrive continuously while a client animates. Compare
     * the native values against the last published snapshot first so an
     * unchanged commit allocates neither a state object nor strings.
     */
    private fun publishStateIfChanged() {
        val previous = stateHolder.value
        val current = wlr_xdg_toplevel.current(toplevelPtr)
        val requested = wlr_xdg_toplevel.requested(toplevelPtr)
        val xdgCurrent = wlr_xdg_surface.current(xdgSurfacePtr)
        val geometry = wlr_xdg_surface.geometry(xdgSurfacePtr)
        val geometryX = wlr_box.x(geometry)
        val geometryY = wlr_box.y(geometry)
        val minSize = NativeSize(
            wlr_xdg_toplevel_state.min_width(current),
            wlr_xdg_toplevel_state.min_height(current),
        )
        val maxSize = NativeSize(
            wlr_xdg_toplevel_state.max_width(current),
            wlr_xdg_toplevel_state.max_height(current),
        )
        val contentGeometry = NativeRect(
            left = geometryX,
            top = geometryY,
            right = geometryX + wlr_box.width(geometry),
            bottom = geometryY + wlr_box.height(geometry),
        )
        val requestedOutputId = resolveOutputId(
            wlr_xdg_toplevel_requested.fullscreen_output(requested),
        )
        val decorationMode = readDecorationMode()
        val committedConfigureSerial = wlr_xdg_surface_state.configure_serial(xdgCurrent)
        val unchanged = previous.title == cachedTitle &&
            previous.appId == cachedAppId &&
            previous.isMapped == wlr_surface.mapped(surfacePtr) &&
            previous.isAlive &&
            previous.isInitialized == wlr_xdg_surface.initialized(xdgSurfacePtr) &&
            previous.minSize == minSize &&
            previous.maxSize == maxSize &&
            previous.contentGeometry == contentGeometry &&
            previous.requestedMaximized == wlr_xdg_toplevel_requested.maximized(requested) &&
            previous.requestedFullscreen == wlr_xdg_toplevel_requested.fullscreen(requested) &&
            previous.requestedMinimized == wlr_xdg_toplevel_requested.minimized(requested) &&
            previous.requestedFullscreenOutputId == requestedOutputId &&
            previous.ackedMaximized == wlr_xdg_toplevel_state.maximized(current) &&
            previous.ackedFullscreen == wlr_xdg_toplevel_state.fullscreen(current) &&
            previous.ackedResizing == wlr_xdg_toplevel_state.resizing(current) &&
            previous.ackedActivated == wlr_xdg_toplevel_state.activated(current) &&
            previous.sentConfigureSerial == sentConfigureSerial &&
            previous.ackedConfigureSerial == ackedConfigureSerial &&
            previous.committedConfigureSerial == committedConfigureSerial &&
            previous.decorationMode == decorationMode
        if (unchanged) return
        stateHolder.update(
            ToplevelState(
                title = cachedTitle,
                appId = cachedAppId,
                isMapped = wlr_surface.mapped(surfacePtr),
                isAlive = !disposed,
                isInitialized = wlr_xdg_surface.initialized(xdgSurfacePtr),
                minSize = minSize,
                maxSize = maxSize,
                contentGeometry = contentGeometry,
                requestedMaximized = wlr_xdg_toplevel_requested.maximized(requested),
                requestedFullscreen = wlr_xdg_toplevel_requested.fullscreen(requested),
                requestedMinimized = wlr_xdg_toplevel_requested.minimized(requested),
                requestedFullscreenOutputId = requestedOutputId,
                ackedMaximized = wlr_xdg_toplevel_state.maximized(current),
                ackedFullscreen = wlr_xdg_toplevel_state.fullscreen(current),
                ackedResizing = wlr_xdg_toplevel_state.resizing(current),
                ackedActivated = wlr_xdg_toplevel_state.activated(current),
                sentConfigureSerial = sentConfigureSerial,
                ackedConfigureSerial = ackedConfigureSerial,
                committedConfigureSerial = committedConfigureSerial,
                decorationMode = decorationMode,
            ),
        )
    }

    private fun negotiateDecoration() {
        if (disposed || negotiationRequested || decorationPtr.isNullAddress()) return
        if (!wlr_xdg_surface.initialized(xdgSurfacePtr)) return
        negotiationRequested = true
        WlrootsNative.wlr_xdg_toplevel_decoration_v1_set_mode(
            decorationPtr,
            WlrootsNative.WLR_XDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE(),
        )
    }

    private fun readState(): ToplevelState {
        val current = wlr_xdg_toplevel.current(toplevelPtr)
        val requested = wlr_xdg_toplevel.requested(toplevelPtr)
        val xdgCurrent = wlr_xdg_surface.current(xdgSurfacePtr)
        val geometry = wlr_xdg_surface.geometry(xdgSurfacePtr)
        val geometryX = wlr_box.x(geometry)
        val geometryY = wlr_box.y(geometry)
        return ToplevelState(
            title = cachedTitle,
            appId = cachedAppId,
            isMapped = wlr_surface.mapped(surfacePtr),
            isAlive = !disposed,
            isInitialized = wlr_xdg_surface.initialized(xdgSurfacePtr),
            minSize = NativeSize(
                wlr_xdg_toplevel_state.min_width(current),
                wlr_xdg_toplevel_state.min_height(current),
            ),
            maxSize = NativeSize(
                wlr_xdg_toplevel_state.max_width(current),
                wlr_xdg_toplevel_state.max_height(current),
            ),
            contentGeometry = NativeRect(
                left = geometryX,
                top = geometryY,
                right = geometryX + wlr_box.width(geometry),
                bottom = geometryY + wlr_box.height(geometry),
            ),
            requestedMaximized = wlr_xdg_toplevel_requested.maximized(requested),
            requestedFullscreen = wlr_xdg_toplevel_requested.fullscreen(requested),
            requestedMinimized = wlr_xdg_toplevel_requested.minimized(requested),
            requestedFullscreenOutputId = resolveOutputId(
                wlr_xdg_toplevel_requested.fullscreen_output(requested),
            ),
            ackedMaximized = wlr_xdg_toplevel_state.maximized(current),
            ackedFullscreen = wlr_xdg_toplevel_state.fullscreen(current),
            ackedResizing = wlr_xdg_toplevel_state.resizing(current),
            ackedActivated = wlr_xdg_toplevel_state.activated(current),
            sentConfigureSerial = sentConfigureSerial,
            ackedConfigureSerial = ackedConfigureSerial,
            committedConfigureSerial = wlr_xdg_surface_state.configure_serial(xdgCurrent),
            decorationMode = readDecorationMode(),
        )
    }

    private fun readDecorationMode(): DecorationMode {
        if (decorationPtr.isNullAddress()) return DecorationMode.None
        val mode = wlr_xdg_toplevel_decoration_v1_state.mode(
            wlr_xdg_toplevel_decoration_v1.current(decorationPtr),
        )
        return when (mode) {
            WlrootsNative.WLR_XDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE() -> DecorationMode.ServerSide
            WlrootsNative.WLR_XDG_TOPLEVEL_DECORATION_V1_MODE_CLIENT_SIDE() -> DecorationMode.ClientSide
            else -> DecorationMode.None
        }
    }

    private fun resolveOutputId(outputPointer: MemorySegment): OutputId? {
        if (outputPointer.isNullAddress()) return null
        val address = outputPointer.address()
        val outputs = backend.outputs.value
        var index = 0
        while (index < outputs.size) {
            val output = outputs[index++]
            if (!output.handle.isNullAddress() && output.handle.address() == address) return output.id
        }
        return null
    }

    private fun resizeEdge(value: Int): ToplevelResizeEdge? = when (value) {
        EDGE_TOP -> ToplevelResizeEdge.Top
        EDGE_BOTTOM -> ToplevelResizeEdge.Bottom
        EDGE_LEFT -> ToplevelResizeEdge.Left
        EDGE_RIGHT -> ToplevelResizeEdge.Right
        EDGE_TOP or EDGE_LEFT -> ToplevelResizeEdge.TopLeft
        EDGE_TOP or EDGE_RIGHT -> ToplevelResizeEdge.TopRight
        EDGE_BOTTOM or EDGE_LEFT -> ToplevelResizeEdge.BottomLeft
        EDGE_BOTTOM or EDGE_RIGHT -> ToplevelResizeEdge.BottomRight
        else -> null
    }

    private fun closeDecorationListeners() {
        for (listener in decorationListeners) listener.close()
        decorationListeners.clear()
    }

    private fun listener(signal: MemorySegment, onEvent: (MemorySegment) -> Unit): SignalListener =
        SignalListener.attach(
            signal,
            onError = { failure -> backend.requestStop(failure) },
            deferClose = backend.dispatcher::defer,
            onEvent = onEvent,
        )

    private fun assertUsable() {
        backend.assertThread()
        check(!disposed) { "WlrootsToplevel(id=$id) has been destroyed" }
    }

    private companion object {
        // enum wlr_edges in wlr/util/edges.h; values are not part of the
        // generated bindings because no included function takes the enum.
        const val EDGE_TOP = 1
        const val EDGE_BOTTOM = 2
        const val EDGE_LEFT = 4
        const val EDGE_RIGHT = 8
    }
}
