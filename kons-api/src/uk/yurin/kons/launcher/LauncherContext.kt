package uk.yurin.kons.launcher

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import uk.yurin.kons.apps.DesktopApp

/** Per-launcher presentation and selection actions supplied by its slot host. */
@Immutable
data class LauncherContext(
    val searchFocusRequester: FocusRequester,
    val dragHandle: Modifier = Modifier,
    val actions: @Composable () -> Unit = {},
    val onSelect: (DesktopApp) -> Unit = {},
    val onDismiss: () -> Unit = {},
)
