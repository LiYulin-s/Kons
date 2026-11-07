package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import java.nio.file.Path
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import uk.yurin.kons.apps.DesktopApp

@OptIn(ExperimentalComposeUiApi::class)
class AppBrowserTest {
    private var time = 0L

    @AfterEach
    fun resetClock() {
        SceneDispatcher.reset()
    }

    private fun fixture() = DesktopApp(
        id = "test.editor.desktop",
        name = "TestEditor",
        genericName = "Editor",
        comment = null,
        icon = null,
        exec = "test-editor",
        workingDirectory = null,
        terminal = false,
        keywords = listOf("text"),
        categories = emptyList(),
        source = Path.of("/usr/share/applications/test.editor.desktop"),
    )

    private fun findText(node: SemanticsNode, text: String): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true) return node
        return node.children.firstNotNullOfOrNull { findText(it, text) }
    }

    @Test
    fun enteringTheBrowserScansInstalledApps() {
        val app = fixture()
        val catalog = AppCatalog(scanner = { listOf(app) }, store = null)
        val scene = ImageComposeScene(600, 500) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    AppBrowser(catalog, iconLoader = null, onLaunch = {})
                }
            }
        }
        try {
            val deadline = System.nanoTime() + 3_000_000_000L
            var found: SemanticsNode? = null
            while (found == null) {
                Snapshot.sendApplyNotifications()
                time += 16
                scene.render(time * 1_000_000).close()
                found = scene.semanticsOwners.firstNotNullOfOrNull { findText(it.rootSemanticsNode, "TestEditor") }
                check(System.nanoTime() < deadline) { "The browser never listed the scanned app (apps=${catalog.apps})" }
                Thread.sleep(5)
            }
            assertNotNull(found)
            assertTrue(catalog.apps.map { it.id } == listOf(app.id))
        } finally {
            scene.close()
        }
    }
}
