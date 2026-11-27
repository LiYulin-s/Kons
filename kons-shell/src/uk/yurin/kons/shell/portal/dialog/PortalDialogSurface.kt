package uk.yurin.kons.shell.portal.dialog

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.shell.inputmethod.InputMethodOwner
import uk.yurin.kons.shell.inputmethod.imePresentation
import uk.yurin.kons.shell.launcher.AppIconFallback
import uk.yurin.kons.shell.ui.keyboardScrollable

/** Bounded in-scene surface shared by portal pages; neither scrim nor focus loss cancels a request. */
@Composable
internal fun PortalDialogSurface(
    identity: String,
    state: PortalDialogState,
    modal: Boolean,
    outputBounds: IntRect?,
    paneTitle: String,
    focusRequester: FocusRequester,
    onCancel: () -> Unit,
    onTab: (backwards: Boolean) -> Unit,
    header: @Composable () -> Unit,
    actions: @Composable () -> Unit,
    preferredHeight: Dp? = null,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val density = LocalDensity.current
    val focusManager = LocalFocusManager.current
    var hasFocus by remember(identity) { mutableStateOf(false) }
    val ownsKeyboardFocus = state.ownsKeyboardFocus
    LaunchedEffect(identity, ownsKeyboardFocus, hasFocus, focusRequester) {
        if (ownsKeyboardFocus && !hasFocus) {
            withFrameNanos { }
            focusRequester.requestFocus()
        } else if (!ownsKeyboardFocus && hasFocus) {
            focusManager.clearFocus(force = true)
        }
    }
    Layout(
        modifier = modifier.fillMaxSize().clipToBounds(),
        content = {
            if (modal) {
                Box(
                    Modifier.fillMaxSize()
                        .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f))
                        .testTag("portal-modal-scrim")
                        .pointerInput(identity) {
                            awaitPointerEventScope {
                                while (true) {
                                    awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                                }
                            }
                        },
                )
            }
            Surface(
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface,
                shadowElevation = 12.dp,
                modifier = Modifier
                    .imePresentation(InputMethodOwner.Portal(identity))
                    .testTag("portal-dialog-surface")
                    .semantics { this.paneTitle = paneTitle; isTraversalGroup = true }
                    .onGloballyPositioned { state.positioned(identity, it.boundsInRoot()) }
                    .onFocusChanged {
                        hasFocus = it.hasFocus
                        state.focusChanged(identity, it.hasFocus)
                    }
                    .onPreviewKeyEvent { event ->
                        when {
                            event.key == Key.Escape -> {
                                if (event.type == KeyEventType.KeyDown) onCancel()
                                true
                            }
                            event.key == Key.Tab -> {
                                if (event.type == KeyEventType.KeyDown) onTab(event.isShiftPressed)
                                true
                            }
                            else -> false
                        }
                    }
                    .focusProperties {
                        onExit = { if (state.ownsKeyboardFocus) cancelFocusChange() }
                    }
                    .focusGroup()
                    .pointerInput(identity, state) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                if (event.type == PointerEventType.Press) state.focusAcquired(identity)
                                // This node already excludes lower siblings from hit testing.
                                // Consuming Final would cancel taps handled by nested lazy lists.
                                awaitPointerEvent(PointerEventPass.Final)
                            }
                        }
                    },
            ) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val scroll = rememberScrollState()
                    val scope = rememberCoroutineScope()
                    if (maxHeight < 200.dp) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .keyboardScrollable(scroll, scope)
                                .verticalScroll(scroll)
                                .testTag("portal-dialog-scroll"),
                        ) {
                            header()
                            Column(
                                Modifier.fillMaxWidth().padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                                content = content,
                            )
                            actions()
                        }
                    } else {
                        Column(Modifier.fillMaxWidth()) {
                            header()
                            Column(
                                Modifier
                                    .weight(1f, fill = preferredHeight != null)
                                    .fillMaxWidth()
                                    .keyboardScrollable(scroll, scope)
                                    .verticalScroll(scroll)
                                    .testTag("portal-dialog-scroll")
                                    .padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                                content = content,
                            )
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            actions()
                        }
                    }
                }
            }
        },
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val root = IntRect(0, 0, width, height)
        val supplied = outputBounds
        val target = if (supplied == null) root else {
            val left = supplied.left.coerceIn(0, width)
            val top = supplied.top.coerceIn(0, height)
            val right = supplied.right.coerceIn(left, width)
            val bottom = supplied.bottom.coerceIn(top, height)
            if (right > left && bottom > top) IntRect(left, top, right, bottom) else root
        }
        val margin = with(density) { 16.dp.roundToPx() }
        val panelWidth = minOf(with(density) { 720.dp.roundToPx() }, (target.width - margin * 2).coerceAtLeast(0))
        val availableHeight = (target.height - margin * 2).coerceAtLeast(0)
        val panelHeight = minOf(availableHeight, preferredHeight?.let { with(density) { it.roundToPx() } } ?: availableHeight)
        val scrim = if (modal) measurables.first().measure(Constraints.fixed(width, height)) else null
        val surface = measurables.last().measure(Constraints(
            minWidth = panelWidth, maxWidth = panelWidth,
            minHeight = if (preferredHeight != null) panelHeight else 0,
            maxHeight = panelHeight,
        ))
        layout(width, height) {
            scrim?.place(0, 0)
            surface.place(target.left + (target.width - surface.width) / 2, target.top + (target.height - surface.height) / 2)
        }
    }
}

@Composable
internal fun PortalApplicationHeader(
    appName: String,
    appIcon: String?,
    iconLoader: AppIconLoader?,
    requestType: String,
) {
    Row(
        Modifier.fillMaxWidth().padding(20.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PortalIcon(appIcon, iconLoader, appName, Modifier.testTag("portal-application-icon"))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                appName,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("portal-application-name"),
            )
            Text(requestType, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
internal fun PortalIcon(name: String?, loader: AppIconLoader?, fallback: String?, modifier: Modifier = Modifier) {
    val pixels = with(LocalDensity.current) { 40.dp.roundToPx() }
    val bitmap by produceState<ImageBitmap?>(null, name, loader, pixels) {
        value = if (name == null || loader == null) null else withContext(Dispatchers.IO) { loader.load(name, pixels) }
    }
    Box(modifier.size(40.dp), contentAlignment = Alignment.Center) {
        val image = bitmap
        if (image != null) {
            Image(image, contentDescription = null, modifier = Modifier.fillMaxSize())
        } else if (fallback != null) {
            AppIconFallback(fallback, 40.dp)
        }
    }
}
