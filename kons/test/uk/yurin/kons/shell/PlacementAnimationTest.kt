package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.dp
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class PlacementAnimationTest {
    private var time = 0L

    @AfterEach
    fun resetClock() {
        SceneDispatcher.reset()
    }

    private fun ImageComposeScene.frame(ms: Long = 16) {
        Snapshot.sendApplyNotifications()
        time += ms
        render(time * 1_000_000).close()
    }

    private class Fixture {
        var target by mutableStateOf(0)
        var enabled by mutableStateOf(true)
        var reset by mutableStateOf(0)
        var drawnX = Float.NaN
    }

    // Mirrors the workspace host: the layout moves a wrapper box, and the
    // animated element is that wrapper's child at (0, 0) within it.
    private fun scene(fixture: Fixture) = ImageComposeScene(800, 200) {
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.offset(x = fixture.target.dp)) {
                Box(
                    Modifier
                        .animatePlacement(fixture.enabled, fixture.reset)
                        .size(50.dp)
                        .onGloballyPositioned { fixture.drawnX = it.positionInRoot().x },
                )
            }
        }
    }

    @Test
    fun replacedSlotStartsAtItsOldPositionAndSettlesOnTheNewOne() {
        val fixture = Fixture()
        val scene = scene(fixture)
        try {
            scene.frame()
            assertEquals(0f, fixture.drawnX)
            fixture.target = 400
            scene.frame()
            // The frame that re-places the slot still draws it where it was.
            assertTrue(fixture.drawnX < 50f, "jumped to ${fixture.drawnX}")
            scene.frame() // animation clock starts on this frame
            scene.frame(100)
            assertTrue(fixture.drawnX in 50f..399f, "mid-flight ${fixture.drawnX}")
            repeat(40) { scene.frame() }
            assertEquals(400f, fixture.drawnX)
        } finally {
            scene.close()
        }
    }

    @Test
    fun disabledOrResetPlacementSnapsImmediately() {
        val fixture = Fixture()
        val scene = scene(fixture)
        try {
            scene.frame()
            fixture.enabled = false
            fixture.target = 300
            scene.frame()
            assertEquals(300f, fixture.drawnX)

            fixture.enabled = true
            scene.frame()
            fixture.reset = 1
            fixture.target = 100
            scene.frame()
            assertEquals(100f, fixture.drawnX)
        } finally {
            scene.close()
        }
    }
}
