package io.hydrion.hub

import android.animation.ValueAnimator
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import io.hydrion.hub.provider.ChatModelPickerState
import io.hydrion.hub.provider.PickerBubbleFace
import io.hydrion.hub.provider.PickerBubbleLayout
import io.hydrion.hub.ui.LocalPickerComposerBounds
import io.hydrion.hub.ui.LocalPickerModelLabelBounds
import io.hydrion.hub.ui.LocalPickerModelTravelX
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.Mode
import io.hydrion.hub.model.RemoteModel
import io.hydrion.hub.provider.EffortFadeMillis
import io.hydrion.hub.provider.deepSeekProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class PickerBubbleMotionTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()
    private val clock get() = screen.mainClock
    private fun node(tag: String) = screen.onNodeWithTag(tag, useUnmergedTree = true)
    private fun bounds(tag: String) = node(tag).fetchSemanticsNode().boundsInRoot
    private fun shell() = bounds("chat-picker-bubble")

    // Retargeted tweens cover only the distance still visible on screen.
    private fun advanceIntoLeg(remainingDistance: Float = 1f) {
        repeat((EffortFadeMillis * remainingDistance * .4f / 16f).roundToInt().coerceAtLeast(1)) {
            clock.advanceTimeByFrame()
            screen.waitForIdle()
        }
    }

    private fun withParkedComposer(test: () -> Unit) {
        assumeTrue("The intermediate-frame checks need animations enabled", ValueAnimator.areAnimatorsEnabled())
        val vm = screen.runOnIdle { ViewModelProvider(screen.activity)[HubViewModel::class.java] }
        val store = vm.providers
        val before = store.catalog.value
        assumeTrue("This fixture exercises the chat composer", vm.state.value.current.mode == Mode.Chat)
        val oldDraft = vm.state.value.draft.text
        val model = deepSeekProvider.models.first().copy(id = "one", name = "Fixture")
        val provider = deepSeekProvider.copy(id = "bubble-test-${UUID.randomUUID()}",
            models = listOf(model) + List(14) { model.copy(id = "other-$it", name = "Other $it") })
        try {
            screen.runOnIdle {
                store.save(provider, "", null)
                store.configure(Mode.Chat, RemoteModel(provider.id, model.id), emptyMap())
                vm.setDraft("A parked draft")
            }
            screen.waitForIdle()
            test()
        } finally {
            clock.autoAdvance = true
            screen.runOnIdle {
                // An unpinned chat follows its default. Drop the fixture pin before removing its provider.
                before.active[Mode.Chat]?.let { store.configure(Mode.Chat, it, before.overrides[it].orEmpty()) }
                    ?: store.followChatDefault()
                store.remove(provider.id)
                vm.setDraft(oldDraft)
                assertEquals(before.active[Mode.Chat], store.catalog.value.active[Mode.Chat])
            }
        }
    }

    @Test fun reversingTheOpeningRetargetsTheVisibleBubbleWithoutReopeningTheOldControls() = withParkedComposer {
        val trigger = node("chat-model-trigger")
        val editor = bounds("composer-capsule")
        trigger.performClick()
        val card = shell()
        val dock = bounds("chat-model-select")
        assertTrue(card.height > dock.height * 3)
        node("effort-dismiss").performClick()
        node("chat-picker-bubble").assertDoesNotExist()
        clock.autoAdvance = false
        trigger.performClick()
        advanceIntoLeg()
        val opening = shell()
        assertEquals("The HUD fades without shrinking", card.width, opening.width, 1f)
        assertTrue(opening.top >= bounds("floating-header").bottom)
        node("effort-dismiss").performClick()
        // The editor is still folding when the tap is queued. Its last measure can
        // increase the available height until the first frame with the controls gone.
        clock.advanceTimeByFrame()
        screen.waitForIdle()
        val released = shell()
        assertEquals(opening.copy(bottom = released.bottom), released)
        assertTrue(released.bottom in opening.bottom..card.bottom)
        advanceIntoLeg(.45f)
        assertEquals("The fading rail must not chase the returning editor", released, shell())
        node("chat-model-select").assertDoesNotExist()
        assertEquals(editor.center.x, bounds("composer-capsule").center.x, 1f)
        clock.autoAdvance = true
        screen.waitForIdle()
        assertEquals(editor, bounds("composer-capsule"))
        trigger.performClick()
        assertEquals(card, shell())
        assertEquals(dock, bounds("chat-model-select"))
    }

    @Test fun fullHeightHudDoesNotFollowToolbarTravelAtQuarterFramesAndAfterInterrupting() {
        val browse = mutableStateOf(false)
        val progress = mutableFloatStateOf(0f)
        lateinit var neutralLabel: IntRect
        screen.runOnUiThread {
            screen.activity.setContent {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val w = constraints.maxWidth
                    val h = constraints.maxHeight
                    val capsule = IntRect(w / 16, h * 2 / 3, w * 15 / 16, h * 15 / 16)
                    neutralLabel = IntRect(w / 2, h * 5 / 6, w * 3 / 4, h * 7 / 8)
                    val p = progress.floatValue
                    val travel = (-80 * p).toInt()
                    val ime = (20 * p).toInt()
                    val picker = remember { ChatModelPickerState() }
                    CompositionLocalProvider(
                        LocalPickerComposerBounds provides capsule.translate(IntOffset(0, -ime)),
                        LocalPickerModelLabelBounds provides neutralLabel.translate(IntOffset(travel, -ime)),
                        LocalPickerModelTravelX provides travel,
                    ) {
                        PickerBubbleLayout(picker, if (browse.value) PickerBubbleFace.Label else PickerBubbleFace.Effort,
                            origin = null, hideForReturn = false, modelBrowseProgress = { progress.floatValue },
                            browsingModels = browse.value, listColor = Color.Gray, effortColor = Color.DarkGray,
                            effortBorder = Color.White, modifier = Modifier.fillMaxSize(), paneTitle = "Effort") {
                            Box(Modifier.height(96.dp))
                        }
                    }
                }
            }
        }
        screen.waitForIdle()
        val card = shell()
        fun sample(p: Float) {
            screen.runOnUiThread { progress.floatValue = p }
            screen.waitForIdle()
            if (p == 1f) {
                node("chat-picker-bubble").assertDoesNotExist()
                return
            }
            val actual = shell()
            assertEquals(card.left, actual.left, 1f)
            assertEquals(card.right, actual.right, 1f)
            assertEquals(card.height, actual.height, 1f)
            // The outgoing layer is frozen. A returning live page follows only the IME inset.
            assertTrue(actual.bottom in (card.bottom - 21f)..(card.bottom + 1f))
        }
        screen.runOnUiThread { browse.value = true }
        for (p in listOf(0f, .25f, .5f, .75f)) sample(p)
        screen.runOnUiThread { browse.value = false }
        for (p in listOf(.75f, .5f)) sample(p)
        screen.runOnUiThread { browse.value = true }
        for (p in listOf(.5f, .75f, 1f)) sample(p)
        screen.runOnUiThread { browse.value = false }
        for (p in listOf(.75f, .5f, .25f, 0f)) sample(p)
    }

    @Test fun openingTheFullModelsPageDismissesTheEffortShellAndAppBackLeavesNoHiddenPicker() = withParkedComposer {
        node("chat-model-trigger").performClick()
        val open = shell()
        clock.autoAdvance = false
        node("chat-model-select").performClick()
        repeat(8) { clock.advanceTimeByFrame(); screen.waitForIdle() }
        val closing = shell()
        assertEquals("The retiring HUD stays in place", open, closing)
        node("chat-model-card").assertDoesNotExist()
        clock.autoAdvance = true
        screen.waitForIdle()
        node("chat-model-list").assertIsDisplayed()
        node("chat-picker-bubble").assertDoesNotExist()
        val selected = screen.runOnIdle {
            ViewModelProvider(screen.activity)[HubViewModel::class.java].providers.catalog.value.active.getValue(Mode.Chat)
        }
        val row = "chat-model-option:${selected.providerId}/${selected.modelId}"
        node("chat-model-results").performScrollToNode(hasTestTag(row))
        node(row).performClick()
        node("chat-model-card").assertIsDisplayed()
        assertEquals(open.width, shell().width, 2f)
        node("chat-model-select").performClick()
        node("chat-model-list").assertIsDisplayed()
        node("chat-picker-bubble").assertDoesNotExist()
        screen.runOnUiThread { screen.activity.onBackPressedDispatcher.onBackPressed() }
        screen.waitForIdle()
        node("chat-model-card").assertDoesNotExist()
        node("chat-picker-bubble").assertDoesNotExist()
        node("chat-model-list").assertDoesNotExist()
        node("chat-model-trigger").performClick()
        node("chat-model-card").assertIsDisplayed()
    }
}
