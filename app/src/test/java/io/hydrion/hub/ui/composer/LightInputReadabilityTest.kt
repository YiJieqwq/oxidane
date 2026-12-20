package io.hydrion.hub.ui.composer

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.roundToIntRect
import androidx.core.graphics.ColorUtils
import androidx.core.view.drawToBitmap
import androidx.lifecycle.ViewModelProvider
import io.hydrion.hub.MainActivity
import io.hydrion.hub.model.Conversation
import io.hydrion.hub.model.HubState
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.Mode
import io.hydrion.hub.provider.ChatTriggerLabel
import io.hydrion.hub.ui.ConversationSurface
import io.hydrion.hub.ui.chrome.rememberChatBackdrop
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.MessageStyle
import io.hydrion.hub.ui.messages.MessageTone
import io.hydrion.hub.ui.theme.HydrionTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w400dp-h869dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LightInputReadabilityTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()

    @Test fun glassInputHasLegibleControls() = checkInput(glass = true)
    @Test fun solidInputHasLegibleControls() = checkInput(glass = false)

    private fun checkInput(glass: Boolean) {
        val waiting = mutableStateOf(false)
        val image = HubState(current = Conversation(mode = Mode.Image))
        screen.activityRule.scenario.onActivity { activity ->
            val vm = ViewModelProvider(activity)[HubViewModel::class.java]
            activity.setContent {
                HydrionTheme {
                    val style = MessageStyle(tone = MessageTone.Light, blueGlassHeader = glass)
                    CompositionLocalProvider(LocalMessageStyle provides style) {
                        ConversationSurface(Modifier.fillMaxSize(), Alignment.Center) {
                            val colors = MaterialTheme.colorScheme
                            val backdrop = rememberChatBackdrop()
                            Spacer(Modifier.matchParentSize().then(backdrop?.source ?: Modifier).background(colors.background))
                            Column {
                                HubComposer(vm, image, ChatTriggerLabel("Image"), modelAvailable = true,
                                    fast = false, onConfigure = {}, onSend = {}, backdrop = backdrop)
                                // Render the actual controls without starting a microphone session.
                                DictationBar(level = { 0f }, onCancel = {}, onSave = {}, onSend = {},
                                    canSend = true, waiting = waiting.value, resultReady = !waiting.value,
                                    modifier = Modifier.background(colors.surfaceContainerHigh))
                            }
                        }
                    }
                }
            }
        }
        fun bounds(tag: String) = screen.onNodeWithTag(tag, true).assertIsDisplayed()
            .fetchSemanticsNode().boundsInWindow.roundToIntRect()
        val hint = screen.onNodeWithText("描述想生成的图片", useUnmergedTree = true).assertIsDisplayed()
            .fetchSemanticsNode().boundsInWindow.roundToIntRect()
        val offset = with(screen.density) { 12.dp.roundToPx() }
        for (finishing in listOf(false, true)) {
            screen.runOnIdle { waiting.value = finishing }
            val buttons = listOf("chat-composer-attach", "chat-dictation-cancel", "chat-dictation-save")
                .associateWith(::bounds)
            val frame = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
            try {
                val fill = frame.getPixel(hint.left - offset, hint.center.y)
                assertTrue("Expected a light image composer", ColorUtils.calculateLuminance(fill) > .5)
                val strokes = (hint.top until hint.bottom).sumOf { y ->
                    (hint.left until hint.right).count { x -> ColorUtils.calculateContrast(frame.getPixel(x, y), fill) >= 4.5 }
                }
                assertTrue("Image prompt has too few legible pixels ($strokes)", strokes >= 24)
                for ((tag, box) in buttons) {
                    val (x, y) = box.center
                    // All three glyphs cross their center. 12 dp stays inside the 16 dp face.
                    val contrast = ColorUtils.calculateContrast(frame.getPixel(x, y), frame.getPixel(x + offset, y))
                    assertTrue("$tag glass=$glass waiting=$finishing contrast=$contrast", contrast >= 3.0)
                }
            } finally {
                frame.recycle()
            }
        }
    }
}
