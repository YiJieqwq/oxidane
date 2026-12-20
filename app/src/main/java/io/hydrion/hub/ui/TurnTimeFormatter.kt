package io.hydrion.hub.ui

import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import io.hydrion.hub.R
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Full message timestamps in the active app language. The rail's coarse date ticks have their own precision. */
@Immutable
internal class TurnTimeFormatter private constructor(private val pattern: String, locale: Locale, zone: ZoneId) {
    private val formatter = DateTimeFormatter.ofPattern(pattern, locale).withZone(zone)

    fun format(epochMillis: Long): String = formatter.format(Instant.ofEpochMilli(epochMillis))

    companion object {
        // Keep only the latest immutable formatter. The UI and background readers can safely share it.
        @Volatile private var latest: TurnTimeFormatter? = null

        private fun get(pattern: String, locale: Locale, zone: ZoneId): TurnTimeFormatter {
            val last = latest
            if (last != null && last.pattern == pattern && last.formatter.locale == locale && last.formatter.zone == zone) return last
            return TurnTimeFormatter(pattern, locale, zone).also { latest = it }
        }

        fun from(resources: Resources, zone: ZoneId): TurnTimeFormatter =
            get(resources.getString(R.string.turn_timestamp_pattern), resources.configuration.locales[0], zone)

        @Composable
        fun current(zone: ZoneId = ZoneId.systemDefault()): TurnTimeFormatter =
            get(stringResource(R.string.turn_timestamp_pattern), LocalConfiguration.current.locales[0], zone)
    }
}
