package uk.yurin.kons.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout as ComposeLayout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import uk.yurin.kons.shell.presentation.animatePlacement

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
        var placed by mutableStateOf(true)
        var drawnX = Float.NaN
    }

    // Mirrors the workspace host: the layout moves a wrapper box, and the
    // animated element is that wrapper's child at (0, 0) within it.
    private fun scene(fixture: Fixture) = ImageComposeScene(800, 200) {
        ComposeLayout(
            content = {
                Box(Modifier.offset(x = fixture.target.dp)) {
                    Box(
                        Modifier
                            .animatePlacement(fixture.enabled, fixture.reset)
                            .size(50.dp)
                            .onGloballyPositioned { fixture.drawnX = it.positionInRoot().x },
                    )
                }
            },
        ) { measurables, constraints ->
            val child = measurables.single().measure(constraints.copy(minWidth = 0, minHeight = 0))
            layout(constraints.maxWidth, constraints.maxHeight) {
                if (fixture.placed) child.place(0, 0)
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

    @Test
    fun interruptedMoveContinuesFromItsDisplayedPosition() {
        val fixture = Fixture()
        val scene = scene(fixture)
        try {
            scene.frame()
            fixture.target = 400
            scene.frame()
            scene.frame()
            scene.frame(80)
            val before = fixture.drawnX
            assertTrue(before > 0f && before < 400f)

            fixture.target = 100
            scene.frame(0)
            assertTrue(abs(fixture.drawnX - before) < 2f, "retarget jumped from $before to ${fixture.drawnX}")
            repeat(40) { scene.frame() }
            assertEquals(100f, fixture.drawnX)
        } finally {
            scene.close()
        }
    }

    @Test
    fun unplacedMoveResumesFromTheLastVisiblePosition() {
        val fixture = Fixture()
        val scene = scene(fixture)
        try {
            scene.frame()
            fixture.target = 400
            scene.frame()
            scene.frame()
            scene.frame(80)
            val before = fixture.drawnX
            assertTrue(before > 0f && before < 400f)
            fixture.placed = false
            scene.frame(0)
            scene.frame(1_000)

            fixture.placed = true
            scene.frame(0)
            assertTrue(abs(fixture.drawnX - before) < 2f, "hidden move finished at ${fixture.drawnX}")
            repeat(40) { scene.frame() }
            assertEquals(400f, fixture.drawnX)
        } finally {
            scene.close()
        }
    }

    @Test
    fun disablingAnInFlightMoveCancelsItsOldDestination() {
        val fixture = Fixture()
        val scene = scene(fixture)
        try {
            scene.frame()
            fixture.target = 400
            scene.frame()
            scene.frame()
            scene.frame(80)
            fixture.enabled = false
            fixture.target = 100
            scene.frame()
            assertEquals(100f, fixture.drawnX)
            repeat(40) { scene.frame() }
            assertEquals(100f, fixture.drawnX)
            fixture.enabled = true
            scene.frame()
            assertEquals(100f, fixture.drawnX)
        } finally {
            scene.close()
        }
    }
}
