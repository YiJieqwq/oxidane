package io.hydrion.hub.model

import org.junit.Assert.assertEquals
import org.junit.Test

class StickerTokensTest {
    @Test fun keepsRepeatedValidCodesAndSourceOffsetsAcrossMarkdown() {
        val text = "🌙 [sticker:01-001][sticker:01-001]\r\n> **[sticker:1234567890-0123456789]**"
        assertEquals(listOf("01-001", "01-001", "1234567890-0123456789"), stickerCodesIn(text))
        assertEquals(listOf(text.indexOf('['), text.indexOf('[', text.indexOf('[') + 1), text.lastIndexOf('[')),
            stickerTokensIn(text).map { it.start })
        assertEquals(28, stickerCodesIn("[sticker:01-001]".repeat(28)).size)
    }

    @Test fun rejectsPartialInvalidEscapedAndLinkMarkers() {
        val text = "[sticker:1-001] [sticker:01-03] [sticker:12345678901-001] [sticker:02-12345678901] " +
            "[sticker:０１-001] [Sticker:01-001] [sticker: 02-003] \\[sticker:02-003] " +
            "[sticker:03-009](https://example.test) [link](https://example.test/[sticker:03-001]) " +
            "\\\\[sticker:07-123] [sticker:02-002"
        assertEquals(listOf("07-123"), stickerCodesIn(text))
    }

    @Test fun ignoresInlineCodeAndBothFenceTypesIncludingIncompleteStreamingBlocks() {
        val text = "`[sticker:04-001]` and `` `[sticker:04-002]` `` and `code\n[sticker:04-003]`\n" +
            "````example\n```\n[sticker:04-004]\n````\n[sticker:04-005]\n" +
            "  ~~~text\n[sticker:04-006]\n~~~~\n[sticker:04-007]\n```\n[sticker:04-008]"
        assertEquals(listOf("04-005", "04-007"), stickerCodesIn(text))
    }
}
