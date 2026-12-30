package io.hydrion.hub

import android.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.Mode
import io.hydrion.hub.model.RemoteModel
import io.hydrion.hub.provider.deepSeekProvider
import io.hydrion.hub.provider.route
import io.hydrion.hub.ui.messages.MessageStyleStore
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import androidx.compose.ui.test.performScrollToNode
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatModelPickerTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()

    private val editor get() = screen.onNode(hasTestTag("chat-draft-editor") and hasSetTextAction())
    private fun control(name: String) = screen.onNodeWithTag("chat-model-$name")
    private fun option(route: RemoteModel) = control("option:${route.providerId}/${route.modelId}")

    private fun softwareKeyboardIsOpen() = screen.runOnUiThread {
        val view = screen.activity.window.decorView
        val insets = ViewCompat.getRootWindowInsets(view)
        val ime = WindowInsetsCompat.Type.ime()
        val nav = WindowInsetsCompat.Type.navigationBars()
        view.hasWindowFocus() && insets != null && insets.isVisible(ime) &&
            insets.getInsets(ime).bottom > insets.getInsets(nav).bottom
    }

    @Test fun draggingPreviewsEffortUntilReleaseAndCancellationRestoresTheCommittedEffort() {
        val vm = screen.runOnIdle { ViewModelProvider(screen.activity)[HubViewModel::class.java] }
        val store = vm.providers
        val before = store.catalog.value
        val previous = requireNotNull(before.selectedEntry(Mode.Chat)).route
        val reason = RemoteModel("demo-chat", "demo-reason")
        val oldValues = before.overrides[reason].orEmpty()
        val appearance = MessageStyleStore.shared(screen.activity)
        val previousEffortColor = appearance.style.value.colorCodeReasoningEffort
        try {
            screen.runOnIdle {
                appearance.update { it.copy(colorCodeReasoningEffort = true) }
                store.configure(Mode.Chat, reason, oldValues + mapOf("effort" to "Low", "speed" to "Standard"))
            }
            editor.performTouchInput { click(center) }
            screen.waitUntil(15_000) { softwareKeyboardIsOpen() }
            // The keyboard can become visible before the toolbar enables its controls.
            screen.waitUntil(15_000) {
                screen.onAllNodes(hasTestTag("chat-model-trigger") and isEnabled() and hasClickAction())
                    .fetchSemanticsNodes().isNotEmpty()
            }
            control("trigger").assertIsDisplayed().performTouchInput { click(center) }
            screen.waitUntil(15_000) { !softwareKeyboardIsOpen() }
            val track = control("effort").assertIsDisplayed()
            val density = screen.activity.resources.displayMetrics.density
            val hit = track.fetchSemanticsNode().boundsInRoot
            assertTrue("The rail needs a 48dp touch width and vertical travel", hit.width >= 48f * density - 1f && hit.height > hit.width)
            val title = screen.onNodeWithTag("chat-model-effort-title", useUnmergedTree = true)
            val dock = control("select")
            val dockBounds = dock.fetchSemanticsNode().boundsInRoot
            fun assertEffort(titleRes: Int, committed: String) {
                val label = screen.activity.getString(titleRes)
                title.assertTextEquals(label)
                assertEquals(label, track.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
                assertEquals("Hydrion $label", dock.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
                val suffix = screen.onNode(hasText(label) and hasAnyAncestor(hasTestTag("chat-model-source-label")),
                    useUnmergedTree = true).assertIsDisplayed()
                val ink = suffix.captureToImage().asAndroidBitmap()
                val peakInk = (0 until ink.height).any { y -> (0 until ink.width).any { x ->
                    val pixel = ink.getPixel(x, y)
                    Color.blue(pixel) > 170 && Color.blue(pixel) - Color.red(pixel) > 50 &&
                        Color.red(pixel) - Color.green(pixel) > 30
                } }
                assertEquals(titleRes == R.string.chat_controls_high, peakInk)
                assertEquals(dockBounds.center, dock.fetchSemanticsNode().boundsInRoot.center)
                assertEquals(hit, track.fetchSemanticsNode().boundsInRoot)
                screen.runOnIdle { assertEquals(committed, store.selection(Mode.Chat).parameters["effort"]) }
            }

            // Both positions belong to Medium. A thumb that snaps while held cannot cover both in turn.
            fun dragWithinMedium(fraction: Float, other: Float) {
                track.performTouchInput { moveTo(Offset(centerX, height * fraction)) }
                assertEffort(R.string.chat_controls_medium, "Low")
                val image = track.captureToImage().asAndroidBitmap()
                fun hasThumbAt(y: Float): Boolean {
                    val pixel = image.getPixel(image.width / 2, (image.height * y).toInt())
                    return minOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel)) > 242
                }
                assertTrue("The thumb should follow the finger at $fraction", hasThumbAt(fraction))
                assertTrue("The opposite part of the rail should stay exposed", !hasThumbAt(other))
            }
            assertEffort(R.string.chat_controls_low, "Low")

            // Exercise the top and bottom edges outside the painted rail.
            track.performTouchInput { down(Offset(centerX, 2.dp.toPx())) }
            assertEffort(R.string.chat_controls_high, "Low")
            dragWithinMedium(.37f, .63f)
            dragWithinMedium(.63f, .37f)
            track.performTouchInput { moveTo(Offset(centerX, 2.dp.toPx())) }
            assertEffort(R.string.chat_controls_high, "Low")
            track.performTouchInput { up() }
            assertEffort(R.string.chat_controls_high, "High")

            // At the bottom, start inside the card's 14dp rounded outline.
            track.performTouchInput { down(Offset(centerX, height - 2.dp.toPx())) }
            assertEffort(R.string.chat_controls_low, "High")
            track.performTouchInput { moveTo(center) }
            assertEffort(R.string.chat_controls_medium, "High")
            track.performTouchInput { cancel() }
            assertEffort(R.string.chat_controls_high, "High")
            control("card").assertIsDisplayed()
            assertFalse("Dragging keeps the keyboard parked", softwareKeyboardIsOpen())
            screen.onNodeWithTag("effort-dismiss").performClick()
            screen.waitUntil(15_000) { softwareKeyboardIsOpen() }
            editor.assertIsFocused()
        } finally {
            screen.runOnIdle {
                appearance.update { it.copy(colorCodeReasoningEffort = previousEffortColor) }
                store.configure(Mode.Chat, reason, oldValues)
                if (previous != reason) store.configure(Mode.Chat, previous, before.overrides[previous].orEmpty())
            }
        }
    }

    @Test fun browsingProvidersDoesNotSwitchModelsUntilAPick() {
        val vm = screen.runOnIdle { ViewModelProvider(screen.activity)[HubViewModel::class.java] }
        val store = vm.providers
        val before = store.catalog.value
        val previous = requireNotNull(before.selectedEntry(Mode.Chat)).route
        val default = requireNotNull(before.defaultEntry(Mode.Chat))
        val reason = RemoteModel("demo-chat", "demo-reason")
        val mini = RemoteModel("demo-chat", "demo-quick")
        val deepSeek = RemoteModel(deepSeekProvider.id, deepSeekProvider.models.first().id)
        val originalDraft = vm.state.value.draft.text
        try {
            screen.runOnIdle {
                store.configure(Mode.Chat, reason, before.overrides[reason].orEmpty())
                vm.setDraft("model picker")
            }
            fun currentTrigger() = control("select").fetchSemanticsNode().config[SemanticsProperties.StateDescription]
            control("trigger").performClick()
            control("select").performClick()
            option(reason).assertIsSelected()
            option(mini).assertIsDisplayed()
            control("results").performScrollToNode(hasTestTag("chat-model-option:${deepSeek.providerId}/${deepSeek.modelId}"))
            option(deepSeek).assertIsDisplayed().assertIsNotSelected()
            screen.runOnIdle { assertEquals(reason, store.catalog.value.active[Mode.Chat]) }
            option(deepSeek).performClick()
            screen.runOnIdle { assertEquals(deepSeek, store.catalog.value.active[Mode.Chat]) }
            val networkParameters = store.selection(Mode.Chat).parameters
            control("fast").assertIsNotEnabled().performTouchInput { click(center) }
            control("ultrafast").assertDoesNotExist()
            screen.runOnIdle { assertEquals(networkParameters, store.selection(Mode.Chat).parameters) }
            control("select").performClick()
            control("results").performScrollToNode(hasTestTag("chat-model-option:${deepSeek.providerId}/${deepSeek.modelId}"))
            option(deepSeek).assertIsSelected()
            control("results").performScrollToNode(hasTestTag("chat-model-option:${reason.providerId}/${reason.modelId}"))
            screen.runOnIdle { assertEquals(deepSeek, store.catalog.value.active[Mode.Chat]) }
            option(reason).performClick()

            assertCardTargetsStaySeparate()
            control("select").performTouchInput { click(Offset(2.dp.toPx(), center.y)) }
            control("list").assertIsDisplayed()
            control("search-field").assertIsDisplayed()
            assertTrue("Browsing from a parked draft keeps the keyboard down", !softwareKeyboardIsOpen())
            control("search-clear").assertDoesNotExist()
            // The centre of the full-window backdrop lies behind a model row.
            screen.onNodeWithTag("composer-panel-dismiss").performTouchInput {
                click(Offset(centerX, 72.dp.toPx()))
            }
            control("list").assertDoesNotExist()
            editor.assertTextEquals("model picker").assertIsNotFocused()
            control("trigger").performClick()
            val effort = control("effort").assertIsDisplayed()
            val initial = store.selection(Mode.Chat).parameters
            val range = effort.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
            val otherEnd = if (range.current == range.range.start) range.range.endInclusive else range.range.start
            effort.performSemanticsAction(SemanticsActions.SetProgress) { it(otherEnd) }
            screen.runOnIdle { assertNotEquals(initial["effort"], store.selection(Mode.Chat).parameters["effort"]) }
            control("fast").assertIsEnabled().performTouchInput { click(center) }
            val expectedSpeed = if (initial["speed"] == "Fast") "Standard" else "Fast"
            screen.runOnIdle { assertEquals(expectedSpeed, store.selection(Mode.Chat).parameters["speed"]) }

            control("select").performClick()
            option(mini).performClick()
            screen.runOnIdle { assertEquals(mini, store.catalog.value.active[Mode.Chat]) }
            assertEquals(store.selection(Mode.Chat).label, currentTrigger())
            control("card").assertIsDisplayed()
            val fixed = control("effort").assertIsDisplayed().fetchSemanticsNode().config
            assertFalse(SemanticsActions.SetProgress in fixed)
            assertFalse(SemanticsProperties.ProgressBarRangeInfo in fixed)
            control("fast").assertIsNotEnabled()
            control("reset").assertIsNotEnabled()
            control("select").performClick()
            option(reason).performClick()
            control("reset").performClick()
            screen.runOnIdle {
                assertEquals(default.route, store.catalog.value.selectedEntry(Mode.Chat)?.route)
                val expected = before.parameters(default.first, emptyMap())
                assertEquals(expected, store.catalog.value.parameters(default.first, default.second))
            }
        } finally {
            screen.runOnIdle {
                val touched = (listOf(reason, mini, deepSeek, default.route).distinct() - previous) + previous
                for (route in touched) store.configure(Mode.Chat, route, before.overrides[route].orEmpty())
                vm.setDraft(originalDraft)
            }
        }
    }

    @Test fun aConfiguredFastOverrideCannotEnableAnUnwiredHttpSpeedControl() {
        val vm = screen.runOnIdle { ViewModelProvider(screen.activity)[HubViewModel::class.java] }
        val store = vm.providers
        val before = store.catalog.value
        val previous = requireNotNull(before.selectedEntry(Mode.Chat)).route
        val demo = before.entries(Mode.Chat).single { it.route == RemoteModel("demo-chat", "demo-reason") }.first
        // Deliberately reuse the local model ID and its declared speed choices under a real HTTP protocol.
        val remote = deepSeekProvider.copy(id = "picker-test-" + UUID.randomUUID(), name = "Picker test", models = listOf(demo))
        val active = RemoteModel(remote.id, demo.id)
        val originalDraft = vm.state.value.draft.text
        try {
            screen.runOnIdle {
                store.save(remote, "", null)
                store.configure(Mode.Chat, active, mapOf("speed" to "Fast"))
                vm.setDraft("do not send")
            }
            control("trigger").performClick()
            control("fast").assertIsNotEnabled().assertIsOff().performTouchInput { click(center) }
            control("ultrafast").assertDoesNotExist()
            screen.runOnIdle {
                assertEquals(active, store.catalog.value.active[Mode.Chat])
                assertEquals("Fast", store.catalog.value.overrides[active]?.get("speed"))
            }
        } finally {
            screen.runOnIdle {
                store.remove(remote.id)
                store.configure(Mode.Chat, previous, before.overrides[previous].orEmpty())
                vm.setDraft(originalDraft)
            }
        }
    }

    private fun assertCardTargetsStaySeparate() {
        val targets = listOf("select", "fast", "reset", "effort")
            .associateWith { control(it).fetchSemanticsNode().boundsInRoot }
        val density = screen.activity.resources.displayMetrics.density
        val minTarget = 48f * density - 1f
        val center = targets.getValue("select")
        val track = targets.getValue("effort")
        val title = screen.onNodeWithTag("chat-effort-readout", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue(title.bottom <= targets.getValue("fast").top)
        assertTrue(targets.getValue("fast").bottom <= targets.getValue("reset").top)
        assertTrue(targets.getValue("reset").bottom < center.top)
        assertTrue(track.bottom < center.top && track.height > track.width)
        val label = screen.onNodeWithTag("chat-model-source-label", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals("Label sits in the middle of its target", center.center.x, label.center.x, 1f)
        assertTrue(center.contains(label.center))
        assertFalse(track.overlaps(title))
        targets.entries.forEachIndexed { index, (name, box) ->
            assertTrue("$name has a 48dp touch target: $box", box.width >= minTarget && box.height >= minTarget)
            for ((otherName, otherBox) in targets.entries.drop(index + 1)) {
                assertTrue("Overlapping $name $box and $otherName $otherBox", !box.overlaps(otherBox))
            }
        }
    }

    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    @Test fun appBackFromGroupedListDismissesThePickerWithoutChangingEditing() {
        editor.performTouchInput { click(center) }
        screen.waitUntil(15_000) { softwareKeyboardIsOpen() }
        val active = screen.runOnIdle {
            val vm = ViewModelProvider(screen.activity)[HubViewModel::class.java]
            requireNotNull(vm.providers.catalog.value.selectedEntry(Mode.Chat)).route
        }
        val draft = "editable draft"
        val selection = TextRange(2, 6)
        editor.performTextReplacement(draft)
        editor.performTextInputSelection(selection)

        fun assertEditing() {
            screen.waitUntil(15_000) { softwareKeyboardIsOpen() }
            editor.assertIsFocused().assertTextEquals(draft)
            assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        }
        val triggerSize = control("trigger").fetchSemanticsNode().size
        val closedLabel = control("trigger").fetchSemanticsNode().config[SemanticsProperties.Text]
        val modelDescription = control("trigger").fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        control("trigger").performTouchInput { click(center) }
        screen.waitUntil(15_000) { !softwareKeyboardIsOpen() }
        control("card").assertIsDisplayed()
        assertEquals(modelDescription, control("select").fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        control("select").performTouchInput { click(center) }
        control("list").assertIsDisplayed()
        control("search-field").assertIsNotFocused()
        control("search-clear").assertDoesNotExist()
        val row = "chat-model-option:${active.providerId}/${active.modelId}"
        control("results").performScrollToNode(hasTestTag(row))
        option(active).assertIsSelected().performTouchInput { click(center) }
        control("card").assertIsDisplayed()
        assertFalse(softwareKeyboardIsOpen())
        // The whole model label, including its inset, opens the list.
        control("select").performTouchInput { click(Offset(5.dp.toPx(), centerY)) }
        control("list").assertIsDisplayed()
        control("search-field").assertIsNotFocused()
        control("results").performScrollToNode(hasTestTag(row))
        option(active).assertIsSelected()
        assertFalse(softwareKeyboardIsOpen())
        screen.runOnUiThread { screen.activity.onBackPressedDispatcher.onBackPressed() }
        screen.onNodeWithTag("chat-provider-list").assertDoesNotExist()
        control("list").assertDoesNotExist()
        control("search-field").assertDoesNotExist()
        control("card").assertDoesNotExist()
        assertEditing()
        assertEquals(closedLabel, control("trigger").fetchSemanticsNode().config[SemanticsProperties.Text])
        assertEquals(triggerSize, control("trigger").fetchSemanticsNode().size)

        control("trigger").performClick()
        screen.waitUntil(15_000) { !softwareKeyboardIsOpen() }
        val dock = control("select")
        val button = dock.fetchSemanticsNode().boundsInRoot
        val edge = Offset(3f * screen.density.density, button.height / 2f)
        dock.performTouchInput { down(edge); cancel() }
        control("list").assertDoesNotExist()
        control("card").assertIsDisplayed()
        screen.onNodeWithTag("effort-dismiss").performTouchInput { click(center) }
        control("card").assertDoesNotExist()
        assertEditing()
    }
}
