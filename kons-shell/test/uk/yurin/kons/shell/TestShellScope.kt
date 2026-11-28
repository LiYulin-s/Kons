package uk.yurin.kons.shell

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.capture.ScreenCaptureHost
import uk.yurin.kons.config.ComponentPreferences
import uk.yurin.kons.display.DisplayEffectsHost
import uk.yurin.kons.keybind.KeybindHost
import uk.yurin.kons.keybind.toEntry
import uk.yurin.kons.notification.NotificationHost
import uk.yurin.kons.notification.NotificationsAdapter
import uk.yurin.kons.preferences.PreferenceStore
import uk.yurin.kons.scope.Applications
import uk.yurin.kons.scope.AudioControls
import uk.yurin.kons.scope.AudioState
import uk.yurin.kons.scope.BluetoothControls
import uk.yurin.kons.scope.BluetoothState
import uk.yurin.kons.scope.ClipboardControls
import uk.yurin.kons.scope.ClipboardItem
import uk.yurin.kons.scope.ClipboardItemKind
import uk.yurin.kons.scope.ClipboardState
import uk.yurin.kons.scope.InputMethods
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.scope.MediaControls
import uk.yurin.kons.scope.MediaSessionState
import uk.yurin.kons.scope.NetworkControls
import uk.yurin.kons.scope.NetworkState
import uk.yurin.kons.scope.Notifications
import uk.yurin.kons.scope.PowerControls
import uk.yurin.kons.scope.PowerState
import uk.yurin.kons.scope.ScreenCapture
import uk.yurin.kons.scope.ShellChrome
import uk.yurin.kons.scope.ShellScope
import uk.yurin.kons.scope.Shortcuts
import uk.yurin.kons.scope.SystemControls
import uk.yurin.kons.shell.runtime.capabilities.WindowManagementImpl
import uk.yurin.kons.window.WindowSlot
import uk.yurin.kons.shell.keybind.coreShellKeybinds
import uk.yurin.kons.shell.inputmethod.InputMethodPreferenceState
import uk.yurin.kons.shell.workspace.WindowManagerState

/** Tests retain ownership of [coroutineScope] and cancel it when their scene or session closes. */
internal class TestShellScope(
    override val coroutineScope: CoroutineScope,
    wm: WindowManagerState = WindowManagerState(2),
    windowsProvider: () -> List<WindowSlot> = { emptyList() },
    apps: List<DesktopApp> = emptyList(),
    pins: List<DesktopApp> = emptyList(),
    onLaunch: (DesktopApp) -> Unit = {},
    onToggleLauncher: () -> Unit = {},
    onClosePanels: () -> Unit = {},
    iconLoader: AppIconLoader? = null,
    applicationsError: String? = null,
    canEditPins: Boolean = true,
    captureFrame: () -> ImageBitmap? = { null },
    captureOutputDir: Path = Path.of(System.getProperty("java.io.tmpdir"), "kons-test-screenshots"),
    val notificationHost: NotificationHost = NotificationHost(coroutineScope),
    override val notifications: Notifications = NotificationsAdapter(notificationHost),
    override val screenCapture: ScreenCapture = ScreenCaptureHost(
        outputDir = captureOutputDir,
        captureFrame = captureFrame,
        notifications = notifications,
    ),
    override val displayEffects: DisplayEffectsHost = DisplayEffectsHost(),
    override val shortcuts: Shortcuts = object : Shortcuts {},
    override val inputMethod: InputMethods = TestInputMethodControls(),
    override val media: MediaControls = TestMediaControls(),
    override val system: SystemControls = TestSystemControls(),
    override val clipboard: ClipboardControls = TestClipboardControls(),
    onToggleAppletPopover: (String) -> Unit = {},
) : ShellScope {
    override val wm = WindowManagementImpl(wm, windowsProvider, onClosePanels)
    override val applications = TestApplications(
        apps, pins, onLaunch, iconLoader, applicationsError, canEditPins,
    )
    override val chrome = object : ShellChrome {
        override fun toggleLauncher() = onToggleLauncher()
        override fun closePanels() = onClosePanels()
        override fun toggleAppletPopover(appletId: String) = onToggleAppletPopover(appletId)
    }
}

internal class TestApplications(
    apps: List<DesktopApp>,
    pins: List<DesktopApp>,
    private val onLaunch: (DesktopApp) -> Unit,
    iconLoader: AppIconLoader?,
    error: String?,
    canEditPins: Boolean,
) : Applications {
    override var installed: List<DesktopApp> by mutableStateOf(apps.toList())
    override var pinned: List<DesktopApp> by mutableStateOf(pins.toList())
    override var iconLoader: AppIconLoader? by mutableStateOf(iconLoader)
    override var error: String? by mutableStateOf(error)
    override var canEditPins: Boolean by mutableStateOf(canEditPins)

    val launches = mutableStateListOf<DesktopApp>()
    val pinCalls = mutableStateListOf<DesktopApp>()
    val unpinCalls = mutableStateListOf<DesktopApp>()
    val movePinnedCalls = mutableStateListOf<Pair<DesktopApp, Int>>()

    override fun launch(app: DesktopApp) {
        launches += app
        onLaunch(app)
    }

    override fun pin(app: DesktopApp) {
        if (!canEditPins) return
        pinCalls += app
        if (pinned.none { it.id == app.id }) pinned = pinned + app
    }

    override fun unpin(app: DesktopApp) {
        if (!canEditPins) return
        unpinCalls += app
        pinned = pinned.filterNot { it.id == app.id }
    }

    override fun movePinned(app: DesktopApp, delta: Int) {
        if (!canEditPins) return
        movePinnedCalls += app to delta
        val current = pinned.toMutableList()
        val index = current.indexOfFirst { it.id == app.id }
        if (index < 0) return
        val target = (index + delta).coerceIn(0, current.lastIndex)
        if (target == index) return
        current.add(target, current.removeAt(index))
        pinned = current
    }
}

internal fun keybindHost(store: PreferenceStore? = null): KeybindHost =
    KeybindHost(coreShellKeybinds { }.map { it.toEntry() }, store)

@OptIn(ExperimentalComposeUiApi::class)
internal fun testShellScene(
    width: Int,
    height: Int,
    scope: ShellScope,
    inputMethod: TestInputMethodPlatform = TestInputMethodPlatform(),
    inputMethodPreferences: InputMethodPreferenceState? = null,
    content: @Composable () -> Unit,
): ImageComposeScene = ImageComposeScene(width, height) {
    CompositionLocalProvider(LocalShellScope provides scope) {
        TestInputMethodEnvironment(width, height, inputMethod, scope.coroutineScope, inputMethodPreferences, content)
    }
}

internal fun <C> testPreferences(current: () -> C, onSet: (C) -> Unit): ComponentPreferences<C> =
    object : ComponentPreferences<C> {
        override val value: C get() = current()
        override fun update(transform: (C) -> C) = onSet(transform(value))
    }

internal open class TestMediaControls(
    initialState: MediaSessionState = MediaSessionState(),
) : MediaControls {
    val mutableState = MutableStateFlow(initialState)
    override val state: StateFlow<MediaSessionState> = mutableState.asStateFlow()

    val actions = mutableListOf<String>()

    override fun selectPlayer(busName: String) {
        actions += "select:$busName"
        mutableState.value = mutableState.value.copy(activeBusName = busName)
    }

    override suspend fun playPause(): String? {
        actions += "playPause"
        return null
    }

    override suspend fun next(): String? {
        actions += "next"
        return null
    }

    override suspend fun previous(): String? {
        actions += "previous"
        return null
    }

    override suspend fun stop(): String? {
        actions += "stop"
        return null
    }

    override suspend fun seekTo(positionMicros: Long): String? {
        actions += "seekTo:$positionMicros"
        return null
    }

    override suspend fun seekBy(deltaMicros: Long): String? {
        actions += "seekBy:$deltaMicros"
        return null
    }

    override suspend fun raise(): String? {
        actions += "raise"
        return null
    }
}

internal open class TestNetworkControls(
    initialState: NetworkState = NetworkState(),
) : NetworkControls {
    val mutableState = MutableStateFlow(initialState)
    override val state: StateFlow<NetworkState> = mutableState.asStateFlow()
    val actions = mutableListOf<String>()

    override suspend fun setWifiEnabled(enabled: Boolean): String? {
        actions += "setWifiEnabled:$enabled"
        mutableState.value = mutableState.value.copy(wifiEnabled = enabled)
        return null
    }

    override suspend fun requestScan(): String? {
        actions += "requestScan"
        return null
    }

    override suspend fun connect(ssid: String, password: String?): String? {
        actions += "connect:$ssid:${password != null}"
        return null
    }

    override suspend fun disconnect(): String? {
        actions += "disconnect"
        return null
    }
}

internal open class TestBluetoothControls(
    initialState: BluetoothState = BluetoothState(),
) : BluetoothControls {
    val mutableState = MutableStateFlow(initialState)
    override val state: StateFlow<BluetoothState> = mutableState.asStateFlow()
    val actions = mutableListOf<String>()

    override suspend fun setPowered(enabled: Boolean): String? {
        actions += "setPowered:$enabled"
        mutableState.value = mutableState.value.copy(powered = enabled)
        return null
    }

    override suspend fun setDiscovering(enabled: Boolean): String? {
        actions += "setDiscovering:$enabled"
        mutableState.value = mutableState.value.copy(discovering = enabled)
        return null
    }

    override suspend fun connect(address: String): String? {
        actions += "connect:$address"
        return null
    }

    override suspend fun disconnect(address: String): String? {
        actions += "disconnect:$address"
        return null
    }

    override suspend fun pair(address: String): String? {
        actions += "pair:$address"
        return null
    }

    override suspend fun remove(address: String): String? {
        actions += "remove:$address"
        return null
    }
}

internal open class TestAudioControls(
    initialState: AudioState = AudioState(),
) : AudioControls {
    val mutableState = MutableStateFlow(initialState)
    override val state: StateFlow<AudioState> = mutableState.asStateFlow()
    val actions = mutableListOf<String>()

    override suspend fun setOutputVolume(volume: Float): String? {
        actions += "setOutputVolume:$volume"
        mutableState.value = mutableState.value.copy(outputVolume = volume)
        return null
    }

    override suspend fun adjustOutputVolume(delta: Float): String? {
        actions += "adjustOutputVolume:$delta"
        mutableState.value = mutableState.value.copy(
            outputVolume = (mutableState.value.outputVolume + delta).coerceIn(0f, 1.5f),
        )
        return null
    }

    override suspend fun setOutputMuted(muted: Boolean): String? {
        actions += "setOutputMuted:$muted"
        mutableState.value = mutableState.value.copy(outputMuted = muted)
        return null
    }

    override suspend fun toggleOutputMute(): String? {
        actions += "toggleOutputMute"
        mutableState.value = mutableState.value.copy(outputMuted = !mutableState.value.outputMuted)
        return null
    }

    override suspend fun setDefaultSink(id: Int): String? {
        actions += "setDefaultSink:$id"
        mutableState.value = mutableState.value.copy(defaultSinkId = id)
        return null
    }

    override suspend fun setInputVolume(volume: Float): String? {
        actions += "setInputVolume:$volume"
        mutableState.value = mutableState.value.copy(inputVolume = volume)
        return null
    }

    override suspend fun setInputMuted(muted: Boolean): String? {
        actions += "setInputMuted:$muted"
        mutableState.value = mutableState.value.copy(inputMuted = muted)
        return null
    }

    override suspend fun setDefaultSource(id: Int): String? {
        actions += "setDefaultSource:$id"
        mutableState.value = mutableState.value.copy(defaultSourceId = id)
        return null
    }
}

internal open class TestPowerControls(
    initialState: PowerState = PowerState(),
) : PowerControls {
    val mutableState = MutableStateFlow(initialState)
    override val state: StateFlow<PowerState> = mutableState.asStateFlow()
    val actions = mutableListOf<String>()

    override suspend fun setPowerProfile(profile: String): String? {
        actions += "setPowerProfile:$profile"
        mutableState.value = mutableState.value.copy(activeProfile = profile)
        return null
    }

    override suspend fun suspendSystem(): String? {
        actions += "suspend"
        return null
    }

    override suspend fun reboot(): String? {
        actions += "reboot"
        return null
    }

    override suspend fun powerOff(): String? {
        actions += "powerOff"
        return null
    }
}

internal class TestSystemControls(
    override val network: TestNetworkControls = TestNetworkControls(),
    override val bluetooth: TestBluetoothControls = TestBluetoothControls(),
    override val audio: TestAudioControls = TestAudioControls(),
    override val power: TestPowerControls = TestPowerControls(),
) : SystemControls

internal open class TestClipboardControls(
    initialState: ClipboardState = ClipboardState(),
) : ClipboardControls {
    val mutableState = MutableStateFlow(initialState)
    override val state: StateFlow<ClipboardState> = mutableState.asStateFlow()
    val thumbnails = mutableMapOf<Long, ImageBitmap>()
    val actions = mutableListOf<String>()
    private var nextId = (initialState.items.maxOfOrNull { it.id } ?: 0L) + 1L

    override fun select(id: Long): Boolean {
        if (mutableState.value.items.none { it.id == id }) return false
        actions += "select:$id"
        mutableState.value = mutableState.value.copy(activeItemId = id)
        return true
    }

    override fun copyText(text: String) {
        actions += "copyText:$text"
        val item = ClipboardItem(
            id = nextId++,
            kind = ClipboardItemKind.Text,
            mimeType = "text/plain;charset=utf-8",
            textPreview = text,
            byteSize = text.toByteArray().size,
            timestampMillis = nextId * 1000L,
        )
        mutableState.value = mutableState.value.copy(
            items = listOf(item) + mutableState.value.items,
            activeItemId = item.id,
        )
    }

    override fun togglePin(id: Long) {
        actions += "togglePin:$id"
        mutableState.value = mutableState.value.copy(
            items = mutableState.value.items.map {
                if (it.id == id) it.copy(pinned = !it.pinned) else it
            }.sortedByDescending { it.pinned },
        )
    }

    override fun remove(id: Long) {
        actions += "remove:$id"
        thumbnails.remove(id)
        mutableState.value = mutableState.value.copy(
            items = mutableState.value.items.filterNot { it.id == id },
            activeItemId = mutableState.value.activeItemId?.takeIf { it != id },
        )
    }

    override fun clearUnpinned() {
        actions += "clearUnpinned"
        val kept = mutableState.value.items.filter { it.pinned }
        val keptIds = kept.mapTo(HashSet()) { it.id }
        mutableState.value = mutableState.value.copy(
            items = kept,
            activeItemId = mutableState.value.activeItemId?.takeIf { it in keptIds },
        )
    }

    override fun clearAll() {
        actions += "clearAll"
        thumbnails.clear()
        mutableState.value = mutableState.value.copy(items = emptyList(), activeItemId = null)
    }

    override fun setPaused(paused: Boolean) {
        actions += "setPaused:$paused"
        mutableState.value = mutableState.value.copy(paused = paused)
    }

    override fun thumbnail(id: Long): ImageBitmap? = thumbnails[id]
}
