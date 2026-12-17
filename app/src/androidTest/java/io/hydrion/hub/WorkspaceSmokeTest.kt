package io.hydrion.hub

import androidx.compose.ui.semantics.SemanticsActions
import io.hydrion.hub.model.Mode
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.UUID
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkspaceSmokeTest {
    @get:Rule
    val screen = createAndroidComposeRule<MainActivity>()

    private fun assertNewChat() = screen.onNodeWithTag("conversation-chip")
        .assertIsDisplayed().assertTextContains(screen.activity.getString(R.string.header_new_chat))

    private fun awaitNode(matcher: SemanticsMatcher) {
        screen.waitUntil(timeoutMillis = 20_000) {
            screen.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun send(prompt: String) {
        val input = screen.onNodeWithContentDescription("消息输入框")
        input.performClick()
        input.performTextInput(prompt)
        screen.onNodeWithContentDescription("发送消息").assertIsEnabled()
            .performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun deleteCurrentImageConversation() {
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.header_actions)).performClick()
        screen.onNode(hasText(screen.activity.getString(R.string.drawer_delete)) and hasAnyAncestor(isPopup())).performClick()
        screen.onNodeWithText("删除").performClick()
        assertNewChat()
    }

    @Test
    fun emptyModeSwitchChatSendAndPinnedHistory() {
        val prompt = "冒烟对话-" + UUID.randomUUID().toString().take(8)
        assertNewChat()
        screen.onNodeWithContentDescription("发送消息").assertIsNotEnabled()
        screen.switchHeaderMode(Mode.Image)
        screen.switchHeaderMode(Mode.Chat)
        send(prompt)

        awaitNode(hasText("本地模拟回复", substring = true))
        screen.onNodeWithTag("conversation-chip").assertTextContains(prompt)
        screen.onNodeWithTag("header-assistant-avatar", true).assertIsDisplayed()
        screen.onAllNodes(hasText("上下文", substring = true)).assertCountEquals(0)
        screen.assertModeLocked()
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.header_sidebar)).performClick()
        screen.onNode(hasText(prompt) and hasContentDescription("Chat") and hasClickAction()).performTouchInput { longClick() }
        screen.onNodeWithText(screen.activity.getString(R.string.drawer_pin)).performClick()
        screen.onNodeWithText(screen.activity.getString(R.string.drawer_pinned)).assertIsDisplayed()
        screen.onNodeWithTag("drawer-new-chat").performClick()
        assertNewChat()
        screen.onNodeWithText(prompt).assertDoesNotExist()
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.header_sidebar)).performClick()
        // Now switch from the fresh draft back into the pinned, mode-locked conversation.
        screen.onNode(hasText(prompt) and hasContentDescription("Chat") and hasClickAction()).performClick()
        screen.assertModeLocked()
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.header_sidebar)).performClick()
        screen.onNode(hasText(prompt) and hasContentDescription("Chat") and hasClickAction()).performTouchInput { longClick() }
        val delete = hasText(screen.activity.getString(R.string.drawer_delete)) and hasClickAction()
        screen.onNode(delete).performClick()
        screen.onNode(delete).performClick()
        screen.onNodeWithText(prompt).assertDoesNotExist()
    }

    @Test
    fun imageGenerationAllowsReferenceOnlyFollowup() {
        val prompt = "冒烟图片-" + UUID.randomUUID().toString().take(8)
        screen.switchHeaderMode(Mode.Image)
        send(prompt)

        awaitNode(hasText("作为参考图"))
        screen.onNodeWithTag("conversation-chip").assertTextContains(prompt)
        screen.assertModeLocked()
        screen.onNodeWithText("作为参考图").performClick()
        screen.onNodeWithContentDescription("移除 参考图").assertExists()
        screen.onNodeWithContentDescription("发送消息").assertIsEnabled()
        screen.onNodeWithContentDescription("移除 参考图").performClick()
        screen.onNodeWithContentDescription("发送消息").assertIsNotEnabled()
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.header_sidebar)).performClick()
        screen.onNodeWithTag("drawer-new-chat").performClick()
        screen.switchHeaderMode(Mode.Image)
        screen.onNode(hasText(prompt) and hasClickAction()).assertIsDisplayed().performClick()
        deleteCurrentImageConversation()
    }
}
