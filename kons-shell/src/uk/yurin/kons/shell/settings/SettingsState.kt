package uk.yurin.kons.shell.settings

import androidx.compose.runtime.Immutable
import com.materialkolor.PaletteStyle
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import uk.yurin.kons.input.InputDeviceConfig
import uk.yurin.kons.input.MouseConfig
import uk.yurin.kons.input.TouchpadConfig
import uk.yurin.kons.shell.appearance.WallpaperPreferences
import uk.yurin.kons.shell.launcher.LauncherState
import uk.yurin.wlroots.OutputConfigRequest
import uk.yurin.wlroots.TouchpadClickMethod
import uk.yurin.wlroots.TouchpadScrollMethod

/** Persisted configuration for one physical output, keyed by [uk.yurin.wlroots.OutputState.configKey]. */
@Immutable
@Serializable
internal data class DisplayOutputPreference(
    val scale: Float = 1f,
    val modeWidth: Int? = null,
    val modeHeight: Int? = null,
    val modeRefreshMHz: Int? = null,
    val transform: Int = 0,
    val enabled: Boolean = true,
    val layoutX: Int? = null,
    val layoutY: Int? = null,
) {
    fun toOutputConfigRequest(): OutputConfigRequest = OutputConfigRequest(
        enabled = enabled,
        modeWidth = modeWidth,
        modeHeight = modeHeight,
        modeRefreshMHz = modeRefreshMHz,
        scale = scale,
        transform = transform,
        layoutX = layoutX,
        layoutY = layoutY,
    )
}

@Immutable
@Serializable
internal data class DisplayPreferences(
    val outputs: Map<String, DisplayOutputPreference> = emptyMap(),
)

@Immutable
@Serializable
internal data class InputPreferences(
    val mouseNaturalScroll: Boolean = false,
    val mouseAccelSpeed: Float = 0f,
    val mouseFlatAccel: Boolean = false,
    val mouseLeftHanded: Boolean = false,
    val mouseMiddleEmulation: Boolean = false,
    val mouseScrollFactor: Float = 1f,
    val touchpadNaturalScroll: Boolean = true,
    val touchpadTapToClick: Boolean = true,
    val touchpadTapAndDrag: Boolean = true,
    val touchpadDisableWhileTyping: Boolean = true,
    val touchpadAccelSpeed: Float = 0f,
    val touchpadFlatAccel: Boolean = false,
    val touchpadLeftHanded: Boolean = false,
    val touchpadMiddleEmulation: Boolean = false,
    val touchpadScrollMethod: String = "two_finger",
    val touchpadClickMethod: String = "clickfinger",
    val touchpadScrollFactor: Float = 1f,
) {
    fun toInputDeviceConfig(): InputDeviceConfig = InputDeviceConfig(
        mouse = MouseConfig(
            naturalScroll = mouseNaturalScroll,
            accelSpeed = mouseAccelSpeed.coerceIn(-1f, 1f),
            flatAccel = mouseFlatAccel,
            leftHanded = mouseLeftHanded,
            middleEmulation = mouseMiddleEmulation,
            scrollFactor = mouseScrollFactor.coerceIn(0.25f, 3f),
        ),
        touchpad = TouchpadConfig(
            naturalScroll = touchpadNaturalScroll,
            tapToClick = touchpadTapToClick,
            tapAndDrag = touchpadTapAndDrag,
            disableWhileTyping = touchpadDisableWhileTyping,
            accelSpeed = touchpadAccelSpeed.coerceIn(-1f, 1f),
            flatAccel = touchpadFlatAccel,
            leftHanded = touchpadLeftHanded,
            middleEmulation = touchpadMiddleEmulation,
            scrollMethod = when (touchpadScrollMethod) {
                "edge" -> TouchpadScrollMethod.Edge
                "disabled" -> TouchpadScrollMethod.Disabled
                else -> TouchpadScrollMethod.TwoFinger
            },
            clickMethod = when (touchpadClickMethod) {
                "button_areas" -> TouchpadClickMethod.ButtonAreas
                else -> TouchpadClickMethod.ClickFinger
            },
            scrollFactor = touchpadScrollFactor.coerceIn(0.25f, 3f),
        ),
    )
}

@Immutable
@Serializable
internal data class AudioPreferences(
    val allowOverdrive: Boolean = false,
    val showUnavailablePorts: Boolean = false,
)

@Immutable
@Serializable
internal data class LockPreferences(
    val autoLockTimeoutMinutes: Int = 0,
    val lockBeforeSleep: Boolean = true,
    val hideNotificationsWhenLocked: Boolean = true,
)

/** Shell settings persisted as one value; independent of applets. */
@Immutable
@Serializable
internal data class SettingsState(
    val darkTheme: Boolean = true,
    val dynamicColor: Boolean = true,
    @Serializable(with = PaletteStyleSerializer::class) val paletteStyle: PaletteStyle = PaletteStyle.TonalSpot,
    val wallpaperKind: WallpaperPreferences = WallpaperPreferences(),
    val reduceTransparency: Boolean = false,
    val launcher: LauncherState = LauncherState(),
    val displays: DisplayPreferences = DisplayPreferences(),
    val input: InputPreferences = InputPreferences(),
    val audio: AudioPreferences = AudioPreferences(),
    val lock: LockPreferences = LockPreferences(),
)

/** `com.materialkolor.PaletteStyle` is a third-party sealed type; store it by name. */
internal object PaletteStyleSerializer : KSerializer<PaletteStyle> {
    override val descriptor = PrimitiveSerialDescriptor("PaletteStyle", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: PaletteStyle) = encoder.encodeString(value.name)

    override fun deserialize(decoder: Decoder): PaletteStyle =
        PaletteStyle.fromNameOrNull(decoder.decodeString()) ?: PaletteStyle.TonalSpot
}
