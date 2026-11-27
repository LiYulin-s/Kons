// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell.applets.clock

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.applet.AppletTileSpan
import uk.yurin.kons.applet.applet
import uk.yurin.kons.config.ComponentPreferences
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_calendar_today
import uk.yurin.kons.resources.ic_schedule
import uk.yurin.kons.shell.ui.QuickControlTile
import uk.yurin.kons.shell.ui.ShellIcon
import uk.yurin.kons.shell.ui.keyboardScrollable

internal val LocalWallClock = compositionLocalOf<() -> ZonedDateTime> { { ZonedDateTime.now() } }

@Composable
internal fun rememberCurrentZonedDateTime(tickSeconds: Boolean): ZonedDateTime {
    val clock = LocalWallClock.current
    var now by remember(clock) { mutableStateOf(clock()) }
    LaunchedEffect(clock, tickSeconds) {
        now = clock()
        while (isActive) {
            val current = clock()
            now = current
            val millisIntoSec = current.nano / 1_000_000L
            val delayMs = if (tickSeconds) {
                (1_000L - millisIntoSec).coerceIn(50L, 1_000L)
            } else {
                val secsRemaining = 60L - current.second
                (secsRemaining * 1_000L - millisIntoSec).coerceIn(250L, 60_000L)
            }
            delay(delayMs)
        }
    }
    return now
}

private fun formatTimeText(
    now: ZonedDateTime,
    use24Hour: Boolean,
    showSeconds: Boolean,
): String {
    val pattern = when {
        use24Hour && showSeconds -> "HH:mm:ss"
        use24Hour -> "HH:mm"
        showSeconds -> "h:mm:ss a"
        else -> "h:mm a"
    }
    return now.format(DateTimeFormatter.ofPattern(pattern, Locale.getDefault()))
}

internal val ClockCalendarApplet: AppletSpec<ClockPreferences> = applet(
    label = "Clock",
    id = "clock",
    defaultPreferences = { ClockPreferences() },
) {
    defaultPlacement(inTopbar = true, inDrawer = true)
    popoverSize(width = 360.dp, height = 480.dp, wrapHeight = false)

    compact { _, modifier ->
        ShellIcon(Res.drawable.ic_schedule, null, modifier)
    }

    compactLabel { preferences ->
        val prefs = preferences.value
        val now = rememberCurrentZonedDateTime(tickSeconds = prefs.showSeconds)
        val timeText = formatTimeText(now, prefs.use24Hour, prefs.showSeconds)
        if (prefs.showDateInTopbar) {
            val dateText = now.format(DateTimeFormatter.ofPattern("EEE, MMM d", Locale.getDefault()))
            "$dateText · $timeText"
        } else {
            timeText
        }
    }

    grid { preferences ->
        item(key = "clock", span = AppletTileSpan.Full) { modifier ->
            val prefs = preferences.value
            val now = rememberCurrentZonedDateTime(tickSeconds = prefs.showSeconds)
            val timeText = formatTimeText(now, prefs.use24Hour, prefs.showSeconds)
            val dateText = now.format(DateTimeFormatter.ofPattern("EEEE, MMM d", Locale.getDefault()))
            QuickControlTile(
                label = timeText,
                subtitle = dateText,
                icon = { ShellIcon(Res.drawable.ic_calendar_today, null) },
                onClick = ::toggleExpanded,
                modifier = modifier,
                expanded = expanded,
                onExpand = ::toggleExpanded,
                expandLabel = "Open Clock & Calendar",
            )
        }
    }

    full { preferences, modifier ->
        ClockCalendarFullView(
            preferences = preferences,
            modifier = modifier,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ClockCalendarFullView(
    preferences: ComponentPreferences<ClockPreferences>,
    modifier: Modifier = Modifier,
) {
    val prefs = preferences.value
    val now = rememberCurrentZonedDateTime(tickSeconds = prefs.showSeconds)
    val todayUtcMillis = remember(now.toLocalDate()) {
        now.toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    }
    val datePickerState = rememberDatePickerState(
        initialSelectedDateMillis = todayUtcMillis,
        initialDisplayedMonthMillis = todayUtcMillis,
    )

    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    Column(
        modifier = modifier
            .fillMaxSize()
            .keyboardScrollable(scrollState, scope)
            .verticalScroll(scrollState)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = formatTimeText(now, prefs.use24Hour, prefs.showSeconds),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = now.format(DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy", Locale.getDefault())),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            FilledTonalButton(
                onClick = {
                    datePickerState.selectedDateMillis = todayUtcMillis
                    datePickerState.displayedMonthMillis = todayUtcMillis
                },
            ) {
                ShellIcon(Res.drawable.ic_calendar_today, null, Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Today")
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = prefs.use24Hour,
                onClick = { preferences.update { it.copy(use24Hour = !it.use24Hour) } },
                label = { Text("24h") },
            )
            FilterChip(
                selected = prefs.showSeconds,
                onClick = { preferences.update { it.copy(showSeconds = !it.showSeconds) } },
                label = { Text("Seconds") },
            )
            FilterChip(
                selected = prefs.showDateInTopbar,
                onClick = { preferences.update { it.copy(showDateInTopbar = !it.showDateInTopbar) } },
                label = { Text("Top bar date") },
            )
        }

        DatePicker(
            state = datePickerState,
            modifier = Modifier.fillMaxWidth(),
            title = null,
            headline = null,
            showModeToggle = false,
            colors = DatePickerDefaults.colors(containerColor = Color.Transparent),
        )
    }
}
