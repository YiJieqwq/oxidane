package io.hydrion.hub.timeline.preview

import io.hydrion.hub.timeline.OutputChannel
import io.hydrion.hub.timeline.OutputChunk
import io.hydrion.hub.timeline.OutputDisplay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class FixtureOutputBatchesTest {
    @Test fun everySecretSplitStaysPrivateAcrossChannelsAndFlushes() = runBlocking {
        val credential = "sample-credential-violet-731"
        for (split in 1 until credential.length) {
            val published = mutableListOf<Pair<List<OutputChunk>, Boolean>>()
            val batch = FixtureOutputBatches { chunks, flushed -> published += chunks to flushed }
            batch.receive(OutputChannel.STDERR, credential.take(split))
            batch.flush()
            assertTrue(published.isEmpty())
            batch.receive(OutputChannel.STDOUT, "Reading sample\n")
            assertFalse(published.single().second)
            batch.receive(OutputChannel.STDERR, credential.drop(split) + "\n")
            val committed = published.last()
            assertTrue(committed.second)
            assertEquals(listOf(1L, 2L), committed.first.map { it.number })
            assertEquals(listOf("Reading sample", "REDACTED"), committed.first.map { it.text })
            assertEquals(OutputDisplay.REDACTED, committed.first.last().display)
        }
    }

    @Test fun overlongLineDropsItsPrefixAndTailUntilTheNextNewline() = runBlocking {
        val committed = mutableListOf<OutputChunk>()
        val batch = FixtureOutputBatches { chunks, flushed -> if (flushed) committed.addAll(chunks) }
        batch.receive(OutputChannel.STDOUT, "x".repeat(128) + "\n")
        batch.receive(OutputChannel.STDOUT, "Reading sample" + "x".repeat(120))
        batch.receive(OutputChannel.STDOUT, "Sample ready\nSample ready\n")
        batch.flush()
        assertEquals(listOf(OutputDisplay.REDACTED, OutputDisplay.TRUNCATED, OutputDisplay.TEXT), committed.map { it.display })
        assertEquals("Sample ready", committed.last().text)
    }
}
