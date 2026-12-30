package io.hydrion.hub

import android.view.KeyEvent
import android.view.ViewConfiguration
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.hydrion.hub.model.HubViewModel
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatModelPickerAnchorTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()

    private fun bounds(tag: String) = screen.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    private val editor get() = screen.onNode(hasTestTag("chat-draft-editor") and hasSetTextAction())
    private val card get() = screen.onNodeWithTag("chat-model-card")
    private val trigger get() = screen.onNodeWithTag("chat-model-trigger")
    private val line get() = screen.onNodeWithTag("composer-editable-text", useUnmergedTree = true)

    private fun keyboardVisible() = screen.runOnUiThread {
        ViewCompat.getRootWindowInsets(screen.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true
    }

    private fun assertAboveComposer() {
        val composer = bounds("composer-capsule")
        val panel = card.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val density = screen.activity.resources.displayMetrics.density
        assertEquals("The whole card clears the composer", 11.5f * density, composer.top - panel.bottom, 2f)
        assertTrue(panel.top >= bounds("floating-header").bottom + 10 * density)
        assertTrue(bounds("chat-model-effort").bottom < composer.top)
        assertEquals(composer.center.x, bounds("chat-model-select").center.x, 1f)
        assertEquals(48f * density, composer.height, 2f)
        screen.onNodeWithTag("thread-indicator", true).assertIsDisplayed()
    }

    @Test fun floatingEffortClearsParkedAndKeyboardOpenMultilineDrafts() {
        val vm = screen.runOnIdle { ViewModelProvider(screen.activity)[HubViewModel::class.java] }
        val title = "picker-" + UUID.randomUUID().toString().take(8)
        val draft = "first line\nsecond line\nthird line"
        val id = screen.runOnIdle { vm.newConversation(); vm.state.value.current.id }
        screen.seedStoppedReply(vm, title)
        screen.runOnIdle { vm.setDraft(draft) }
        try {
            screen.runOnIdle { vm.newConversation() }
            screen.onNodeWithContentDescription(screen.activity.getString(R.string.header_sidebar)).performClick()
            screen.onNode(hasText(title) and hasContentDescription("Chat") and hasClickAction()).performClick()
            editor.assertIsNotFocused().assertTextEquals(draft)
            line.performTouchInput { click(center) }
            screen.waitUntil(15_000) { keyboardVisible() }
            card.assertDoesNotExist()
            repeat(2) {
                trigger.performTouchInput { click(center) }
                screen.waitUntil(15_000) { !keyboardVisible() }
                assertAboveComposer()
                screen.runOnIdle { assertEquals(draft, vm.state.value.draft.text) }
                screen.onNodeWithTag("effort-dismiss").performTouchInput { click(center) }
                card.assertDoesNotExist()
                screen.waitUntil(15_000) { keyboardVisible() }
                editor.assertIsFocused().assertTextEquals(draft)
            }
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            screen.waitUntil(15_000) { !keyboardVisible() }
            trigger.performTouchInput { click(center) }
            assertAboveComposer()
            screen.onNodeWithTag("effort-dismiss").performClick()
            screen.waitForIdle()
            assertTrue("A parked editor stays parked", !keyboardVisible())
            editor.assertTextEquals(draft)
            assertTrue("The full multiline editor returns", bounds("composer-editable-text").height > 40f * screen.density.density)
        } finally {
            screen.runOnIdle { vm.deleteConversation(id) }
        }
    }

    @Test fun tappingTheOldToolbarAreaDoesNotSendOrStartTheIme() {
        val vm = screen.runOnIdle { ViewModelProvider(screen.activity)[HubViewModel::class.java] }
        val previous = screen.runOnIdle { vm.state.value.draft.text }
        try {
            screen.runOnIdle { vm.setDraft("4111") }
            assertTrue("Start with a parked draft", !keyboardVisible())
            val send = bounds("chat-composer-send").center
            val before = screen.runOnIdle { vm.state.value.current.messages }
            trigger.performTouchInput { click(center) }
            assertAboveComposer()
            assertTrue(!bounds("chat-model-select").contains(send))
            val root = screen.onRoot()
            val origin = root.fetchSemanticsNode().boundsInRoot.topLeft
            root.performTouchInput { click(send - origin) }
            card.assertDoesNotExist()
            editor.assertIsNotFocused().assertTextEquals("4111")
            assertTrue(!keyboardVisible())
            screen.runOnIdle { assertEquals(before, vm.state.value.current.messages) }
        } finally { screen.runOnIdle { vm.setDraft(previous) } }
    }

    @Test fun aModelBrowserVisitRestoresTheSelectionAndOriginalKeyboard() {
        val vm = screen.runOnIdle { ViewModelProvider(screen.activity)[HubViewModel::class.java] }
        val previous = screen.runOnIdle { vm.state.value.draft.text }
        val selection = TextRange(2, 5)
        try {
            screen.runOnIdle { vm.setDraft("test input") }
            editor.performClick()
            screen.waitUntil(15_000) { keyboardVisible() }
            editor.performTextInputSelection(selection)
            trigger.performClick()
            screen.waitUntil(15_000) { !keyboardVisible() }
            assertAboveComposer()
            screen.onNodeWithTag("chat-model-select").performTouchInput { click(center) }
            screen.onNodeWithTag("chat-model-search-field").assertIsNotFocused()
            assertTrue(!keyboardVisible())
            screen.runOnUiThread { screen.activity.onBackPressedDispatcher.onBackPressed() }
            screen.waitUntil(15_000) { keyboardVisible() }
            editor.assertIsFocused().assertTextEquals("test input")
            assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
            editor.performTextInput("X")
            screen.runOnIdle { assertEquals("teXinput", vm.state.value.draft.text) }
        } finally { screen.runOnIdle { vm.setDraft(previous) } }
    }

    @Test fun withoutAPickerTheEditorUsesThePlatformTextSelectionGestures() {
        val vm = screen.runOnIdle { ViewModelProvider(screen.activity)[HubViewModel::class.java] }
        val previous = screen.runOnIdle { vm.state.value.draft.text }
        val text = "alpha bravo omega"
        val native = "reference-text-field"
        fun selections(field: SemanticsNodeInteraction, line: SemanticsNodeInteraction): Pair<TextRange, TextRange> {
            field.performClick()
            val layouts = mutableListOf<TextLayoutResult>()
            field.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val glyph = layouts.single().getBoundingBox(text.indexOf("bravo") + 2)
            val x = glyph.left + glyph.width * .25f
            fun selection() = field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange]
            field.performTextInputSelection(TextRange.Zero)
            line.performTouchInput {
                advanceEventTime(ViewConfiguration.getDoubleTapTimeout().toLong() + 1)
                doubleClick(Offset(x, centerY))
            }
            val doubleTapped = selection()
            field.performTextInputSelection(TextRange.Zero)
            line.performTouchInput {
                advanceEventTime(ViewConfiguration.getDoubleTapTimeout().toLong() + 1)
                longClick(Offset(x, centerY))
            }
            return doubleTapped to selection()
        }
        try {
            screen.runOnIdle { vm.setDraft(text) }
            screen.onNodeWithTag("chat-model-card").assertDoesNotExist()
            val actual = selections(screen.onNode(hasTestTag("chat-draft-editor") and hasSetTextAction()),
                screen.onNodeWithTag("composer-editable-text", useUnmergedTree = true))
            // Compare the same physical gestures with an undecorated editor on this Compose/Android version.
            screen.runOnUiThread {
                screen.activity.setContent {
                    var value by remember { mutableStateOf(TextFieldValue(text)) }
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        BasicTextField(value, { value = it }, Modifier.fillMaxWidth().testTag(native))
                    }
                }
            }
            val reference = screen.onNodeWithTag(native)
            val expected = selections(reference, reference)
            assertEquals("Unmodified double tap selection", expected.first, actual.first)
            assertEquals(TextRange(6, 11), expected.second)
            assertEquals("Native touch word selection remains reachable", expected.second, actual.second)
        } finally {
            screen.runOnIdle { vm.setDraft(previous) }
        }
    }

    @Test fun nextTapCanFocusTheRestoredEditor() {
        val vm = screen.runOnIdle { ViewModelProvider(screen.activity)[HubViewModel::class.java] }
        val previous = screen.runOnIdle { vm.state.value.draft.text }
        val editor = screen.onNode(hasTestTag("chat-draft-editor") and hasSetTextAction())
        try {
            screen.runOnIdle { vm.setDraft("first\nsecond\nthird") }
            val trigger = screen.onNodeWithTag("chat-model-trigger")
            trigger.performClick()
            assertAboveComposer()
            screen.onNodeWithTag("effort-dismiss").performTouchInput { click(center) }
            card.assertDoesNotExist()
            line.performTouchInput { click(center) }
            screen.waitUntil(15_000) { keyboardVisible() }
            editor.assertIsFocused()
        } finally {
            screen.mainClock.autoAdvance = true
            screen.runOnIdle { vm.setDraft(previous) }
        }
    }
}
