package io.oxidane.desktop

import io.oxidane.reader.ReplyBook
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.*

class ArchiveOpeningTest {
    @Test fun lateOpenCannotReplaceTheNewSelection() = runBlocking {
        val file = File("../history-reader/src/jvmTest/resources/android-format1-branch.zip")
        val book = ReplyBook.open(file)
        val sample = Reading(book, book.page(size = 1), 1)
        val opening = ArchiveOpening(this)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val shown = mutableListOf<String>()
        val first = opening.start({
            started.complete(Unit)
            withContext(NonCancellable) { release.await() }
            sample
        }) { shown.add("first") }
        try {
            started.await()
            opening.start({ sample }) { it.getOrThrow(); shown.add("second") }.join()
        } finally {
            release.complete(Unit)
        }
        first.join()
        assertEquals(listOf("second"), shown)
    }
}
