package uk.yurin.kons.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.layout.Layout as ComposeLayout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.jetbrains.skia.Picture
import org.jetbrains.skiko.SceneDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import uk.yurin.kons.shell.interaction.onPressDragOrClick
import uk.yurin.kons.shell.presentation.SlotAppearanceController
import uk.yurin.kons.shell.presentation.SlotExitOverlay
import uk.yurin.kons.shell.presentation.SlotSurface
import uk.yurin.kons.shell.presentation.rememberSlotAppearanceController
import uk.yurin.kons.shell.workspace.SlotId
import uk.yurin.kons.shell.workspace.WorkspaceId

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class SlotAppearanceTest {
    private var time = 0L

    @AfterEach
    fun resetClock() {
        SceneDispatcher.reset()
    }

    private enum class Content(val color: Color) {
        Red(Color.Red), Green(Color.Green), Blue(Color.Blue),
    }

    /** Counts actual graphics resources, including repeated use of pooled identities. */
    private class CountingGraphicsContext(private val delegate: GraphicsContext) : GraphicsContext by delegate {
        val active: MutableSet<GraphicsLayer> = Collections.newSetFromMap(IdentityHashMap())
        var created = 0
        var released = 0

        override fun createGraphicsLayer(): GraphicsLayer = delegate.createGraphicsLayer().also {
            assertTrue(active.add(it), "a live graphics layer was allocated twice")
            created++
        }

        override fun releaseGraphicsLayer(layer: GraphicsLayer) {
            assertTrue(active.remove(layer), "a graphics layer was released without a live allocation")
            released++
            delegate.releaseGraphicsLayer(layer)
        }

        fun assertBalanced() {
            assertTrue(created > 0, "the scene must exercise real graphics layers")
            assertTrue(active.isEmpty(), "graphics layers survived scene disposal")
            assertEquals(created, released)
        }
    }

    private class Fixture(
        val withMutableChild: Boolean = false,
        val withMutableFrame: Boolean = false,
    ) {
        val id = SlotId(1L)
        var workspace by mutableStateOf(WorkspaceId(1))
        var visible by mutableStateOf(true)
        var placed by mutableStateOf(true)
        var mounted by mutableStateOf(true)
        var width by mutableStateOf(200)
        var height by mutableStateOf(120)
        var x by mutableStateOf(40)
        var y by mutableStateOf(35)
        var viewportX by mutableStateOf(0)
        var viewportY by mutableStateOf(0)
        var animatePositions by mutableStateOf(false)
        var fullscreen by mutableStateOf(true)
        var content by mutableStateOf(Content.Red)
        var ordinaryUpdate by mutableStateOf(0)
        val focusRequester = FocusRequester()
        var focused by mutableStateOf(false)
        var coordinates: LayoutCoordinates? = null
        var handleCoordinates: LayoutCoordinates? = null
        var handleClicks = 0
        var handleDrags = 0
        var backgroundClicks = 0
        var keyEvents = 0
        var overlayMounts = 0
        var liveContents = 0
        var maximumLiveContents = 0
        val mounts = mutableMapOf<Content, Int>()
        val disposals = mutableMapOf<Content, Int>()
        val clicks = mutableMapOf<Content, Int>()
        lateinit var appearance: SlotAppearanceController
        lateinit var graphics: CountingGraphicsContext
        var mutableChild: GraphicsLayer? = null
        var mutableFrame: GraphicsLayer? = null
        val pictures: MutableSet<Picture> = Collections.newSetFromMap(IdentityHashMap())

        fun reRecordChild(color: Color) {
            assertNotNull(mutableChild).record(Density(1f), LayoutDirection.Ltr, IntSize(width, height)) {
                drawRect(color)
            }
        }

        fun reRecordFrame(color: Color) {
            assertNotNull(mutableFrame).record(Density(1f), LayoutDirection.Ltr, IntSize(24, 24)) {
                drawRect(color)
            }
        }

        fun rememberPictures() {
            for (record in appearance.records.values) {
                record.outgoing.forEach { pictures.add(it.picture) }
                record.exitPicture?.let { pictures.add(it) }
            }
        }

        fun assertResourcesReleased() {
            graphics.assertBalanced()
            assertTrue(pictures.all { it.isClosed }, "immutable pictures survived their transitions or scene disposal")
        }

        fun liveRect(): Rect {
            val coordinates = assertNotNull(coordinates)
            val origin = coordinates.localToRoot(Offset.Zero)
            val end = coordinates.localToRoot(Offset(coordinates.size.width.toFloat(), coordinates.size.height.toFloat()))
            return Rect(origin, end)
        }

        val center: Offset get() = Offset(viewportX + x + width / 2f, viewportY + y + height / 2f)
    }

    private fun scene(fixture: Fixture) = testInputMethodScene(800, 500) {
        val realGraphics = LocalGraphicsContext.current
        val graphics = remember(realGraphics) { CountingGraphicsContext(realGraphics) }
        fixture.graphics = graphics
        CompositionLocalProvider(LocalGraphicsContext provides graphics) {
            val mutableChild = if (fixture.withMutableChild) {
                remember(graphics) {
                    graphics.createGraphicsLayer().also {
                        fixture.mutableChild = it
                        fixture.reRecordChild(Color.Red)
                    }
                }
            } else null
            if (mutableChild != null) {
                DisposableEffect(mutableChild) {
                    onDispose { graphics.releaseGraphicsLayer(mutableChild) }
                }
            }
            val mutableFrame = if (fixture.withMutableFrame) {
                remember(graphics) {
                    graphics.createGraphicsLayer().also {
                        fixture.mutableFrame = it
                        fixture.reRecordFrame(Color.Yellow)
                    }
                }
            } else null
            if (mutableFrame != null) {
                DisposableEffect(mutableFrame) {
                    onDispose { graphics.releaseGraphicsLayer(mutableFrame) }
                }
            }
            MaterialTheme {
                val appearance = rememberSlotAppearanceController()
                fixture.appearance = appearance
                Box(
                    Modifier.fillMaxSize().background(Color.Black)
                        .clickable(interactionSource = null, indication = null) { fixture.backgroundClicks++ },
                ) {
                    ComposeLayout(
                        modifier = Modifier.offset(fixture.viewportX.dp, fixture.viewportY.dp).fillMaxSize()
                            .onGloballyPositioned { appearance.viewportCoordinates = it },
                        content = {
                            if (fixture.mounted) {
                                val content = fixture.content
                                SlotSurface(
                                    id = fixture.id,
                                    workspaceId = fixture.workspace,
                                    contentKey = content,
                                    visible = fixture.visible,
                                    focused = fixture.focused,
                                    fullscreen = fixture.fullscreen,
                                    appearance = appearance,
                                    animatePositions = fixture.animatePositions,
                                    modifier = Modifier
                                        .onGloballyPositioned { fixture.coordinates = it }
                                        .focusRequester(fixture.focusRequester)
                                        .onFocusChanged { fixture.focused = it.isFocused }
                                        .onPreviewKeyEvent {
                                            if (it.type == KeyEventType.KeyDown) fixture.keyEvents++
                                            true
                                        }
                                        .focusable(),
                                    overlay = {
                                        DisposableEffect(Unit) {
                                            fixture.overlayMounts++
                                            onDispose { }
                                        }
                                        // A separately recorded frame decoration is outside
                                        // the keyed content, just like the live focus border.
                                        if (mutableFrame != null) {
                                            Box(
                                                Modifier.align(Alignment.BottomEnd).size(24.dp)
                                                    .drawWithContent { drawLayer(mutableFrame) },
                                            )
                                        }
                                        Box(
                                            Modifier.align(Alignment.TopCenter).size(48.dp, 16.dp)
                                                .onGloballyPositioned { fixture.handleCoordinates = it }
                                                .semantics { contentDescription = "handle" }
                                                .onPressDragOrClick(
                                                    onDrag = { _, _ -> fixture.handleDrags++ },
                                                    onClick = { fixture.handleClicks++ },
                                                ),
                                        )
                                    },
                                ) {
                                    DisposableEffect(content) {
                                        fixture.mounts[content] = (fixture.mounts[content] ?: 0) + 1
                                        fixture.liveContents++
                                        fixture.maximumLiveContents = maxOf(fixture.maximumLiveContents, fixture.liveContents)
                                        onDispose {
                                            fixture.liveContents--
                                            fixture.disposals[content] = (fixture.disposals[content] ?: 0) + 1
                                        }
                                    }
                                    val description = "${content.name}:${fixture.ordinaryUpdate}"
                                    Box(
                                        Modifier.fillMaxSize().background(content.color)
                                            .drawWithContent {
                                                drawContent()
                                                mutableChild?.let { drawLayer(it) }
                                            }
                                            .semantics { contentDescription = description }
                                            .clickable(interactionSource = null, indication = null) {
                                                fixture.clicks[content] = (fixture.clicks[content] ?: 0) + 1
                                            },
                                    )
                                }
                            }
                        },
                    ) { measurables, constraints ->
                        val child = measurables.singleOrNull()?.measure(Constraints.fixed(fixture.width, fixture.height))
                        layout(constraints.maxWidth, constraints.maxHeight) {
                            if (fixture.visible && fixture.placed) child?.place(fixture.x, fixture.y)
                        }
                    }
                    SlotExitOverlay(
                        appearance,
                        fixture.workspace,
                        Modifier.offset(fixture.viewportX.dp, fixture.viewportY.dp).fillMaxSize(),
                    )
                }
            }
        }
    }

    private fun ImageComposeScene.frame(fixture: Fixture, ms: Long = 16, sample: Offset? = null): Color? {
        Snapshot.sendApplyNotifications()
        time += ms
        SceneDispatcher.advanceTo(time)
        val color = render(time * 1_000_000).use { image ->
            sample?.let { image.toComposeImageBitmap().toPixelMap()[it.x.toInt(), it.y.toInt()] }
        }
        fixture.appearance.reconcile(
            fixture.workspace,
            if (fixture.mounted && fixture.visible && fixture.placed && fixture.width > 0 && fixture.height > 0) {
                setOf(fixture.id)
            } else {
                emptySet()
            },
        )
        fixture.rememberPictures()
        return color
    }

    private fun ImageComposeScene.settle(fixture: Fixture) {
        repeat(25) { frame(fixture) }
    }

    private fun ImageComposeScene.click(point: Offset) {
        sendPointerEvent(PointerEventType.Press, point, button = PointerButton.Primary)
        sendPointerEvent(PointerEventType.Release, point, button = PointerButton.Primary)
    }

    private fun ImageComposeScene.pressKey() {
        sendKeyEvent(KeyEvent(Key.A, KeyEventType.KeyDown))
        sendKeyEvent(KeyEvent(Key.A, KeyEventType.KeyUp))
    }

    private fun descriptions(node: SemanticsNode): List<String> =
        node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() + node.children.flatMap(::descriptions)

    private fun ImageComposeScene.descriptions(): List<String> =
        semanticsOwners.flatMap { descriptions(it.rootSemanticsNode) }

    private fun assertSameColor(expected: Color, actual: Color, tolerance: Float = 0.025f) {
        assertTrue(abs(expected.red - actual.red) < tolerance, "red changed from ${expected.red} to ${actual.red}")
        assertTrue(abs(expected.green - actual.green) < tolerance, "green changed from ${expected.green} to ${actual.green}")
        assertTrue(abs(expected.blue - actual.blue) < tolerance, "blue changed from ${expected.blue} to ${actual.blue}")
    }

    @Test
    fun entranceTransformsLiveCoordinatesAndInputWithoutChangingMeasuredSize() {
        val fixture = Fixture()
        val scene = scene(fixture)
        try {
            scene.frame(fixture)
            scene.frame(fixture)
            scene.frame(fixture, 70)
            assertEquals(IntSize(fixture.width, fixture.height), assertNotNull(fixture.coordinates).size)
            val rect = fixture.liveRect()
            assertTrue(rect.width > fixture.width * 0.89f && rect.width < fixture.width)
            assertTrue(rect.left > fixture.x && rect.top > fixture.y)

            val handle = assertNotNull(fixture.handleCoordinates)
            val point = handle.localToRoot(Offset(handle.size.width / 2f, handle.size.height / 2f))
            scene.click(point)
            assertEquals(1, fixture.handleClicks)
            scene.sendPointerEvent(PointerEventType.Press, point, button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Move, point + Offset(30f, 0f), button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Move, point + Offset(60f, 0f), button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Release, point + Offset(60f, 0f), button = PointerButton.Primary)
            assertTrue(fixture.handleDrags > 0, "the visible animated handle must receive dragging")
            scene.settle(fixture)
            assertEquals(Rect(40f, 35f, 240f, 155f), fixture.liveRect())
        } finally {
            scene.close()
        }
        fixture.assertResourcesReleased()
    }

    @Test
    fun resizeRedirectsFromTheCurrentVisualSizeAndNeverDelaysFinalMeasurement() {
        val fixture = Fixture()
        val scene = scene(fixture)
        try {
            scene.settle(fixture)
            fixture.width = 400
            scene.frame(fixture, 0)
            assertEquals(400, assertNotNull(fixture.coordinates).size.width)
            assertTrue(abs(fixture.liveRect().width - 200f) < 2f)
            scene.frame(fixture)
            scene.frame(fixture, 80)
            val current = fixture.liveRect()
            assertTrue(current.width > 200f && current.width < 400f)

            fixture.width = 300
            fixture.height = 220
            scene.frame(fixture, 0)
            assertEquals(IntSize(300, 220), assertNotNull(fixture.coordinates).size)
            assertTrue(abs(fixture.liveRect().width - current.width) < 2f, "resize returned to its previous target")
            assertTrue(abs(fixture.liveRect().left - current.left) < 2f)
            scene.settle(fixture)
            assertEquals(Rect(40f, 35f, 340f, 255f), fixture.liveRect())
        } finally {
            scene.close()
        }
        fixture.assertResourcesReleased()
    }

    @Test
    fun simultaneousResizeAndPlacementDoNotApplyTheMoveTwice() {
        val fixture = Fixture().apply { animatePositions = true }
        val scene = scene(fixture)
        try {
            scene.settle(fixture)
            fixture.x = 340
            fixture.width = 400
            scene.frame(fixture, 0)
            assertTrue(abs(fixture.liveRect().left - 40f) < 2f)
            assertEquals(400, assertNotNull(fixture.coordinates).size.width)
            scene.frame(fixture)
            scene.frame(fixture, 70)
            val current = fixture.liveRect()
            assertTrue(current.left > 40f && current.left < 340f)
            assertTrue(current.width > 200f && current.width < 400f)
            scene.settle(fixture)
            assertEquals(Rect(340f, 35f, 740f, 155f), fixture.liveRect())
        } finally {
            scene.close()
        }
        fixture.assertResourcesReleased()
    }

    @Test
    fun rapidReplacementsFreezeTheDisplayedMixtureWithOnlyOneLiveContentTree() {
        val fixture = Fixture()
        val scene = scene(fixture)
        try {
            scene.settle(fixture)
            val baselineLayers = fixture.graphics.active.size
            fixture.content = Content.Green
            scene.frame(fixture, 0)
            assertEquals(1, fixture.mounts[Content.Green])
            assertEquals(1, fixture.disposals[Content.Red])
            assertEquals(1, fixture.liveContents)
            scene.frame(fixture)
            val mixture = assertNotNull(scene.frame(fixture, 65, fixture.center))
            assertTrue(mixture.red > 0f && mixture.green > 0f && mixture.blue < 0.01f)
            assertFalse(scene.descriptions().any { it.startsWith(Content.Red.name) })

            fixture.content = Content.Blue
            val redirected = assertNotNull(scene.frame(fixture, 0, fixture.center))
            assertSameColor(mixture, redirected)
            scene.frame(fixture)
            val secondMixture = assertNotNull(scene.frame(fixture, 65, fixture.center))
            assertTrue(secondMixture.red > 0f && secondMixture.green > 0f && secondMixture.blue > 0f)
            scene.click(fixture.center)
            assertEquals(1, fixture.clicks[Content.Blue])
            assertEquals(null, fixture.clicks[Content.Red])
            assertEquals(null, fixture.clicks[Content.Green])
            scene.settle(fixture)
            assertSameColor(Color.Blue, assertNotNull(scene.frame(fixture, sample = fixture.center)))
            assertEquals(baselineLayers, fixture.graphics.active.size, "retained layers must be released after crossfade")
            assertEquals(1, fixture.maximumLiveContents)
            assertEquals(1, fixture.overlayMounts, "the shared frame/overlay must not remount on content replacement")

            val allocations = fixture.graphics.created
            fixture.ordinaryUpdate++
            scene.frame(fixture)
            assertEquals(allocations, fixture.graphics.created, "ordinary content updates are not replacements")
            assertEquals(1, fixture.mounts[Content.Blue])
        } finally {
            scene.close()
        }
        fixture.assertResourcesReleased()
    }

    @Test
    fun replacementsKeepImmutablePixelsWhenTheOldNestedLayerIsRerecorded() {
        val fixture = Fixture(withMutableChild = true)
        val scene = scene(fixture)
        try {
            scene.settle(fixture)
            val baselineLayers = fixture.graphics.active.size
            assertTrue(fixture.pictures.isEmpty(), "ordinary drawing must not allocate immutable pictures")
            assertSameColor(Color.Red, assertNotNull(scene.frame(fixture, 0, fixture.center)))

            fixture.content = Content.Green
            scene.frame(fixture, 0)
            val record = assertNotNull(fixture.appearance.records[fixture.id])
            val firstPicture = record.outgoing.single().picture
            fixture.reRecordChild(Color.Blue)
            fixture.ordinaryUpdate++
            assertSameColor(Color.Red, assertNotNull(scene.frame(fixture, 0, fixture.center)))
            assertFalse(firstPicture.isClosed)
            scene.frame(fixture)
            val mixture = assertNotNull(scene.frame(fixture, 65, fixture.center))
            assertTrue(mixture.red > 0f && mixture.blue > 0f && mixture.green < 0.01f)

            // The next replacement must retain both the red picture and the
            // partially displayed blue child, not another reference to that child.
            fixture.content = Content.Red
            assertSameColor(mixture, assertNotNull(scene.frame(fixture, 0, fixture.center)))
            assertEquals(2, record.outgoing.size)
            assertTrue(record.outgoing.first().picture === firstPicture)
            fixture.reRecordChild(Color.Green)
            fixture.ordinaryUpdate++
            assertSameColor(mixture, assertNotNull(scene.frame(fixture, 0, fixture.center)))
            scene.frame(fixture)
            val redirected = assertNotNull(scene.frame(fixture, 65, fixture.center))
            assertTrue(redirected.red > 0f && redirected.green > 0f && redirected.blue > 0f)
            scene.settle(fixture)
            assertSameColor(Color.Green, assertNotNull(scene.frame(fixture, 0, fixture.center)))
            assertEquals(baselineLayers, fixture.graphics.active.size)
            assertEquals(2, fixture.pictures.size)
            assertTrue(fixture.pictures.all { it.isClosed }, "completed replacements must close every picture")

            val allocations = fixture.graphics.created
            fixture.ordinaryUpdate++
            scene.settle(fixture)
            assertEquals(allocations, fixture.graphics.created)
            assertEquals(2, fixture.pictures.size, "steady frames must not copy display lists")
            assertEquals(1, fixture.maximumLiveContents)
        } finally {
            scene.close()
        }
        fixture.assertResourcesReleased()
    }

    @Test
    fun exitPicturesIgnoreNestedRerecordsAndFocusChangesThenReleaseOnRestoreAndDisposal() {
        val fixture = Fixture(withMutableChild = true, withMutableFrame = true).apply { fullscreen = false }
        val scene = scene(fixture)
        try {
            scene.settle(fixture)
            fixture.focusRequester.requestFocus()
            scene.settle(fixture)
            assertTrue(fixture.focused)
            val borderPoint = Offset(fixture.x + fixture.width / 2f, fixture.y.toFloat())
            val focusedBorder = assertNotNull(scene.frame(fixture, 0, borderPoint))
            val decorationPoint = Offset(fixture.x + fixture.width - 12f, fixture.y + fixture.height - 12f)
            assertSameColor(Color.Yellow, assertNotNull(scene.frame(fixture, 0, decorationPoint)))
            assertSameColor(Color.Red, assertNotNull(scene.frame(fixture, 0, fixture.center)))

            fixture.visible = false
            scene.frame(fixture, 0)
            val record = assertNotNull(fixture.appearance.records[fixture.id])
            val firstExit = assertNotNull(record.exitPicture)
            fixture.reRecordChild(Color.Blue)
            fixture.reRecordFrame(Color.Magenta)
            fixture.focused = false
            fixture.fullscreen = true
            fixture.ordinaryUpdate++
            assertSameColor(Color.Red, assertNotNull(scene.frame(fixture, 0, fixture.center)))
            assertSameColor(focusedBorder, assertNotNull(scene.frame(fixture, 0, borderPoint)))
            assertSameColor(Color.Yellow, assertNotNull(scene.frame(fixture, 0, decorationPoint)))
            assertFalse(firstExit.isClosed)
            scene.frame(fixture)
            val fading = assertNotNull(scene.frame(fixture, 45, decorationPoint))
            assertTrue(fading.red > 0f && fading.green > 0f && fading.blue < 0.01f)
            assertTrue(abs(fading.red - fading.green) < 0.025f, "the frozen frame picked up its new magenta decoration")

            val allocations = fixture.graphics.created
            fixture.visible = true
            scene.frame(fixture, 0)
            assertTrue(fixture.appearance.records[fixture.id] === record)
            assertEquals(allocations, fixture.graphics.created, "restoring must reuse the live graphics layers")
            assertTrue(firstExit.isClosed, "the resumed live frame must drop the exit picture")
            assertEquals(null, record.exitPicture)
            scene.settle(fixture)
            assertSameColor(Color.Blue, assertNotNull(scene.frame(fixture, 0, fixture.center)))

            fixture.visible = false
            scene.frame(fixture, 0)
            val secondExit = assertNotNull(record.exitPicture)
            assertTrue(secondExit !== firstExit)
            fixture.reRecordChild(Color.Green)
            fixture.ordinaryUpdate++
            assertSameColor(Color.Blue, assertNotNull(scene.frame(fixture, 0, fixture.center)))
            fixture.mounted = false
            scene.frame(fixture, 0)
            assertFalse(secondExit.isClosed, "the drawing-only exit must outlive the disposed content tree")
            assertEquals(0, fixture.liveContents)
        } finally {
            scene.close()
        }
        assertEquals(2, fixture.pictures.size)
        fixture.assertResourcesReleased()
    }

    @Test
    fun hiddenContentHasNoFocusSemanticsOrPointerTargetsWhileItsSnapshotExits() {
        val fixture = Fixture()
        val scene = scene(fixture)
        try {
            scene.settle(fixture)
            fixture.focusRequester.requestFocus()
            scene.frame(fixture)
            assertTrue(fixture.focused)
            fixture.visible = false
            scene.frame(fixture, 0)
            scene.frame(fixture)
            scene.frame(fixture, 45)
            val snapshot = assertNotNull(scene.frame(fixture, 0, fixture.center))
            assertTrue(snapshot.red > 0f, "the removed live surface should leave a drawing-only exit")
            assertFalse(fixture.focused)
            assertTrue(scene.descriptions().isEmpty(), "exit drawings must not retain old accessible actions")
            scene.click(fixture.center)
            assertEquals(1, fixture.backgroundClicks)
            assertTrue(fixture.clicks.isEmpty())
            val keys = fixture.keyEvents
            scene.pressKey()
            assertEquals(keys, fixture.keyEvents)

            // A phase/content change while hidden must not mutate the old picture
            // or allocate a new live record. The new tree remains mounted once.
            val allocations = fixture.graphics.created
            fixture.content = Content.Blue
            val hiddenUpdate = assertNotNull(scene.frame(fixture, 0, fixture.center))
            assertSameColor(snapshot, hiddenUpdate)
            assertEquals(allocations, fixture.graphics.created)
            scene.settle(fixture)
            assertTrue(fixture.graphics.active.isEmpty())
            assertSameColor(Color.Black, assertNotNull(scene.frame(fixture, sample = fixture.center)))
            fixture.visible = true
            scene.settle(fixture)
            assertSameColor(Color.Blue, assertNotNull(scene.frame(fixture, sample = fixture.center)))
            assertEquals(1, fixture.mounts[Content.Blue], "showing an already composed content tree must not recreate it")
        } finally {
            scene.close()
        }
        fixture.assertResourcesReleased()
    }

    @Test
    fun returningDuringExitReusesTheFrozenLayersAndContinuesItsGeometry() {
        val fixture = Fixture()
        val scene = scene(fixture)
        try {
            scene.settle(fixture)
            fixture.content = Content.Green
            fixture.width = 400
            scene.frame(fixture)
            scene.frame(fixture, 65)
            fixture.visible = false
            scene.frame(fixture, 0)
            scene.frame(fixture)
            scene.frame(fixture, 45)
            val exiting = assertNotNull(scene.frame(fixture, 0, fixture.center))
            val allocations = fixture.graphics.created
            fixture.visible = true
            val restored = assertNotNull(scene.frame(fixture, 0, fixture.center))
            assertSameColor(exiting, restored)
            assertEquals(allocations, fixture.graphics.created, "an interrupted exit must reuse its retained live record")
            scene.settle(fixture)
            assertSameColor(Color.Green, assertNotNull(scene.frame(fixture, sample = fixture.center)))
            assertEquals(Rect(40f, 35f, 440f, 155f), fixture.liveRect())
            assertEquals(1, fixture.mounts[Content.Green])
        } finally {
            scene.close()
        }
        fixture.assertResourcesReleased()
    }

    @Test
    fun rejectedPlacementNeverAcquiresAndWorkspaceReconcileKeepsNewlyPlacedRecords() {
        val fixture = Fixture().apply { placed = false }
        val scene = scene(fixture)
        try {
            scene.settle(fixture)
            assertEquals(0, fixture.graphics.created, "unplaced compositions must not allocate visual records")
            fixture.placed = true
            scene.settle(fixture)
            val activeLayers = fixture.graphics.active.size
            assertTrue(activeLayers > 0)
            fixture.workspace = WorkspaceId(2)
            fixture.content = Content.Green
            scene.frame(fixture)
            scene.settle(fixture)
            assertSameColor(Color.Green, assertNotNull(scene.frame(fixture, sample = fixture.center)))
            assertEquals(activeLayers, fixture.graphics.active.size)
            assertEquals(1, fixture.mounts[Content.Green])
            fixture.placed = false
            scene.frame(fixture)
            scene.settle(fixture)
            assertTrue(fixture.graphics.active.isEmpty(), "a layout rejection must exit the last actual placement")
        } finally {
            scene.close()
        }
        fixture.assertResourcesReleased()
    }

    @Test
    fun exitSnapshotKeepsItsRootPositionWhenTheViewportOriginChanges() {
        val fixture = Fixture().apply { y = 80 }
        val scene = scene(fixture)
        try {
            scene.settle(fixture)
            fixture.visible = false
            scene.frame(fixture, 0)
            val originalPoint = Offset(140f, 100f)
            val original = assertNotNull(scene.frame(fixture, 16, originalPoint))
            assertTrue(original.red > 0f)

            // Restoring shell chrome changes the current viewport, not the
            // frozen snapshot's position in the output.
            fixture.viewportX = 8
            fixture.viewportY = 52
            val repositioned = assertNotNull(scene.frame(fixture, 0, originalPoint))
            assertSameColor(original, repositioned)
            val belowOriginal = assertNotNull(scene.frame(fixture, 0, Offset(140f, 230f)))
            assertSameColor(Color.Black, belowOriginal)
            scene.settle(fixture)
            assertTrue(fixture.graphics.active.isEmpty())
        } finally {
            scene.close()
        }
        fixture.assertResourcesReleased()
    }

    @Test
    fun disposalDuringInterruptedTransitionsReleasesEveryAllocationOnce() {
        val fixture = Fixture()
        val scene = scene(fixture)
        try {
            scene.settle(fixture)
            for (content in listOf(Content.Green, Content.Blue, Content.Red, Content.Green)) {
                fixture.content = content
                fixture.width += 20
                scene.frame(fixture)
                scene.frame(fixture, 35)
            }
            fixture.visible = false
            scene.frame(fixture)
            scene.frame(fixture, 25)
            fixture.visible = true
            scene.frame(fixture)
            fixture.workspace = WorkspaceId(2)
            scene.frame(fixture)
            fixture.content = Content.Blue
            scene.frame(fixture)
            fixture.mounted = false
            scene.frame(fixture)
            assertEquals(0, fixture.liveContents)
            assertTrue(scene.descriptions().isEmpty())
        } finally {
            scene.close()
        }
        fixture.assertResourcesReleased()
    }
}
