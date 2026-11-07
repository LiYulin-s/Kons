package uk.yurin.kons.window

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import java.lang.foreign.MemorySegment
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import uk.yurin.wlroots.NativeRect
import uk.yurin.wlroots.SurfaceId

/**
 * Coordinate cutover for the seat router and the window registry.
 *
 * The fixture uses a real [ImageComposeScene] transform: the window node is
 * placed at (100, 80) and scaled by 2, exactly like a caller
 * `Modifier.offset(...).graphicsLayer(...)`. The tests then verify that scene
 * positions invert that transform once, that committed content keeps its 1:1
 * native coordinates (no frame/content ratio), and that popup and frame-done
 * rectangles pass through the same transform exactly once.
 */
@OptIn(ExperimentalComposeUiApi::class)
class WindowCoordinateTest {
    @AfterEach
    fun resetClock() {
        SceneDispatcher.reset()
    }

    private class Probe {
        var coordinates: LayoutCoordinates? = null
    }

    @Composable
    private fun TransformedWindow(probe: Probe) {
        Box(
            Modifier
                .offset(100.dp, 80.dp)
                .graphicsLayer(
                    scaleX = 2f,
                    scaleY = 2f,
                    transformOrigin = TransformOrigin(0f, 0f),
                )
                .onGloballyPositioned { probe.coordinates = it }
                .size(800.dp, 600.dp),
        )
    }

    /** Runs [block] while the attached scene still owns the coordinates. */
    private fun withTransformedWindow(block: (LayoutCoordinates) -> Unit) {
        val probe = Probe()
        val scene = ImageComposeScene(800, 600) {
            TransformedWindow(probe)
        }
        try {
            scene.render(0).close()
            block(assertNotNull(probe.coordinates))
        } finally {
            scene.close()
        }
    }

    @Test
    fun sceneTransformIsInvertedOnceForSurfaceInput() = withTransformedWindow { coordinates ->
        assertEquals(IntSize(800, 600), coordinates.size)

        // Scene (160, 170) is inside the offset and 2x scaled node.
        assertEquals(Offset(30f, 45f), coordinates.windowToLocal(Offset(160f, 170f)))
        assertEquals(Offset(160f, 170f), coordinates.localToWindow(Offset(30f, 45f)))

        val presentation = WindowPresentation { false }
        presentation.coordinates = coordinates
        presentation.size = coordinates.size
        val local = assertNotNull(presentation.toLocal(Offset(160f, 170f)))
        assertEquals(Offset(30f, 45f), local)

        // A root surface at (-10, -20) in window content space.
        assertEquals(Offset(40f, 65f), toSurfaceLocal(local, -10, -20))
    }

    @Test
    fun delayedCommitKeepsCommittedContentAtOneToOneScale() = withTransformedWindow { coordinates ->
        val presentation = WindowPresentation { false }
        presentation.coordinates = coordinates
        // Ordered after the frame reached 800x600 but before the client commits
        // its geometry, the presentation still has the measured frame size.
        presentation.size = IntSize(800, 600)

        // Window-local (300, 200): inside a 400x300 committed buffer. Its
        // scene position is (100 + 2*300, 80 + 2*200).
        val inside = assertNotNull(presentation.toLocal(Offset(700f, 480f)))
        assertEquals(Offset(300f, 200f), inside)
        assertEquals(Offset(310f, 220f), toSurfaceLocal(inside, -10, -20))

        // Window-local (700, 500): outside that buffer. A frame/content ratio
        // would fold it back inside; the native mapping must leave it outside.
        val outside = assertNotNull(presentation.toLocal(Offset(1500f, 1080f)))
        assertEquals(Offset(700f, 500f), outside)
        val outsideSurface = toSurfaceLocal(outside, -10, -20)
        assertEquals(Offset(710f, 520f), outsideSurface)
        assertTrue(outsideSurface.x >= 400f)
        assertTrue(outsideSurface.y >= 300f)
    }

    @Test
    fun popupBoundsMapDesktopOnceAndAddGeometryOffset() = withTransformedWindow { coordinates ->
        val geometry = IntRect(5, 7, 405, 307)
        val desktop = NativeRect(0, 0, 1000, 600)

        // Corners: (0,0)->(-50,-40), (1000,600)->(450,260) after inversion.
        val bounds = popupConstraintBounds(
            coordinates = coordinates,
            presentationSize = IntSize(800, 600),
            geometry = geometry,
            desktop = desktop,
        )
        assertEquals(IntRect(-45, -33, 455, 267), bounds)

        // The scene origin is the desktop origin: the popup box uses desktop
        // extent only, never a second desktop offset.
        assertEquals(
            IntRect(-45, -33, 455, 267),
            popupConstraintBounds(
                coordinates,
                IntSize(800, 600),
                geometry,
                NativeRect(50, 40, 1050, 640),
            ),
        )

        // No attached presentation: the committed desktop box is used as-is.
        assertEquals(
            IntRect(5, 7, 1005, 607),
            popupConstraintBounds(null, IntSize.Zero, geometry, desktop),
        )
        // An unplaced presentation has zero size and must not contribute
        // stale coordinates either.
        assertEquals(
            IntRect(5, 7, 1005, 607),
            popupConstraintBounds(coordinates, IntSize.Zero, geometry, desktop),
        )
    }

    @Test
    fun frameDoneMapsNativeUnionOnceAndKeepsDesktopOffset() = withTransformedWindow { coordinates ->
        // Root surface already carries the committed geometry offset
        // (-10, -20); an unmapped or dead surface must not widen the union.
        val surfaces = listOf(
            TestSurface(x = -10, y = -20, size = IntSize(420, 340)),
            TestSurface(x = -300, y = -300, size = IntSize(2000, 2000), isMapped = false),
            TestSurface(x = -300, y = -300, size = IntSize(2000, 2000), isAlive = false),
        )
        val nativeBounds = nativeSurfaceUnion(IntSize(400, 300), surfaces)
        assertEquals(IntRect(-10, -20, 410, 320), nativeBounds)

        val desktop = NativeRect(50, 40, 1050, 640)
        val windowBounds = frameBounds(coordinates, nativeBounds, desktop)
        // (-10,-20)->(80,40) and (410,320)->(920,720) through the 2x scene
        // transform, then shifted by the desktop origin.
        assertEquals(NativeRect(130, 80, 970, 760), windowBounds)

        assertTrue(windowBounds.intersects(NativeRect(0, 0, 1280, 800)))
        assertTrue(windowBounds.intersects(NativeRect(900, 700, 1200, 900)))
        assertFalse(windowBounds.intersects(NativeRect(1280, 0, 2560, 800)))
        assertFalse(windowBounds.intersects(NativeRect(0, 800, 1280, 1600)))
    }

    private class TestSurface(
        override val x: Int,
        override val y: Int,
        override val size: IntSize,
        override val isMapped: Boolean = true,
        override val isAlive: Boolean = true,
    ) : WindowSurface {
        override val id = SurfaceId(1)
        override val handle: MemorySegment = MemorySegment.NULL
        override val inputRegions: List<IntRect> = emptyList()
        override val generation: Long = 0L
    }
}
