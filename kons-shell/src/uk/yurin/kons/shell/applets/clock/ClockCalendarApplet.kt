// SPDX-License-Identifier: GPL-3.0-or-later
package uk.yurin.kons.shell.applets.clock

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.time.DayOfWeek
import java.time.YearMonth
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import uk.yurin.kons.applet.AppletSpec
import uk.yurin.kons.applet.AppletTileSpan
import uk.yurin.kons.applet.applet
import uk.yurin.kons.config.ComponentPreferences
import uk.yurin.kons.resources.Res
import uk.yurin.kons.resources.ic_calendar_today
import uk.yurin.kons.resources.ic_chevron_left
import uk.yurin.kons.resources.ic_chevron_right
import uk.yurin.kons.resources.ic_schedule
import uk.yurin.kons.shell.ui.QuickControlTile
import uk.yurin.kons.shell.ui.SettingSwitch
import uk.yurin.kons.shell.ui.ShellIcon
import uk.yurin.kons.shell.ui.TooltipIconButton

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
    defaultPlacement(inTopbar = true, inDrawer = false)
    popoverSize(width = 300.dp, height = 380.dp, wrapHeight = true)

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
                expandLabel = "Open Calendar",
            )
        }
    }

    full { preferences, modifier ->
        ClockCalendarFullView(
            preferences = preferences.value,
            modifier = modifier,
        )
    }

    configurator { preferences, modifier ->
        ClockPreferenceControls(preferences, modifier)
    }
}

@Composable
internal fun ClockPreferenceControls(
    preferences: ComponentPreferences<ClockPreferences>,
    modifier: Modifier = Modifier,
) {
    val prefs = preferences.value
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        SettingSwitch("24-hour clock", prefs.use24Hour) { checked ->
            preferences.update { it.copy(use24Hour = checked) }
        }
        SettingSwitch("Show seconds", prefs.showSeconds) { checked ->
            preferences.update { it.copy(showSeconds = checked) }
        }
        SettingSwitch("Show date in top bar", prefs.showDateInTopbar) { checked ->
            preferences.update { it.copy(showDateInTopbar = checked) }
        }
    }
}

@Composable
private fun ClockCalendarFullView(
    preferences: ClockPreferences,
    modifier: Modifier = Modifier,
) {
    val now = rememberCurrentZonedDateTime(tickSeconds = preferences.showSeconds)
    val today = now.toLocalDate()
    val currentMonth = remember(today) { YearMonth.from(today) }
    var displayedMonth by remember { mutableStateOf(currentMonth) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Live clock header
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp)) {
            Text(
                text = formatTimeText(now, preferences.use24Hour, preferences.showSeconds),
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = now.format(DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy", Locale.getDefault())),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // Compact monthly calendar card
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = displayedMonth.format(DateTimeFormatter.ofPattern("MMMM yyyy", Locale.getDefault())),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(start = 4.dp).weight(1f),
                    )
                    if (displayedMonth != currentMonth) {
                        TextButton(onClick = { displayedMonth = currentMonth }) {
                            Text("Today")
                        }
                    }
                    TooltipIconButton(
                        icon = Res.drawable.ic_chevron_left,
                        label = "Previous month",
                        onClick = { displayedMonth = displayedMonth.minusMonths(1) },
                    )
                    TooltipIconButton(
                        icon = Res.drawable.ic_chevron_right,
                        label = "Next month",
                        onClick = { displayedMonth = displayedMonth.plusMonths(1) },
                    )
                }

                // Weekday headers (Mon..Sun)
                val weekDays = remember {
                    listOf(
                        DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY,
                        DayOfWeek.THURSDAY, DayOfWeek.FRIDAY, DayOfWeek.SATURDAY, DayOfWeek.SUNDAY,
                    )
                }
                Row(modifier = Modifier.fillMaxWidth()) {
                    weekDays.forEach { dow ->
                        Text(
                            text = dow.getDisplayName(TextStyle.NARROW, Locale.getDefault()),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                // Day grid
                val firstDayOffset = displayedMonth.atDay(1).dayOfWeek.value - 1 // Monday=0
                val daysInMonth = displayedMonth.lengthOfMonth()
                val totalCells = ((firstDayOffset + daysInMonth + 6) / 7) * 7
                val rows = totalCells / 7
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    for (row in 0 until rows) {
                        Row(modifier = Modifier.fillMaxWidth()) {
                            for (col in 0 until 7) {
                                val cellIndex = row * 7 + col
                                val dayNum = cellIndex - firstDayOffset + 1
                                Box(
                                    modifier = Modifier.weight(1f).padding(vertical = 2.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (dayNum in 1..daysInMonth) {
                                        val isToday = displayedMonth == currentMonth && dayNum == today.dayOfMonth
                                        Box(
                                            modifier = Modifier
                                                .size(28.dp)
                                                .clip(CircleShape)
                                                .background(
                                                    if (isToday) MaterialTheme.colorScheme.primary
                                                    else MaterialTheme.colorScheme.surfaceContainerHigh,
                                                ),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = dayNum.toString(),
                                                style = MaterialTheme.typography.labelMedium.copy(
                                                    fontWeight = if (isToday) FontWeight.SemiBold else FontWeight.Normal,
                                                ),
                                                color = if (isToday) {
                                                    MaterialTheme.colorScheme.onPrimary
                                                } else {
                                                    MaterialTheme.colorScheme.onSurface
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
