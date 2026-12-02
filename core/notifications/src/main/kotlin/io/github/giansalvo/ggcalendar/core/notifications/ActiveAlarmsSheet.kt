package io.github.giansalvo.ggcalendar.core.notifications

import androidx.compose.ui.platform.testTag
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Alarm
import androidx.compose.material.icons.outlined.AlarmOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Date
import javax.inject.Inject

@HiltViewModel
class ActiveAlarmsViewModel @Inject constructor(private val scheduler: ReminderScheduler, private val engine: ReminderEngine) : ViewModel() {
    suspend fun load(): List<ActiveAlarm> = scheduler.upcomingAlarms()

    suspend fun skip(alarm: ActiveAlarm) = engine.skip(alarm)
}

/** "Active alarms": the alarms that will ring in the coming weeks, with when, for which event and how long is left. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActiveAlarmsSheet(onDismiss: () -> Unit, onOpenEvent: (eventId: String, beginUtc: Long) -> Unit, viewModel: ActiveAlarmsViewModel = hiltViewModel()) {
    var alarms by remember { mutableStateOf<List<ActiveAlarm>?>(null) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var closing by remember { mutableStateOf<ActiveAlarm?>(null) }
    val scope = rememberCoroutineScope()
    // The list is read again every minute (an alarm that rang leaves it); the time left follows the clock more often.
    LaunchedEffect(Unit) {
        while (true) {
            alarms = viewModel.load()
            delay(60_000)
        }
    }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(15_000)
        }
    }
    closing?.let { alarm ->
        AlertDialog(
            modifier = Modifier.exposeTestTags(),
            onDismissRequest = { closing = null },
            title = { Text(stringResource(R.string.close_alarm_title)) },
            text = { Text(stringResource(R.string.close_alarm_text, alarm.title.ifBlank { stringResource(R.string.alarm_title) })) },
            confirmButton = {
                TextButton(modifier = Modifier.testTag("alarm_close_confirm"), onClick = {
                    closing = null
                    scope.launch {
                        viewModel.skip(alarm)
                        alarms = viewModel.load()
                    }
                }) { Text(stringResource(R.string.close_alarm)) }
            },
            dismissButton = { TextButton(onClick = { closing = null }) { Text(stringResource(R.string.keep_alarm)) } },
        )
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))) {
        // A fixed height: the list arrives after the sheet is shown, and a sheet that grows once open stays anchored to its first
        // (small) height, so the rows ended below the screen on a slow device (emulator API 36, 13/10/2026).
        Column(Modifier.exposeTestTags().testTag("sheet_alarms").fillMaxWidth().fillMaxHeight(0.6f).navigationBarsPadding().padding(horizontal = 20.dp)) {
            Text(stringResource(R.string.active_alarms_title), style = MaterialTheme.typography.titleLarge)
            val list = alarms
            if (list != null && list.isEmpty()) {
                Text(
                    stringResource(R.string.active_alarms_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 24.dp),
                )
            }
            LazyColumn(Modifier.weight(1f).padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(0.dp)) {
                items(list.orEmpty(), key = { it.fireAt.toString() + it.eventId + it.minutesBefore + it.snoozed }) { alarm ->
                    AlarmRow(
                        alarm, now,
                        onClick = {
                            onOpenEvent(alarm.eventId, alarm.beginUtc)
                            onDismiss()
                        },
                        onClose = { closing = alarm },
                    )
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun AlarmRow(alarm: ActiveAlarm, now: Long, onClick: () -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val whenText = DateUtils.formatDateTime(
        context, alarm.fireAt,
        DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_ALL or DateUtils.FORMAT_SHOW_TIME,
    )
    val details = buildString {
        if (alarm.snoozed) append(stringResource(R.string.snoozed)).append(" · ")
        val begin = DateFormat.getTimeFormat(context).format(Date(alarm.beginUtc))
        // "60 minutes before 9:45 PM": the first line is when the alarm rings, this one says how it relates to the event
        if (alarm.allDay) {
            append(stringResource(R.string.all_day))
            if (alarm.minutesBefore > 0 && !alarm.snoozed) append(" · ").append(pluralStringResource(R.plurals.minutes_before, alarm.minutesBefore, alarm.minutesBefore))
        } else if (alarm.minutesBefore > 0 && !alarm.snoozed) append(pluralStringResource(R.plurals.minutes_before_time, alarm.minutesBefore, alarm.minutesBefore, begin))
        else append(begin)
    }
    Row(Modifier.testTag("alarm_row").fillMaxWidth().clickable(onClick = onClick).padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Outlined.Alarm, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(end = 16.dp))
        Column(Modifier.weight(1f)) {
            Text(whenText, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            Text(
                alarm.title.ifBlank { stringResource(R.string.alarm_title) },
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(details, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(remaining(alarm.fireAt - now), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(start = 12.dp))
        IconButton(onClick = onClose, modifier = Modifier.testTag("alarm_close")) { Icon(Icons.Outlined.AlarmOff, contentDescription = stringResource(R.string.close_alarm)) }
    }
}

/** "2 g 3 h", "1 h 15 min", "7 min", "< 1 min": how long until the alarm rings. */
@Composable
private fun remaining(millis: Long): String {
    val minutes = (millis / 60_000).coerceAtLeast(0)
    return when {
        millis < 60_000 -> stringResource(R.string.remaining_less_than_minute)
        minutes >= 24 * 60 -> stringResource(R.string.remaining_days_hours, (minutes / (24 * 60)).toInt(), (minutes / 60 % 24).toInt())
        minutes >= 60 -> stringResource(R.string.remaining_hours_minutes, (minutes / 60).toInt(), (minutes % 60).toInt())
        else -> stringResource(R.string.remaining_minutes, minutes.toInt())
    }
}
