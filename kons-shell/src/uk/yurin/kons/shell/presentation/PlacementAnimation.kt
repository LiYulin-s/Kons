package uk.yurin.kons.shell.presentation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.AnimationVector2D
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.UnplacedAwareModifierNode
import androidx.compose.ui.node.invalidatePlacement
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.round
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Spring used when a layout re-places a slot: ~220ms settle. Damping 0.9 keeps
 * the overshoot under 1%; 0.75 overshot a full-width move by ~22px past the
 * screen edge in the native smoke.
 */
internal val SlotPlacementSpring: AnimationSpec<IntOffset> =
    spring(dampingRatio = 0.9f, stiffness = 400f, visibilityThreshold = IntOffset(1, 1))

/**
 * Slides the element from its previous on-screen position to the one its
 * ancestors just chose. The position is tracked in root coordinates because
 * the element usually sits inside a wrapper (e.g. a layout `slot { }` box)
 * that the layout moves, so its position in its direct parent never changes.
 * Only the position animates: the measured size (and therefore the client
 * configure) changes immediately. The offset is applied in the placement pass,
 * so input mapping follows what is drawn. Assumes no scaling transform between
 * the root and this element.
 *
 * [enabled] = false snaps (Float drags must track the pointer). Changing
 * [resetKey] forgets the previous position, e.g. across workspace switches,
 * where a slot's earlier placement is unrelated to the new one.
 */
internal fun Modifier.animatePlacement(enabled: Boolean, resetKey: Any?): Modifier =
    this then AnimatePlacementElement(enabled, resetKey)

private data class AnimatePlacementElement(
    val enabled: Boolean,
    val resetKey: Any?,
) : ModifierNodeElement<AnimatePlacementNode>() {
    override fun create() = AnimatePlacementNode(enabled, resetKey)

    override fun update(node: AnimatePlacementNode) {
        node.configure(enabled, resetKey)
    }
}

private class AnimatePlacementNode(
    var enabled: Boolean,
    var resetKey: Any?,
) : Modifier.Node(), LayoutModifierNode, UnplacedAwareModifierNode {
    private var animatable: Animatable<IntOffset, AnimationVector2D>? = null
    private var animationJob: Job? = null
    private var targetPosition: IntOffset? = null
    private var placedPosition: IntOffset? = null

    fun configure(enabled: Boolean, resetKey: Any?) {
        if (this.resetKey != resetKey) {
            this.resetKey = resetKey
            forget()
        }
        if (this.enabled != enabled) {
            this.enabled = enabled
            animationJob?.cancel()
            animationJob = null
            targetPosition = null
        }
    }

    private fun forget() {
        animationJob?.cancel()
        animationJob = null
        animatable = null
        targetPosition = null
        placedPosition = null
    }

    override fun onDetach() {
        forget()
    }

    override fun onUnplaced() {
        animationJob?.cancel()
        animationJob = null
        // Do not finish an invisible move behind an exit snapshot. Re-entry
        // continues from the position that was actually placed on screen.
        animatable = placedPosition?.let { Animatable(it, IntOffset.VectorConverter) }
        targetPosition = null
        // An ancestor can mark a retained subtree placed again without rerunning
        // its cached modifier placement. Re-subscribe to the new Animatable on return.
        invalidatePlacement()
    }

    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) {
            val target = coordinates?.positionInRoot()?.round()
            if (target == null || isLookingAhead) {
                placeable.place(0, 0)
                return@layout
            }
            if (!enabled) {
                animationJob?.cancel()
                animationJob = null
                animatable = null
                targetPosition = target
                placedPosition = target
                placeable.place(0, 0)
                return@layout
            }
            val anim = animatable ?: Animatable(placedPosition ?: target, IntOffset.VectorConverter)
                .also { animatable = it }
            if (targetPosition != target) {
                animationJob?.cancel()
                targetPosition = target
                animationJob = coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    anim.animateTo(target, SlotPlacementSpring)
                }
            }
            // Reading `value` subscribes this placement block, so each frame re-places only.
            placedPosition = anim.value
            placeable.place(anim.value - target)
        }
    }
}
