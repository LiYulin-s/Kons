package uk.yurin.kons.input

import androidx.compose.runtime.Immutable
import uk.yurin.wlroots.PointerDeviceConfig
import uk.yurin.wlroots.TouchpadClickMethod
import uk.yurin.wlroots.TouchpadScrollMethod

/** Mouse pointer configuration applied to non-touchpad libinput pointer devices. */
@Immutable
data class MouseConfig(
    val naturalScroll: Boolean = false,
    val accelSpeed: Float = 0f,
    val flatAccel: Boolean = false,
    val leftHanded: Boolean = false,
    val middleEmulation: Boolean = false,
    val scrollFactor: Float = 1f,
) {
    fun toPointerDeviceConfig(): PointerDeviceConfig = PointerDeviceConfig(
        naturalScroll = naturalScroll,
        accelSpeed = accelSpeed.coerceIn(-1f, 1f),
        flatAccel = flatAccel,
        leftHanded = leftHanded,
        middleEmulation = middleEmulation,
        tapToClick = false,
        tapAndDrag = false,
        disableWhileTyping = false,
    )
}

/** Touchpad configuration applied to libinput touchpad devices. */
@Immutable
data class TouchpadConfig(
    val naturalScroll: Boolean = true,
    val tapToClick: Boolean = true,
    val tapAndDrag: Boolean = true,
    val disableWhileTyping: Boolean = true,
    val accelSpeed: Float = 0f,
    val flatAccel: Boolean = false,
    val leftHanded: Boolean = false,
    val middleEmulation: Boolean = false,
    val scrollMethod: TouchpadScrollMethod = TouchpadScrollMethod.TwoFinger,
    val clickMethod: TouchpadClickMethod = TouchpadClickMethod.ClickFinger,
    val scrollFactor: Float = 1f,
) {
    fun toPointerDeviceConfig(): PointerDeviceConfig = PointerDeviceConfig(
        naturalScroll = naturalScroll,
        accelSpeed = accelSpeed.coerceIn(-1f, 1f),
        flatAccel = flatAccel,
        leftHanded = leftHanded,
        middleEmulation = middleEmulation,
        tapToClick = tapToClick,
        tapAndDrag = tapAndDrag,
        disableWhileTyping = disableWhileTyping,
        scrollMethod = scrollMethod,
        clickMethod = clickMethod,
    )
}

/** Combined mouse & touchpad preferences applied by the compositor runtime. */
@Immutable
data class InputDeviceConfig(
    val mouse: MouseConfig = MouseConfig(),
    val touchpad: TouchpadConfig = TouchpadConfig(),
)
