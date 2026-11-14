package uk.yurin.kons.shell.portal.wallpaper

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uk.yurin.kons.apps.AppIconLoader
import uk.yurin.kons.portal.dialog.PortalPrompt
import uk.yurin.kons.portal.wallpaper.PortalWallpaperTarget
import uk.yurin.kons.shell.portal.dialog.PortalApplicationHeader
import uk.yurin.kons.shell.portal.dialog.PortalDialogState
import uk.yurin.kons.shell.portal.dialog.PortalDialogSurface
import uk.yurin.kons.shell.appearance.decodeWallpaperImage

/** Preview is mandatory here even when show-preview=false: applications cannot grant themselves consent. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PortalWallpaper(
    prompt: PortalPrompt.Wallpaper,
    state: PortalDialogState,
    outputBounds: IntRect?,
    appName: String,
    appIcon: String?,
    iconLoader: AppIconLoader?,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var bitmap by remember(prompt.image) { mutableStateOf<ImageBitmap?>(null) }
    var error by remember(prompt.image) { mutableStateOf<String?>(null) }
    LaunchedEffect(prompt.image) {
        try {
            bitmap = withContext(Dispatchers.IO) { decodeWallpaperImage(prompt.image.encoded).bitmap }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            error = failure.message ?: "无法解码图片"
        }
    }
    val supported = prompt.target == PortalWallpaperTarget.Background
    val canConfirm = supported && bitmap != null && error == null
    val cancel = remember { FocusRequester() }
    val confirm = remember { FocusRequester() }
    var confirmationFocused by remember { mutableStateOf(false) }
    PortalDialogSurface(
        identity = prompt.identity.handle,
        state = state,
        modal = true,
        outputBounds = outputBounds,
        paneTitle = "$appName · 设置壁纸",
        focusRequester = if (confirmationFocused && canConfirm) confirm else cancel,
        onCancel = onCancel,
        onTab = {
            confirmationFocused = if (canConfirm) !confirmationFocused else false
            (if (confirmationFocused) confirm else cancel).requestFocus()
        },
        header = { PortalApplicationHeader(appName, appIcon, iconLoader, "设置壁纸") },
        actions = {
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier.focusRequester(cancel).onFocusChanged { if (it.isFocused) confirmationFocused = false }
                        .testTag("portal-wallpaper-cancel"),
                ) { Text(if (supported) "取消" else "关闭") }
                Button(
                    onClick = { if (canConfirm) onConfirm() },
                    enabled = canConfirm,
                    modifier = Modifier.focusRequester(confirm).onFocusChanged { if (it.isFocused) confirmationFocused = true }
                        .testTag("portal-wallpaper-confirm"),
                ) { Text("设为壁纸") }
            }
        },
        modifier = modifier,
    ) {
        Text(prompt.image.name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("portal-wallpaper-name"))
        Text(
            when (prompt.target) {
                PortalWallpaperTarget.Background -> "应用到：桌面背景"
                PortalWallpaperTarget.Lockscreen -> "应用到：锁屏"
                PortalWallpaperTarget.Both -> "应用到：桌面背景和锁屏"
            },
            modifier = Modifier.testTag("portal-wallpaper-target"),
        )
        if (!supported) {
            Text(
                "Kons 尚不支持锁屏壁纸。此次请求不会更改桌面背景。",
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("portal-wallpaper-unsupported"),
            )
        }
        val preview = bitmap
        if (preview != null) {
            Image(
                preview, contentDescription = "壁纸预览",
                modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp).testTag("portal-wallpaper-preview"),
                contentScale = ContentScale.Crop,
            )
        } else if (error == null) {
            Text("正在读取预览…", modifier = Modifier.testTag("portal-wallpaper-loading"))
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("portal-wallpaper-error")) }
        Text("只有确认后才会保存图片并更改壁纸。", style = MaterialTheme.typography.bodyMedium)
    }
}
