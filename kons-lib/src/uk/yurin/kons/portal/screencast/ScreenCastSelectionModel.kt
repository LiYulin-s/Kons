package uk.yurin.kons.portal.screencast

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Image
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import uk.yurin.kons.capture.CaptureCursorMode
import uk.yurin.kons.capture.CaptureInventory
import uk.yurin.kons.capture.CaptureSelection
import uk.yurin.kons.capture.CaptureService
import uk.yurin.kons.capture.CaptureSource
import uk.yurin.kons.capture.CaptureSourceSnapshot
import uk.yurin.kons.capture.CaptureTarget
import uk.yurin.kons.capture.CaptureUnavailableException

/**
 * Compositor-owner selection and real, surface-specific previews. There is no implicit selection
 * or consent: [selection] revalidates the current inventory at the explicit confirmation action.
 * A single sampler requests at most two frames per second and retains at most two GPU targets.
 */
class ScreenCastSelectionModel(
    scope: CoroutineScope,
    private val capture: CaptureService,
    private val types: UInt,
    val multiple: Boolean,
) : AutoCloseable {
    private val owner = Thread.currentThread()
    private val modelJob = SupervisorJob(requireNotNull(scope.coroutineContext[Job]) { "ScreenCast selection requires an owned scope Job" })
    private val modelScope = CoroutineScope(scope.coroutineContext + modelJob)
    private val mutableState = MutableStateFlow(ScreenCastSelectionState())
    val state: StateFlow<ScreenCastSelectionState> = mutableState.asStateFlow()
    private val targets = LinkedHashMap<CaptureSource, CaptureTarget>()
    private val previewErrors = LinkedHashMap<CaptureSource, String>()
    private var inventory: CaptureInventory? = null
    private var selectionError: String? = null
    private var nextPreview = 0
    private var closed = false

    init {
        check(modelJob.isActive) { "ScreenCast selection scope is not active" }
        reconcile(capture.inventory.value)
        modelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                capture.inventory.collect { reconcile(it) }
            } finally {
                close()
            }
        }
        modelScope.launch {
            while (isActive) {
                assertOwner()
                reconcile(capture.inventory.value)
                val choices = mutableState.value.choices
                if (choices.isNotEmpty()) {
                    val choice = choices[nextPreview.mod(choices.size)]
                    nextPreview = (nextPreview + 1).mod(choices.size)
                    sample(choice.snapshot)
                }
                delay(PREVIEW_INTERVAL_MILLIS)
            }
        }
    }

    fun toggle(source: CaptureSource) {
        assertOwner()
        if (closed || !modelJob.isActive) return
        reconcile(capture.inventory.value)
        val current = mutableState.value
        if (current.choices.none { it.snapshot.source == source }) return
        selectionError = null
        publish(current.choices, screenCastToggledSelection(current.selected, source, multiple))
    }

    /** Empty means invalid, closed, or not explicitly selected; it must never become a success. */
    fun selection(): List<CaptureSource> {
        assertOwner()
        if (closed || !modelJob.isActive) return emptyList()
        reconcile(capture.inventory.value)
        val current = mutableState.value
        return screenCastValidatedSelection(current.choices.map { it.snapshot }, current.selected, types, multiple)
    }

    override fun close() {
        assertOwner()
        if (closed) return
        closed = true
        modelJob.cancel()
        for (target in targets.values) target.close()
        targets.clear()
        previewErrors.clear()
        inventory = null
        selectionError = null
        // Compose owns the immutable thumbnail copies; dropping them releases them once any
        // retained display-list/composition reference is gone. Never close a bitmap still drawn.
        mutableState.value = ScreenCastSelectionState()
    }

    private fun reconcile(next: CaptureInventory) {
        assertOwner()
        if (closed || inventory === next) return
        inventory = next
        val snapshots = screenCastAvailableSources(next, types)
        val current = mutableState.value
        val selected = screenCastRetainedSelection(current.choices.map { it.snapshot }, current.selected, snapshots)
        if (selected.size != current.selected.size) selectionError = "所选来源已关闭或不再可用，请重新选择。"
        val available = snapshots.associateBy { requireNotNull(it.source) }
        val iterator = targets.iterator()
        while (iterator.hasNext()) {
            val (source, target) = iterator.next()
            val snapshot = available[source]
            if (snapshot == null || target.state.value.source?.sourceGeneration != snapshot.sourceGeneration) {
                iterator.remove()
                target.close()
            }
        }
        val previous = current.choices.associateBy { it.snapshot.source }
        previewErrors.keys.removeAll { source ->
            available[source] == null || previous[source]?.snapshot?.sourceGeneration != available[source]?.sourceGeneration
        }
        val choices = snapshots.map { snapshot ->
            val old = previous[snapshot.source]?.takeIf {
                it.snapshot.sourceGeneration == snapshot.sourceGeneration && it.snapshot.sizeGeneration == snapshot.sizeGeneration
            }
            ScreenCastSourceChoice(snapshot, old?.preview)
        }
        publish(choices, selected)
    }

    private fun publish(choices: List<ScreenCastSourceChoice>, selected: Set<CaptureSource>) {
        val error = when {
            !screenCastTypesSupported(types) -> "请求的共享来源类型不受支持。"
            choices.isEmpty() -> "没有可共享的显示器或窗口。"
            selectionError != null -> selectionError
            else -> previewErrors.values.firstOrNull()
        }
        mutableState.value = ScreenCastSelectionState(
            choices = choices,
            selected = selected,
            error = error,
            canConfirm = !closed && selected.isNotEmpty() && (multiple || selected.size == 1) &&
                selected.all { source -> choices.any { it.snapshot.source == source } },
        )
    }

    private fun target(snapshot: CaptureSourceSnapshot): CaptureTarget {
        val source = requireNotNull(snapshot.source)
        val existing = targets.remove(source)
        if (existing != null && !existing.state.value.closed) {
            targets[source] = existing
            return existing
        }
        existing?.close()
        if (targets.size == MAX_PREVIEW_TARGETS) {
            val oldest = targets.entries.iterator()
            val retired = oldest.next().value
            oldest.remove()
            retired.close()
        }
        return capture.createTarget(modelScope, CaptureSelection.Source(source), CaptureCursorMode.Hidden).also { targets[source] = it }
    }

    private suspend fun sample(snapshot: CaptureSourceSnapshot) {
        val source = requireNotNull(snapshot.source)
        try {
            val frame = withTimeoutOrNull(PREVIEW_TIMEOUT_MILLIS) { target(snapshot).capture() }
                ?: throw CaptureUnavailableException("等待预览画面超时")
            reconcile(capture.inventory.value)
            if (closed || !modelJob.isActive) return
            val current = mutableState.value
            val index = current.choices.indexOfFirst {
                it.snapshot.source == source && it.snapshot.sourceGeneration == frame.sourceGeneration &&
                    it.snapshot.sizeGeneration == frame.sizeGeneration
            }
            if (index < 0) return
            val preview = frame.snapshotImage()?.use(::screenCastPreview)
                ?: throw CaptureUnavailableException("来源画面已变化，正在重新获取预览")
            val choices = current.choices.toMutableList()
            choices[index] = choices[index].copy(preview = preview)
            previewErrors.remove(source)
            publish(choices, current.selected)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            if (closed || !modelJob.isActive) return
            reconcile(capture.inventory.value)
            val current = mutableState.value
            if (current.choices.none { it.snapshot.source == source && it.snapshot.sourceGeneration == snapshot.sourceGeneration }) return
            val title = snapshot.title.ifBlank { if (source is CaptureSource.Monitor) "显示器" else "窗口" }
            val reason = failure.message?.takeIf { it.isNotBlank() } ?: "无法读取画面"
            previewErrors[source] = "$title 的预览不可用：$reason"
            publish(current.choices, current.selected)
        }
    }

    private fun assertOwner() {
        check(Thread.currentThread() === owner) { "ScreenCast selection accessed outside its compositor owner thread" }
    }

    private companion object {
        const val PREVIEW_INTERVAL_MILLIS = 500L
        const val PREVIEW_TIMEOUT_MILLIS = 1_500L
        const val MAX_PREVIEW_TARGETS = 2
    }
}

internal fun screenCastTypesSupported(types: UInt): Boolean = types != 0u && (types and 3u) == types

internal fun screenCastAvailableSources(inventory: CaptureInventory, types: UInt): List<CaptureSourceSnapshot> {
    if (!screenCastTypesSupported(types)) return emptyList()
    return inventory.sources.filter { screenCastSourceAllowed(it, types) }.distinctBy { it.source }
}

internal fun screenCastRetainedSelection(
    previous: List<CaptureSourceSnapshot>,
    selected: Set<CaptureSource>,
    current: List<CaptureSourceSnapshot>,
): Set<CaptureSource> {
    val generations = previous.associate { it.source to it.sourceGeneration }
    return current.mapNotNullTo(LinkedHashSet()) { snapshot ->
        snapshot.source?.takeIf { it in selected && generations[it] == snapshot.sourceGeneration }
    }
}

internal fun screenCastToggledSelection(selected: Set<CaptureSource>, source: CaptureSource, multiple: Boolean): Set<CaptureSource> =
    when {
        source in selected -> selected - source
        multiple -> selected + source
        else -> setOf(source)
    }

internal fun screenCastValidatedSelection(
    snapshots: List<CaptureSourceSnapshot>,
    selected: Set<CaptureSource>,
    types: UInt,
    multiple: Boolean,
): List<CaptureSource> {
    if (!screenCastTypesSupported(types) || selected.isEmpty() || !multiple && selected.size != 1) return emptyList()
    val result = ArrayList<CaptureSource>(selected.size)
    for (snapshot in snapshots) {
        val source = snapshot.source ?: continue
        if (source in selected && source !in result && screenCastSourceAllowed(snapshot, types)) result.add(source)
    }
    return result.takeIf { it.size == selected.size } ?: emptyList()
}

private fun screenCastSourceAllowed(snapshot: CaptureSourceSnapshot, types: UInt): Boolean =
    snapshot.logicalBounds.width > 0 && snapshot.logicalBounds.height > 0 && when (snapshot.source) {
        is CaptureSource.Monitor -> (types and 1u) != 0u
        is CaptureSource.Window -> (types and 2u) != 0u
        null -> false
    }

/** Downsample once on the owner; no native image or full-size CPU frame is retained by the UI. */
internal fun screenCastPreview(image: Image): ImageBitmap {
    val scale = minOf(1f, 320f / image.width, 180f / image.height)
    val width = (image.width * scale).roundToInt().coerceAtLeast(1)
    val height = (image.height * scale).roundToInt().coerceAtLeast(1)
    val preview = ImageBitmap(width, height)
    try {
        Canvas(preview.asSkiaBitmap()).use { canvas ->
            canvas.drawImageRect(
                image, Rect.makeWH(image.width.toFloat(), image.height.toFloat()),
                Rect.makeWH(width.toFloat(), height.toFloat()), SamplingMode.LINEAR, null, false,
            )
        }
        return preview
    } catch (failure: Throwable) {
        preview.asSkiaBitmap().close()
        throw failure
    }
}
