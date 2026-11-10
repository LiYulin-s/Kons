package uk.yurin.kons.shell.window

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import uk.yurin.kons.window.WindowPreview
import uk.yurin.kons.window.WindowSlot

/**
 * Live, non-interactive thumbnail of one window for drawers and overviews.
 * Uses [WindowPreview], so it never steals the window's presentation, focus or
 * input; the app initial shows until the client has committed content.
 * [highlighted] outlines the natively focused window. Callers size it.
 */
@Composable
internal fun WindowThumbnail(
    window: WindowSlot,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(8.dp),
    highlighted: Boolean = false,
) {
    WindowPreview(
        window = window,
        modifier = modifier
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .border(
                width = if (highlighted) 1.5.dp else 0.5.dp,
                color = if (highlighted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                shape = shape,
            ),
        placeholder = {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    windowInitial(window),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        },
    )
}

/** Native app badge shared by window thumbnails and the shell content adapter. */
internal fun windowInitial(window: WindowSlot): String {
    val app = window.appId?.substringAfterLast('.')?.takeIf { it.isNotBlank() }
    return (app ?: window.title).trim().take(1).uppercase().ifEmpty { "?" }
}
