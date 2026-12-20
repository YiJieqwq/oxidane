package io.hydrion.hub.ui

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.unit.IntRect
import io.hydrion.hub.ui.messages.MessageStyleStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import kotlin.math.abs

private val darkOutline = 0xFF393E44.toInt()
private val lightOutline = 0xFFC5CAD1.toInt()

/** A plain face reaches the single hairline on both sides. Ignore only the
 * partial coverage of a circle's outermost pixel, not the inner stroke. */
internal fun assertFlatChatEdges(frame: Bitmap, bounds: IntRect, name: String, x: Int = bounds.center.x,
    light: Boolean = false, density: Float = 1f) {
    val stroke = kotlin.math.ceil(density * .5f).toInt()
    val outline = if (light) lightOutline else darkOutline
    for (top in listOf(true, false)) {
        fun pixel(inset: Int) = frame.getPixel(x,
            if (top) bounds.top + inset else bounds.bottom - 1 - inset)
        val face = pixel(5)
        val edge = if (top) "top" else "bottom"
        for (inset in 0..4) {
            val actual = pixel(inset)
            val label = "$name $edge at $inset px"
            val expected = if (inset < stroke) outline else face
            if (bounds.width == bounds.height && inset <= stroke) {
                // At the centre, the rounded stroke covers nearly all of the pixel.
                for (shift in listOf(0, 8, 16)) {
                    fun channel(color: Int) = (color ushr shift) and 255
                    assertEquals(label, channel(expected).toDouble(), channel(actual).toDouble(), if (inset == 0) 6.0 else 2.0)
                }
            } else if (light && inset >= stroke) {
                // The light backdrop is dithered, even over a neutral canvas.
                for (shift in listOf(0, 8, 16)) {
                    assertEquals(label, ((face ushr shift) and 255).toDouble(), ((actual ushr shift) and 255).toDouble(), 1.0)
                }
            } else assertEquals(label, expected, actual)
        }
    }
}

internal fun assertHeaderGlassTint(face: Int, name: String, identity: Boolean = false) {
    val tint = Color.blue(face) - Color.red(face)
    val role = if (identity) 9 else 12 // surfaceContainerHigh / secondaryContainer on the neutral canvas
    assertTrue("$name M3 header over neutral content, B-R=$tint", abs(tint - role) <= 2)
}

internal fun assertComposerGlassTint(face: Int, name: String) {
    val tint = Color.blue(face) - Color.red(face)
    assertTrue("$name M3 input over neutral content, B-R=$tint", tint in 7..11)
}

internal fun assertGlassEditor(frame: Bitmap, bounds: IntRect, name: String) {
    val face = frame.getPixel(bounds.center.x, bounds.top + 5)
    assertComposerGlassTint(face, name)
    assertTrue("$name cool mid-tone", Color.green(face) in (Color.red(face) + 1) until Color.blue(face))
    // A moving backdrop changes the face, never the opaque perimeter.
    for (y in listOf(bounds.top, bounds.bottom - 1)) {
        assertEquals("$name outline at $y", darkOutline, frame.getPixel(bounds.center.x, y))
    }
}

// The style store survives activity recreation and is shared by tests in one Robolectric sandbox.
internal fun AndroidComposeTestRule<*, *>.withChatFinish(blue: Boolean, check: () -> Unit) {
    val styles = MessageStyleStore.shared(activity)
    val previous = styles.style.value.blueGlassHeader
    try {
        runOnIdle { styles.update { it.copy(blueGlassHeader = blue) } }
        check()
    } finally {
        runOnIdle { styles.update { it.copy(blueGlassHeader = previous) } }
    }
}
