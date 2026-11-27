package uk.yurin.wlroots

import java.lang.foreign.MemorySegment
import kotlinx.coroutines.flow.StateFlow
import uk.yurin.wlroots.ffm.SignalListener
import uk.yurin.wlroots.ffm.cStringOrNull
import uk.yurin.wlroots.ffm.isNullAddress
import uk.yurin.wlroots.ffm.generated.WlrootsNative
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

/** Touchpad scrolling method mapped to `libinput_config_scroll_method`. */
enum class TouchpadScrollMethod {
    TwoFinger,
    Edge,
    Disabled,
}

/** Touchpad click method mapped to `libinput_config_click_method`. */
enum class TouchpadClickMethod {
    ClickFinger,
    ButtonAreas,
}

/** Pointer / touchpad configuration applied directly to a libinput device handle. */
data class PointerDeviceConfig(
    val naturalScroll: Boolean = false,
    val accelSpeed: Float = 0f,
    val flatAccel: Boolean = false,
    val leftHanded: Boolean = false,
    val middleEmulation: Boolean = false,
    val tapToClick: Boolean = true,
    val tapAndDrag: Boolean = true,
    val disableWhileTyping: Boolean = true,
    val scrollMethod: TouchpadScrollMethod = TouchpadScrollMethod.TwoFinger,
    val clickMethod: TouchpadClickMethod = TouchpadClickMethod.ClickFinger,
)

/** Copied, immutable description of one native input device. */
data class InputDeviceState(
    val id: InputDeviceId,
    val name: String,
    val type: InputDeviceType,
    val isAlive: Boolean,
    val isLibinput: Boolean = false,
    val isTouchpad: Boolean = false,
    val hasNaturalScroll: Boolean = false,
    val hasAccel: Boolean = false,
    val hasDwt: Boolean = false,
    val hasLeftHanded: Boolean = false,
    val hasMiddleEmulation: Boolean = false,
)

/**
 * A backend-owned wlroots input device.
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

    private val initialLibinputCaps: LibinputCapabilities = probeLibinputCapabilities(device)

    private val nativeState = NativeState(
        InputDeviceState(
            id = id,
            name = name,
            type = type,
            isAlive = true,
            isLibinput = initialLibinputCaps.isLibinput,
            isTouchpad = initialLibinputCaps.isTouchpad,
            hasNaturalScroll = initialLibinputCaps.hasNaturalScroll,
            hasAccel = initialLibinputCaps.hasAccel,
            hasDwt = initialLibinputCaps.hasDwt,
            hasLeftHanded = initialLibinputCaps.hasLeftHanded,
            hasMiddleEmulation = initialLibinputCaps.hasMiddleEmulation,
        ),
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
     * Registers a synchronous owner-thread state observer.
     */
    fun observeState(listener: (InputDeviceState) -> Unit): AutoCloseable =
        nativeState.observe(listener)

    /**
     * Applies mouse/touchpad libinput configuration on the compositor owner thread.
     * Safe no-op for non-libinput devices (e.g. nested Wayland or headless virtual pointers).
     */
    fun applyPointerConfig(config: PointerDeviceConfig) {
        backend.assertThread()
        if (closed || !isAlive || type != InputDeviceType.Pointer) return
        if (!WlrootsNative.wlr_input_device_is_libinput(device)) return
        val libinputDev = WlrootsNative.wlr_libinput_get_device_handle(device)
        if (libinputDev.isNullAddress()) return

        if (WlrootsNative.libinput_device_config_scroll_has_natural_scroll(libinputDev) != 0) {
            WlrootsNative.libinput_device_config_scroll_set_natural_scroll_enabled(
                libinputDev,
                if (config.naturalScroll) 1 else 0,
            )
        }
        if (WlrootsNative.libinput_device_config_accel_is_available(libinputDev) != 0) {
            val profiles = WlrootsNative.libinput_device_config_accel_get_profiles(libinputDev)
            val desiredProfile = if (config.flatAccel) {
                WlrootsNative.LIBINPUT_CONFIG_ACCEL_PROFILE_FLAT()
            } else {
                WlrootsNative.LIBINPUT_CONFIG_ACCEL_PROFILE_ADAPTIVE()
            }
            if ((profiles and desiredProfile) != 0) {
                WlrootsNative.libinput_device_config_accel_set_profile(libinputDev, desiredProfile)
            }
            WlrootsNative.libinput_device_config_accel_set_speed(
                libinputDev,
                config.accelSpeed.coerceIn(-1f, 1f).toDouble(),
            )
        }
        if (WlrootsNative.libinput_device_config_left_handed_is_available(libinputDev) != 0) {
            WlrootsNative.libinput_device_config_left_handed_set(
                libinputDev,
                if (config.leftHanded) 1 else 0,
            )
        }
        if (WlrootsNative.libinput_device_config_middle_emulation_is_available(libinputDev) != 0) {
            WlrootsNative.libinput_device_config_middle_emulation_set_enabled(
                libinputDev,
                if (config.middleEmulation) {
                    WlrootsNative.LIBINPUT_CONFIG_MIDDLE_EMULATION_ENABLED()
                } else {
                    WlrootsNative.LIBINPUT_CONFIG_MIDDLE_EMULATION_DISABLED()
                },
            )
        }

        val fingerCount = WlrootsNative.libinput_device_config_tap_get_finger_count(libinputDev)
        if (fingerCount > 0) {
            WlrootsNative.libinput_device_config_tap_set_enabled(
                libinputDev,
                if (config.tapToClick) WlrootsNative.LIBINPUT_CONFIG_TAP_ENABLED()
                else WlrootsNative.LIBINPUT_CONFIG_TAP_DISABLED(),
            )
            WlrootsNative.libinput_device_config_tap_set_drag_enabled(
                libinputDev,
                if (config.tapAndDrag) WlrootsNative.LIBINPUT_CONFIG_DRAG_ENABLED()
                else WlrootsNative.LIBINPUT_CONFIG_DRAG_DISABLED(),
            )
            WlrootsNative.libinput_device_config_tap_set_button_map(
                libinputDev,
                WlrootsNative.LIBINPUT_CONFIG_TAP_MAP_LRM(),
            )
        }

        if (WlrootsNative.libinput_device_config_dwt_is_available(libinputDev) != 0) {
            WlrootsNative.libinput_device_config_dwt_set_enabled(
                libinputDev,
                if (config.disableWhileTyping) WlrootsNative.LIBINPUT_CONFIG_DWT_ENABLED()
                else WlrootsNative.LIBINPUT_CONFIG_DWT_DISABLED(),
            )
        }

        val scrollMethods = WlrootsNative.libinput_device_config_scroll_get_methods(libinputDev)
        val targetScrollMethod = when (config.scrollMethod) {
            TouchpadScrollMethod.TwoFinger -> WlrootsNative.LIBINPUT_CONFIG_SCROLL_2FG()
            TouchpadScrollMethod.Edge -> WlrootsNative.LIBINPUT_CONFIG_SCROLL_EDGE()
            TouchpadScrollMethod.Disabled -> WlrootsNative.LIBINPUT_CONFIG_SCROLL_NO_SCROLL()
        }
        if (targetScrollMethod == WlrootsNative.LIBINPUT_CONFIG_SCROLL_NO_SCROLL() ||
            (scrollMethods and targetScrollMethod) != 0
        ) {
            WlrootsNative.libinput_device_config_scroll_set_method(libinputDev, targetScrollMethod)
        }

        val clickMethods = WlrootsNative.libinput_device_config_click_get_methods(libinputDev)
        val targetClickMethod = when (config.clickMethod) {
            TouchpadClickMethod.ClickFinger -> WlrootsNative.LIBINPUT_CONFIG_CLICK_METHOD_CLICKFINGER()
            TouchpadClickMethod.ButtonAreas -> WlrootsNative.LIBINPUT_CONFIG_CLICK_METHOD_BUTTON_AREAS()
        }
        if ((clickMethods and targetClickMethod) != 0) {
            WlrootsNative.libinput_device_config_click_set_method(libinputDev, targetClickMethod)
        }
    }

    init {
        destroyListener = SignalListener.attach(
            wlr_input_device.events.destroy(wlr_input_device.events(device)),
            backend::requestStop,
            backend.dispatcher::defer,
        ) {
            handleDestroyed()
        }
    }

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
        "WlrootsInputDevice(id=$id, name='$name', type=$type, touchpad=${nativeState.value.isTouchpad}, isAlive=${nativeState.value.isAlive})"

    private data class LibinputCapabilities(
        val isLibinput: Boolean = false,
        val isTouchpad: Boolean = false,
        val hasNaturalScroll: Boolean = false,
        val hasAccel: Boolean = false,
        val hasDwt: Boolean = false,
        val hasLeftHanded: Boolean = false,
        val hasMiddleEmulation: Boolean = false,
    )

    private companion object {
        fun probeLibinputCapabilities(device: MemorySegment): LibinputCapabilities {
            if (!WlrootsNative.wlr_input_device_is_libinput(device)) return LibinputCapabilities()
            val libinputDev = WlrootsNative.wlr_libinput_get_device_handle(device)
            if (libinputDev.isNullAddress()) return LibinputCapabilities()
            return LibinputCapabilities(
                isLibinput = true,
                isTouchpad = WlrootsNative.libinput_device_config_tap_get_finger_count(libinputDev) > 0,
                hasNaturalScroll = WlrootsNative.libinput_device_config_scroll_has_natural_scroll(libinputDev) != 0,
                hasAccel = WlrootsNative.libinput_device_config_accel_is_available(libinputDev) != 0,
                hasDwt = WlrootsNative.libinput_device_config_dwt_is_available(libinputDev) != 0,
                hasLeftHanded = WlrootsNative.libinput_device_config_left_handed_is_available(libinputDev) != 0,
                hasMiddleEmulation = WlrootsNative.libinput_device_config_middle_emulation_is_available(libinputDev) != 0,
            )
        }
    }
}
