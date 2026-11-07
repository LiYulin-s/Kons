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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uk.yurin.kons.apps.DesktopApp
import uk.yurin.kons.input.composeTypedEvents
import uk.yurin.kons.apps.PinnedAppStore

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class BottomLauncherTest {
    @TempDir
    lateinit var tmp: Path

    private var time = 0L

    @AfterEach
    fun resetClock() {
        SceneDispatcher.reset()
    }

    private fun app(id: String, name: String, keywords: List<String> = emptyList()) = DesktopApp(
        id = "$id.desktop", name = name, genericName = null, comment = null, icon = null, exec = id,
        workingDirectory = null, terminal = false, keywords = keywords, categories = emptyList(),
        source = Path.of("/$id.desktop"),
    )

    private val installed = listOf(
        app("firefox", "Firefox"),
        app("org.kde.konsole", "Konsole", listOf("terminal")),
        app("org.kde.kate", "Kate"),
        app("org.kde.spectacle", "Spectacle"),
    )

    private fun ImageComposeScene.frame(times: Int = 1) = repeat(times) {
        Snapshot.sendApplyNotifications()
        time += 16
        render(time * 1_000_000).close()
    }

    private fun ImageComposeScene.pointer(type: PointerEventType, at: Offset, pressed: Boolean, secondary: Boolean = false) {
        time += 10
        sendPointerEvent(
            type, at, timeMillis = time,
            buttons = PointerButtons(isPrimaryPressed = pressed && !secondary, isSecondaryPressed = pressed && secondary),
            button = if (type == PointerEventType.Press || type == PointerEventType.Release) {
                if (secondary) PointerButton.Secondary else PointerButton.Primary
            } else null,
        )
        frame()
    }

    private fun ImageComposeScene.click(at: Offset, secondary: Boolean = false) {
        pointer(PointerEventType.Press, at, true, secondary)
        pointer(PointerEventType.Release, at, false, secondary)
    }

    private fun ImageComposeScene.swipe(from: Offset, dy: Float) {
        pointer(PointerEventType.Press, from, true)
        for (step in 1..6) pointer(PointerEventType.Move, from + Offset(0f, dy * step / 6), true)
        pointer(PointerEventType.Release, from + Offset(0f, dy), false)
    }

    /** Searches the main scene and every popup (menus, tooltips) for a node with [text] as text or description. */
    private fun ImageComposeScene.findText(text: String): SemanticsNode? =
        semanticsOwners.firstNotNullOfOrNull { find(it.rootSemanticsNode, text) }

    private fun find(node: SemanticsNode, text: String): SemanticsNode? {
        val texts = node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty()
        val description = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        if (text in texts || text in description) return node
        return node.children.firstNotNullOfOrNull { find(it, text) }
    }

    /** The catalog scans on a real IO thread; render until [text] appears (or give up after 3s). */
    private fun ImageComposeScene.awaitText(text: String): SemanticsNode {
        val deadline = System.nanoTime() + 3_000_000_000L
        while (true) {
            findText(text)?.let { return it }
            check(System.nanoTime() < deadline) { "\"$text\" never appeared" }
            Thread.sleep(5)
            frame()
        }
    }

    @Test
    fun twoStagesSearchPinAndLaunch() {
        val store = PinnedAppStore(tmp.resolve("pinned-apps")).also { it.save(listOf("firefox.desktop")) }
        val catalog = AppCatalog(scanner = { installed }, store = store)
        var stage by mutableStateOf(LauncherStage.Hidden)
        val launched = mutableListOf<String>()
        val scene = ImageComposeScene(1000, 800) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    BottomLauncher(
                        stage = stage,
                        catalog = catalog,
                        iconLoader = null,
                        settings = ShellSettings(),
                        onStageChange = { stage = it },
                        onLaunch = { launched += it.id },
                    )
                }
            }
        }
        try {
            scene.frame()
            // Stage 1: swipe up from the bottom edge opens the pinned dock.
            scene.swipe(Offset(500f, 796f), -120f)
            assertEquals(LauncherStage.Dock, stage)
            val dock = scene.awaitText("Firefox").boundsInRoot.center
            assertNull(scene.findText("Kate"), "unpinned apps are not in the dock")

            // Stage 2: swiping the dock up shows every app.
            scene.swipe(dock, -120f)
            assertEquals(LauncherStage.All, stage)
            scene.awaitText("Kate")

            // Search is focused: typing (delivered as the keyboard adapter does) filters
            // by keyword, Enter launches the top hit.
            for (c in "term") {
                scene.sendKeyEvent(KeyEvent(Key(c.code.toLong()), KeyEventType.KeyDown, codePoint = c.code))
                composeTypedEvents(c.code).forEach(scene::sendKeyEvent)
                scene.sendKeyEvent(KeyEvent(Key(c.code.toLong()), KeyEventType.KeyUp))
                scene.frame()
            }
            scene.frame(5)
            assertNull(scene.findText("Kate"), "search filtered the grid")
            assertNotNull(scene.findText("Konsole"))
            scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyDown))
            scene.frame()
            assertEquals(listOf("org.kde.konsole.desktop"), launched)
            assertEquals(LauncherStage.Hidden, stage, "launching closes the launcher")

            // Right-click → Pin persists, and the dock shows the new pin.
            stage = LauncherStage.All
            scene.click(scene.awaitText("Kate").boundsInRoot.center, secondary = true)
            scene.click(scene.awaitText("Pin").boundsInRoot.center)
            val deadline = System.nanoTime() + 3_000_000_000L
            while (store.load() != listOf("firefox.desktop", "org.kde.kate.desktop")) {
                check(System.nanoTime() < deadline) { "pin was not persisted: ${store.load()}" }
                Thread.sleep(5)
                scene.frame()
            }

            // Swiping the sheet's drag handle down returns to the dock (once the pin menu has gone).
            scene.frame(25)
            val handle = scene.awaitText("Drag handle").boundsInRoot.center
            scene.swipe(handle, 120f)
            assertEquals(LauncherStage.Dock, stage)
            scene.frame(25)
            assertNotNull(scene.findText("Kate"), "newly pinned app in the dock")
        } finally {
            scene.close()
        }
    }

    @Test
    fun firstRunSeedsDefaultPins() {
        val store = PinnedAppStore(tmp.resolve("never-written"))
        val catalog = AppCatalog(scanner = { installed }, store = store)
        runBlocking { catalog.refresh() }
        assertEquals(listOf("Firefox", "Konsole", "Kate"), catalog.pinnedApps.map { it.name })
    }
}
