package io.hydrion.hub.timeline.qa

import android.Manifest
import android.content.pm.PackageManager
import android.os.Looper
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import io.hydrion.hub.R
import io.hydrion.hub.model.Generation
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.WorkspaceLoad
import io.hydrion.hub.model.isActive
import io.hydrion.hub.model.ToolCallState
import io.hydrion.hub.timeline.FactKind
import io.hydrion.hub.timeline.OutputChannel
import io.hydrion.hub.timeline.OutputDisplay
import io.hydrion.hub.timeline.ThreadTimeline
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
class TimelineRecoveryActivityTest {
    @get:Rule val screen = createAndroidComposeRule<TimelineRecoveryActivity>()

    private fun readyLauncher(): HubViewModel {
        val activity = screen.activity
        assertTrue(activity.packageName.endsWith(".timelineqa"))
        assertEquals(PackageManager.PERMISSION_DENIED, activity.checkSelfPermission(Manifest.permission.INTERNET))
        val vm = screen.runOnIdle { ViewModelProvider(activity)[HubViewModel::class.java] }
        screen.waitUntil(15_000) { shadowOf(Looper.getMainLooper()).idle(); vm.workspaceLoad.value == WorkspaceLoad.Ready }
        return vm
    }

    private fun send(prompt: String) {
        screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement(prompt)
        screen.onNodeWithContentDescription("发送消息").assertIsEnabled().performClick()
    }

    private fun openTimeline() {
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.conversation_timeline)).performClick()
    }

    @Test fun isolatedLauncherSendsOnlyFixtureResponsesAndShowsItsTimeline() {
        val vm = readyLauncher()
        send("complete")
        screen.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.state.value.current.messages.lastOrNull()?.let { it.prompt == "complete" && !it.status.isActive } == true
        }
        val completed = vm.state.value.current.messages.last()
        assertEquals(completed.error, Generation.Completed, completed.status)
        assertEquals("Completed fixture text.", completed.text)
        openTimeline()
        screen.waitUntil(15_000) {
            screen.onAllNodes(hasText("Completed") and hasAnyAncestor(hasTestTag("thread-timeline")),
                useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        screen.onNodeWithTag("thread-indicator", useUnmergedTree = true).performClick()
        screen.onNodeWithTag("thread-timeline").assertDoesNotExist()
        send("hold")
        try {
            screen.waitUntil(15_000) {
                shadowOf(Looper.getMainLooper()).idle()
                vm.state.value.current.messages.lastOrNull()?.let { it.status.isActive && it.text == "Saved partial text." } == true
            }
        } finally {
            screen.onNodeWithContentDescription("停止生成").performClick()
        }
    }

    @Test fun heldOutputStaysAtTheVisibleForceStopBarrierWhileLauncherIsBackgrounded() {
        val vm = readyLauncher()
        assertTrue(vm.state.value.current.messages.isEmpty())
        send("sample-output-hold")
        try {
            screen.waitUntil(15_000) {
                shadowOf(Looper.getMainLooper()).idle()
                vm.state.value.current.messages.lastOrNull()?.toolCalls?.singleOrNull()?.let {
                    it.name == "sample_progress" && it.state == ToolCallState.Running
                } == true
            }
            val chat = vm.state.value.current
            val turn = "turn:" + chat.messages.first().id
            val directory = File(screen.activity.noBackupFilesDir, "qa-threads/${chat.id}")
            openTimeline()
            val toggle = hasTestTag("preview-toggle:$turn")
            screen.waitUntil(15_000) { screen.onAllNodes(toggle, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            screen.onNode(toggle, useUnmergedTree = true).performClick()
            fun visible(text: String) = screen.onAllNodes(hasText(text) and hasAnyAncestor(hasTestTag("thread-timeline")),
                useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            // Drive the real fixture's delayed second batch on Robolectric's paused Android clock.
            screen.waitUntil(15_000) {
                shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
                visible("stdout · Sample ready") && visible("Latest output awaiting save")
            }
            screen.onNodeWithText("Latest output awaiting save", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
            screen.onNodeWithText("stdout · Sample ready", useUnmergedTree = true).assertIsDisplayed()
            assertTrue(visible("stderr · Output redacted") && visible("stdout · Output truncated"))
            assertFalse(visible("Execution completed"))

            fun checkCommittedPrefix() = runBlocking {
                ThreadTimeline.open(directory, chat.id).use { db ->
                    val at = db.watermark()
                    val facts = db.events(turn, at)
                    val execution = facts.single { it.kind == FactKind.TOOL_EXECUTION }
                    val chunks = requireNotNull(db.output(execution.id, at)).chunks
                    assertEquals(listOf(1L, 2L, 3L, 4L), chunks.map { it.number })
                    assertEquals(listOf(OutputChannel.STDOUT, OutputChannel.STDERR, OutputChannel.STDERR, OutputChannel.STDOUT),
                        chunks.map { it.channel })
                    assertEquals(listOf("Reading sample", "Checking sample"), chunks.take(2).map { it.text })
                    assertEquals(listOf(OutputDisplay.REDACTED, OutputDisplay.TRUNCATED), chunks.drop(2).map { it.display })
                    assertEquals(1, facts.count { it.kind == FactKind.DISPATCH })
                    assertFalse(facts.any { it.kind == FactKind.TOOL_RESULT || it.kind == FactKind.TOOL_DELIVERY ||
                        (it.kind == FactKind.ENTITY_END && it.parent == turn) })
                    at
                }
            }
            val barrier = checkCommittedPrefix()
            // Opening Android App info stops the Activity before the operator force-stops the process.
            // Exercise that first transition here. The crash-image test covers a separate process incarnation.
            screen.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS)
            assertEquals(barrier, checkCommittedPrefix())
            screen.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            screen.waitUntil(15_000) { visible("Latest output awaiting save") }
            assertEquals(barrier, checkCommittedPrefix())
        } finally {
            screen.activityRule.scenario.onActivity { vm.stop() }
        }
    }
}
