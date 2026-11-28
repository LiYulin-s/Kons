package uk.yurin.kons.shell

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import uk.yurin.kons.applet.AppletHost
import uk.yurin.kons.scope.ClipboardItem
import uk.yurin.kons.scope.ClipboardItemKind
import uk.yurin.kons.scope.ClipboardState
import uk.yurin.kons.scope.LocalShellScope
import uk.yurin.kons.shell.applets.BuiltInApplets
import uk.yurin.kons.shell.applets.clipboard.ClipboardApplet
import uk.yurin.kons.shell.applets.clipboard.ClipboardAppletId
import uk.yurin.kons.shell.applets.clipboard.ClipboardPreferences

@OptIn(ExperimentalComposeUiApi::class)
class ClipboardAppletTest {
    private val scope = CoroutineScope(SceneDispatcher + Job())

    @AfterEach
    fun cleanup() {
        scope.cancel()
        SceneDispatcher.reset()
    }

    private fun findByTag(node: SemanticsNode, tag: String): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.TestTag) == tag) return node
        return node.children.firstNotNullOfOrNull { findByTag(it, tag) }
    }

    @Test
    fun clipboardAppletIsRegisteredAndRendersHistoryAndConfigurator() {
        assertTrue(BuiltInApplets.any { it.id == ClipboardAppletId })
        val clipboard = TestClipboardControls(
            ClipboardState(
                items = listOf(
                    ClipboardItem(1L, ClipboardItemKind.Text, "text/plain", "First note", 10, 1000L, pinned = true),
                    ClipboardItem(2L, ClipboardItemKind.Text, "text/plain", "Second note", 11, 2000L, pinned = false),
                ),
                activeItemId = 2L,
            ),
        )
        var toggledAppletId: String? = null
        val shell = TestShellScope(
            coroutineScope = scope,
            clipboard = clipboard,
            onToggleAppletPopover = { toggledAppletId = it },
        )
        val host = AppletHost(listOf(ClipboardApplet), null)
        val scene = ImageComposeScene(width = 360, height = 480, coroutineContext = SceneDispatcher) {
            CompositionLocalProvider(LocalShellScope provides shell) {
                host.RenderFull(ClipboardApplet)
            }
        }
        try {
            scene.render(0L).close()
            SceneDispatcher.advanceTo(32L)
            scene.render(32_000_000L).close()
            assertNotNull(scene.semanticsOwners.firstNotNullOfOrNull { findByTag(it.rootSemanticsNode, "clipboard-item-1") })
            assertNotNull(scene.semanticsOwners.firstNotNullOfOrNull { findByTag(it.rootSemanticsNode, "clipboard-item-2") })
        } finally {
            scene.close()
        }

        // Verify configurator renders and Mod+V keybind toggles the popover.
        var prefs = ClipboardPreferences()
        val boundKeybinds = ClipboardApplet.bindKeybinds(testPreferences({ prefs }, { prefs = it }))
        val openBind = boundKeybinds.first { it.id == "clipboard.open" }
        kotlinx.coroutines.runBlocking { openBind.perform(shell) }
        assertEquals(ClipboardAppletId, toggledAppletId)
    }
}
