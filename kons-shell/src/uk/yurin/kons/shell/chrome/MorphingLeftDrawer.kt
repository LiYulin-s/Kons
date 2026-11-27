package uk.yurin.kons.shell.chrome

import androidx.compose.animation.animateColor
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import kotlin.math.roundToInt
import uk.yurin.kons.shell.interaction.onPressDragOrClick
import uk.yurin.kons.shell.interaction.shellInputGate
import uk.yurin.kons.shell.ui.shellFocusTrap

/** One resident surface, with full-size content clipped rather than scaled during the morph. */
@Composable
internal fun MorphingLeftDrawer(
    open: Boolean,
    panelWidth: Dp,
    reduceTransparency: Boolean,
    openLabel: String,
    closeLabel: String,
    onOpen: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    preservePointerInput: Boolean = false,
    content: @Composable (interactive: Boolean) -> Unit,
) {
    val density = LocalDensity.current
    val colors = MaterialTheme.colorScheme
    val expandedShape = MaterialTheme.shapes.extraLarge
    val spatialSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    val effectsSpec = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val colorSpec = MaterialTheme.motionScheme.defaultEffectsSpec<Color>()
    val transition = updateTransition(open, label = "sideDrawerTransition")
    val spatialProgress by transition.animateFloat(
        transitionSpec = { spatialSpec },
        label = "sideDrawerGeometry",
    ) { if (it) 1f else 0f }
    val containerColor by transition.animateColor(
        transitionSpec = { colorSpec },
        label = "sideDrawerContainer",
    ) {
        if (it) colors.surfaceContainerLow.copy(alpha = if (reduceTransparency) 1f else 0.94f)
        else colors.primary
    }
    val contentAlpha by transition.animateFloat(
        transitionSpec = { effectsSpec },
        label = "sideDrawerContent",
    ) { if (it) 1f else 0f }
    val scrimAlpha by transition.animateFloat(
        transitionSpec = { effectsSpec },
        label = "sideDrawerScrim",
    ) { if (it) 0.32f else 0f }
    val scrimInteraction = remember { MutableInteractionSource() }
    var edgeDrag by remember { mutableFloatStateOf(0f) }
    var gripDrag by remember { mutableFloatStateOf(0f) }
    val dragThreshold = with(density) { 32.dp.toPx() }

    BoxWithConstraints(modifier.fillMaxSize().clipToBounds()) {
        val outputWidth = constraints.maxWidth
        val outputHeight = constraints.maxHeight
        val margin = with(density) { 12.dp.roundToPx() }
        val expandedWidth = minOf(
            with(density) { panelWidth.roundToPx() }.coerceAtLeast(0),
            (outputWidth - margin * 2).coerceAtLeast(0),
        )
        val expandedHeight = (outputHeight - margin * 2).coerceAtLeast(0)
        val compactWidth = with(density) { 5.dp.roundToPx() }.coerceAtMost(outputWidth)
        val compactHeight = with(density) { 64.dp.roundToPx() }.coerceAtMost(outputHeight)
        // Retain the spring's value and velocity. Its undershoot must not unplace the
        // resident pill (and its in-flight pointer path); other overshoot stays on-screen.
        val geometryProgress = spatialProgress.coerceAtLeast(0f)
        val surfaceWidth = lerp(compactWidth.toFloat(), expandedWidth.toFloat(), geometryProgress)
            .coerceIn(0f, outputWidth.toFloat()).roundToInt()
        val surfaceHeight = lerp(compactHeight.toFloat(), expandedHeight.toFloat(), geometryProgress)
            .coerceIn(0f, outputHeight.toFloat()).roundToInt()
        val surfaceX = lerp(0f, margin.toFloat(), geometryProgress)
            .roundToInt().coerceIn(0, outputWidth - surfaceWidth)
        val surfaceY = lerp((outputHeight - compactHeight) / 2f, margin.toFloat(), geometryProgress)
            .roundToInt().coerceIn(0, outputHeight - surfaceHeight)
        val interactive = open && spatialProgress >= 0.25f && expandedWidth > 0 && expandedHeight > 0
        val shape = morphingDrawerShape(
            expandedShape,
            geometryProgress,
            Size(surfaceWidth.toFloat(), surfaceHeight.toFloat()),
            density,
        )

        if (open || scrimAlpha > 0f) {
            val scrimInput = if (open && !preservePointerInput) {
                Modifier.clickable(
                    interactionSource = scrimInteraction,
                    indication = null,
                    onClickLabel = closeLabel,
                    onClick = onClose,
                )
            } else {
                Modifier
            }
            Box(
                Modifier.fillMaxSize()
                    .background(colors.scrim.copy(alpha = scrimAlpha.coerceIn(0f, 0.32f)))
                    .then(scrimInput),
            )
        }

        Layout(
            modifier = Modifier.fillMaxSize(),
            content = {
                Surface(
                    shape = shape,
                    color = containerColor,
                    contentColor = colors.onSurface,
                    modifier = Modifier
                        .testTag("left-drawer-surface")
                        .shellFocusTrap(enabled = interactive),
                ) {
                    Box(Modifier.fillMaxSize().shellInputGate(interactive, preservePointerInput)) {
                        Layout(
                            modifier = Modifier.fillMaxSize().graphicsLayer {
                                alpha = contentAlpha.coerceIn(0f, 1f)
                            },
                            content = {
                                Box(Modifier.fillMaxSize().padding(end = 12.dp)) {
                                    content(interactive)
                                }
                            },
                        ) { measurables, currentConstraints ->
                            val child = if (expandedWidth > 0 && expandedHeight > 0) {
                                measurables.single().measure(Constraints.fixed(expandedWidth, expandedHeight))
                            } else {
                                null
                            }
                            layout(currentConstraints.maxWidth, currentConstraints.maxHeight) {
                                child?.place(x = 0, y = 0)
                            }
                        }
                        Box(
                            Modifier
                                .align(Alignment.CenterEnd)
                                .width(12.dp)
                                .fillMaxHeight()
                                .graphicsLayer { alpha = contentAlpha.coerceIn(0f, 1f) }
                                .onPressDragOrClick(
                                    enabled = interactive,
                                    onClickLabel = closeLabel,
                                    focusable = false,
                                    onDragStart = { gripDrag = 0f },
                                    onDrag = { _, delta ->
                                        gripDrag -= delta.x
                                        if (open && gripDrag > dragThreshold) {
                                            gripDrag = 0f
                                            onClose()
                                        }
                                    },
                                    onDragEnd = { gripDrag = 0f },
                                    onDragCancel = { gripDrag = 0f },
                                    onClick = onClose,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                Modifier.size(width = 4.dp, height = 32.dp)
                                    .background(colors.onSurfaceVariant.copy(alpha = 0.4f), CircleShape),
                            )
                        }
                    }
                }
            },
        ) { measurables, _ ->
            val surface = measurables.single().measure(Constraints.fixed(surfaceWidth, surfaceHeight))
            layout(outputWidth, outputHeight) {
                if (surfaceWidth > 0 && surfaceHeight > 0) surface.place(surfaceX, surfaceY)
            }
        }

        if (!open && !transition.isRunning) {
            Box(
                Modifier
                    .align(Alignment.CenterStart)
                    .width(12.dp)
                    .fillMaxHeight()
                    .onPressDragOrClick(
                        onClickLabel = openLabel,
                        onDragStart = { edgeDrag = 0f },
                        onDrag = { _, delta ->
                            edgeDrag += delta.x
                            if (edgeDrag > dragThreshold) {
                                edgeDrag = 0f
                                onOpen()
                            }
                        },
                        onDragEnd = { edgeDrag = 0f },
                        onDragCancel = { edgeDrag = 0f },
                        onClick = onOpen,
                    ),
            )
        }
    }
}

private fun morphingDrawerShape(
    expandedShape: CornerBasedShape,
    progress: Float,
    size: Size,
    density: Density,
): RoundedCornerShape {
    val compactCorner = with(density) { 4.dp.toPx() }
    return RoundedCornerShape(
        topStart = lerp(compactCorner, expandedShape.topStart.toPx(size, density), progress).coerceAtLeast(0f),
        topEnd = lerp(compactCorner, expandedShape.topEnd.toPx(size, density), progress).coerceAtLeast(0f),
        bottomEnd = lerp(compactCorner, expandedShape.bottomEnd.toPx(size, density), progress).coerceAtLeast(0f),
        bottomStart = lerp(compactCorner, expandedShape.bottomStart.toPx(size, density), progress).coerceAtLeast(0f),
    )
}
