package io.hydrion.hub.ui.messages

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleStartEffect
import io.hydrion.hub.R
import io.hydrion.hub.model.Message
import java.time.Instant
import java.time.MonthDay
import java.time.ZoneId

private val occasions = mapOf(
    MonthDay.of(1, 1) to R.string.turn_new_year,
    MonthDay.of(12, 24) to R.string.turn_christmas_eve,
    MonthDay.of(12, 25) to R.string.turn_christmas_day,
)

@Immutable
internal data class ChatDate(val zone: ZoneId, @StringRes val occasion: Int?)

/** The first row in transcript order owns the label, even when a search jump skips that row. */
internal fun chatDateAt(messages: List<Message>, index: Int, zone: ZoneId): ChatDate {
    val time = messages[index].createdAt
    if (time <= 0L) return ChatDate(zone, null)
    val day = Instant.ofEpochMilli(time).atZone(zone).toLocalDate()
    val label = occasions[MonthDay.from(day)] ?: return ChatDate(zone, null)
    // Check only marked days. Imported or edited rows may have non-monotonic timestamps.
    val start = day.atStartOfDay(zone).toInstant().toEpochMilli()
    val end = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    for (i in index - 1 downTo 0) {
        val earlier = messages[i].createdAt
        if (earlier > 0L && earlier in start until end) return ChatDate(zone, null)
    }
    return ChatDate(zone, label)
}

/** One observer for the open transcript. Re-read on start in case the zone changed in the background. */
@Composable
internal fun rememberChatZone(): ZoneId {
    val context = LocalContext.current
    var zone by remember { mutableStateOf(ZoneId.systemDefault()) }
    LifecycleStartEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_TIMEZONE_CHANGED) zone = ZoneId.systemDefault()
            }
        }
        context.registerReceiver(receiver, IntentFilter(Intent.ACTION_TIMEZONE_CHANGED))
        zone = ZoneId.systemDefault()
        onStopOrDispose { context.unregisterReceiver(receiver) }
    }
    return zone
}
