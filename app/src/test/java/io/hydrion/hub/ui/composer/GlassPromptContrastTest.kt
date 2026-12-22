package io.hydrion.hub.ui.composer

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.roundToIntRect
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.ViewModelProvider
import io.hydrion.hub.MainActivity
import io.hydrion.hub.R
import io.hydrion.hub.model.HubState
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.provider.ChatTriggerLabel
import io.hydrion.hub.ui.ConversationSurface
import io.hydrion.hub.ui.ThreadPageSearch
import io.hydrion.hub.ui.chrome.rememberChatBackdrop
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.MessageStyle
import io.hydrion.hub.ui.messages.MessageTone
import io.hydrion.hub.ui.theme.HydrionTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GlassPromptContrastTest {
    private val ui = createAndroidComposeRule<MainActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(IsolatedMessageStyles()).around(ui)

    @Test fun chatPromptOverMovingPhotos() = checkPrompt(timeline = false)
    @Test fun timelinePromptOverMovingPhotos() = checkPrompt(timeline = true)

    private fun checkPrompt(timeline: Boolean) {
        val state = HubState()
        val search = ThreadPageSearch().apply { totalTurns = 241 }
        val page = mutableStateOf(Color.Black)
        val tone = mutableStateOf(MessageTone.Dark)
        val glass = mutableStateOf(true)
        val sampled = mutableStateOf(true)
        val fraction = mutableFloatStateOf(if (timeline) 1f else 0f)
        ui.activityRule.scenario.onActivity { activity ->
            val vm = ViewModelProvider(activity)[HubViewModel::class.java]
            activity.setContent {
                HydrionTheme {
                    val style = MessageStyle(tone = tone.value, blueGlassHeader = glass.value)
                    CompositionLocalProvider(LocalMessageStyle provides style) {
                        ConversationSurface(Modifier.fillMaxSize(), Alignment.Center) {
                            val backdrop = if (sampled.value) rememberChatBackdrop() else null
                            Box(Modifier.matchParentSize().then(backdrop?.source ?: Modifier).background(page.value))
                            HubComposer(vm, state, ChatTriggerLabel("Test"), modelAvailable = true, fast = false,
                                onConfigure = {}, onSend = {}, backdrop = backdrop, timelineSearch = search,
                                pageSearch = search.takeIf { timeline && fraction.floatValue == 1f },
                                timelineFraction = fraction.floatValue)
                        }
                    }
                }
            }
        }
        val label = if (timeline) ui.activity.getString(R.string.timeline_search_hint)
            else ui.activity.getString(R.string.chat_message_hint, state.composerAssistantName)
        fun sample(color: Color, expectedInk: Int? = null, progress: Float = if (timeline) 1f else 0f): Int {
            ui.runOnIdle { page.value = color; fraction.floatValue = progress }
            val box = ui.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
                .fetchSemanticsNode().boundsInWindow.roundToIntRect()
            // Use the composited window. A software view draw can omit the filtered backdrop.
            val shell = ui.onNodeWithTag("composer-capsule", useUnmergedTree = true)
            val origin = shell.fetchSemanticsNode().boundsInWindow.roundToIntRect().topLeft
            val frame = shell.captureToImage().asAndroidBitmap()
            try {
                fun pixel(x: Int, y: Int) = frame.getPixel(x - origin.x, y - origin.y)
                val fill = pixel(box.left - with(ui.density) { 4.dp.roundToPx() }, box.center.y)
                // Sample the drawn stems, not the nominal TextStyle or a single edge pixel.
                val ink = (box.top until box.bottom).flatMap { y ->
                    (box.left until box.right).map { x -> pixel(x, y) }
                }.groupingBy { it }.eachCount().filterValues { it >= 24 }.keys
                    .maxBy { ColorUtils.calculateContrast(it, fill) }
                val ratio = ColorUtils.calculateContrast(ink, fill)
                val note = "$label $progress on $color glass=${glass.value} sampled=${sampled.value}" +
                    " ink=${ink.toUInt().toString(16)} fill=${fill.toUInt().toString(16)} contrast=$ratio"
                println(note)
                assertTrue(note, ratio >= 4.5)
                if (expectedInk != null) for (shift in listOf(0, 8, 16)) {
                    fun channel(rgb: Int) = ((rgb ushr shift) and 255).toDouble()
                    assertEquals(note, channel(expectedInk), channel(ink), 1.0)
                } else if (progress == 0f || progress == 1f) {
                    val channels = listOf(0, 8, 16).map { (ink ushr it) and 255 }
                    assertTrue(note, channels.max() - channels.min() <= 2)
                }
                return fill
            } finally { frame.recycle() }
        }
        val hint = 0xFFAFAFAF.toInt()
        val black = sample(Color.Black, hint)
        val white = sample(Color.White)
        assertTrue("A photo must still show through", (white and 255) - (black and 255) in 47..55)
        sample(Color.Cyan)
        sample(Color.Yellow)
        sample(Color.Magenta)
        sample(Color(0xFF00C000))
        sample(Color.White, progress = if (timeline) .99f else .01f)
        assertEquals(black, sample(Color.Black, hint))
        ui.runOnIdle { sampled.value = false }
        val fallback = sample(Color.White, hint)
        ui.runOnIdle { sampled.value = true; glass.value = false }
        assertEquals(fallback, sample(Color.Yellow, hint))
        ui.runOnIdle { tone.value = MessageTone.Light; glass.value = true }
        sample(Color.Black, 0xFF444E5F.toInt())
        sample(Color.White, 0xFF444E5F.toInt())
    }
}
