package io.hydrion.hub.ui.messages

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.roundToIntRect
import io.hydrion.hub.MainActivity
import io.hydrion.hub.ui.chrome.ChatHeaderLayout
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatEdgeFadeRenderTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun mirroredMasksTrackTheCapsulesAndReleaseBothScrollEndpoints() {
        val capsule = mutableStateOf<IntRect?>(null)
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                val list = rememberLazyListState()
                val bars = PaddingValues(top = 108.dp, bottom = 101.dp)
                Box(Modifier.padding(top = 32.dp)) {
                    // A white backing exposes the actual opacity of the black overlays.
                    LazyColumn(
                        Modifier.size(120.dp, 520.dp).testTag("fade-probe")
                            .chatEdgeFades(bars, list, Color.Black, EdgeFadeStyle.Chat, ChatHeaderLayout.TopPadding) {
                                capsule.value
                            }.background(Color.White),
                        state = list, contentPadding = bars,
                    ) { items(40) { Spacer(Modifier.height(64.dp)) } }
                }
            }
        }
        val probe = ui.onNodeWithTag("fade-probe")
        val bounds = probe.fetchSemanticsNode().boundsInWindow.roundToIntRect()
        fun px(dp: Int) = with(ui.density) { dp.dp.roundToPx() }
        fun check(top: Boolean, bottom: Boolean, composerTop: Int = 419, reach: Int = 48) {
            val frame = probe.captureToImage().toPixelMap()
            fun sample(y: Int, alpha: Float) {
                val actual = 1f - frame[frame.width / 2, y].red
                assertEquals("y=$y top=$top bottom=$bottom composerTop=$composerTop", alpha, actual, .012f)
            }
            sample(0, if (top) .95f else 0f)
            sample(frame.height - 1, if (bottom) .95f else 0f)
            for ((step, alpha) in listOf(.35f, .21f, .10f, .03f, 0f).withIndex()) {
                val distance = step * reach / 4
                sample(px(103 + distance), if (top) alpha else 0f)
                sample(px(composerTop - distance) - 1, if (bottom) alpha else 0f)
            }
            sample(px((103 + composerTop) / 2), 0f)
        }
        check(top = false, bottom = true)
        probe.performScrollToIndex(16)
        check(top = true, bottom = true)
        fun resize(top: Int) = ui.runOnIdle {
            capsule.value = IntRect(bounds.left, bounds.top + px(top), bounds.right, bounds.bottom - px(12))
        }
        resize(247)
        check(top = true, bottom = true, composerTop = 247, reach = 24)
        resize(352)
        check(top = true, bottom = true, composerTop = 352)
        probe.performScrollToIndex(39)
        check(top = true, bottom = false, composerTop = 352)
    }
}
