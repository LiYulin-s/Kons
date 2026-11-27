package uk.yurin.kons.shell.lock

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_arrow_right
import uk.yurin.kons.resources.ic_battery_full
import uk.yurin.kons.resources.ic_bedtime
import uk.yurin.kons.resources.ic_lock
import uk.yurin.kons.resources.ic_power_settings_new
import uk.yurin.kons.resources.ic_restart_alt
import uk.yurin.kons.resources.ic_volume_off
import uk.yurin.kons.resources.ic_wifi
import uk.yurin.kons.resources.ic_wifi_off
import uk.yurin.kons.scope.NetworkKind
import uk.yurin.kons.scope.SystemControls
import uk.yurin.kons.shell.ui.ShellIcon
import uk.yurin.kons.shell.ui.TooltipIconButton
import uk.yurin.kons.shell.ui.shellFocusTrap

private enum class LockPowerConfirm {
    Reboot,
    PowerOff,
}

@Composable
internal fun LockScreenOverlay(
    controller: LockScreenController,
    use24Hour: Boolean,
    system: SystemControls,
    reduceTransparency: Boolean,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val powerState by system.power.state.collectAsState()
    val networkState by system.network.state.collectAsState()
    val audioState by system.audio.state.collectAsState()

    var now by remember { mutableStateOf(ZonedDateTime.now()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = ZonedDateTime.now()
            delay(1_000L)
        }
    }

    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var pendingConfirm by remember { mutableStateOf<LockPowerConfirm?>(null) }
    val focusRequester = remember { FocusRequester() }
    val shakeOffset = remember { Animatable(0f) }

    LaunchedEffect(controller.locked) {
        if (controller.locked) {
            password = ""
            pendingConfirm = null
            runCatching { focusRequester.requestFocus() }
        }
    }

    LaunchedEffect(controller.failedAttemptTick) {
        if (controller.failedAttemptTick > 0) {
            password = ""
            for (target in listOf(-12f, 12f, -8f, 8f, -4f, 0f)) {
                shakeOffset.animateTo(target, tween(40))
            }
            runCatching { focusRequester.requestFocus() }
        }
    }

    val timeFormatter = remember(use24Hour) {
        DateTimeFormatter.ofPattern(if (use24Hour) "HH:mm" else "h:mm a", Locale.getDefault())
    }
    val dateFormatter = remember {
        DateTimeFormatter.ofPattern("EEEE, MMMM d", Locale.getDefault())
    }

    val scrimColor = MaterialTheme.colorScheme.surface.copy(alpha = if (reduceTransparency) 0.96f else 0.78f)
    val bottomScrim = MaterialTheme.colorScheme.surface.copy(alpha = if (reduceTransparency) 1f else 0.92f)

    Box(
        modifier = modifier
            .fillMaxSize()
            .testTag("lock-screen-overlay")
            .background(
                Brush.verticalGradient(
                    colors = listOf(scrimColor, bottomScrim),
                ),
            )
            .pointerInput(Unit) {
                // Trap all pointer events on Initial pass so nothing behind the lock screen is reachable.
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent(PointerEventPass.Initial)
                    }
                }
            }
            .shellFocusTrap()
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    if (pendingConfirm != null) {
                        pendingConfirm = null
                        true
                    } else if (password.isNotEmpty()) {
                        password = ""
                        controller.clearError()
                        true
                    } else {
                        true
                    }
                } else {
                    false
                }
            },
    ) {
        // Center column: clock + date + unlock card
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 24.dp)
                .widthIn(max = 360.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = timeFormatter.format(now),
                style = MaterialTheme.typography.displayLarge.copy(
                    fontSize = 72.sp,
                    fontWeight = FontWeight.Light,
                    letterSpacing = (-2).sp,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
            )
            Text(
                text = dateFormatter.format(now),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )

            Spacer(Modifier.height(28.dp))

            // User avatar + name
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(56.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = controller.username.take(1).uppercase(),
                        style = MaterialTheme.typography.headlineSmall,
                    )
                }
            }
            Text(
                text = controller.username,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )

            Spacer(Modifier.height(8.dp))

            // Password input row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .offset { IntOffset(shakeOffset.value.roundToInt(), 0) },
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = password,
                    onValueChange = {
                        password = it
                        if (controller.errorMessage != null) controller.clearError()
                    },
                    placeholder = { Text("Password") },
                    singleLine = true,
                    enabled = !controller.authenticating,
                    isError = controller.errorMessage != null,
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(
                        onDone = { controller.submitPassword(password) },
                    ),
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.85f),
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.72f),
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .focusRequester(focusRequester)
                        .testTag("lock-password-input"),
                )
                FilledTonalIconButton(
                    onClick = { controller.submitPassword(password) },
                    enabled = !controller.authenticating && password.isNotEmpty(),
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("lock-submit-button"),
                ) {
                    if (controller.authenticating) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        ShellIcon(Res.drawable.ic_arrow_right, contentDescription = "Unlock", modifier = Modifier.size(20.dp))
                    }
                }
            }

            Box(
                modifier = Modifier.height(22.dp),
                contentAlignment = Alignment.Center,
            ) {
                controller.errorMessage?.let { error ->
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("lock-error-message"),
                    )
                }
            }
        }

        // Bottom bar: compact status on left, power actions on right
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 20.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Minimal status pill
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.72f),
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ShellIcon(Res.drawable.ic_lock, contentDescription = null, modifier = Modifier.size(16.dp))
                    if (powerState.hasBattery) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ShellIcon(Res.drawable.ic_battery_full, contentDescription = null, modifier = Modifier.size(16.dp))
                            Text("${powerState.batteryPercentage.roundToInt()}%", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    if (networkState.available) {
                        val netIcon = if (networkState.primaryType == NetworkKind.None) {
                            Res.drawable.ic_wifi_off
                        } else {
                            Res.drawable.ic_wifi
                        }
                        ShellIcon(netIcon, contentDescription = null, modifier = Modifier.size(16.dp))
                    }
                    if (audioState.available && audioState.outputMuted) {
                        ShellIcon(Res.drawable.ic_volume_off, contentDescription = null, modifier = Modifier.size(16.dp))
                    }
                }
            }

            // Compact power actions with in-place confirmation
            AnimatedContent(
                targetState = pendingConfirm,
                transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(120)) },
                label = "lockPowerConfirm",
            ) { confirm ->
                if (confirm == null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (powerState.canSuspend) {
                            TooltipIconButton(
                                icon = Res.drawable.ic_bedtime,
                                label = "Suspend",
                                onClick = { scope.launch { system.power.suspendSystem() } },
                            )
                        }
                        if (powerState.canReboot) {
                            TooltipIconButton(
                                icon = Res.drawable.ic_restart_alt,
                                label = "Restart",
                                onClick = { pendingConfirm = LockPowerConfirm.Reboot },
                            )
                        }
                        if (powerState.canPowerOff) {
                            TooltipIconButton(
                                icon = Res.drawable.ic_power_settings_new,
                                label = "Power off",
                                onClick = { pendingConfirm = LockPowerConfirm.PowerOff },
                            )
                        }
                    }
                } else {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = if (confirm == LockPowerConfirm.Reboot) "Restart?" else "Power off?",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            OutlinedButton(onClick = { pendingConfirm = null }) {
                                Text("Cancel")
                            }
                            Button(
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError,
                                ),
                                onClick = {
                                    pendingConfirm = null
                                    scope.launch {
                                        if (confirm == LockPowerConfirm.Reboot) system.power.reboot()
                                        else system.power.powerOff()
                                    }
                                },
                            ) {
                                Text(if (confirm == LockPowerConfirm.Reboot) "Restart" else "Power off")
                            }
                        }
                    }
                }
            }
        }
    }
}
