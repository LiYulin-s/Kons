package uk.yurin.kons.window

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class WindowPlacementTest {
    @AfterEach
    fun resetDispatcher() {
        SceneDispatcher.reset()
    }

    private data class Update(
        val presentation: WindowPresentation,
        val size: IntSize,
        val configuration: WindowConfiguration,
    )

    /** In-memory implementation of the effects boundary a native window would provide. */
    private class RecordingSink : WindowPlacementSink {
        override var presentation: WindowPresentation? = null
        val updates = ArrayList<Update>()
        val unplaces = ArrayList<WindowPresentation>()

        override fun updatePresentation(
            presentation: WindowPresentation,
            size: IntSize,
            configuration: WindowConfiguration,
        ) {
            updates.add(Update(presentation, size, configuration))
        }

        override fun unplacePresentation(presentation: WindowPresentation) {
            if (this.presentation !== presentation) return
            unplaces.add(presentation)
            presentation.clearPlacement()
        }
    }

    /**
     * Attaches one externally owned production node to the real layout tree so
     * the test can also replay a stale global callback after an unplace.
     */
    private class NodeElement(private val node: WindowPlacementNode) : ModifierNodeElement<WindowPlacementNode>() {
        override fun create(): WindowPlacementNode = node
        override fun update(node: WindowPlacementNode) = Unit
        override fun equals(other: Any?): Boolean = other is NodeElement && other.node === node
        override fun hashCode(): Int = System.identityHashCode(node)
    }

    private class SceneState {
        var placed by mutableStateOf(true)
        var modified by mutableStateOf(true)
        var target by mutableStateOf(IntSize(800, 600))
    }

    @Composable
    private fun Host(node: WindowPlacementNode, state: SceneState) {
        val element = remember(node) { NodeElement(node) }
        Layout(
            content = {
                Box(if (state.modified) Modifier.then(element) else Modifier)
            },
        ) { measurables, _ ->
            val child = measurables.single()
            if (state.placed) {
                val target = state.target
                val placeable = child.measure(Constraints.fixed(target.width, target.height))
                layout(1000, 800) { placeable.place(0, 0) }
            } else {
                layout(1000, 800) {}
            }
        }
    }

    private fun presentation() = WindowPresentation { true }

    @Test
    fun placedUnplacedPlacedPublishesOnlyTheCurrentSize() {
        val sink = RecordingSink()
        val presentation = presentation()
        sink.presentation = presentation
        val node = WindowPlacementNode(presentation, sink)
        val state = SceneState()
        val scene = ImageComposeScene(1000, 800) { Host(node, state) }
        try {
            scene.render(0).close()
            assertTrue(presentation.isPlaced)
            assertEquals(IntSize(800, 600), presentation.size)
            assertTrue(sink.updates.isNotEmpty())
            assertTrue(sink.updates.all { it.size == IntSize(800, 600) })
            val stale = assertNotNull(presentation.coordinates)

            state.placed = false
            Snapshot.sendApplyNotifications()
            scene.render(16_666_667L).close()
            assertFalse(presentation.isPlaced)
            assertEquals(IntSize.Zero, presentation.size)
            assertNull(presentation.coordinates)
            assertTrue(sink.unplaces.contains(presentation))
            val afterUnplace = sink.updates.size

            // A global callback queued before onUnplaced must not revive placement.
            node.onGloballyPositioned(stale)
            assertEquals(afterUnplace, sink.updates.size)
            assertFalse(presentation.isPlaced)

            state.target = IntSize(500, 400)
            Snapshot.sendApplyNotifications()
            scene.render(33_333_334L).close()
            assertEquals(afterUnplace, sink.updates.size)
            assertEquals(IntSize.Zero, presentation.size)

            state.placed = true
            Snapshot.sendApplyNotifications()
            scene.render(50_000_001L).close()
            assertTrue(presentation.isPlaced)
            assertEquals(IntSize(500, 400), presentation.size)
            assertTrue(sink.updates.size > afterUnplace)
            assertTrue(sink.updates.drop(afterUnplace).all { it.size == IntSize(500, 400) })
        } finally {
            scene.close()
        }
    }

    @Test
    fun placedRemeasurePublishesNewSizeWithoutUnplacing() {
        val sink = RecordingSink()
        val presentation = presentation()
        sink.presentation = presentation
        val node = WindowPlacementNode(presentation, sink)
        val state = SceneState()
        val scene = ImageComposeScene(1000, 800) { Host(node, state) }
        try {
            scene.render(0).close()
            assertTrue(sink.unplaces.isEmpty())

            state.target = IntSize(720, 540)
            Snapshot.sendApplyNotifications()
            scene.render(16_666_667L).close()
            assertTrue(presentation.isPlaced)
            assertEquals(IntSize(720, 540), presentation.size)
            assertTrue(sink.unplaces.isEmpty())
            assertTrue(sink.updates.any { it.size == IntSize(720, 540) })
        } finally {
            scene.close()
        }
    }

    @Test
    fun zeroAxisUnplacesAndRestoringPositiveSizeRepublishes() {
        val sink = RecordingSink()
        val presentation = presentation()
        sink.presentation = presentation
        val node = WindowPlacementNode(presentation, sink)
        val state = SceneState()
        val scene = ImageComposeScene(1000, 800) { Host(node, state) }
        try {
            scene.render(0).close()
            val stale = assertNotNull(presentation.coordinates)
            assertTrue(presentation.isPlaced)

            for ((index, zero) in listOf(IntSize(0, 400), IntSize(400, 0)).withIndex()) {
                val frame = (index * 2 + 1) * 16_666_667L
                state.target = zero
                Snapshot.sendApplyNotifications()
                scene.render(frame).close()
                assertFalse(presentation.isPlaced, "zero=$zero")
                assertEquals(IntSize.Zero, presentation.size)
                assertNull(presentation.coordinates)
                assertTrue(sink.unplaces.isNotEmpty())
                assertTrue(sink.updates.none { it.size == zero })
                val updatesAfterZero = sink.updates.size

                node.onGloballyPositioned(stale)
                assertEquals(updatesAfterZero, sink.updates.size)

                val positive = IntSize(640, 480)
                val updatesBeforeRestore = sink.updates.size
                state.target = positive
                Snapshot.sendApplyNotifications()
                scene.render(frame + 16_666_667L).close()
                assertTrue(presentation.isPlaced)
                assertEquals(positive, presentation.size)
                assertTrue(sink.updates.drop(updatesBeforeRestore).any { it.size == positive })
            }
        } finally {
            scene.close()
        }
    }

    @Test
    fun configureUnplacesThePreviousCurrentPresentationBeforeReplacement() {
        val sink = RecordingSink()
        val old = presentation()
        sink.presentation = old
        val node = WindowPlacementNode(old, sink)
        val state = SceneState()
        val scene = ImageComposeScene(1000, 800) { Host(node, state) }
        try {
            scene.render(0).close()
            val stale = assertNotNull(old.coordinates)
            assertTrue(old.isPlaced)
            assertEquals(IntSize(800, 600), old.size)
            val updatesBefore = sink.updates.size
            val unplacesBefore = sink.unplaces.size

            val replacement = presentation()
            node.configure(replacement, sink)
            assertEquals(unplacesBefore + 1, sink.unplaces.size)
            assertFalse(old.isPlaced)
            assertNull(old.coordinates)
            assertEquals(IntSize.Zero, old.size)

            // The sink still points at the old presentation until attach;
            // global publication is the only configure boundary.
            node.onGloballyPositioned(stale)
            assertFalse(replacement.isPlaced)
            assertEquals(updatesBefore, sink.updates.size)

            sink.presentation = replacement
            node.onPlaced(stale)
            assertTrue(replacement.isPlaced)
            assertEquals(IntSize.Zero, replacement.size)
            assertEquals(updatesBefore, sink.updates.size)

            node.onGloballyPositioned(stale)
            assertEquals(stale, replacement.coordinates)
            assertEquals(IntSize(800, 600), replacement.size)
            assertEquals(updatesBefore + 1, sink.updates.size)
            assertEquals(replacement, sink.updates.last().presentation)
            assertEquals(IntSize(800, 600), sink.updates.last().size)
        } finally {
            scene.close()
        }
    }

    @Test
    fun staleCallbacksDoNotClearAReplacementPresentation() {
        val sink = RecordingSink()
        val old = presentation()
        sink.presentation = old
        val node = WindowPlacementNode(old, sink)
        val state = SceneState()
        val scene = ImageComposeScene(1000, 800) { Host(node, state) }
        try {
            scene.render(0).close()
            val stale = assertNotNull(old.coordinates)
            val replacement = presentation()
            sink.presentation = replacement
            val updatesBefore = sink.updates.size
            val unplacesBefore = sink.unplaces.size

            node.onUnplaced()
            node.onGloballyPositioned(stale)
            node.onPlaced(stale)
            assertEquals(unplacesBefore, sink.unplaces.size)
            assertEquals(updatesBefore, sink.updates.size)
            assertFalse(replacement.isPlaced)
            assertEquals(IntSize.Zero, replacement.size)

            // The element update must not unplace a presentation that is
            // already newer than the node's stale references.
            node.configure(replacement, sink)
            assertEquals(unplacesBefore, sink.unplaces.size)
            assertFalse(replacement.isPlaced)

            node.onPlaced(stale)
            node.onGloballyPositioned(stale)
            assertTrue(replacement.isPlaced)
            assertEquals(IntSize(800, 600), replacement.size)
        } finally {
            scene.close()
        }
    }

    @Test
    fun detachUnplacesTheCurrentPresentation() {
        val sink = RecordingSink()
        val presentation = presentation()
        sink.presentation = presentation
        val node = WindowPlacementNode(presentation, sink)
        val state = SceneState()
        val scene = ImageComposeScene(1000, 800) { Host(node, state) }
        try {
            scene.render(0).close()
            val stale = assertNotNull(presentation.coordinates)
            val updatesBefore = sink.updates.size
            assertTrue(presentation.isPlaced)

            state.modified = false
            Snapshot.sendApplyNotifications()
            scene.render(16_666_667L).close()
            assertFalse(presentation.isPlaced)
            assertNull(presentation.coordinates)
            assertEquals(IntSize.Zero, presentation.size)
            assertTrue(sink.unplaces.contains(presentation))
            assertEquals(updatesBefore, sink.updates.size)

            // The detached node must not re-publish even if a stale global
            // callback is delivered directly.
            node.onGloballyPositioned(stale)
            assertFalse(presentation.isPlaced)
            assertEquals(updatesBefore, sink.updates.size)
        } finally {
            scene.close()
        }
    }

    @Test
    fun detachDoesNotClearAReplacementPresentation() {
        val sink = RecordingSink()
        val old = presentation()
        sink.presentation = old
        val node = WindowPlacementNode(old, sink)
        val state = SceneState()
        val scene = ImageComposeScene(1000, 800) { Host(node, state) }
        try {
            scene.render(0).close()
            val replacement = presentation()
            sink.presentation = replacement
            val unplacesBefore = sink.unplaces.size

            state.modified = false
            Snapshot.sendApplyNotifications()
            scene.render(16_666_667L).close()
            assertEquals(unplacesBefore, sink.unplaces.size)
            assertFalse(replacement.isPlaced)
            assertEquals(IntSize.Zero, replacement.size)
        } finally {
            scene.close()
        }
    }
}
