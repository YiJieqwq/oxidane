package io.hydrion.hub.runtime

import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceTextFileTest {
    @get:Rule val temp = TemporaryFolder()
    private val workspace = ProotWorkspace(UUID.randomUUID().toString())
    private val target = WorkspaceFileTarget(UUID.randomUUID().toString(), workspace.id, "/workspace/docs/note.txt")
    private lateinit var files: ProotFiles
    private lateinit var doc: Path

    @Before fun createBoundFile() {
        assumeTrue(Files.newDirectoryStream(temp.root.toPath()).use { it is SecureDirectoryStream<*> })
        createManagedWorkspace(temp.root, workspace) {}
        files = ProotFiles(temp.root, null)
        val root = files.workspaceDirectory(workspace, "/workspace")
        doc = Files.createDirectory(root.resolve("docs")).resolve("note.txt")
        Files.write(doc, "original".toByteArray())
    }

    private fun open() = files.withWorkspaceFile(target) { it.preview(target)!! }
    private fun save(snapshot: WorkspaceTextSnapshot, value: String, permitted: () -> Boolean = { true }) =
        files.withWorkspaceFile(snapshot.target) { it.save(snapshot, value, permitted) }

    @Test fun changedPermissionOrRevokedActionLeavesOriginalAndNoStagingFile() {
        val snapshot = open()
        Files.setPosixFilePermissions(doc, PosixFilePermissions.fromString("r--------"))
        assertFalse(open().writable)
        assertThrows(AccessDeniedException::class.java) { save(snapshot, "new") }
        Files.setPosixFilePermissions(doc, PosixFilePermissions.fromString("rw-r-----"))
        var checks = 0
        assertThrows(AccessDeniedException::class.java) { save(snapshot, "revoked") { ++checks == 1 } }
        assertEquals("original", doc.toFile().readText())
        assertEquals(listOf("note.txt"), Files.newDirectoryStream(doc.parent).use { it.map { f -> f.fileName.toString() } })
        save(open(), "new")
        assertEquals("new", doc.toFile().readText())
        assertEquals("rw-r-----", PosixFilePermissions.toString(Files.getPosixFilePermissions(doc)))
    }

    @Test fun replacementDeletionAndRedirectedPathsCannotReceiveAnOlderDraft() {
        val snapshot = open()
        Files.move(doc, doc.resolveSibling("first.txt"))
        assertThrows(NoSuchFileException::class.java) { save(snapshot, "do not recreate") }
        assertFalse(Files.exists(doc))
        Files.write(doc, "original".toByteArray())
        assertThrows(WorkspaceFileConflict::class.java) { save(snapshot, "wrong entry") }
        val outside = Files.write(temp.newFolder("other").toPath().resolve("private.txt"), "other".toByteArray())
        Files.delete(doc)
        Files.createSymbolicLink(doc, outside)
        assertNull(files.withWorkspaceFile(target) { it.preview(target) })
        assertThrows(WorkspaceFileConflict::class.java) { save(snapshot, "wrong target") }
        Files.delete(doc)
        Files.createLink(doc, outside)
        assertNull(files.withWorkspaceFile(target) { it.preview(target) })
        Files.move(doc.parent, doc.parent.resolveSibling("old-docs"))
        Files.createSymbolicLink(doc.parent, outside.parent)
        assertThrows(IOException::class.java) { save(snapshot, "wrong parent") }
        assertThrows(IllegalArgumentException::class.java) {
            val escaped = target.copy(guestPath = "/workspace/../other/private.txt")
            files.withWorkspaceFile(escaped) { it.preview(escaped) }
        }
        assertEquals("other", outside.toFile().readText())
    }

    @Test fun unsupportedTextStaysMetadataOnlyAndInvalidDraftIsNeverWritten() {
        val snapshot = open()
        assertThrows(WorkspaceTextLimit::class.java) { save(snapshot, "x".repeat(128 * 1024 + 1)) }
        assertEquals("original", doc.toFile().readText())
        for (bytes in listOf(byteArrayOf(0xC3.toByte()), byteArrayOf(65, 0), ByteArray(128 * 1024 + 1))) {
            Files.write(doc, bytes)
            assertNull(files.withWorkspaceFile(target) { it.preview(target) })
        }
        Files.write(doc.resolveSibling("table.csv"), "name,count\nA,2".toByteArray())
        val table = target.copy(guestPath = "/workspace/docs/table.csv")
        assertFalse(files.withWorkspaceFile(table) { it.preview(table)!!.writable })
    }
}
