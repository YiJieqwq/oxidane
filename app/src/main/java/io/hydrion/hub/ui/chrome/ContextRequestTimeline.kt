package io.hydrion.hub.ui.chrome

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.model.RequestTimeline

private data class Event(val time: Long, val label: Int, val toolNumber: Int? = null)

@Composable
internal fun ContextRequestTimeline(rounds: List<RequestTimeline>, onBack: () -> Unit) {
    ContextDetailPage(R.string.context_request_timeline, "context-request-timeline", onBack) {
        val colors = MaterialTheme.colorScheme
        Text(stringResource(if (rounds.isEmpty()) R.string.timeline_empty else R.string.timeline_scope),
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        for (round in rounds) {
            Text(stringResource(R.string.timeline_request, round.number),
                Modifier.padding(top = 12.dp, bottom = 4.dp).semantics { heading() },
                style = MaterialTheme.typography.titleSmall, color = colors.primary)
            val events = remember(round) {
                buildList {
                    add(Event(round.startedMs, R.string.timeline_start))
                    round.firstBodyMs?.let { add(Event(it, R.string.timeline_body)) }
                    round.toolMs.forEachIndexed { index, time -> add(Event(time, R.string.timeline_tool, index + 1)) }
                    round.endedMs?.let { add(Event(it, R.string.timeline_end)) }
                }.sortedBy { it.time }
            }
            for (event in events) {
                val label = event.toolNumber?.let { stringResource(event.label, it) } ?: stringResource(event.label)
                ContextInfoRow(label, stringResource(R.string.timeline_offset, event.time - round.startedMs),
                    "timeline-${round.number}-${event.label}-${event.toolNumber ?: 0}")
            }
        }
    }
}
