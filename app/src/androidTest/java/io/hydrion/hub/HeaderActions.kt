package io.hydrion.hub

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import android.view.KeyEvent
import androidx.test.platform.app.InstrumentationRegistry
import io.hydrion.hub.model.Mode

private fun AndroidComposeTestRule<*, MainActivity>.modeAction(mode: Mode) =
    hasAnyAncestor(isPopup()) and hasText(activity.getString(
        if (mode == Mode.Chat) R.string.drawer_chat else R.string.header_image_mode))

internal fun AndroidComposeTestRule<*, MainActivity>.switchHeaderMode(mode: Mode) {
    onNodeWithContentDescription(activity.getString(R.string.header_actions)).performTouchInput { click() }
    onNode(modeAction(mode)).assertIsDisplayed().performTouchInput { click() }
    onNodeWithTag("conversation-chip").assertTextContains(activity.getString(
        if (mode == Mode.Chat) R.string.header_new_chat else R.string.header_image_mode))
}

internal fun AndroidComposeTestRule<*, MainActivity>.assertModeLocked() {
    onNodeWithContentDescription(activity.getString(R.string.header_actions)).performTouchInput { click() }
    onNode(hasAnyAncestor(isPopup()) and hasText(activity.getString(R.string.drawer_new))).assertIsDisplayed()
    onNode(modeAction(Mode.Chat)).assertDoesNotExist()
    onNode(modeAction(Mode.Image)).assertDoesNotExist()
    InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
    waitForIdle()
}
