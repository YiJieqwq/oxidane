package io.hydrion.hub.timeline

import android.os.Looper
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import io.hydrion.hub.MainActivity
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.ModelProfile
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h869dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ProfileLiveHistoryTest : PlainChatFixture(createAndroidComposeRule<MainActivity>()) {
    @Test fun openProfileCountsIncomingTextBeforeCompletion() = liveHistory(openBeforeText = true)
    @Test fun openingDuringAReplyIncludesTheTextAlreadyVisible() = liveHistory(openBeforeText = false)

    private fun liveHistory(openBeforeText: Boolean) {
        // An opaque request field prevents a wire estimate. The fake stream never reports input usage.
        val model = ProviderModel("fixture", "Fixture", profile = ModelProfile(requestBody = """{"opaque":true}"""))
        val deliver = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val prompt = "问".repeat(21)
        val answer = "答".repeat(100)
        val vm = attach(isolatedApp(), null) { _, _, reply ->
            flow {
                emit(reply.copy(status = Generation.Generating))
                deliver.await()
                emit(reply.copy(status = Generation.Generating, text = answer))
                finish.await()
                emit(reply.copy(status = Generation.Completed, text = answer))
            }
        }
        fun awaitReply(status: Generation, text: String) = screen.waitUntil(12_000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.state.value.current.messages.lastOrNull()?.let { it.status == status && it.text == text } == true
        }
        fun openProfile() {
            screen.onNodeWithTag("conversation-chip", true).performTouchInput { click() }
            screen.onNodeWithTag("thread-context", true).assertIsDisplayed().performTouchInput { click() }
            screen.onNodeWithTag("profile-history-estimate", true).performScrollTo().assertIsDisplayed()
        }
        fun reading(expected: String): String {
            val row = hasAnyAncestor(hasTestTag("profile-history-estimate"))
            val estimate = row and hasText("≈", substring = true)
            try {
                screen.waitUntil(6_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    screen.onAllNodes(row and hasText(expected), true).fetchSemanticsNodes().isNotEmpty()
                }
            } catch (_: ComposeTimeoutException) {
                // Compare the actual live value and the settled value in the same assertion.
            }
            return screen.onNode(estimate, true).fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        }
        try {
            screen.runOnIdle {
                vm.providers.save(Provider("fixture", Mode.Chat, "Fixture", ChatProtocol.ResponsesHttp.label,
                    "https://fixture.invalid/v1", listOf(model)), "unit-test-only", model.id)
            }
            screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement(prompt)
            screen.onNodeWithContentDescription("发送消息").performClick()
            awaitReply(Generation.Generating, "")
            if (openBeforeText) {
                openProfile()
                assertEquals("≈21", reading("≈21"))
            }
            deliver.complete(Unit)
            awaitReply(Generation.Generating, answer)
            if (!openBeforeText) openProfile()
            val live = reading("≈121")
            val chat = vm.state.value.current
            assertTrue(chat.messages.last().status.isActive)
            assertEquals(121L, chat.messages.sumOf { it.visibleTextTokens() })
            val meter = requireNotNull(vm.inputReading(chat.id, vm.contextMessages(chat).last())?.value)
            assertNull(meter.estimate)
            assertNull(meter.reported)
            finish.complete(Unit)
            awaitReply(Generation.Completed, answer)
            val settled = reading("≈121")
            println("Visible history openBeforeText=$openBeforeText live=$live settled=$settled")
            assertEquals(listOf("≈121", "≈121"), listOf(live, settled))
        } finally {
            deliver.complete(Unit)
            finish.complete(Unit)
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }
}
