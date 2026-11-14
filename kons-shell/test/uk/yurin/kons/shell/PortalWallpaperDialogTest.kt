package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Surface
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uk.yurin.kons.portal.dialog.PortalDecision
import uk.yurin.kons.portal.dialog.PortalDialogHost
import uk.yurin.kons.portal.request.PortalIdentity
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.portal.wallpaper.PortalWallpaperImage
import uk.yurin.kons.portal.wallpaper.PortalWallpaperTarget
import uk.yurin.kons.shell.appearance.Wallpaper
import uk.yurin.kons.shell.appearance.WallpaperKind
import uk.yurin.kons.shell.appearance.WallpaperPreferences
import uk.yurin.kons.shell.appearance.prepareWallpaperImage
import uk.yurin.kons.shell.portal.dialog.PortalDialogState
import uk.yurin.kons.shell.portal.dialog.PortalDialogs

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
@org.junit.jupiter.api.Timeout(30)
class PortalWallpaperDialogTest {
    @TempDir lateinit var temporary: Path
    private val owner = CoroutineScope(SceneDispatcher + SupervisorJob())
    private val host = PortalDialogHost(owner)
    private val state = PortalDialogState()
    private var time = 0L

    @AfterEach fun close() {
        host.close()
        owner.cancel()
        SceneDispatcher.reset()
    }

    private fun image(): PortalWallpaperImage = runBlocking {
        val path = temporary.resolve("有 空格.png")
        Surface.makeRasterN32Premul(32, 24).use { surface ->
            surface.canvas.clear(0xff00aa66.toInt())
            surface.makeImageSnapshot().use { image -> assertNotNull(image.encodeToData()).use { Files.write(path, it.bytes) } }
        }
        prepareWallpaperImage(path.toUri().toASCIIString())
    }

    private fun scene(width: Int = 640, height: Int = 460) = testShellScene(width, height, TestShellScope(owner)) {
        MaterialTheme {
            Box(Modifier.fillMaxSize()) { PortalDialogs(host, state, appName = { "Trusted Wallpaper App" }) }
        }
    }

    private fun SemanticsNode.find(tag: String): SemanticsNode? =
        if (config.getOrNull(SemanticsProperties.TestTag) == tag) this else children.firstNotNullOfOrNull { it.find(tag) }

    private fun ImageComposeScene.tag(tag: String): SemanticsNode? =
        semanticsOwners.firstNotNullOfOrNull { it.rootSemanticsNode.find(tag) }

    private fun ImageComposeScene.frame() {
        Snapshot.sendApplyNotifications()
        time += 16
        SceneDispatcher.advanceTo(time)
        render(time * 1_000_000).close()
    }

    private fun ImageComposeScene.await(label: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (true) {
            frame()
            if (condition()) return
            check(System.nanoTime() < deadline) { "Timed out waiting for $label" }
            Thread.yield()
        }
    }

    private fun ImageComposeScene.press(key: Key) {
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown)); frame()
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp)); frame()
    }

    @Test
    fun safeDefaultEnterCancelsAndApprovalRequiresExplicitTraversalAfterPreview() {
        val image = image()
        var decision: PortalDecision? = null
        val first = PortalPrompt.Wallpaper(PortalIdentity("wallpaper-one", "org.example.Wallpaper"), image, PortalWallpaperTarget.Background)
        owner.launch { decision = host.request(first) }
        val scene = scene()
        try {
            scene.await("safe cancel focus and decoded preview") {
                scene.tag("portal-wallpaper-cancel")?.config?.getOrNull(SemanticsProperties.Focused) == true &&
                    scene.tag("portal-wallpaper-preview") != null
            }
            assertNull(decision)
            assertNotNull(scene.tag("portal-wallpaper-target"))
            scene.press(Key.Enter)
            scene.await("cancelled request") { decision != null }
            assertSame(PortalDecision.Cancelled, decision)
            decision = null
            owner.launch { decision = host.request(first.copy(identity = first.identity.copy(handle = "wallpaper-two"))) }
            scene.await("second decoded preview") {
                scene.tag("portal-wallpaper-preview") != null &&
                    scene.tag("portal-wallpaper-cancel")?.config?.getOrNull(SemanticsProperties.Focused) == true &&
                    scene.tag("portal-wallpaper-confirm")?.config?.getOrNull(SemanticsProperties.Disabled) == null
            }
            scene.press(Key.Tab)
            scene.await("explicit confirm focus") { scene.tag("portal-wallpaper-confirm")?.config?.getOrNull(SemanticsProperties.Focused) == true }
            scene.press(Key.Enter)
            scene.await("approved request") { decision != null }
            assertSame(PortalDecision.Wallpaper, decision)
        } finally { scene.close() }
    }

    @Test
    fun unsupportedLockscreenExplainsFailureKeepsConfirmationDisabledAndEscCloses() {
        var decision: PortalDecision? = null
        val prompt = PortalPrompt.Wallpaper(PortalIdentity("wallpaper-unsupported", "org.example.Wallpaper"), image(), PortalWallpaperTarget.Both)
        owner.launch { decision = host.request(prompt) }
        val scene = scene(width = 360, height = 300)
        try {
            scene.await("unsupported target dialog") { scene.tag("portal-wallpaper-unsupported") != null }
            assertNotNull(scene.tag("portal-wallpaper-confirm")?.config?.getOrNull(SemanticsProperties.Disabled))
            scene.press(Key.Tab)
            assertEquals(true, scene.tag("portal-wallpaper-cancel")?.config?.getOrNull(SemanticsProperties.Focused))
            scene.press(Key.Escape)
            scene.await("escape cancellation") { decision != null }
            assertSame(PortalDecision.Cancelled, decision)
            assertNull(host.prompt.value)
        } finally { scene.close() }
    }

    @Test
    fun presetConfiguratorClearsImagePathAndRestoreRetainsTheSavedPreset() {
        var preferences by mutableStateOf(WallpaperPreferences(WallpaperKind.Forest, "/saved/holiday.png"))
        val scene = testShellScene(640, 600, TestShellScope(owner)) {
            MaterialTheme { Wallpaper.Configurator(preferences, { preferences = it }) }
        }
        fun SemanticsNode.text(value: String): SemanticsNode? =
            if (config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true) this
            else children.firstNotNullOfOrNull { it.text(value) }
        fun findText(value: String) = scene.semanticsOwners.firstNotNullOfOrNull { it.rootSemanticsNode.text(value) }
        fun click(node: SemanticsNode) {
            val position = node.boundsInRoot.center
            time += 10
            scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Press, position,
                timeMillis = time,
                buttons = androidx.compose.ui.input.pointer.PointerButtons(isPrimaryPressed = true),
                button = androidx.compose.ui.input.pointer.PointerButton.Primary)
            scene.frame()
            time += 10
            scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Release, position,
                timeMillis = time,
                buttons = androidx.compose.ui.input.pointer.PointerButtons(),
                button = androidx.compose.ui.input.pointer.PointerButton.Primary)
            scene.frame()
        }
        try {
            scene.frame()
            assertNotNull(scene.tag("wallpaper-image-name"))
            click(assertNotNull(scene.tag("wallpaper-restore-preset")))
            assertEquals(WallpaperPreferences(WallpaperKind.Forest), preferences)
            preferences = WallpaperPreferences(WallpaperKind.Forest, "/saved/holiday.png")
            scene.frame()
            click(assertNotNull(findText("Ember")))
            assertEquals(WallpaperPreferences(WallpaperKind.Ember), preferences)
            assertNull(preferences.imagePath)
        } finally { scene.close() }
    }
}
