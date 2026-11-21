package uk.yurin.kons.lyrics.ui.words

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import uk.yurin.kons.lyrics.ui.LocalVisualWorkActive

internal val LocalLyricsAnimationVisible = compositionLocalOf { true }

@Composable
internal fun rememberLyricsAnimationVisibility(): Flow<Boolean> {
    val visible = LocalLyricsAnimationVisible.current
    val windowVisible = LocalVisualWorkActive.current
    return remember(visible, windowVisible) {
        windowVisible.map { shown -> visible && shown }.distinctUntilChanged()
    }
}

internal suspend fun animateLyricsFrames(
    visibility: Flow<Boolean>,
    shouldAnimate: () -> Boolean = { true },
    onFrame: (Long) -> Unit,
) {
    visibility.collectLatest { visible ->
        if (visible) {
            do {
                withFrameNanos { onFrame(it / 1_000_000L) }
            } while (shouldAnimate())
        }
    }
}
