package uk.yurin.kons.shell.presentation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.draw
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.jetbrains.skia.Picture
import org.jetbrains.skia.PictureRecorder
import uk.yurin.kons.shell.workspace.SlotId
import uk.yurin.kons.shell.workspace.WorkspaceId

private const val SlotEnterDurationMillis = 220
private const val SlotExitDurationMillis = 180
private const val SlotReplacementDurationMillis = 180
private const val SlotInitialScale = 0.90f
private val SlotEnterTranslation = 8.dp
private val WorkspaceSwitchSlideOffset = 48.dp

private val SnapshotDensity = Density(1f)
// Match RenderNode's non-clipping recording bounds, including frame shadows.
private const val SnapshotMin = -(1 shl 30).toFloat()
private const val SnapshotMax = ((1 shl 30) - 1).toFloat()

internal class ShellSlotVisualRecord(
    val id: SlotId,
    val workspaceId: WorkspaceId,
    val layer: GraphicsLayer,
    var contentLayer: GraphicsLayer,
) {
    var bounds: IntRect by mutableStateOf(IntRect.Zero)
    var drawn = false
    var exiting: Boolean by mutableStateOf(false)
    var released = false
    var visibility by mutableStateOf(Animatable(0f))
    var visibilityJob: Job? = null

    var morphFromWidth = 0f
    var morphFromHeight = 0f
    var morph by mutableStateOf(Animatable(1f))
    var morphJob: Job? = null

    var hasContentKey = false
    var contentKey: Any? = null
    var contentDrawn = false
    val outgoing = ArrayList<RetainedSlotLayer>()
    var replacement by mutableStateOf(Animatable(1f))
    var replacementJob: Job? = null

    // A departure freezes the last *drawn* mixture and geometry, not an animation's
    // next value or a layout target that has not reached the display yet.
    var drawnBounds = IntRect.Zero
    var drawnWidth = 0f
    var drawnHeight = 0f
    var drawnVisibility = 0f
    var drawnReplacement = 1f
    var exitVisibility = 0f
    var exitPicture: Picture? = null
    var enterDirection = 0
    var exitDirection = 0

    fun width(): Float = morphFromWidth + (bounds.width - morphFromWidth) * morph.value
    fun height(): Float = morphFromHeight + (bounds.height - morphFromHeight) * morph.value
}

internal class RetainedSlotLayer(
    val layer: GraphicsLayer,
    val picture: Picture,
    var weight: Float,
)

/** Owns display lists, never content trees. All live geometry belongs to Compose. */
@Stable
internal class SlotAppearanceController(
    private val graphicsContext: GraphicsContext,
    private val scope: CoroutineScope,
) {
    val records = mutableStateMapOf<SlotId, ShellSlotVisualRecord>()
    var viewportCoordinates: LayoutCoordinates? = null
    var pendingEnterDirection: Int = 0
    private val snapshotDrawScope = CanvasDrawScope()

    fun acquire(id: SlotId, workspaceId: WorkspaceId): ShellSlotVisualRecord {
        val existing = records[id]
        if (existing != null && !existing.released && existing.workspaceId == workspaceId) {
            if (existing.exiting) {
                existing.visibilityJob?.cancel()
                existing.exiting = false
                existing.exitDirection = 0
                enter(existing, existing.exitVisibility)
                animateMorph(existing)
                animateReplacement(existing)
            }
            return existing
        }
        if (existing != null) removeAndRelease(existing)
        val created = ShellSlotVisualRecord(
            id = id,
            workspaceId = workspaceId,
            layer = graphicsContext.createGraphicsLayer(),
            contentLayer = graphicsContext.createGraphicsLayer(),
        ).apply {
            enterDirection = pendingEnterDirection
        }
        records[id] = created
        enter(created, 0f)
        return created
    }

    /** Called with the committed placement set, including rejected/empty layouts. */
    fun reconcile(
        activeWorkspaceId: WorkspaceId,
        visibleSlotIds: Set<SlotId>,
        switchDirection: Int = 0,
    ) {
        for (record in records.values.toList()) {
            if (record.workspaceId != activeWorkspaceId) {
                if (switchDirection != 0 && !record.exiting && record.drawn && record.drawnWidth > 0f && record.drawnHeight > 0f) {
                    record.exitDirection = switchDirection
                    exit(record)
                } else if (switchDirection == 0 || !record.exiting) {
                    removeAndRelease(record)
                }
            } else if (record.id !in visibleSlotIds && !record.exiting) {
                if (!record.drawn || record.drawnWidth <= 0f || record.drawnHeight <= 0f) {
                    removeAndRelease(record)
                } else {
                    record.exitDirection = 0
                    exit(record)
                }
            }
        }
    }

    fun updateBounds(record: ShellSlotVisualRecord, next: IntRect) {
        if (record.released || record.exiting || record.bounds == next) return
        val previous = record.bounds
        val width = record.width()
        val height = record.height()
        record.bounds = next
        if (!record.drawn || previous.width <= 0 || previous.height <= 0) {
            record.morphFromWidth = next.width.toFloat()
            record.morphFromHeight = next.height.toFloat()
        } else if (previous.width != next.width || previous.height != next.height) {
            // Placement already owns translation. Only morph size, anchored at the
            // animated top-left, so a simultaneous move never applies its delta twice.
            record.morphJob?.cancel()
            record.morphFromWidth = width
            record.morphFromHeight = height
            record.morph = Animatable(0f)
            animateMorph(record)
        }
    }

    fun updateContent(record: ShellSlotVisualRecord, key: Any) {
        if (record.hasContentKey && record.contentKey == key) return
        record.hasContentKey = true
        record.contentKey = key
        if (!record.contentDrawn) return

        record.replacementJob?.cancel()
        val progress = record.drawnReplacement
        val iterator = record.outgoing.iterator()
        while (iterator.hasNext()) {
            val outgoing = iterator.next()
            outgoing.weight *= 1f - progress
            if (outgoing.weight <= 0f) {
                releaseRetained(outgoing)
                iterator.remove()
            }
        }
        if (progress > 0f) {
            record.outgoing += RetainedSlotLayer(record.contentLayer, freeze(record.contentLayer), progress)
        } else {
            graphicsContext.releaseGraphicsLayer(record.contentLayer)
        }
        record.contentLayer = graphicsContext.createGraphicsLayer()
        record.contentDrawn = false
        record.replacement = Animatable(0f)
        record.drawnReplacement = 0f
        animateReplacement(record)
    }

    /**
     * GraphicsLayer records mutable RenderNode drawables, including nested layers.
     * finishRecordingAsPicture snapshots those drawables recursively. Re-record the
     * retained layer with only that immutable picture so it drops the live subtree
     * dependencies; its alpha/geometry can still animate without copying pixels.
     */
    private fun freeze(layer: GraphicsLayer): Picture {
        val size = layer.size
        val alpha = layer.alpha
        val picture = try {
            layer.alpha = 1f
            PictureRecorder().use { recorder ->
                val canvas = recorder.beginRecording(SnapshotMin, SnapshotMin, SnapshotMax, SnapshotMax)
                snapshotDrawScope.draw(
                    density = SnapshotDensity,
                    layoutDirection = LayoutDirection.Ltr,
                    canvas = canvas.asComposeCanvas(),
                    size = Size(size.width.toFloat(), size.height.toFloat()),
                    graphicsLayer = null,
                ) {
                    drawLayer(layer)
                }
                recorder.finishRecordingAsPicture()
            }
        } finally {
            layer.alpha = alpha
        }
        try {
            layer.record(SnapshotDensity, LayoutDirection.Ltr, size) {
                drawContext.canvas.skiaCanvas.drawPicture(picture)
            }
        } catch (failure: Throwable) {
            picture.close()
            throw failure
        }
        return picture
    }

    private fun enter(record: ShellSlotVisualRecord, from: Float) {
        record.visibilityJob?.cancel()
        record.visibility = Animatable(from.coerceIn(0f, 1f))
        record.visibilityJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            record.visibility.animateTo(1f, tween(SlotEnterDurationMillis))
        }
    }

    private fun animateMorph(record: ShellSlotVisualRecord) {
        record.morphJob?.cancel()
        if (record.morph.value >= 1f) return
        record.morphJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            record.morph.animateTo(1f, tween(SlotEnterDurationMillis))
        }
    }

    private fun animateReplacement(record: ShellSlotVisualRecord) {
        record.replacementJob?.cancel()
        if (record.outgoing.isEmpty()) return
        record.replacementJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            record.replacement.animateTo(1f, tween(SlotReplacementDurationMillis))
            if (!record.released && !record.exiting) releaseOutgoing(record)
        }
    }

    private fun exit(record: ShellSlotVisualRecord) {
        record.visibilityJob?.cancel()
        record.morphJob?.cancel()
        record.morphJob = null
        record.replacementJob?.cancel()
        record.replacementJob = null
        // Freeze before the hidden tree can reuse a child layer or update its
        // focus decoration. Merely stopping record.layer.record is not a snapshot.
        if (record.exitPicture == null) record.exitPicture = freeze(record.layer)
        record.bounds = record.drawnBounds
        record.morphFromWidth = record.drawnWidth
        record.morphFromHeight = record.drawnHeight
        record.morph = Animatable(0f)
        record.replacement = Animatable(record.drawnReplacement)
        record.exiting = true
        record.exitVisibility = record.drawnVisibility
        record.visibility = Animatable(record.drawnVisibility)
        record.visibilityJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            record.visibility.animateTo(0f, tween(SlotExitDurationMillis))
            if (records[record.id] === record && record.exiting) removeAndRelease(record)
        }
    }

    private fun releaseRetained(retained: RetainedSlotLayer) {
        graphicsContext.releaseGraphicsLayer(retained.layer)
        retained.picture.close()
    }

    private fun releaseOutgoing(record: ShellSlotVisualRecord) {
        for (outgoing in record.outgoing) releaseRetained(outgoing)
        record.outgoing.clear()
    }

    private fun removeAndRelease(record: ShellSlotVisualRecord) {
        records.remove(record.id, record)
        releaseRecord(record)
    }

    private fun releaseRecord(record: ShellSlotVisualRecord) {
        if (record.released) return
        record.released = true
        record.visibilityJob?.cancel()
        record.visibilityJob = null
        record.morphJob?.cancel()
        record.morphJob = null
        record.replacementJob?.cancel()
        record.replacementJob = null
        // Drop the enclosing display list first, then its retained dependencies.
        graphicsContext.releaseGraphicsLayer(record.layer)
        graphicsContext.releaseGraphicsLayer(record.contentLayer)
        releaseOutgoing(record)
        record.exitPicture?.close()
        record.exitPicture = null
    }

    fun releaseAll() {
        val all = records.values.toList()
        records.clear()
        all.forEach(::releaseRecord)
    }
}

@Composable
internal fun rememberSlotAppearanceController(): SlotAppearanceController {
    val graphicsContext = LocalGraphicsContext.current
    val scope = rememberCoroutineScope()
    val controller = remember(graphicsContext, scope) {
        SlotAppearanceController(graphicsContext, scope)
    }
    DisposableEffect(controller) {
        onDispose { controller.releaseAll() }
    }
    return controller
}

/** Bounds are sampled outside the live transform; descendants remain inside it. */
internal fun Modifier.slotAppearance(
    controller: SlotAppearanceController,
    id: SlotId,
    workspaceId: WorkspaceId,
    visible: Boolean,
): Modifier {
    fun updateBounds(coordinates: LayoutCoordinates, placed: Boolean) {
        if (!visible || !coordinates.isAttached) return
        val size = coordinates.size
        if (size.width <= 0 || size.height <= 0) return
        val record = if (placed) controller.acquire(id, workspaceId) else {
            controller.records[id]?.takeIf { it.workspaceId == workspaceId && !it.released && !it.exiting }
                ?: return
        }
        val topLeft = coordinates.localToRoot(Offset.Zero)
        val left = topLeft.x.roundToInt()
        val top = topLeft.y.roundToInt()
        controller.updateBounds(record, IntRect(left, top, left + size.width, top + size.height))
    }
    return this
        .onPlaced { updateBounds(it, placed = true) }
        .onGloballyPositioned { updateBounds(it, placed = false) }
        .graphicsLayer {
            val record = controller.records[id]
            if (!visible || record == null || record.released || record.exiting || record.workspaceId != workspaceId) {
                alpha = 0f
            } else {
                val progress = record.visibility.value
                val scale = SlotInitialScale + (1f - SlotInitialScale) * progress
                val width = record.width()
                val height = record.height()
                transformOrigin = TransformOrigin(0f, 0f)
                scaleX = if (size.width > 0f) width / size.width * scale else 1f
                scaleY = if (size.height > 0f) height / size.height * scale else 1f
                val slideX = record.enterDirection * (1f - progress) * WorkspaceSwitchSlideOffset.toPx()
                translationX = width * (1f - scale) / 2f + slideX
                translationY = height * (1f - scale) / 2f + (1f - progress) * SlotEnterTranslation.toPx()
                alpha = progress
                if (record.drawn) {
                    // Layer properties can animate without re-recording drawContent.
                    record.drawnBounds = record.bounds
                    record.drawnWidth = width
                    record.drawnHeight = height
                    record.drawnVisibility = progress
                }
            }
        }
        .drawWithContent {
            if (!visible) return@drawWithContent
            val record = controller.records[id]?.takeIf {
                it.workspaceId == workspaceId && !it.released && !it.exiting
            } ?: return@drawWithContent
            val width = size.width.roundToInt()
            val height = size.height.roundToInt()
            if (width <= 0 || height <= 0) return@drawWithContent
            record.layer.alpha = 1f
            record.layer.record(size = IntSize(width, height)) {
                this@drawWithContent.drawContent()
            }
            record.exitPicture?.close()
            record.exitPicture = null
            drawLayer(record.layer)
            record.drawn = true
            record.drawnBounds = record.bounds
            record.drawnWidth = record.width()
            record.drawnHeight = record.height()
            record.drawnVisibility = record.visibility.value
        }
}

/** Captures only keyed content. The single live frame and focus root are outside. */
internal fun Modifier.slotContentAppearance(
    controller: SlotAppearanceController,
    id: SlotId,
    workspaceId: WorkspaceId,
    contentKey: Any,
    visible: Boolean,
): Modifier = drawWithContent {
    if (!visible) return@drawWithContent
    val record = controller.records[id]?.takeIf {
        it.workspaceId == workspaceId && !it.released && !it.exiting
    } ?: return@drawWithContent
    val width = size.width.roundToInt()
    val height = size.height.roundToInt()
    if (width <= 0 || height <= 0) return@drawWithContent
    controller.updateContent(record, contentKey)
    record.contentLayer.record(size = IntSize(width, height)) {
        this@drawWithContent.drawContent()
    }
    val progress = record.replacement.value
    for (outgoing in record.outgoing) {
        drawSlotLayer(outgoing.layer, outgoing.weight * (1f - progress), width, height)
    }
    drawSlotLayer(record.contentLayer, progress, width, height)
    record.contentDrawn = true
    record.drawnReplacement = progress
}

private fun DrawScope.drawSlotLayer(layer: GraphicsLayer, alpha: Float, width: Int, height: Int) {
    if (alpha <= 0f || layer.size.width <= 0 || layer.size.height <= 0) return
    layer.alpha = alpha
    withTransform({
        scale(width.toFloat() / layer.size.width, height.toFloat() / layer.size.height, Offset.Zero)
    }) {
        drawLayer(layer)
    }
}

@Composable
internal fun SlotExitOverlay(
    controller: SlotAppearanceController,
    activeWorkspaceId: WorkspaceId,
    modifier: Modifier = Modifier,
) {
    Box(modifier.drawBehind {
        val origin = controller.viewportCoordinates?.takeIf { it.isAttached }?.localToRoot(Offset.Zero)
            ?: Offset.Zero
        for (record in controller.records.values) {
            val matchesWorkspace = record.workspaceId == activeWorkspaceId || record.exitDirection != 0
            if (!record.exiting || !record.drawn || record.released || !matchesWorkspace) continue
            val width = record.layer.size.width
            val height = record.layer.size.height
            if (width <= 0 || height <= 0) continue
            val progress = record.visibility.value
            record.exitVisibility = progress
            if (progress <= 0f) continue
            val scale = SlotInitialScale + (1f - SlotInitialScale) * progress
            val translationY = (1f - progress) * SlotEnterTranslation.toPx()
            val translationX = -record.exitDirection * (1f - progress) * WorkspaceSwitchSlideOffset.toPx()
            record.layer.alpha = progress
            withTransform({
                translate(
                    record.drawnBounds.left - origin.x + record.drawnWidth * (1f - scale) / 2f + translationX,
                    record.drawnBounds.top - origin.y + record.drawnHeight * (1f - scale) / 2f + translationY,
                )
                scale(record.drawnWidth / width * scale, record.drawnHeight / height * scale, Offset.Zero)
            }) {
                drawLayer(record.layer)
            }
        }
    })
}
