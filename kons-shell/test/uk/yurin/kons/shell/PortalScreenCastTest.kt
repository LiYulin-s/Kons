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
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import uk.yurin.kons.portal.screencast.ScreenCastSharingSession
import uk.yurin.kons.shell.portal.screencast.PortalSharingIndicator

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class PortalScreenCastTest {
    private var time = 0L
    private var sharing by mutableStateOf(emptyList<ScreenCastSharingSession>())
    private val stopped = ArrayList<String>()

    @AfterEach
    fun resetScene() { SceneDispatcher.reset() }

    private fun scene(width: Int = 900, height: Int = 600) = ImageComposeScene(width, height) {
        MaterialTheme {
            Box(Modifier.fillMaxSize()) {
                PortalSharingIndicator(sharing, stopped::add)
            }
        }
    }

    private fun ImageComposeScene.frame() {
        Snapshot.sendApplyNotifications()
        time += 16
        SceneDispatcher.advanceTo(time)
        render(time * 1_000_000).close()
    }

    private fun SemanticsNode.find(predicate: (SemanticsNode) -> Boolean): SemanticsNode? =
        if (predicate(this)) this else children.firstNotNullOfOrNull { it.find(predicate) }

    private fun ImageComposeScene.tag(tag: String): SemanticsNode? = semanticsOwners.firstNotNullOfOrNull {
        it.rootSemanticsNode.find { node -> node.config.getOrNull(SemanticsProperties.TestTag) == tag }
    }

    private fun ImageComposeScene.click(tag: String) {
        val point = assertNotNull(this.tag(tag)).boundsInRoot.center
        sendPointerEvent(
            PointerEventType.Press, point, timeMillis = ++time,
            buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary,
        )
        sendPointerEvent(
            PointerEventType.Release, point, timeMillis = ++time,
            buttons = PointerButtons(isPrimaryPressed = false), button = PointerButton.Primary,
        )
        frame()
    }

    private fun ImageComposeScene.press(key: Key) {
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
        frame()
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
        frame()
    }

    @Test
    fun eachSessionHasAnIndependentAccessibleStopActionAndTheLastRemovalHidesTheBar() {
        sharing = listOf(
            ScreenCastSharingSession("/session/first", "org.example.First", listOf("Display 1")),
            ScreenCastSharingSession("/session/second", "org.example.Second", listOf("Editor")),
        )
        val scene = scene()
        try {
            repeat(3) { scene.frame() }
            val indicator = assertNotNull(scene.tag("portal-sharing-indicator"))
            assertEquals("屏幕共享", indicator.config.getOrNull(SemanticsProperties.PaneTitle))
            assertEquals(true, indicator.config.getOrNull(SemanticsProperties.IsTraversalGroup))
            val second = assertNotNull(scene.tag("portal-sharing-stop-/session/second"))
            val description = assertNotNull(second.config.getOrNull(SemanticsProperties.ContentDescription)).joinToString()
            assertTrue(description.contains("org.example.Second") && description.contains("Editor"))
            scene.click("portal-sharing-stop-/session/second")
            assertEquals(listOf("/session/second"), stopped)
            sharing = sharing.filterNot { it.sessionHandle == "/session/second" }
            scene.frame()
            assertNotNull(scene.tag("portal-sharing-stop-/session/first"))
            assertNull(scene.tag("portal-sharing-stop-/session/second"))
            scene.click("portal-sharing-stop-/session/first")
            assertEquals(listOf("/session/second", "/session/first"), stopped)
            sharing = emptyList()
            scene.frame()
            assertNull(scene.tag("portal-sharing-indicator"))
        } finally { scene.close() }
    }

    @Test
    fun narrowBarIsHeightBoundedScrollableAndPreservesFullNamesForAccessibility() {
        val longSource = "A long window title with enough detail to identify the exact document being shared"
        sharing = (1..6).map { index ->
            ScreenCastSharingSession("/session/$index", if (index == 1) "" else "org.example.Application$index", listOf("Display $index", longSource))
        }
        val scene = scene(width = 320, height = 260)
        try {
            repeat(3) { scene.frame() }
            val indicator = assertNotNull(scene.tag("portal-sharing-indicator"))
            assertTrue(indicator.boundsInRoot.height <= 200f)
            assertTrue(indicator.boundsInRoot.width <= 320f)
            val scroll = assertNotNull(indicator.find { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null })
                .config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
            assertTrue(assertNotNull(scroll).maxValue() > 0f)
            val first = assertNotNull(scene.tag("portal-sharing-stop-/session/1"))
            val description = assertNotNull(first.config.getOrNull(SemanticsProperties.ContentDescription)).joinToString()
            assertTrue(description.contains("未标识的应用"))
            assertTrue(description.contains(longSource))
            assertTrue(stopped.isEmpty(), "showing or scrolling the indicator cannot stop a session")
        } finally { scene.close() }
    }

    @Test
    fun stopRemainsAKeyboardButtonWithoutAnApplicationMouseHandler() {
        sharing = listOf(ScreenCastSharingSession("/session/keyboard", "org.example.Keyboard", listOf("Display")))
        val scene = scene()
        try {
            repeat(3) { scene.frame() }
            scene.press(Key.Tab)
            assertEquals(true, scene.tag("portal-sharing-stop-/session/keyboard")?.config?.getOrNull(SemanticsProperties.Focused))
            scene.press(Key.Enter)
            assertEquals(listOf("/session/keyboard"), stopped)
        } finally { scene.close() }
    }
}
