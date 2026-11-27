// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.nio.file.Path
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterEach
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.io.TempDir
import uk.yurin.kons.lyrics.host.LyricsCacheStore
import uk.yurin.kons.lyrics.host.LyricsHost
import uk.yurin.kons.lyrics.host.LyricsHostConfig
import uk.yurin.kons.lyrics.host.LyricsLoadStatus
import uk.yurin.kons.lyrics.model.LyricsProvider
import uk.yurin.kons.scope.AudioDeviceSummary
import uk.yurin.kons.scope.AudioState
import uk.yurin.kons.scope.BatteryStatus
import uk.yurin.kons.scope.BluetoothDeviceSummary
import uk.yurin.kons.scope.BluetoothState
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.scope.MediaPlaybackStatus
import uk.yurin.kons.scope.MediaPlayerSummary
import uk.yurin.kons.scope.MediaSessionState
import uk.yurin.kons.scope.MediaTrack
import uk.yurin.kons.scope.NetworkKind
import uk.yurin.kons.scope.NetworkState
import uk.yurin.kons.scope.PowerState
import uk.yurin.kons.scope.WifiNetworkSummary
import uk.yurin.kons.shell.applets.audio.AudioApplet
import uk.yurin.kons.shell.applets.bluetooth.BluetoothApplet
import uk.yurin.kons.shell.applets.clock.ClockCalendarApplet
import uk.yurin.kons.shell.applets.clock.ClockPreferences
import uk.yurin.kons.shell.applets.clock.LocalWallClock
import uk.yurin.kons.shell.applets.media.LocalLyricsHost
import uk.yurin.kons.shell.applets.media.MediaApplet
import uk.yurin.kons.shell.applets.media.MediaPreferences
import uk.yurin.kons.shell.applets.power.PowerApplet
import uk.yurin.kons.shell.applets.wifi.WifiApplet

@OptIn(
    ExperimentalComposeUiApi::class,
    InternalComposeUiApi::class,
    ExperimentalMaterial3ExpressiveApi::class,
)
class NewAppletsTest {
    @TempDir
    lateinit var tempDir: Path

    private var clockMs = 1L

    @AfterEach
    fun tearDownDispatcher() {
        SceneDispatcher.reset()
        clockMs = 1L
    }

    private fun ImageComposeScene.pump(frames: Int = 5, stepMs: Long = 16L) {
        repeat(frames) {
            Snapshot.sendApplyNotifications()
            clockMs += stepMs
            SceneDispatcher.advanceTo(clockMs)
            render(clockMs * 1_000_000L).close()
        }
    }

    private fun ImageComposeScene.root(): SemanticsNode =
        semanticsOwners.last().rootSemanticsNode

    private fun ImageComposeScene.clickNode(node: SemanticsNode) {
        val center = node.boundsInRoot.center
        clockMs += 10L
        sendPointerEvent(
            PointerEventType.Press,
            center,
            timeMillis = clockMs,
            buttons = PointerButtons(isPrimaryPressed = true),
            button = PointerButton.Primary,
        )
        pump(frames = 2)
        clockMs += 10L
        sendPointerEvent(
            PointerEventType.Release,
            center,
            timeMillis = clockMs,
            buttons = PointerButtons(isPrimaryPressed = false),
            button = PointerButton.Primary,
        )
        pump(frames = 4)
    }

    private fun findByText(node: SemanticsNode, substring: String): SemanticsNode? {
        val label = node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
        if (label.contains(substring)) return node
        return node.children.firstNotNullOfOrNull { findByText(it, substring) }
    }

    private fun findByTag(node: SemanticsNode, tag: String): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.TestTag) == tag) return node
        return node.children.firstNotNullOfOrNull { findByTag(it, tag) }
    }

    private fun collectText(node: SemanticsNode, out: MutableList<String> = mutableListOf()): List<String> {
        node.config.getOrNull(SemanticsProperties.Text)?.forEach { out += it.text }
        node.children.forEach { collectText(it, out) }
        return out
    }

    @Test
    fun mediaAppletRespectsWhitelistGateAndRendersLyricsView(): Unit = runBlocking {
        val httpHits = AtomicInteger(0)
        val mockHttp = HttpClient(
            MockEngine {
                httpHits.incrementAndGet()
                respond(
                    content = """
                        [
                          {
                            "id": 7,
                            "name": "Clockwork",
                            "artistName": "Artist",
                            "duration": 180.0,
                            "instrumental": false,
                            "syncedLyrics": "[00:01.00] First synced line\n[00:05.00] Second synced line"
                          }
                        ]
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            },
        )
        val scope = CoroutineScope(SupervisorJob() + SceneDispatcher)
        val media = TestMediaControls(
            MediaSessionState(
                players = listOf(
                    MediaPlayerSummary(
                        busName = "org.mpris.MediaPlayer2.firefox.instance_9",
                        identity = "Mozilla Firefox",
                        desktopEntry = "firefox",
                        status = MediaPlaybackStatus.Paused,
                        positionMicros = 2_000_000L,
                        track = MediaTrack(title = "Clockwork", artists = listOf("Artist"), lengthMicros = 180_000_000L),
                    ),
                ),
            ),
        )
        val testScope = TestShellScope(coroutineScope = scope, media = media)
        val lyricsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val lyricsHost = LyricsHost(
            parentScope = lyricsScope,
            media = media,
            httpClient = mockHttp,
            cacheStore = LyricsCacheStore(tempDir),
            ownsHttpClient = false,
            initialConfig = LyricsHostConfig(providerOrder = listOf(LyricsProvider.LRCLIB)),
        )
        var mediaPrefs by mutableStateOf(MediaPreferences(enabledProviders = listOf(LyricsProvider.LRCLIB)))
        val prefHandle = testPreferences({ mediaPrefs }) { next ->
            mediaPrefs = next
            lyricsHost.updateConfig(next.toHostConfig())
        }

        lyricsHost.start()
        withTimeout(5_000L) {
            lyricsHost.state.first { it.status == LyricsLoadStatus.Unwhitelisted }
        }
        assertEquals(0, httpHits.get())

        val scene = ImageComposeScene(width = 400, height = 520) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                CompositionLocalProvider(
                    LocalShellScope provides testScope,
                    LocalLyricsHost provides lyricsHost,
                ) {
                    Box(Modifier.fillMaxSize()) {
                        MediaApplet.FullView(prefHandle, Modifier.fillMaxSize(), testScope)
                    }
                }
            }
        }
        try {
            scene.pump()
            val allowBtn = assertNotNull(findByText(scene.root(), "Enable for"))
            // Click 1-click whitelist opt-in.
            allowBtn.config.getOrNull(SemanticsProperties.Text)
            scene.clickNode(allowBtn)
            assertTrue("firefox" in mediaPrefs.playerWhitelist)

            withTimeout(5_000L) {
                lyricsHost.state.first { it.status == LyricsLoadStatus.Ready && it.entries.isNotEmpty() }
            }
            assertEquals(1, httpHits.get())
            scene.pump(frames = 8)
            val texts = collectText(scene.root()).joinToString("\n")
            assertTrue(texts.contains("First synced line"), "Expected synced lyrics in UI, got: $texts")

            // CompactLabel shows active lyric when whitelisted and Ready.
            val compactScene = ImageComposeScene(width = 300, height = 60) {
                MaterialTheme(motionScheme = MotionScheme.expressive()) {
                    CompositionLocalProvider(
                        LocalShellScope provides testScope,
                        LocalLyricsHost provides lyricsHost,
                    ) {
                        Text(MediaApplet.CompactLabel(prefHandle, testScope))
                    }
                }
            }
            try {
                compactScene.pump()
                assertNotNull(findByText(compactScene.root(), "First synced line"))
            } finally {
                compactScene.close()
            }
        } finally {
            scene.close()
            lyricsHost.close()
            lyricsHost.awaitClosed()
            mockHttp.close()
            lyricsScope.cancel()
            scope.cancel()
        }
    }

    @Test
    fun clockCalendarAppletRendersTimeAndDatePicker(): Unit {
        val scope = CoroutineScope(SupervisorJob() + SceneDispatcher)
        val testScope = TestShellScope(coroutineScope = scope)
        val fixedTime = ZonedDateTime.of(2026, 11, 20, 9, 5, 30, 0, ZoneOffset.UTC)
        var prefs by mutableStateOf(ClockPreferences(use24Hour = true, showSeconds = false, showDateInTopbar = true))
        val prefHandle = testPreferences({ prefs }) { prefs = it }

        val scene = ImageComposeScene(width = 360, height = 520) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                CompositionLocalProvider(
                    LocalShellScope provides testScope,
                    LocalWallClock provides { fixedTime },
                ) {
                    Box(Modifier.fillMaxSize()) {
                        ClockCalendarApplet.FullView(prefHandle, Modifier.fillMaxSize(), testScope)
                    }
                }
            }
        }
        try {
            scene.pump()
            val allText = collectText(scene.root()).joinToString("\n")
            assertTrue(allText.contains("09:05"), "Expected 09:05 clock header, got: $allText")
            assertTrue(allText.contains("2026"), "Expected calendar year 2026, got: $allText")
            assertTrue(allText.contains("20"), "Expected day 20 in calendar grid, got: $allText")
            // Embedded preferences must live in configurator {}, not inside the calendar popover.
            assertFalse(allText.contains("Top bar date"), "Calendar popover must not embed config chips")
        } finally {
            scene.close()
            scope.cancel()
        }
    }

    @Test
    fun systemControlAppletsRenderAndDispatchActions(): Unit {
        assertFalse(BluetoothApplet.defaultInTopbar)
        assertTrue(BluetoothApplet.defaultInDrawer)

        val scope = CoroutineScope(SupervisorJob() + SceneDispatcher)
        val system = TestSystemControls(
            network = TestNetworkControls(
                NetworkState(
                    available = true,
                    wifiEnabled = true,
                    primaryType = NetworkKind.Ethernet,
                    networks = listOf(
                        WifiNetworkSummary("CafeWifi", strength = 80, secured = true, connected = false, saved = false),
                    ),
                ),
            ),
            bluetooth = TestBluetoothControls(
                BluetoothState(
                    available = true,
                    powered = true,
                    devices = listOf(
                        BluetoothDeviceSummary("/dev/1", "AA:BB:CC:DD:EE:FF", "Studio Headphones", paired = true, batteryPercentage = 85),
                    ),
                ),
            ),
            audio = TestAudioControls(
                AudioState(
                    available = true,
                    outputVolume = 0.65f,
                    outputMuted = false,
                    defaultSinkId = 1,
                    sinks = listOf(
                        AudioDeviceSummary(1, "speakers", "Speakers", 0.65f, false, true),
                        AudioDeviceSummary(2, "hdmi", "HDMI Output", 1.0f, false, false),
                    ),
                    inputVolume = 0.8f,
                    defaultSourceId = 3,
                    sources = listOf(AudioDeviceSummary(3, "mic", "Built-in Mic", 0.8f, false, true)),
                ),
            ),
            power = TestPowerControls(
                PowerState(
                    available = true,
                    hasBattery = true,
                    batteryPercentage = 72.0,
                    batteryStatus = BatteryStatus.Discharging,
                    timeToEmptySeconds = 5_400L,
                    activeProfile = "balanced",
                    availableProfiles = listOf("power-saver", "balanced", "performance"),
                    canSuspend = true,
                    canReboot = true,
                    canPowerOff = true,
                ),
            ),
        )
        val testScope = TestShellScope(coroutineScope = scope, system = system)
        val unitPref = testPreferences({ Unit }) { }

        // 1. Wi-Fi inline password prompt + connect
        val wifiScene = ImageComposeScene(width = 340, height = 460) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                CompositionLocalProvider(LocalShellScope provides testScope) {
                    WifiApplet.FullView(unitPref, Modifier.fillMaxSize(), testScope)
                }
            }
        }
        try {
            wifiScene.pump()
            assertNotNull(findByText(wifiScene.root(), "Ethernet connected"))
            val row = assertNotNull(findByText(wifiScene.root(), "CafeWifi"))
            wifiScene.clickNode(row)
            val pwNode = assertNotNull(findByText(wifiScene.root(), "Password"))
            val setText = pwNode.config.getOrNull(SemanticsActions.SetText)
            if (setText != null) {
                setText.action?.invoke(androidx.compose.ui.text.AnnotatedString("secret123"))
                wifiScene.pump()
                val connectBtn = assertNotNull(findByText(wifiScene.root(), "Connect"))
                wifiScene.clickNode(connectBtn)
                assertTrue("connect:CafeWifi:true" in system.network.actions)
            }
        } finally {
            wifiScene.close()
        }

        // 2. Bluetooth device battery badge & Connect
        val btScene = ImageComposeScene(width = 340, height = 440) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                CompositionLocalProvider(LocalShellScope provides testScope) {
                    BluetoothApplet.FullView(unitPref, Modifier.fillMaxSize(), testScope)
                }
            }
        }
        try {
            btScene.pump()
            val devRow = assertNotNull(findByText(btScene.root(), "Studio Headphones"))
            assertNotNull(findByText(btScene.root(), "85%"))
            btScene.clickNode(devRow)
            assertTrue("connect:AA:BB:CC:DD:EE:FF" in system.bluetooth.actions)
        } finally {
            btScene.close()
        }

        // 3. Audio sink switcher & label
        val audioScene = ImageComposeScene(width = 340, height = 420) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                CompositionLocalProvider(LocalShellScope provides testScope) {
                    AudioApplet.FullView(unitPref, Modifier.fillMaxSize(), testScope)
                }
            }
        }
        try {
            audioScene.pump()
            val hdmi = assertNotNull(findByText(audioScene.root(), "HDMI Output"))
            audioScene.clickNode(hdmi)
            assertTrue("setDefaultSink:2" in system.audio.actions)
        } finally {
            audioScene.close()
        }

        // 4. Power profile switch & two-step confirmation for Reboot
        val powerScene = ImageComposeScene(width = 320, height = 420) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                CompositionLocalProvider(LocalShellScope provides testScope) {
                    PowerApplet.FullView(unitPref, Modifier.fillMaxSize(), testScope)
                }
            }
        }
        try {
            powerScene.pump()
            assertNotNull(findByText(powerScene.root(), "72%"))
            val saverChip = assertNotNull(findByText(powerScene.root(), "Power saver"))
            powerScene.clickNode(saverChip)
            assertTrue("setPowerProfile:power-saver" in system.power.actions)

            val rebootBtn = assertNotNull(findByText(powerScene.root(), "Restart"))
            powerScene.clickNode(rebootBtn)
            powerScene.pump(frames = 12)
            // First tap replaces the grid in-place with confirmation, NOT executing reboot yet.
            assertFalse("reboot" in system.power.actions)
            assertNotNull(findByText(powerScene.root(), "Restart now?"))
            val confirmBtn = assertNotNull(findByTag(powerScene.root(), "power-confirm-button"))
            powerScene.clickNode(confirmBtn)
            assertTrue("reboot" in system.power.actions)
        } finally {
            powerScene.close()
            scope.cancel()
        }
    }

    @Test
    fun wifiPasswordPromptAndPowerConfirmCancelAutoFocusOnOpen() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val system = TestSystemControls(
            network = TestNetworkControls(
                NetworkState(
                    available = true,
                    wifiEnabled = true,
                    networks = listOf(
                        WifiNetworkSummary("CafeWifi", strength = 70, secured = true, connected = false, saved = false),
                    ),
                ),
            ),
            power = TestPowerControls(
                PowerState(
                    available = true,
                    canSuspend = true,
                    canReboot = true,
                    canPowerOff = true,
                ),
            ),
        )
        val testScope = TestShellScope(coroutineScope = scope, system = system)
        val unitPref = testPreferences({ Unit }) { }

        val wifiScene = ImageComposeScene(width = 340, height = 420) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                CompositionLocalProvider(LocalShellScope provides testScope) {
                    WifiApplet.FullView(unitPref, Modifier.fillMaxSize(), testScope)
                }
            }
        }
        try {
            wifiScene.pump()
            val row = assertNotNull(findByText(wifiScene.root(), "CafeWifi"))
            wifiScene.clickNode(row)
            wifiScene.pump(frames = 8)
            val pwNode = assertNotNull(findByText(wifiScene.root(), "Password"))
            assertEquals(true, pwNode.config.getOrNull(SemanticsProperties.Focused))
        } finally {
            wifiScene.close()
        }

        val powerScene = ImageComposeScene(width = 320, height = 420) {
            MaterialTheme(motionScheme = MotionScheme.expressive()) {
                CompositionLocalProvider(LocalShellScope provides testScope) {
                    PowerApplet.FullView(unitPref, Modifier.fillMaxSize(), testScope)
                }
            }
        }
        try {
            powerScene.pump()
            val rebootBtn = assertNotNull(findByText(powerScene.root(), "Restart"))
            powerScene.clickNode(rebootBtn)
            powerScene.pump(frames = 12)
            val cancelBtn = assertNotNull(findByText(powerScene.root(), "Cancel"))
            assertEquals(true, cancelBtn.config.getOrNull(SemanticsProperties.Focused))
            powerScene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyDown))
            powerScene.pump(frames = 2)
            powerScene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyUp))
            powerScene.pump(frames = 12)
            assertFalse("reboot" in system.power.actions)
            assertEquals(null, findByText(powerScene.root(), "Restart now?"))
        } finally {
            powerScene.close()
            scope.cancel()
        }
    }
}
