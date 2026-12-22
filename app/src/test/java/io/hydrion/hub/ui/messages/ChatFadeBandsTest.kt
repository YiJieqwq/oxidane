package io.hydrion.hub.ui.messages

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatFadeBandsTest {
    @Test fun chatReachesEquallyFarFromEachCapsuleAcrossImeAndDraftHeights() {
        for (scale in listOf(1f, 1.5f, 2.625f, 3f)) {
            for ((height, top) in listOf(869f to 768f, 520f to 402f, 520f to 352f)) {
                val bands = chatFadeBands(height * scale, 103f * scale, 101f * scale, top * scale,
                    (height - 12f) * scale, scale, EdgeFadeStyle.Chat)
                assertEquals(151f * scale, bands.topLength, .01f)
                assertEquals((top - 48f) * scale, height * scale - bands.bottomLength, .01f)
                assertEquals(103f * scale, bands.topLength * bands.headerStop, .01f)
                assertEquals(48f * scale, bands.bottomLength * bands.capsuleTopStop, .01f)
            }
        }
    }

    @Test fun shrinkingTheVisibleGapSharesTheRemainingSpaceEvenlyWithoutAHardCut() {
        for (gap in 72..216) {
            val top = 80f + gap
            val bands = chatFadeBands(410f, 80f, 0f, top, 398f, 1f, EdgeFadeStyle.Chat)
            val reach = ((gap - 96f) / 2f).coerceIn(0f, 48f)
            assertEquals(reach, (bands.topLength - 80f).coerceAtLeast(0f), .01f)
            assertEquals(reach, (top - (410f - bands.bottomLength)).coerceAtLeast(0f), .01f)
            assertTrue(410f - bands.topLength - bands.bottomLength >= 95.99f)
            assertTrue(bands.headerStop < 1f && bands.capsuleTopStop > 0f)
        }
    }

    @Test fun chatTracksTheDockDuringStaleImeFramesAndSkipsMissingBars() {
        fun bands(top: Float?, bottom: Float?) = chatFadeBands(520f, 103f, 118f, top, bottom, 1f, EdgeFadeStyle.Chat)
        val fallback = bands(null, null)
        assertEquals(166f, fallback.bottomLength, .01f)
        assertEquals(fallback, bands(768f, 817f))
        assertEquals(fallback, bands(402f, 401f))
        val empty = chatFadeBands(520f, 0f, 0f, null, null, 1f, EdgeFadeStyle.Chat)
        assertEquals(0f, empty.topLength, 0f)
        assertEquals(0f, empty.bottomLength, 0f)
    }

    @Test fun timelineKeepsItsFourAndTenDpReaches() {
        for (scale in listOf(1f, 2f, 3f)) {
            val bands = chatFadeBands(869f * scale, 108f * scale, 101f * scale, 768f * scale, 817f * scale,
                scale, EdgeFadeStyle.Timeline)
            assertEquals(112f * scale, bands.topLength, .01f)
            assertEquals(111f * scale, bands.bottomLength, .01f)
            assertEquals(108f * scale, bands.topLength * bands.headerStop, .01f)
            assertEquals(10f * scale, bands.bottomLength * bands.capsuleTopStop, .01f)
        }
    }

    private fun checkBands(height: Float, header: Float, top: Float, bottom: Float, density: Float) {
        val bands = chatFadeBands(height, header, height - top + 20f, top, bottom, density)
        val start = height - bands.bottomLength
        assertEquals(header + 56f * density, bands.topLength, .01f)
        assertEquals(header, bands.headerStop * bands.topLength, .01f)
        assertEquals(top - 28f * density, start, .01f)
        assertEquals(top, start + bands.capsuleTopStop * bands.bottomLength, .01f)
        assertEquals(bottom, start + bands.capsuleBottomStop * bands.bottomLength, .01f)
    }

    @Test fun normalViewportFadesTrackTheVisibleEdgesAcrossDensities() {
        checkBands(820f, 83f, 724f, 785f, 1f)
        checkBands(1640f, 166f, 1448f, 1570f, 2f)
    }

    @Test fun keyboardAndMultilineCapsulesUseTheirOwnMeasuredEdges() {
        checkBands(520f, 82f, 402f, 508f, 1f)
        checkBands(520f, 82f, 352f, 508f, 1f)
    }

    @Test fun missingAndStaleFramesFallBackToTheScaffoldBar() {
        val fallback = chatFadeBands(600f, 80f, 120f, null, null, 1f)
        assertEquals(148f, fallback.bottomLength, 0f)
        assertEquals(1f, fallback.capsuleBottomStop, 0f)
        for ((top, bottom) in listOf(-1f to 80f, 590f to 638f, 480f to 480f)) {
            assertEquals(fallback, chatFadeBands(600f, 80f, 120f, top, bottom, 1f))
        }
        assertEquals(0f, chatFadeBands(600f, 0f, 0f, null, null, 1f).bottomLength, 0f)
    }

    @Test fun crampedAndEmptyViewportsKeepAnUnshadedReadingBand() {
        for (style in EdgeFadeStyle.entries) for (height in listOf(0f, 60f, 175f, 240f)) {
            val bands = chatFadeBands(height, 86f, 130f, null, null, 1f, style)
            assertTrue(height - bands.bottomLength - bands.topLength >= height / 3f - .01f)
            assertTrue(bands.headerStop in 0f..1f && bands.capsuleTopStop in 0f..bands.capsuleBottomStop)
        }
    }
}
