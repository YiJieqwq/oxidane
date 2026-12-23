package io.hydrion.hub.project

import io.hydrion.hub.model.Attachment
import io.hydrion.hub.model.Conversation
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.Role
import kotlin.test.*

class FileProjectTest {
    private val chat = Conversation(id = "selected-thread")
    private val binding = ProjectBinding(chat.id, "owner", "dev", 1)

    @Test fun grantsCannotFollowAnAliasOrARecreatedOwner() {
        assertTrue(binding.permits(chat, binding))
        assertFalse(binding.permits(chat, null))
        assertFalse(binding.permits(chat, binding.copy(generation = 3)))
        assertFalse(binding.permits(chat, binding.copy(instance = "imported")))
        assertFalse(binding.permits(chat, binding.copy(environmentId = "build")))
        assertFalse(binding.permits(chat.copy(id = "fork"), binding))
        assertFalse(binding.permits(chat.copy(panelActionsDenied = true), binding))
        assertFalse(binding.permits(chat.copy(archived = true), binding))
        assertFalse(binding.permits(chat.copy(environmentId = "legacy"), binding))
    }

    @Test fun manualUnbindAlsoDeniesTheCurrentMatchingGeneration() {
        val detached = binding.copy(enabled = false)
        assertFalse(detached.permits(chat, detached))
        assertFalse(binding.permits(chat, detached))
        assertFalse(binding.permits(chat, binding.copy(generation = 2, enabled = true)))
    }

    @Test fun revisionAndPositionAreBothRequiredEvenWithEqualIdsAndNames() {
        val item = Attachment("att", "同名.zip", uri = "content://test/1")
        val msg = Message(id = "slot", role = Role.User, attachments = listOf(item))
        val selection = ProjectAttachment(msg.id, msg.sourceId, 0, item)
        assertTrue(selection.matches(msg))
        assertFalse(selection.matches(msg.copy(id = "other")))
        assertFalse(selection.matches(msg.copy(sourceId = "other")))
        assertFalse(selection.matches(msg.copy(attachments = listOf(item.copy(uri = "content://test/2")))))
        assertFalse(selection.copy(ordinal = 1).matches(msg))
        assertFalse(selection.matches(msg.copy(role = Role.Assistant)))
    }

    @Test fun namesAreOneLiteralComponentAndCollisionNamesKeepTheExtension() {
        assertEquals("海边 散步.tar (2).gz", projectFileName("海边 散步.tar.gz", 2))
        assertEquals(".env (3)", projectFileName(".env", 3))
        assertEquals("文".repeat(85), projectFileName("文".repeat(85)))
        assertEquals("a%2Fb", projectFileName("a%2Fb"))
        for (bad in listOf("", " ", ".", "..", "../a", "a/b", "a\\b", "a\u0000b", "a\u202eb", "文".repeat(86)))
            assertFailsWith<IllegalArgumentException> { projectFileName(bad) }
        assertEquals("文".repeat(83) + " (2)", projectFileName("文".repeat(85), 2))
    }

    @Test fun collisionNumbersReserveUtf8BytesWithoutSplittingCharactersOrExtensions() {
        val prefix = "字".repeat(82)
        assertEquals("$prefix (2).txt", projectFileName("$prefix.txt", 2))
        assertEquals("$prefix (2).txt", projectFileName("${prefix}字.txt", 2))
        assertEquals("$prefix (10).txt", projectFileName("${prefix}字.txt", 10))
        assertEquals("字".repeat(81) + " (100).txt", projectFileName("${prefix}字.txt", 100))
        val extension = ".报告"
        val stem = "x".repeat(244)
        assertEquals("$stem (2)$extension", projectFileName(stem + "🥳" + extension, 2))
        for (cluster in listOf("a\u0301", "🇨🇳", "👍🏽", "👩‍💻", "👨‍👩‍👧‍👦")) {
            val base = "a".repeat(248 - cluster.encodeToByteArray().size)
            assertEquals("$base (2).txt", projectFileName("$base$cluster.txt", 2))
        }
        assertFailsWith<CharacterCodingException> { projectFileName("x\uD800.txt", 2) }
        for (invalid in listOf("字".repeat(86), "x." + "z".repeat(253)))
            assertFailsWith<IllegalArgumentException> { projectFileName(invalid, 2) }
    }

    @Test fun onlyProvedPublicationMayProduceAnOriginalReceipt() {
        assertEquals(ProjectOutcome.Cancelled, recoverProjectCopy(true, false))
        assertEquals(ProjectOutcome.Saved, recoverProjectCopy(false, true))
        assertEquals(ProjectOutcome.Unknown, recoverProjectCopy(true, true))
        assertEquals(ProjectOutcome.Unknown, recoverProjectCopy(false, false))
        assertEquals("/oxidane/environments/dev/workspace/result (2).txt",
            ProjectReceipt("op", "dev", 1, "v_2", "result (2).txt", 2, "digest", 1).destination)
    }
}
