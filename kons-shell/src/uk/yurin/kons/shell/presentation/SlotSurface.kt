package uk.yurin.kons.shell.presentation

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import uk.yurin.kons.shell.inputmethod.imePresentation
import uk.yurin.kons.shell.workspace.SlotId
import uk.yurin.kons.shell.interaction.shellInputGate
import uk.yurin.kons.shell.workspace.WorkspaceId

/** The one container for a slot; content identity is opaque to its presentation. */
@Composable
internal fun SlotSurface(
    id: SlotId,
    workspaceId: WorkspaceId,
    contentKey: Any,
    visible: Boolean,
    focused: Boolean,
    fullscreen: Boolean,
    appearance: SlotAppearanceController,
    animatePositions: Boolean = true,
    modifier: Modifier = Modifier,
    overlay: @Composable BoxScope.() -> Unit = {},
    content: @Composable () -> Unit,
) {
    SlotFrame(
        focused = focused,
        fullscreen = fullscreen,
        modifier = Modifier
            .zIndex(if (focused) 1f else 0f)
            .shellInputGate(visible)
            .animatePlacement(enabled = animatePositions, resetKey = workspaceId)
            .slotAppearance(appearance, id, workspaceId, visible)
            .imePresentation(id)
            .then(modifier),
        overlay = overlay,
    ) {
        Box(
            Modifier.slotContentAppearance(appearance, id, workspaceId, contentKey, visible),
            propagateMinConstraints = true,
        ) {
            // Only the new content is composed. Retained pictures are immutable
            // drawing commands, never a second content tree or an input target.
            key(contentKey) { content() }
        }
    }
}

@Composable
internal fun SlotFrame(
    focused: Boolean,
    modifier: Modifier = Modifier,
    fullscreen: Boolean = false,
    overlay: @Composable BoxScope.() -> Unit = {},
    content: @Composable () -> Unit,
) {
    val shape = if (fullscreen) RectangleShape else MaterialTheme.shapes.large
    val frameModifier = if (fullscreen) modifier else modifier.shadow(8.dp, shape)
    Box(frameModifier, propagateMinConstraints = true) {
        content()
        if (!fullscreen) {
            val borderColor by animateColorAsState(
                targetValue = if (focused) {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.85f)
                } else {
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                },
                animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
                label = "slotFrameBorder",
            )
            Box(
                Modifier.matchParentSize().border(
                    width = if (focused) 1.5.dp else 1.dp,
                    color = borderColor,
                    shape = shape,
                ),
            )
        }
        // Overlay controls must never participate in the content's size decision.
        Box(Modifier.matchParentSize(), content = overlay)
    }
}
