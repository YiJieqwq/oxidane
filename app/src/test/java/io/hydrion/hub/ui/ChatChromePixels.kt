package io.hydrion.hub.ui

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.unit.IntRect
import io.hydrion.hub.ui.messages.MessageStyleStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import kotlin.math.abs

internal fun assertTwoPixelChatRim(frame: Bitmap, bounds: IntRect, name: String, rim: Int, fill: Int) {
    fun pixel(dy: Int) = frame.getPixel(bounds.center.x, bounds.top + dy)
    assertEquals("$name second pixel", rim, pixel(1))
    if (bounds.width != bounds.height) {
        assertEquals("$name first pixel", rim, pixel(0))
        val edge = Color.red(rim)
        val base = Color.red(fill)
        assertTrue("$name rim must be lighter than the face", edge > base)
        assertTrue("$name first inner transition", Color.red(pixel(2)) in (base + 1) until edge)
        assertTrue("$name second inner transition", Color.red(pixel(3)) in (base + 1) until Color.red(pixel(2)))
        assertEquals("$name fill", fill, pixel(4))
        return
    }
    // At the very top of a circle, Skia antialiases both sides of the curved stroke.
    fun distance(a: Int, b: Int) = maxOf(abs(Color.red(a) - Color.red(b)),
        abs(Color.green(a) - Color.green(b)), abs(Color.blue(a) - Color.blue(b)))
    assertTrue("$name first pixel is on the rim", distance(pixel(0), rim) < distance(pixel(0), fill))
    assertTrue("$name feathered inner rim", distance(pixel(2), fill) > distance(pixel(3), fill))
    assertEquals("$name solid fill", fill, pixel(5))
}

internal fun assertFaintGlassTint(face: Int, name: String) {
    val tint = Color.blue(face) - Color.red(face)
    assertTrue("$name faint cool tint over neutral content, B-R=$tint", tint in 3..7)
}

internal fun assertGlassEditor(frame: Bitmap, bounds: IntRect, name: String) {
    val face = frame.getPixel(bounds.center.x, bounds.top + 5)
    val rim = frame.getPixel(bounds.center.x, bounds.top)
    assertFaintGlassTint(face, name)
    assertTrue("$name cool mid-tone", Color.green(face) in (Color.red(face) + 1) until Color.blue(face))
    assertTrue("$name fine highlight", Color.blue(rim) > Color.blue(face))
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
