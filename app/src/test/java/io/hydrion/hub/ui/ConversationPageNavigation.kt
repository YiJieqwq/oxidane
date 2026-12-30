package io.hydrion.hub.ui

import android.view.View
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import io.hydrion.hub.MainActivity
import io.hydrion.hub.R
import kotlin.math.roundToInt
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.ComposeTestRule
import org.junit.Assert.assertTrue

// The scrolling chat paints under both floating surfaces. Scroll the control into the
// visible reading area before a real tap, even if Compose considers it already displayed.
internal fun ComposeTestRule.tapInChat(node: SemanticsNodeInteraction): SemanticsNodeInteraction {
    val top = onNodeWithTag("floating-header", true).fetchSemanticsNode().boundsInRoot.bottom
    val bottom = onNodeWithTag("composer-capsule", true).fetchSemanticsNode().boundsInRoot.top
    val y = node.performScrollTo().fetchSemanticsNode().boundsInRoot.center.y
    if (y !in top..bottom) onNodeWithTag("message-timeline")
        .performSemanticsAction(SemanticsActions.ScrollBy) { scroll -> assertTrue(scroll(0f, y - (top + bottom) / 2)) }
    assertTrue(node.fetchSemanticsNode().boundsInRoot.center.y in top..bottom)
    return node.assertIsEnabled().performTouchInput { click() }
}

/** Start above the composer, in the body of the current chat. */
internal fun ComposeTestRule.openConversationTimeline() {
    val editorTop = onNodeWithTag("composer-capsule", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top
    onNodeWithTag("conversation-pages").performTouchInput {
        val y = minOf(height * .28f, editorTop - 24f).coerceAtLeast(1f)
        swipe(Offset(width * .8f, y), Offset(width * .18f, y), 360)
    }
    onNodeWithTag("thread-timeline").assertIsDisplayed()
}

/** Swipe the timeline body to return without dismissing a raised keyboard first. */
internal fun ComposeTestRule.returnFromTimeline() {
    val editorTop = onNodeWithTag("composer-capsule", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top
    onNodeWithTag("thread-timeline").performTouchInput {
        val y = minOf(height * .28f, editorTop - 24f).coerceAtLeast(1f)
        swipe(Offset(width * .18f, y), Offset(width * .8f, y), 360)
    }
    onNodeWithTag("thread-timeline").assertDoesNotExist()
}

internal fun AndroidComposeTestRule<*, MainActivity>.openChatTools() {
    val sticker = hasContentDescription(activity.getString(R.string.chat_stickers))
    fun ime(height: Int) = runOnUiThread {
        val view = activity.findViewById<View>(android.R.id.content)
        val type = WindowInsetsCompat.Type.ime()
        ViewCompat.dispatchApplyWindowInsets(view, WindowInsetsCompat.Builder(ViewCompat.getRootWindowInsets(view)
            ?: WindowInsetsCompat.CONSUMED).setInsets(type, Insets.of(0, 0, 0, (height * density.density).roundToInt()))
            .setVisible(type, height > 0).build())
    }
    if (onAllNodes(sticker).fetchSemanticsNodes().isEmpty()) {
        onNode(hasSetTextAction() and hasTestTag("chat-draft-editor")).performClick()
        ime(240)
    }
    onNodeWithTag("header-more", true).performSemanticsAction(SemanticsActions.OnLongClick)
    ime(0)
    onNodeWithTag("chat-tools-page").assertIsDisplayed()
}

internal fun AndroidComposeTestRule<*, MainActivity>.openInteractionContext() {
    openChatTools()
    onNodeWithTag("panel-action:InteractionContext").performScrollTo().performClick()
    onNodeWithTag("agent-thread-context").performScrollTo().performClick()
    onNodeWithTag("context-usage-summary").assertExists()
}

internal fun AndroidComposeTestRule<*, MainActivity>.contextBack() {
    onNode(hasContentDescription(activity.getString(R.string.settings_back)) and
        hasAnyAncestor(hasTestTag("interaction-context-window"))).performClick()
}

internal fun AndroidComposeTestRule<*, MainActivity>.closeInteractionContext() {
    contextBack()
    onNodeWithContentDescription(activity.getString(R.string.settings_back)).performClick()
    onNodeWithTag("composer-panel-dismiss").performTouchInput { click(percentOffset(.5f, .04f)) }
}
