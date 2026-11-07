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
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

@OptIn(ExperimentalComposeUiApi::class)
class TopBarTest {
    private var time = 0L

    @AfterEach
    fun resetClock() {
        SceneDispatcher.reset()
    }

    private fun ImageComposeScene.frame(times: Int = 1) = repeat(times) {
        Snapshot.sendApplyNotifications()
        time += 16
        render(time * 1_000_000).close()
    }

    private fun ImageComposeScene.pointer(type: PointerEventType, at: Offset, pressed: Boolean) {
        time += 10
        sendPointerEvent(
            type,
            at,
            timeMillis = time,
            buttons = PointerButtons(isPrimaryPressed = pressed),
            button = if (type == PointerEventType.Press || type == PointerEventType.Release) PointerButton.Primary else null,
        )
    }

    private fun ImageComposeScene.click(at: Offset) {
        pointer(PointerEventType.Press, at, true)
        frame()
        pointer(PointerEventType.Release, at, false)
        frame()
    }

    private fun findText(node: SemanticsNode, text: String): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true) return node
        return node.children.firstNotNullOfOrNull { findText(it, text) }
    }

    private fun findDescription(node: SemanticsNode, text: String): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it == text } == true) return node
        return node.children.firstNotNullOfOrNull { findDescription(it, text) }
    }

    @Test
    fun chipOpensItsAppletAndDraggingTheBarRevealsTheSheet() {
        val wm = WindowManagerState(2)
        val applets = AppletHost(null)
        val catalog = AppCatalog(scanner = { emptyList() }, store = null)
        var expanded by mutableStateOf(false)
        var opened: AppletKind? = null
        val scene = ImageComposeScene(900, 700) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    TopBar(
                        expanded = expanded,
                        wm = wm,
                        windows = emptyList(),
                        applets = applets,
                        catalog = catalog,
                        iconLoader = null,
                        drag = ShellDragState(),
                        reduceTransparency = false,
                        onExpandedChange = { expanded = it },
                        onOpenApplet = { opened = it },
                        onLaunchApp = {},
                        onExit = {},
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        try {
            scene.frame()
            val chip = requireNotNull(findText(scene.semanticsOwners.single().rootSemanticsNode, "Brightness"))
            scene.click(chip.boundsInRoot.center)
            assertEquals(AppletKind.Brightness, opened)

            // Dragging the resident bar down crossfades into the workspace sheet.
            scene.pointer(PointerEventType.Press, Offset(400f, 20f), true)
            scene.pointer(PointerEventType.Move, Offset(400f, 60f), true)
            scene.frame()
            scene.pointer(PointerEventType.Move, Offset(400f, 120f), true)
            scene.frame()
            scene.pointer(PointerEventType.Release, Offset(400f, 120f), false)
            scene.frame()
            assertTrue(expanded, "dragging the bar down expands the sheet")

            scene.frame(30)
            val root = scene.semanticsOwners.single().rootSemanticsNode
            assertNotNull(findText(root, "Workspace 1"))
            assertNotNull(findDescription(root, "Drag handle"))
            assertNotNull(findDescription(root, "Window gap"))
        } finally {
            scene.close()
        }
    }
}
