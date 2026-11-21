package uk.yurin.kons.shell.applets.screenshot

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import uk.yurin.kons.config.ComponentPreferences
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_photo_camera
import uk.yurin.kons.scope.ShellScope
import uk.yurin.kons.shell.ui.SettingSwitch
import uk.yurin.kons.shell.ui.ShellIcon

@Composable
internal fun ScreenshotPanel(
    preferences: ComponentPreferences<ScreenshotPreferences>,
    scope: ShellScope,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ScreenshotControls(preferences, scope)
    }
}

@Composable
internal fun ScreenshotControls(
    preferences: ComponentPreferences<ScreenshotPreferences>,
    scope: ShellScope,
    modifier: Modifier = Modifier,
) {
    val capture = scope.screenCapture
    val latestCapture = capture.lastCapture
    val hint = scope.shortcuts.hint(ScreenshotApplet.actionId("capture"))
    Column(
        modifier,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Button(
            onClick = {
                scope.coroutineScope.launch {
                    capture.capture(notify = preferences.value.notifyOnCapture)
                }
            },
            enabled = !capture.isCapturing,
            shape = MaterialTheme.shapes.large,
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .testTag("capture-screen-button"),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ShellIcon(Res.drawable.ic_photo_camera, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text(
                        if (capture.isCapturing) "Capturing…" else "Capture screen",
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (hint != null) {
                    Surface(
                        shape = MaterialTheme.shapes.extraSmall,
                        color = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ) {
                        Text(
                            text = hint,
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
            }
        }
        ScreenshotPreferenceControls(preferences)
        if (latestCapture != null) {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val preview = latestCapture.preview
                    if (preview != null) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(88.dp)
                                .clip(MaterialTheme.shapes.medium)
                                .background(MaterialTheme.colorScheme.surfaceContainerLowest),
                            contentAlignment = Alignment.Center,
                        ) {
                            Image(
                                bitmap = preview,
                                contentDescription = "Latest screenshot preview",
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Crop,
                            )
                        }
                    }
                    Text(
                        text = latestCapture.path.fileName.toString(),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${latestCapture.width}×${latestCapture.height}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
internal fun ScreenshotPreferenceControls(
    preferences: ComponentPreferences<ScreenshotPreferences>,
    modifier: Modifier = Modifier,
) {
    SettingSwitch("Notify after capture", preferences.value.notifyOnCapture, modifier) { notify ->
        preferences.update { it.copy(notifyOnCapture = notify) }
    }
}
