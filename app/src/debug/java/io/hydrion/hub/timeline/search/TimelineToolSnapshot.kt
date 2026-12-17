package io.hydrion.hub.timeline.search

import io.hydrion.hub.timeline.digest
import java.util.Base64
import java.util.UUID

/** Membership is metadata. Reading a partition or a detail requires a separate authorization check. */
internal interface TimelineToolData : TimelineSearchSource {
    val threadIds: Set<UUID>
    fun detail(thread: UUID, id: String): SearchRecord?
}

internal class AmbiguousTimelineFact : IllegalStateException()

private val segmentEncoder = Base64.getUrlEncoder().withoutPadding()
private fun String.referenceSegment(): String = segmentEncoder.encodeToString(toByteArray(Charsets.UTF_8))

// Page targets can coalesce a proposal and result. Qualify the original fact by owner and
// object layer so that get can also distinguish an item from its opening event.
internal val SearchRecord.reference: String
    get() {
        val parts = listOf(turnKey, layer, sourceId ?: target).joinToString("/") { it.referenceSegment() }
        return thread.toString() + "/f1/" + digest(parts.toByteArray(Charsets.US_ASCII))
    }

/** One immutable, in-memory fixture horizon. Constructing the directory never evaluates a reader. */
internal class SyntheticTimelineSnapshot(readers: Map<UUID, TimelineSearchSource>) : TimelineToolData {
    private val partitions = readers.mapValues { (thread, reader) ->
        lazy {
            val index = LinkedHashMap<String, SearchRecord>()
            for (row in reader.read(thread)) {
                if (row.thread != thread) continue
                val previous = index.put(row.reference, row)
                if (previous != null && previous != row) throw AmbiguousTimelineFact()
            }
            index
        }
    }
    override val threadIds: Set<UUID> = partitions.keys.toSet()
    override fun read(thread: UUID): List<SearchRecord> = partitions[thread]?.value?.values?.toList().orEmpty()
    override fun detail(thread: UUID, id: String): SearchRecord? = partitions[thread]?.value?.get(id)
}
