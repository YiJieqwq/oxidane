package io.hydrion.hub.ui.chrome

import android.content.res.Configuration
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import io.hydrion.hub.MainActivity
import io.hydrion.hub.model.Conversation
import io.hydrion.hub.model.Mode
import io.hydrion.hub.model.TokenUsage
import io.hydrion.hub.model.LocalAssistant
import io.hydrion.hub.R
import io.hydrion.hub.ui.composer.ConnectionInfo
import io.hydrion.hub.ui.composer.HeaderStatus
import io.hydrion.hub.ui.composer.LinkState
import io.hydrion.hub.ui.composer.rememberWorkspacePanel
import io.hydrion.hub.ui.theme.HydrionTheme
import java.util.Locale
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ConversationChipTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()

    @Test fun keepsTheAssistantBesideBothRowsAndCentresTheMeasuredPill() {
        val bound = Conversation(title = "A long conversation title for a shared writing workspace", environmentId = "sample")
        val empty = Conversation(title = "Unbound chat")
        val chat = mutableStateOf(empty)
        val language = mutableStateOf(Locale.ENGLISH)
        screen.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                val config = remember(language.value) { Configuration(activity.resources.configuration).apply { setLocale(language.value) } }
                val context = remember(config) { activity.createConfigurationContext(config) }
                CompositionLocalProvider(LocalContext provides context, LocalConfiguration provides config) {
                    HydrionTheme {
                        Box(Modifier.width(330.dp)) {
                            val current = chat.value
                            Header(mode = Mode.Chat, locked = true, title = current.title, pinned = false,
                                contextUsage = ContextUsage(TokenUsage(inputTokens = 123400), 150000), contextWindow = remember { ContextWindowState() },
                                assistant = LocalAssistant.Default,
                                status = { room ->
                                    HeaderStatus(current.environmentId, null,
                                        ConnectionInfo("WebSocket", "Offline", "Responses", LinkState.Idle),
                                        rememberWorkspacePanel(current.id), room) {}
                                },
                                onMode = {}, onDrawer = {}, onNew = {}, onRename = {}, onPin = {}, onFind = {}, onDelete = {})
                        }
                    }
                }
            }
        }
        val avatar = screen.onNodeWithTag("header-assistant-avatar", useUnmergedTree = true)
        val chip = screen.onNodeWithTag("conversation-chip")
        screen.onNodeWithText("Not bound", useUnmergedTree = true).assertDoesNotExist()
        screen.runOnIdle { language.value = Locale.SIMPLIFIED_CHINESE }
        screen.onNodeWithText("未绑定", useUnmergedTree = true).assertDoesNotExist()
        val chinese = screen.activity.createConfigurationContext(Configuration(screen.activity.resources.configuration)
            .apply { setLocale(Locale.SIMPLIFIED_CHINESE) })
        val ratio = chinese.getString(R.string.context_used_of, "123400", "150000")
        avatar.assertIsDisplayed().assert(hasStateDescription(chinese.getString(R.string.context_reported) + " · " + ratio))
        val identity = screen.onNodeWithTag("header-identity", true)
        val initial = identity.fetchSemanticsNode().boundsInRoot
        for (item in listOf(empty, bound, empty)) {
            screen.runOnIdle { chat.value = item }
            val title = chip.assertIsDisplayed().assertTextContains(item.title).fetchSemanticsNode().boundsInRoot
            val icon = avatar.fetchSemanticsNode().boundsInRoot
            val plate = identity.fetchSemanticsNode().boundsInRoot
            val detail = screen.onNodeWithTag("header-status", true).fetchSemanticsNode().boundsInRoot
            assertTrue(icon.right < title.left)
            assertEquals(title.left, detail.left, 1f)
            assertEquals(title.bottom, detail.top, 1f)
            assertEquals(icon.center.y, plate.center.y, 1f)
            assertEquals(initial.center.x, plate.center.x, 1f)
            if (item == empty) assertEquals(initial, plate)
            val layouts = mutableListOf<TextLayoutResult>()
            screen.onNodeWithText(item.title, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertEquals(item == bound, layouts.single().isLineEllipsized(0))
        }
    }
}
