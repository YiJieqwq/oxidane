package io.oxidane.reader

import io.hydrion.hub.model.Role
import io.hydrion.hub.timeline.TurnWindow
import io.hydrion.hub.timeline.turnPage
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.*
import kotlinx.coroutines.runBlocking

class PackageReaderTest {
    private fun fixture() = requireNotNull(javaClass.getResourceAsStream("/android-format1-branch.zip"))
    @Test fun readsAndroidExportInTwoPagesWithoutChangingIt() = runBlocking {
        val file = Files.createTempFile("android-export", ".zip").toFile()
        try {
            fixture().use { input -> file.outputStream().use { input.copyTo(it) } }
            val before = sha(file.readBytes())
            val reader = readPackage(file)
            assertEquals("reader-sample", reader.thread)
            val first = reader.turnPage(TurnWindow.After(0), 1).single()
            val second = reader.turnPage(TurnWindow.After(first.cursor), 1).single()
            assertEquals(listOf("turn:q1", "turn:q2"), listOf(first.id, second.id))
            val reply = first.selected.single { it.role == Role.Assistant }
            assertEquals("636ecea7-f477-4120-b5c3-e220701f4483", reply.selection.sourceId)
            assertEquals(1, reply.selection.version)
            assertTrue(reply.copied)
            assertFalse(first.complete)
            assertTrue(second.complete)
            assertEquals("local-answer", second.selected.single { !it.copied }.selection.sourceId)
            assertTrue(reader.turnPage(TurnWindow.After(second.cursor), 1).isEmpty())
            assertEquals(before, sha(file.readBytes()))
        } finally { Files.delete(file.toPath()) }
    }

    @Test fun rejectsChangedMemberBeforeReturningProjection() {
        val file = Files.createTempFile("changed-export", ".zip").toFile()
        try {
            ZipInputStream(fixture()).use { input ->
                ZipOutputStream(file.outputStream()).use { output ->
                    while (true) {
                        val entry = input.nextEntry ?: break
                        output.putNextEntry(ZipEntry(entry.name))
                        input.copyTo(output)
                        if (entry.name == "rows/chat_revision") output.write(0)
                        output.closeEntry()
                    }
                }
            }
            assertFailsWith<IllegalArgumentException> { readPackage(file) }
        } finally { Files.delete(file.toPath()) }
    }
}
