package uk.yurin.wlroots

import java.lang.foreign.MemorySegment
import kotlinx.coroutines.flow.StateFlow
import uk.yurin.wlroots.ffm.SignalListener
import uk.yurin.wlroots.ffm.cStringOrNull
import uk.yurin.wlroots.ffm.isNullAddress
import uk.yurin.wlroots.ffm.generated.wlr_input_device

/**
 * The wlroots input device kinds. Only keyboard, pointer and touch are routed
 * by Kons; the remaining kinds are exposed for other WM consumers.
 */
enum class InputDeviceType(val nativeValue: Int) {
    Keyboard(0),
    Pointer(1),
    Touch(2),
    Tablet(3),
    TabletPad(4),
    Switch(5),
    Other(-1),
    ;

    companion object {
        internal fun fromNative(value: Int): InputDeviceType =
            entries.firstOrNull { it.nativeValue == value } ?: Other
    }
}

/** Copied, immutable description of one native input device. */
data class InputDeviceState(
    val id: InputDeviceId,
    val name: String,
    val type: InputDeviceType,
    val isAlive: Boolean,
)

/**
 * A backend-owned wlroots input device.
 *
 * The wrapper is created by [WlrootsBackend] before the new-device signal is
 * forwarded to the host. It owns the device's `destroy` listener only; the
 * native `wlr_input_device` itself belongs to the wlroots backend and is never
 * destroyed or freed here. [state] carries only copied values; the live native
 * pointer is available through the explicitly owner-checked [handle] escape.
 *
 * Device death is delivered synchronously on the compositor thread before the
 * native object is freed, so [observeState] observers can drop their routing
 * state without registering a second native destroy listener. This listener is
 * attached by the backend before any cursor/keyboard adapter is attached to the
 * device, so it also runs before wlroots finishes the device-specific structs;
 * observers can therefore close their keyboard listeners before
 * `wlr_keyboard_finish()` asserts that they are gone.
 */
class WlrootsInputDevice internal constructor(
    private val backend: WlrootsBackend,
    val id: InputDeviceId,
    private val device: MemorySegment,
    private val onDestroyed: (WlrootsInputDevice) -> Unit,
) {
    init {
        backend.assertThread()
        require(!device.isNullAddress()) { "Cannot wrap a NULL input device (id=$id)" }
    }

    val name: String = wlr_input_device.name(device).cStringOrNull() ?: ""

    val type: InputDeviceType = InputDeviceType.fromNative(wlr_input_device.type(device))

    private val nativeState = NativeState(
        InputDeviceState(id = id, name = name, type = type, isAlive = true),
        backend::assertThread,
        backend::requestStop,
    )

    private var destroyListener: SignalListener? = null
    private var closed: Boolean = false

    /** Copied device state, safe to observe from any thread after construction. */
    val state: StateFlow<InputDeviceState> = nativeState.flow

    val isAlive: Boolean get() = nativeState.value.isAlive

    /**
     * Live native pointer for native adapters. This is the only escape hatch
     * for the `wlr_input_device`; it is owner-thread checked and fails once the
     * device has been destroyed.
     */
    val handle: MemorySegment
        get() {
            backend.assertThread()
            check(!closed) { "WlrootsInputDevice (id=$id) has been destroyed" }
            return device
        }

    /**
     * Registers a synchronous owner-thread state observer. The current state is
     * replayed immediately. The listener is invoked on the compositor thread,
     * so device death is observed before the native destroy callback returns.
     */
    fun observeState(listener: (InputDeviceState) -> Unit): AutoCloseable =
        nativeState.observe(listener)

    init {
        destroyListener = SignalListener.attach(
            wlr_input_device.events.destroy(wlr_input_device.events(device)),
            backend::requestStop,
            backend.dispatcher::defer,
        ) {
            handleDestroyed()
        }
    }

    /**
     * Detaches the wrapper and publishes its terminal `isAlive = false` state.
     * Called by the backend during an orderly shutdown. Idempotent and must run
     * on the compositor thread; it does not destroy the native device.
     */
    internal fun dispose() {
        backend.assertThread()
        if (closed) return
        handleDestroyed()
    }

    private fun handleDestroyed() {
        if (closed) return
        closed = true
        try {
            nativeState.update(nativeState.value.copy(isAlive = false))
        } finally {
            try {
                destroyListener?.close()
                destroyListener = null
            } finally {
                try {
                    onDestroyed(this)
                } finally {
                    nativeState.clearObservers()
                }
            }
        }
    }

    override fun toString(): String =
        "WlrootsInputDevice(id=$id, name='$name', type=$type, isAlive=${nativeState.value.isAlive})"
}
