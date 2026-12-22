package io.hydrion.hub.provider

import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import io.hydrion.hub.model.Mode
import io.hydrion.hub.timeline.PlainChatFixture
import io.hydrion.hub.ui.theme.HydrionTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(sdk = [35], qualifiers = "en-rUS-w407dp-h915dp-night-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LocalModelPickerTest : PlainChatFixture() {
    @Test fun disclosureKeepsTheFirstPresetInPlaceAndTheImportedListLazy() {
        val models = List(300) { ProviderModel("import-$it", "Installed $it") }
        val provider = Provider("fixture", Mode.Chat, "Fixture", "local", "", models)
        screen.runOnIdle {
            screen.activity.setContent {
                HydrionTheme {
                    ProviderModelsTab(provider, emptySet(), { error("Unexpected edit") }, { error("Unexpected picker") },
                        fetchModels = { error("Unexpected network access") })
                }
            }
        }
        screen.onNodeWithText("Select model").performClick()
        val inPicker = hasAnyAncestor(isDialog())
        fun header(text: String) = screen.onNode(inPicker and hasText("$text ·", substring = true) and hasClickAction())
        fun model(name: String) = screen.onNode(inPicker and hasAnyAncestor(hasScrollToIndexAction()) and hasText(name),
            useUnmergedTree = true)
        val available = header("Available")
        val added = header("Added")
        val first = model(localModelChoices(provider, "").available.first().name)
        val origin = first.assertIsDisplayed().fetchSemanticsNode().positionInRoot
        available.performClick()
        first.assertDoesNotExist()
        val closed = added.fetchSemanticsNode().positionInRoot.y
        screen.mainClock.autoAdvance = false
        try {
            available.performClick()
            repeat(5) {
                screen.mainClock.advanceTimeByFrame()
                screen.waitForIdle()
            }
            assertEquals(origin, first.assertIsDisplayed().fetchSemanticsNode().positionInRoot)
            val moving = added.fetchSemanticsNode().positionInRoot.y
            available.performClick()
            screen.mainClock.advanceTimeBy(700)
            first.assertDoesNotExist()
            assertEquals(closed, added.fetchSemanticsNode().positionInRoot.y, 1f)
            assertTrue(moving > closed)
        } finally { screen.mainClock.autoAdvance = true }
        added.performClick()
        model("Installed 0").assertDoesNotExist()
        added.performClick()
        model("Installed 0").assertIsDisplayed()
        model("Installed 299").assertDoesNotExist()
        val list = screen.onNode(inPicker and hasScrollToIndexAction())
        list.performScrollToKey("configured/import-299")
        model("Installed 299").assertIsDisplayed()
        model("Installed 0").assertDoesNotExist()
        list.performScrollToIndex(0)
        screen.onNode(inPicker and hasSetTextAction()).performTextReplacement("Installed 299")
        available.assertDoesNotExist()
        model("Installed 299").assertIsDisplayed()
    }
}
