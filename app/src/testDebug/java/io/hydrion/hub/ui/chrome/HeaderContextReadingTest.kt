package io.hydrion.hub.ui.chrome

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import io.hydrion.hub.model.Mode
import io.hydrion.hub.model.RequestInputEstimate
import io.hydrion.hub.model.TokenUsage
import io.hydrion.hub.ui.theme.HydrionTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HeaderContextReadingTest {
    @get:Rule val screen = createAndroidComposeRule<ComponentActivity>()

    @Test @Config(qualifiers = "zh-rCN-w360dp-h800dp-xhdpi")
    fun chineseInputStatusIsAnnouncedOnce() =
        checkReading("本轮请求输入", "未统计", "上限未知", "本地估算", "服务端实报")

    @Test @Config(qualifiers = "en-rUS-w360dp-h800dp-xhdpi")
    fun englishInputStatusIsAnnouncedOnce() =
        checkReading("This request’s input", "Not measured", "Limit unknown", "Local estimate", "Server reported")

    private fun checkReading(input: String, missing: String, limitUnknown: String, estimate: String, reported: String) {
        val current = mutableStateOf(ContextUsage(null, null))
        val profile = ThreadProfileState()
        val window = ContextWindowState()
        screen.setContent {
            HydrionTheme {
                Header(mode = Mode.Chat, locked = true, title = "Sample", pinned = false,
                    contextUsage = current.value, contextWindow = window, profile = profile, onMode = {},
                    onDrawer = {}, onNew = {}, onRename = {}, onPin = {}, onFind = {}, onDelete = {})
            }
        }
        fun expect(usage: ContextUsage, value: String) {
            screen.runOnIdle { current.value = usage }
            val reading = screen.onNodeWithTag("header-assistant-avatar").assertIsDisplayed()
                .fetchSemanticsNode().config[SemanticsProperties.StateDescription]
            println("AVATAR_STATE $reading")
            assertEquals("$input · $value", reading)
        }
        expect(ContextUsage(null, null), "$missing / $limitUnknown")
        expect(ContextUsage(TokenUsage(totalTokens = 0), 4096), "$missing / 4096")
        val local = RequestInputEstimate(9, 2, 1)
        expect(ContextUsage(null, 4096, local), "$estimate · 12 / 4096")
        expect(ContextUsage(TokenUsage(inputTokens = 0), 4096, local), "$reported · 0 / 4096")
        expect(ContextUsage(TokenUsage(inputTokens = 0), null), "$reported · 0 / $limitUnknown")
        expect(ContextUsage(null, 4096), "$missing / 4096")
    }
}
