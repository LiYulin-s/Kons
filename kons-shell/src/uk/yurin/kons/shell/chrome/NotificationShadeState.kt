package uk.yurin.kons.shell.chrome

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animate
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.gestures.AnchoredDraggableDefaults
import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.gestures.DraggableAnchors
import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.TargetedFlingBehavior
import androidx.compose.foundation.gestures.anchoredDraggable
import androidx.compose.foundation.gestures.animateTo
import androidx.compose.foundation.gestures.snapTo
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import kotlin.math.abs
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal enum class ShadeStage { Closed, Notifications, Controls }

/** Navigation commands and gesture results share a position, but not a command serial. */
@Stable
internal class NotificationShadeState(initialStage: ShadeStage) {
    val draggableState = AnchoredDraggableState(initialStage)
    var requestedStage by mutableStateOf(initialStage)
        private set
    var requestSerial by mutableLongStateOf(0L)
        private set
    var isDragging by mutableStateOf(false)
        private set

    private var requestPending by mutableStateOf(false)
    private var requestPreventsInput = false
    private var gesture by mutableStateOf<ShadeDrag?>(null)
    private var notificationsAllowed = true
    private var notificationsAnchor = Float.NaN
    private var controlsAnchor = Float.NaN
    private val interactions = MutableInteractionSource()

    // Capture ownership at emission, not when a buffered interaction is collected. A Start
    // already emitted before an external close must not acquire that close's newer serial.
    val interactionSource: MutableInteractionSource = object : MutableInteractionSource {
        override val interactions = this@NotificationShadeState.interactions.interactions

        override suspend fun emit(interaction: Interaction) {
            recordInteraction(interaction)
            this@NotificationShadeState.interactions.emit(interaction)
        }

        override fun tryEmit(interaction: Interaction): Boolean {
            recordInteraction(interaction)
            return this@NotificationShadeState.interactions.tryEmit(interaction)
        }
    }

    val isVisible: Boolean by derivedStateOf {
        requestedStage != ShadeStage.Closed || isDragging || hasGestureMotion ||
            draggableState.isAnimationRunning ||
            (draggableState.offset.isFinite() && draggableState.offset > 0f)
    }

    /** Suitable for content/focus gating; release alone does not mean the fling has settled. */
    val isSettled: Boolean by derivedStateOf {
        !requestPending && !isDragging && !hasGestureMotion &&
            !draggableState.isAnimationRunning &&
            draggableState.settledValue == draggableState.targetValue &&
            atAnchor(draggableState.settledValue)
    }

    private val hasGestureMotion: Boolean
        get() = gesture?.let { it.accepted && it.serial == requestSerial } == true

    fun request(stage: ShadeStage) {
        requestPreventsInput = stage == ShadeStage.Closed || isDragging || gesture != null
        requestedStage = stage
        requestSerial++
        requestPending = true
    }

    /** Called only after navigation has checked both the drag's serial and Right ownership. */
    fun completeDrag(stage: ShadeStage) {
        requestedStage = stage
    }

    /** Called from layout; an in-flight anchored transaction owns reconciliation of its offset. */
    fun updateAnchors(
        notificationsHeightPx: Float,
        controlsHeightPx: Float,
        allowNotifications: Boolean,
    ) {
        // Subpixel anchors keep all stages distinct even for a temporarily zero-sized output.
        // The layout still clips to its real available height; this is not a minimum panel size.
        val controls = controlsHeightPx.finiteNonNegative().coerceAtLeast(0.002f)
        val notifications = notificationsHeightPx.finiteNonNegative()
            .coerceIn(controls * 0.001f, controls * 0.999f)
        if (notifications == notificationsAnchor && controls == controlsAnchor &&
            notificationsAllowed == allowNotifications
        ) return

        val activeGesture = gesture?.takeIf { it.accepted && it.serial == requestSerial }
        val logicalTarget = when {
            !draggableState.offset.isFinite() || requestPending -> requestedStage
            activeGesture?.end == DragEnd.Cancelled -> activeGesture.startStage
            activeGesture != null -> activeGesture.flingTarget
                ?: draggableState.anchors.closestAnchor(draggableState.offset)
                ?: draggableState.settledValue
            else -> requestedStage
        }
        notificationsAllowed = allowNotifications
        notificationsAnchor = notifications
        controlsAnchor = controls
        if (!allowNotifications && requestedStage == ShadeStage.Notifications) {
            requestedStage = ShadeStage.Controls
        }
        activeGesture?.flingTarget = activeGesture?.flingTarget?.let(::allowedStage)
        draggableState.updateAnchors(
            DraggableAnchors {
                ShadeStage.Closed at 0f
                if (allowNotifications) ShadeStage.Notifications at notifications
                ShadeStage.Controls at controls
            },
            newTarget = allowedStage(logicalTarget),
        )
    }

    private fun allowedStage(stage: ShadeStage): ShadeStage =
        if (stage == ShadeStage.Notifications && !notificationsAllowed) ShadeStage.Controls else stage

    private fun atAnchor(stage: ShadeStage): Boolean {
        val anchor = draggableState.anchors.positionOf(stage)
        return anchor.isFinite() && draggableState.offset == anchor
    }

    private fun recordInteraction(interaction: Interaction) {
        when (interaction) {
            is DragInteraction.Start -> {
                val accepted = !requestPending || !requestPreventsInput
                gesture = ShadeDrag(interaction, requestSerial, draggableState.settledValue, accepted)
                isDragging = accepted
                // A real drag can catch a normal opening animation. Do not launch a queued
                // command after that drag has already taken ownership of the position.
                if (accepted) requestPending = false
            }
            is DragInteraction.Stop -> gesture?.takeIf { it.start === interaction.start }?.let {
                it.end = DragEnd.Stopped
                isDragging = false
            }
            is DragInteraction.Cancel -> gesture?.takeIf { it.start === interaction.start }?.let {
                it.end = DragEnd.Cancelled
                isDragging = false
            }
        }
    }

    private fun ownsGesture(drag: ShadeDrag): Boolean =
        gesture === drag && drag.accepted && drag.serial == requestSerial && !requestPending

    private fun finishGesture(navigation: ShellNavigationState, drag: ShadeDrag, stage: ShadeStage) {
        if (!ownsGesture(drag)) return
        navigation.finishNotificationShadeDrag(stage, drag.serial)
        if (gesture === drag) gesture = null
    }

    internal fun trackFling(
        delegate: TargetedFlingBehavior,
        animationSpec: AnimationSpec<Float>,
    ): FlingBehavior = object : FlingBehavior {
        override suspend fun ScrollScope.performFling(initialVelocity: Float): Float {
            val drag = gesture ?: return initialVelocity
            // Foundation also starts a zero-velocity fling after cancellation. That fling must
            // neither fight rollback nor resurrect a gesture invalidated by an external command.
            if (!ownsGesture(drag) || drag.end != DragEnd.Stopped || drag.flingCompleted) {
                return initialVelocity
            }
            val restarting = drag.flingStarted
            drag.flingStarted = true
            val remainingVelocity = if (restarting && drag.flingTarget != null) {
                // updateAnchors restarts Foundation's transaction. Retain its already selected
                // logical destination instead of choosing again using the old pixel offset.
                val target = draggableState.anchors.positionOf(allowedStage(drag.flingTarget!!))
                if (target.isFinite()) {
                    animate(
                        initialValue = draggableState.offset,
                        targetValue = target,
                        animationSpec = animationSpec,
                    ) { value, _ -> scrollBy(value - draggableState.offset) }
                }
                0f
            } else {
                with(delegate) {
                    performFling(initialVelocity) { remaining ->
                        if (remaining != 0f || drag.flingTarget == null) {
                            drag.flingTarget = draggableState.anchors.closestAnchor(
                                draggableState.offset + remaining,
                            )
                        }
                    }
                }
            }
            drag.flingTarget = draggableState.anchors.closestAnchor(draggableState.offset)
            drag.flingCompleted = true
            return remainingVelocity
        }
    }

    private suspend fun animatePreventingInput(
        stage: ShadeStage,
        animationSpec: AnimationSpec<Float>,
    ) {
        draggableState.anchoredDrag(stage, MutatePriority.PreventUserInput) { anchors, target ->
            val destination = anchors.positionOf(target)
            if (destination.isFinite()) {
                animate(
                    initialValue = draggableState.offset.takeIf { it.isFinite() } ?: 0f,
                    targetValue = destination,
                    initialVelocity = draggableState.lastVelocity,
                    animationSpec = animationSpec,
                ) { value, velocity -> dragTo(value, velocity) }
            }
        }
    }

    internal suspend fun bindMotion(
        navigation: ShellNavigationState,
        animationSpec: AnimationSpec<Float>,
    ): Unit = coroutineScope {
        var gestureCompletion: Job? = null
        try {
            launch(start = CoroutineStart.UNDISPATCHED) {
                interactionSource.interactions.collect { interaction ->
                    val drag = gesture ?: return@collect
                    when (interaction) {
                        is DragInteraction.Start -> {
                            if (drag.start !== interaction || !ownsGesture(drag)) return@collect
                            gestureCompletion?.cancel()
                            navigation.beginNotificationShadeDrag()
                        }
                        is DragInteraction.Stop -> {
                            if (drag.start !== interaction.start || !ownsGesture(drag)) return@collect
                            gestureCompletion?.cancel()
                            gestureCompletion = launch {
                                val stage = snapshotFlow {
                                    val settled = draggableState.settledValue
                                    val anchor = draggableState.anchors.positionOf(settled)
                                    if (ownsGesture(drag) && drag.flingCompleted &&
                                        settled == drag.flingTarget && anchor.isFinite() &&
                                        abs(draggableState.offset - anchor) < 0.5f
                                    ) settled else null
                                }.filterNotNull().first()
                                if (!ownsGesture(drag)) return@launch
                                // A generic Foundation drag can leave a resize target hint set.
                                // Canonicalize only after its fling, without issuing a new command
                                // or animation; navigation receives only the final settled stage.
                                if (!atAnchor(stage) || draggableState.targetValue != stage ||
                                    draggableState.isAnimationRunning
                                ) draggableState.snapTo(stage)
                                finishGesture(navigation, drag, stage)
                            }
                        }
                        is DragInteraction.Cancel -> {
                            if (drag.start !== interaction.start || !ownsGesture(drag)) return@collect
                            gestureCompletion?.cancel()
                            gestureCompletion = launch {
                                val stage = allowedStage(drag.startStage)
                                animatePreventingInput(stage, animationSpec)
                                finishGesture(navigation, drag, stage)
                            }
                        }
                    }
                }
            }
            launch {
                snapshotFlow { requestSerial }.collectLatest { serial ->
                    if (serial != requestSerial || !requestPending) return@collectLatest
                    gestureCompletion?.cancel()
                    snapshotFlow {
                        serial != requestSerial || !requestPending ||
                            draggableState.anchors.hasPositionFor(requestedStage)
                    }.first { it }
                    if (serial != requestSerial || !requestPending) return@collectLatest
                    val stage = requestedStage
                    if (requestPreventsInput) {
                        animatePreventingInput(stage, animationSpec)
                    } else {
                        draggableState.animateTo(stage, animationSpec)
                    }
                    if (serial == requestSerial) requestPending = false
                }
            }
            awaitCancellation()
        } finally {
            gestureCompletion?.cancel()
            gesture = null
            isDragging = false
        }
    }

    private class ShadeDrag(
        val start: DragInteraction.Start,
        val serial: Long,
        val startStage: ShadeStage,
        val accepted: Boolean,
    ) {
        var end: DragEnd? = null
        var flingStarted = false
        var flingTarget: ShadeStage? = null
        var flingCompleted by mutableStateOf(false)
    }

    private enum class DragEnd { Stopped, Cancelled }
}

private fun Float.finiteNonNegative(): Float = if (isFinite()) coerceAtLeast(0f) else 0f

/** Keep mounted inside KonsTheme even when the shade's surface is not placed. */
@Composable
internal fun BindNotificationShadeMotion(navigation: ShellNavigationState) {
    val state = navigation.notificationShade
    val animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    LaunchedEffect(navigation, state, animationSpec) {
        state.bindMotion(navigation, animationSpec)
    }
}

/** All three gesture entry points share physics, interaction ownership and fling completion. */
@Composable
internal fun notificationShadeDragModifier(
    state: NotificationShadeState,
    enabled: Boolean = true,
): Modifier {
    val animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    val delegate = AnchoredDraggableDefaults.flingBehavior(
        state = state.draggableState,
        positionalThreshold = ShadePositionalThreshold,
        animationSpec = animationSpec,
    )
    val flingBehavior = remember(state, delegate, animationSpec) {
        state.trackFling(delegate, animationSpec)
    }
    return Modifier.anchoredDraggable(
        state = state.draggableState,
        orientation = Orientation.Vertical,
        enabled = enabled,
        interactionSource = state.interactionSource,
        // Animation catching starts at down, even when native input has consumed it.
        // Keep the slop boundary for every entry, including a moving shade.
        startDragImmediately = false,
        flingBehavior = flingBehavior,
    )
}

private val ShadePositionalThreshold: (Float) -> Float = { it * 0.5f }
