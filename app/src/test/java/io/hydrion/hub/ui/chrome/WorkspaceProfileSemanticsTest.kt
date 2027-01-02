package io.hydrion.hub.ui.chrome

import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import io.hydrion.hub.R
import io.hydrion.hub.timeline.PlainChatFixture
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(sdk = [35], qualifiers = "en-rUS-w407dp-h915dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WorkspaceProfileSemanticsTest : PlainChatFixture() {
    @After fun close() { screen.activityRule.scenario.onActivity { owner.viewModelStore.clear() } }

    @Test fun filesOnlyIsExposedOnceAcrossProfileBindingChanges() = checkProfile("Files only")

    @Test @Config(qualifiers = "zh-rCN-w407dp-h915dp")
    fun chineseFilesOnlyIsExposedOnceAcrossProfileBindingChanges() = checkProfile("仅文件")

    private fun checkProfile(filesOnly: String) {
        val vm = attach(isolatedApp(), null) { _, _, _ -> error("No model request expected") }
        Snapshot.sendApplyNotifications()
        fun label(id: Int) = screen.activity.getString(id)
        assertEquals(filesOnly, label(R.string.project_files_only))
        val draft = "Unsent profile note"
        screen.onNode(hasTestTag("chat-draft-editor") and hasSetTextAction()).performTextReplacement(draft)
        fun awaitBinding(enabled: Boolean) = screen.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.currentProject.value?.enabled == enabled && screen.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()
        }
        awaitBinding(true)
        val initial = requireNotNull(vm.currentProject.value)
        screen.onNodeWithTag("status-environment", true).performTouchInput { click() }
        val row = screen.onNodeWithTag("profile-bind")
        fun inspect(bound: Boolean): Int {
            val action = label(if (bound) R.string.status_switch else R.string.panel_choose)
            val config = row.performScrollTo().assertIsDisplayed().assertIsEnabled().fetchSemanticsNode().config
            assertEquals(Role.Button, config[SemanticsProperties.Role])
            assertEquals(action, config[SemanticsActions.OnClick].label)
            val text = config[SemanticsProperties.Text].map { it.text }
            val state = config.getOrNull(SemanticsProperties.StateDescription)
            println("profile bound=$bound text=$text state=$state action=$action")
            assertEquals(if (bound) listOf(filesOnly, action) else listOf(action), text)
            if (!bound) assertEquals(label(R.string.panel_unbound), state)
            val files = screen.onNodeWithTag("profile-action:Files")
            if (bound) files.assertIsEnabled() else files.assertIsNotEnabled()
            assertEquals(draft, vm.state.value.draft.text)
            return (text + listOfNotNull(state)).count { it == filesOnly }
        }
        fun select(title: String, enabled: Boolean) {
            row.performTouchInput { click() }
            screen.onNode(hasText(title) and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
            awaitBinding(enabled)
        }
        val before = inspect(true)
        select(label(R.string.panel_clear_binding), false)
        val cleared = inspect(false)
        select(filesOnly, true)
        val restored = inspect(true)
        assertEquals(initial.copy(generation = initial.generation + 2), vm.currentProject.value)
        assertEquals(listOf(1, 0, 1), listOf(before, cleared, restored))
    }
}
