package io.hydrion.hub.ui.composer

import android.app.Application
import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import android.provider.CalendarContract
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.graphics.ColorUtils
import androidx.core.view.drawToBitmap
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import io.hydrion.hub.ui.openInteractionContext
import io.hydrion.hub.ui.tapInChat
import io.hydrion.hub.ui.closeInteractionContext
import io.hydrion.hub.ui.contextBack
import io.hydrion.hub.ui.assertChatTextStyle
import io.hydrion.hub.ui.assertComposerGlassTint
import io.hydrion.hub.MainActivity
import io.hydrion.hub.R
import io.hydrion.hub.localtools.SkillDocument
import io.hydrion.hub.localtools.skillFile
import io.hydrion.hub.localtools.NoteType
import io.hydrion.hub.localtools.memoryFile
import io.hydrion.hub.localtools.McpDefinition
import io.hydrion.hub.localtools.mcpFile
import io.hydrion.hub.model.*
import io.hydrion.hub.ui.HydrionApp
import io.hydrion.hub.ui.messages.MessageStyleStore
import io.hydrion.hub.ui.messages.MessageTone
import io.hydrion.hub.ui.settings.assistantFeatureDirectory
import io.hydrion.hub.project.CopyResult
import io.hydrion.hub.project.ProjectAttachment
import io.hydrion.hub.provider.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.attribute.PosixFilePermissions
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer

private typealias WaitFailure = (String, Throwable) -> AssertionError

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w407dp-h915dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HostToolPanelTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()
    private lateinit var owner: ViewModelStoreOwner
    private lateinit var app: Application
    private lateinit var vm: HubViewModel
    private lateinit var files: Path
    private var chatStream: ChatStream = { _, _, _ -> error("No model request expected") }

    @Before fun start() {
        val host = screen.activity
        files = Files.createTempDirectory(host.cacheDir.toPath(), "panel-")
        app = object : Application() {
            init { attachBaseContext(host.applicationContext) }
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = files.toFile()
            override fun getSharedPreferences(name: String, mode: Int) = baseContext.getSharedPreferences(files.fileName.toString() + name, mode)
        }
        mountPanelHost()
    }

    private fun mountPanelHost(trace: DrawerTrace? = null) {
        owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        screen.runOnIdle {
            val factory = object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    HubViewModel(app) { protocol, request, reply -> chatStream(protocol, request, reply) } as T
            }
            vm = ViewModelProvider(owner, factory)[HubViewModel::class.java]
            trace?.expectedOwner = owner
        }
        awaitUi(::WorkspaceNotReady) { vm.workspaceLoad.value == WorkspaceLoad.Ready }
        screen.activityRule.scenario.onActivity { activity ->
            vm.setDraft("Panel draft")
            trace?.installing(activity)
            activity.setContent {
                CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                    HydrionApp()
                    trace?.ObserveMount()
                }
            }
        }
        // Replacing MainActivity's existing ComposeView content writes snapshot state.
        // Publish it before polling the project, which only the mounted UI subscribes to.
        Snapshot.sendApplyNotifications()
    }
    @After fun close() { screen.activityRule.scenario.onActivity { owner.viewModelStore.clear() } }

    private fun label(id: Int) = screen.activity.getString(id)
    private fun act(id: String) = screen.onNodeWithTag("panel-action:" + id)
    private fun tap(id: String, failure: WaitFailure? = null) {
        awaitUi(failure) { screen.onAllNodes(hasTestTag("panel-action:" + id) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        if (id in listOf("Environment", "Settings", "Files", "Terminal")) act(id).assertIsDisplayed().performTouchInput { click() }
        else act(id).performScrollTo().performClick()
    }
    private fun enable(id: String) {
        val tag = "panel-switch:" + id
        awaitUi { screen.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        screen.onNodeWithTag(tag).performScrollTo().assertIsOff().performClick().assertIsOn()
    }
    private fun dialogButton(id: Int) = screen.onNode(hasText(label(id)) and hasClickAction() and hasAnyAncestor(isDialog())).performClick()

    // Gradle's short failure log prints the exception type and line, omitting the message.
    private class WorkspaceNotReady(s: String, t: Throwable) : AssertionError(s, t)
    private class InitialProjectNotEnabled(s: String, t: Throwable) : AssertionError(s, t)
    private class RecreatedDraftNotObserved(s: String, t: Throwable) : AssertionError(s, t)
    private class DrawerHistoryNotObserved(s: String, t: Throwable) : AssertionError(s, t)
    private class ParkedDraftNotObserved(s: String, t: Throwable) : AssertionError(s, t)
    private class DetachedHistoryNotObserved(s: String, t: Throwable) : AssertionError(s, t)
    private class PickerActionNotEnabled(s: String, t: Throwable) : AssertionError(s, t)
    private class StaleChoiceWarningMissing(s: String, t: Throwable) : AssertionError(s, t)
    private class RestoredBindingNotObserved(s: String, t: Throwable) : AssertionError(s, t)
    private class ClearBindingNotObserved(s: String, t: Throwable) : AssertionError(s, t)
    private class FirstPeerBindingNotObserved(s: String, t: Throwable) : AssertionError(s, t)
    private class SettingsActionNotEnabled(s: String, t: Throwable) : AssertionError(s, t)
    private class ProjectDescriptionMissing(s: String, t: Throwable) : AssertionError(s, t)
    private class FilesOnlyBindingNotObserved(s: String, t: Throwable) : AssertionError(s, t)
    private class LatestPeerBindingNotObserved(s: String, t: Throwable) : AssertionError(s, t)
    private class EditedDraftNotPersisted(s: String, t: Throwable) : AssertionError(s, t)

    private class NoProjectRevision(t: Throwable) : Exception(t)
    private class NoProjectObserver(t: Throwable) : Exception(t)

    private fun awaitUi(failure: WaitFailure? = null, test: () -> Boolean) {
        var polls = 0
        try {
            screen.waitUntil(10000) {
                polls++
                shadowOf(Looper.getMainLooper()).idle()
                test()
            }
        } catch (timeout: ComposeTimeoutException) {
            if (failure == null) throw timeout
            val store = vm.threadStore
            val load = vm.workspaceLoad.value
            val chat = vm.state.value.current
            val project = if (load == WorkspaceLoad.Ready) vm.currentProject.value else null
            val revision = store?.projectRevision?.value
            val observers = store?.projectRevision?.subscriptionCount?.value
            // Preserve the original timeout. Surface missing publication/subscription in short logs too.
            val cause = when {
                load != WorkspaceLoad.Ready -> timeout
                revision == 0L -> NoProjectRevision(timeout)
                observers == 0 -> NoProjectObserver(timeout)
                else -> timeout
            }
            throw failure("10s, polls=$polls, mainIdle=${Looper.getMainLooper().queue.isIdle}, load=$load, " +
                "revision=${store?.revision?.value}, projectRevision=$revision, " +
                "observers=$observers, generation=${project?.generation}, " +
                "enabled=${project?.enabled}, sameThread=${project?.threadId == chat.id}, " +
                "hasContainer=${chat.environmentId != null}, hasNotice=${vm.notice.value != null}", cause)
        }
    }

    private fun waitForText(text: String, failure: WaitFailure? = null) =
        awaitUi(failure) { screen.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    private fun open() {
        screen.onNodeWithTag("header-more", true).assertIsEnabled().performSemanticsAction(SemanticsActions.OnLongClick)
        // The scrolling body exposes its semantics only after the composer finishes opening.
        val page = screen.onNodeWithTag("chat-tools-page")
        awaitUi { page.isDisplayed() }
        page.assertIsDisplayed()
        screen.onNodeWithTag("chat-tools-section:workspace", true).assertDoesNotExist()
        screen.onNodeWithTag("composer-environment").assertDoesNotExist()
    }

    private fun closeTools() {
        screen.runOnUiThread { screen.activity.onBackPressedDispatcher.onBackPressed() }
        screen.onNodeWithTag("chat-tools-page").assertDoesNotExist()
        screen.onNodeWithTag("header-status").assertIsDisplayed()
    }

    private fun workspace() {
        screen.onNodeWithTag("status-environment", true).assertHasClickAction().performSemanticsAction(SemanticsActions.OnLongClick)
        screen.onNodeWithTag("workspace-page", true).assertIsDisplayed()
        screen.onNodeWithTag("chat-tools-page").assertDoesNotExist()
    }

    private fun seedLegacyDenial() = screen.runOnIdle {
        vm.setPanelActionsDenied(vm.state.value.current.id, true)
        check(vm.state.value.current.panelActionsDenied)
    }

    private fun restoreActions() {
        val restore = screen.onNodeWithText(label(R.string.panel_restore_actions))
        restore.performScrollTo().assertIsDisplayed().performClick()
        restore.assertDoesNotExist()
        assertFalse(vm.state.value.current.panelActionsDenied)
    }

    private fun closeWorkspace() {
        screen.runOnUiThread { screen.activity.onBackPressedDispatcher.onBackPressed() }
        screen.onNodeWithTag("workspace-page", true).assertDoesNotExist()
    }

    private fun saveRuntimeName(name: String) {
        val field = hasSetTextAction() and hasText(label(R.string.runtime_name))
        screen.onNode(field).performTextReplacement(name)
        screen.onNode(hasText(label(R.string.settings_save)) and hasClickAction()).performScrollTo().performClick()
        // A disabled editor can still expose the typed name while the catalog is saving.
        // Wait for the saved row in the catalog, not the text inside the sheet.
        val row = hasText(name) and hasAnyAncestor(hasScrollToIndexAction()) and hasClickAction() and isEnabled()
        awaitUi { screen.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
        screen.onNode(row).assertIsDisplayed()
        screen.onNode(field).assertDoesNotExist()
    }

    @Test @Config(qualifiers = "zh-rCN-w407dp-h915dp")
    fun emptyChatHintFollowsTheAssistantSelectedInTheDrawer() {
        val other = screen.runOnIdle {
            vm.setDraft("")
            assertTrue(vm.addAssistant("月笺"))
            vm.state.value.assistants.last()
        }
        fun hint(value: String) = screen.onNode(hasAnyAncestor(hasTestTag("composer-capsule")) and hasText(value),
            useUnmergedTree = true)
        fun assertEditorType(node: SemanticsNodeInteraction, weight: Int) {
            val layouts = mutableListOf<TextLayoutResult>()
            node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val style = layouts.single().layoutInput.style
            assertChatTextStyle(style, weight = weight)
            assertEquals(24.sp, style.lineHeight)
        }
        assertEditorType(hint("问问HydrionHub").assertIsDisplayed(), 400)
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.header_sidebar)).performClick()
        screen.onNodeWithContentDescription(label(R.string.drawer_assistants)).performClick()
        screen.onNodeWithTag("assistant-row-" + other.id).performClick()
        awaitUi { vm.state.value.current.assistantId == other.id }
        assertEditorType(hint("问问月笺").assertIsDisplayed(), 400)
        hint("问问HydrionHub").assertDoesNotExist()
        val editor = hasTestTag("chat-draft-editor") and hasSetTextAction()
        screen.onNode(editor).performTextReplacement("一段草稿 · Draft")
        assertEditorType(screen.onNode(editor), 380)
        open()
        screen.onNodeWithTag("tools-search-field").assertDoesNotExist()
        hint("问问月笺").assertDoesNotExist()
        // The drawer-selected assistant's draft returns after a tap on the exposed scrim.
        screen.onNodeWithTag("composer-panel-dismiss").performTouchInput { click(percentOffset(.5f, .06f)) }
        awaitUi { screen.onAllNodesWithTag("chat-tools-page").fetchSemanticsNodes().isEmpty() }
        screen.onNode(editor).assertTextContains("一段草稿 · Draft").performTextClearance()
        assertEditorType(hint("问问月笺").assertIsDisplayed(), 400)
        val blank = vm.state.value.copy(assistants = listOf(other.copy(name = "  ")))
        assertEquals(LocalAssistant.Default.name, blank.composerAssistantName)
        assertEquals(LocalAssistant.Default.name, blank.copy(assistants = emptyList()).composerAssistantName)
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp")
    fun agentPanelOpensOnlyTheCurrentMemoryAndThreadContextAndPreservesTheDraft() =
        checkAgentConfiguration("Agent Configuration", "Control Panel", listOf("Basic", "Prompts", "Memory", "Custom"))

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp")
    fun agentConfigurationAndControlPanelUseTheCurrentThreadInChinese() =
        checkAgentConfiguration("智能体配置", "控制面板", listOf("基础", "提示词", "记忆", "自定义"))

    private fun checkAgentConfiguration(configurationTitle: String, panelTitle: String, tabs: List<String>) {
        val defaultId = screen.runOnIdle { vm.state.value.current.assistantId }
        screen.seedStoppedReply(vm, "Archived fixture ".repeat(28), "Offline fixture")
        screen.runOnIdle {
            assertTrue(vm.addAssistant("Garden agent"))
            vm.selectAssistant(vm.state.value.assistants.last().id)
        }
        screen.seedStoppedReply(vm, "Current fixture", "Offline fixture")
        screen.runOnIdle { vm.setDraft("Panel draft") }
        val initial = vm.state.value
        val chat = initial.current
        assertNotEquals(defaultId, chat.assistantId)
        val config = hasTestTag("assistant-detail-" + chat.assistantId)
        fun selectedTab(resource: Int) = screen.onNode(hasText(label(resource)) and hasAnyAncestor(config) and isSelected())
        fun leaveAgent() = screen.onNode(hasContentDescription(label(R.string.settings_back)) and hasAnyAncestor(config)).performClick()
        val noteFiles = screen.activity.assistantFeatureDirectory()
        runBlocking {
            for ((owner, note) in listOf(chat.assistantId to "Visible fixture note", defaultId to "Other fixture note")) {
                memoryFile(noteFiles, owner).update { it.copy(enabled = true).save(null, note, NoteType.Workflow) }
            }
        }
        runBlocking {
            for ((owner, name) in listOf(chat.assistantId to "garden-skill", defaultId to "default-skill")) {
                val skill = SkillDocument.parse("---\nname: $name\ndescription: Local fixture\n---\nSample text.")
                skillFile(noteFiles, owner).update { it.install(skill, null) }
            }
        }
        screen.onNodeWithTag("conversation-chip").performSemanticsAction(SemanticsActions.OnLongClick)
        screen.onNodeWithTag("thread-agent-configuration").performClick()
        screen.onNode(config).assertIsDisplayed()
        selectedTab(R.string.assistant_basic).assertIsDisplayed()
        screen.onNode(hasText(configurationTitle) and hasAnyAncestor(config)).assertIsDisplayed()
        screen.onNodeWithTag("assistant-detail-" + defaultId).assertDoesNotExist()
        val tab = SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Tab) and hasAnyAncestor(config)
        screen.onAllNodes(tab).assertCountEquals(4)
        val pageBounds = screen.onNode(config).getUnclippedBoundsInRoot()
        var previousEnd = pageBounds.left
        tabs.forEach { title ->
            val button = screen.onNode(tab and hasText(title)).assertIsDisplayed()
            val bounds = button.getUnclippedBoundsInRoot()
            assertTrue("$title fits in order", bounds.left >= previousEnd && bounds.right <= pageBounds.right)
            previousEnd = bounds.right
            val layouts = mutableListOf<TextLayoutResult>()
            button.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            assertEquals(1, layout.lineCount)
            assertEquals(title.length, layout.getLineEnd(0, visibleEnd = true))
            assertTrue("All glyphs in $title fit", layout.getLineLeft(0) >= 0f && layout.getLineRight(0) <= layout.size.width)
            assertFalse(layout.isLineEllipsized(0))
        }
        screen.onNode(tab and hasText(tabs[1])).performClick().assertIsSelected()
        screen.onNodeWithTag("assistant-system-prompt").assertIsDisplayed()
        screen.onNode(tab and hasText(tabs[3])).performClick().assertIsSelected()
        screen.onNodeWithText(label(R.string.agent_custom_request_scope)).assertIsDisplayed()
        for (title in listOf(R.string.settings_skill, R.string.settings_mcp)) {
            screen.onNode(hasText(label(title)) and hasAnyAncestor(config)).assertDoesNotExist()
        }
        leaveAgent()
        screen.onNode(hasTestTag("chat-draft-editor") and hasSetTextAction()).assertTextContains("Panel draft")
        open()
        val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
        screen.onNode(heading and hasText(label(R.string.panel_agent_context))).assertIsDisplayed()
        screen.onNode(heading and hasText(label(R.string.panel_agent_permissions))).performScrollTo().assertIsDisplayed()
        screen.onNodeWithText(panelTitle).assertIsDisplayed()
        fun closeExtension() = screen.onNode(hasContentDescription(label(R.string.settings_back)) and
            hasAnyAncestor(isDialog())).performClick()
        val noClick = !hasClickAction()
        val noSwitch = SemanticsMatcher.keyNotDefined(SemanticsProperties.ToggleableState)
        closeTools()
        workspace()
        screen.onNodeWithTag("chat-tools-group:workspace").assertDoesNotExist()
        screen.onNodeWithTag("chat-tools-group:shell").assertDoesNotExist()
        for (res in listOf(R.string.panel_network_access, R.string.panel_http_secrets)) {
            screen.onNode(hasText(label(res)) and hasAnyAncestor(hasTestTag("chat-tools-section:workspace")))
                .performScrollTo().assertIsDisplayed().assertTextContains(label(R.string.panel_not_available)).assert(noClick and noSwitch)
        }
        for (id in listOf("Environment", "Settings", "Files", "Terminal")) act(id).assertIsDisplayed()
        for (id in listOf("Path", "Info", "Permissions")) act(id).assertDoesNotExist()
        closeWorkspace()
        open()
        screen.onNodeWithTag("chat-tools-group:shell").performScrollTo().assertTextEquals("Oxidane Shell")
        val sections = listOf("shell", "agent-tools", "web", "image")
        for (id in sections) {
            screen.onNodeWithTag("chat-tools-group:$id").performScrollTo().assertIsDisplayed().assert(heading and noClick)
        }
        for (old in listOf("local", "mcp", "environment")) screen.onNodeWithTag("chat-tools-section:$old").assertDoesNotExist()
        for ((section, labels) in mapOf(
            "shell" to listOf(R.string.panel_cross_thread_records, R.string.panel_agent_messages, R.string.panel_agent_dispatch),
            "agent-tools" to listOf(R.string.panel_phone_use)
        )) {
            for (res in labels) {
                screen.onNode(hasText(label(res)) and hasAnyAncestor(hasTestTag("chat-tools-section:$section")))
                    .performScrollTo().assertIsDisplayed().assertTextContains(label(R.string.panel_not_available)).assert(noClick and noSwitch)
            }
        }
        for (id in listOf("Create", "Calendar", "Mcp", "Skills", "Time", "AskUser", "Browser")) {
            act(id).performScrollTo().assertIsDisplayed()
        }
        val toolGroup = hasAnyAncestor(hasTestTag("chat-tools-section:agent-tools"))
        for (id in listOf("Skills", "Mcp")) {
            screen.onAllNodesWithTag("panel-action:$id").assertCountEquals(1)
            act(id).assert(toolGroup).assertTextContains("Garden agent")
        }
        tap("Skills")
        waitForText("garden-skill")
        screen.onNodeWithText("default-skill").assertDoesNotExist()
        waitForText(label(R.string.skill_paste))
        screen.onNodeWithText(label(R.string.skill_paste)).performClick()
        screen.onNodeWithText("SKILL.md").assertIsDisplayed()
        screen.onNodeWithText(label(R.string.settings_cancel)).performClick()
        closeExtension()
        tap("Mcp")
        waitForText(label(R.string.mcp_add_fixture))
        screen.onNodeWithText(label(R.string.mcp_add_fixture)).performClick()
        waitForText(label(R.string.mcp_fixture))
        runBlocking {
            val added = mcpFile(noteFiles, chat.assistantId).read().servers.single()
            assertFalse(added.trusted)
            assertFalse(added.enabled)
            assertTrue(mcpFile(noteFiles, defaultId).read().servers.isEmpty())
        }
        closeExtension()
        act("InteractionContext").performScrollTo()
        assertTrue(act("InteractionContext").getUnclippedBoundsInRoot().top < act("PersistentMemory").getUnclippedBoundsInRoot().top)
        act("PersistentMemory").performScrollTo().assertTextContains(label(R.string.panel_persistent_memory_detail))
        tap("PersistentMemory")
        selectedTab(R.string.settings_memory).assertIsDisplayed()
        waitForText("Visible fixture note")
        screen.onNodeWithText("Visible fixture note").performScrollTo().assertIsDisplayed()
        screen.onNodeWithText("Other fixture note").assertDoesNotExist()
        leaveAgent()
        val list = screen.onNodeWithTag("chat-tools-page")
        act("Browser").performScrollTo().assertIsDisplayed()
        assertTrue(list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value() > 0f)
        act("InteractionContext").performScrollTo().assertTextContains(label(R.string.panel_interaction_context_detail))
        tap("InteractionContext")
        screen.onNodeWithTag("thread-info").assertDoesNotExist()
        selectedTab(R.string.assistant_basic).assertIsDisplayed()
        screen.onNodeWithTag("agent-thread-context").performScrollTo().performClick()
        screen.onNodeWithTag("context-usage-summary").assertIsDisplayed()
        val expected = "≈" + chat.messages.sumOf { it.visibleTextTokens() }
        val history = hasTestTag("context-visible-history") and hasText(expected)
        awaitUi { screen.onAllNodes(history).fetchSemanticsNodes().isNotEmpty() }
        screen.onNode(history).performScrollTo().assertIsDisplayed()
        screen.onNode(hasText(label(R.string.context_management)) and hasClickAction()).performScrollTo().performClick()
        screen.onNodeWithText(label(R.string.assistant_limit)).performScrollTo().assertIsDisplayed()
        screen.onNodeWithTag("interaction-context-window").assertDoesNotExist()
        leaveAgent()
        screen.onNodeWithTag("composer-panel-dismiss").performTouchInput { click(percentOffset(.5f, .04f)) }
        screen.onNode(hasTestTag("chat-draft-editor") and hasSetTextAction()).assertTextContains("Panel draft")
        assertEquals(chat.id, vm.state.value.current.id)
        assertEquals(initial.draft, vm.state.value.draft)
        assertEquals(chat.panelActionsDenied, vm.state.value.current.panelActionsDenied)
        assertEquals(initial.assistants, vm.state.value.assistants)
    }

    @Test fun containerDownloadOffersTheArm64UrlAndCancelLeavesTheFormAlone() {
        org.robolectric.shadows.ShadowBuild.setSupportedAbis(arrayOf("arm64-v8a", "armeabi-v7a"))
        workspace()
        tap("Settings")
        waitForText(label(R.string.container_add))
        screen.onNode(hasText(label(R.string.container_add)) and hasClickAction()).performClick()
        val fingerprint = hasSetTextAction() and hasText(label(R.string.runtime_expected))
        val existing = "a".repeat(64)
        screen.onNode(fingerprint).performTextReplacement(existing)
        screen.onNode(hasText(label(R.string.ubuntu_download)) and hasClickAction()).performScrollTo().performClick()
        val address = screen.onNode(hasSetTextAction() and hasText(label(R.string.ubuntu_download_url)))
        val confirm = screen.onNodeWithText(label(R.string.ubuntu_download_confirm))
        val expected = "https://cdimage.ubuntu.com/ubuntu-base/releases/26.04/release/ubuntu-base-26.04.1-base-arm64.tar.gz"
        address.assertTextContains(expected)
        address.performTextReplacement("http://invalid.example/base")
        confirm.assertIsNotEnabled()
        screen.onNodeWithText(label(R.string.ubuntu_download_reset)).performClick()
        address.assertTextContains(expected)
        screen.onNode(hasText(label(R.string.settings_cancel)) and hasAnyAncestor(hasAnyDescendant(hasText(
            label(R.string.ubuntu_download_url))) and isDialog())).performClick()
        address.assertDoesNotExist()
        screen.onNode(fingerprint).assertTextContains(existing)
        screen.onNodeWithText(label(R.string.ubuntu_archive_local)).assertHasClickAction()
        assertTrue(runBlocking { vm.environments.catalog() }.containers.isEmpty())
    }

    @Test fun firstSaveFromFilesOnlyWithAndroidHardLinksDenied() {
        val name = "栈桥与灯塔同名文件测试" + "合成行程".repeat(18) + ".txt"
        val second = name.dropLast(5) + " (2).txt"
        val contents = listOf("上午十点，在栈桥集合。", "下午两点，从灯塔出发。")
        assertEquals(253, name.toByteArray().size)
        assertEquals(254, second.toByteArray().size)
        val dir = Files.createDirectories(files.resolve("restored-attachments"))
        for ((i, content) in contents.withIndex()) {
            val file = "picked-fixture$i.txt"
            Files.write(dir.resolve(file), content.toByteArray())
            screen.runOnIdle {
                vm.setDraft(if (i == 0) "Quartz108A" else "Quartz108B")
                vm.addAttachment(Attachment("fixture-$i", name,
                    "content://${app.packageName}.images/restored/$file", mimeType = "text/plain"))
                vm.send("Local fixture", mapOf("speed" to "Fast"), search = "禁用", imageTool = "禁用")
            }
            screen.waitUntil(15_000) {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
                vm.state.value.current.messages.size == 2 * (i + 1) && !vm.state.value.isGenerating
            }
        }
        awaitUi { vm.currentProject.value?.enabled == true }
        val project = requireNotNull(vm.currentProject.value)
        fun tapTag(tag: String) {
            val node = screen.onNodeWithTag(tag)
            awaitUi { node.isDisplayed() }
            node.assertIsEnabled().performTouchInput { click() }
        }
        screen.onNodeWithTag("status-environment", true).performTouchInput { click() }
        awaitUi { screen.onAllNodes(hasTestTag("profile-action:Files") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        screen.onNodeWithTag("profile-action:Files").performScrollTo().assertIsDisplayed().performTouchInput { click() }
        waitForText(label(R.string.project_empty))
        tapTag("project-copy")
        tapTag("project-source:1:0")
        waitForText(label(R.string.project_confirm))
        tapTag("project-save")
        val saved = screen.activity.getString(R.string.project_saved, name)
        val failure = label(R.string.project_failed)
        awaitUi { screen.onAllNodes(hasText(saved) or hasText(failure)).fetchSemanticsNodes().isNotEmpty() }
        if (screen.onAllNodesWithText(failure).fetchSemanticsNodes().isNotEmpty()) {
            screen.onNodeWithText(label(R.string.project_picker)).assertExists()
            screen.onNode(hasContentDescription(label(R.string.settings_back)) and hasAnyAncestor(isDialog())).performClick()
            screen.onNodeWithContentDescription(label(R.string.project_retry)).performClick()
            waitForText(label(R.string.project_empty))
            fail("$failure / ${label(R.string.project_empty)}")
        }
        screen.onNodeWithText(saved).assertExists()
        tapTag("project-copy")
        tapTag("project-source:3:0")
        tapTag("project-save")
        waitForText(label(R.string.project_keep_both))
        tapTag("project-keep")
        waitForText(screen.activity.getString(R.string.project_saved, second))
        val snapshot = Files.createTempDirectory(files, "receipts").toFile()
        check(requireNotNull(vm.threadStore).root.copyRecursively(snapshot))
        val cold = FileProjectStore(app, ThreadChatStore(snapshot).also { it.load() })
        runBlocking {
            val binding = requireNotNull(cold.binding(project.threadId))
            val records = cold.list(binding) { true }
            assertEquals(2, records.size)
            for ((i, expected) in listOf(name, second).withIndex()) {
                val row = records.single { it.receipt.name == expected }
                assertEquals(33L, row.receipt.bytes)
                assertEquals(contents[i], cold.preview(binding, row.receipt.operationId) { true }.text)
            }
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xhdpi")
    fun profileCopiesTwoLocalAttachmentsAndReopensTheirReceiptsWithoutContainers() {
        val dir = Files.createDirectories(files.resolve("restored-attachments"))
        fun send(index: Int, text: String, content: String) {
            val name = "picked-local$index.txt"
            Files.write(dir.resolve(name), content.toByteArray())
            screen.runOnIdle {
                vm.setDraft(text)
                vm.addAttachment(Attachment("local-$index", "行程.txt",
                    "content://${app.packageName}.images/restored/$name", mimeType = "text/plain"))
                vm.send("Local fixture", mapOf("speed" to "Fast"), search = "禁用", imageTool = "禁用")
            }
            screen.waitUntil(15_000) {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
                vm.state.value.current.messages.size == index * 2 && !vm.state.value.isGenerating
            }
        }
        fun capture(name: String) {
            val location = System.getenv("OXIDANE_PROJECT_PREVIEW_DIR") ?: return
            val image = screen.onAllNodes(isDialog()).let { nodes ->
                nodes[nodes.fetchSemanticsNodes().lastIndex].captureToImage().asAndroidBitmap()
            }
            java.io.File(location, "$name.png").outputStream().use {
                check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        fun tapTag(tag: String) {
            val node = screen.onNodeWithTag(tag)
            awaitUi { node.isDisplayed() }
            node.assertIsEnabled().performTouchInput { click() }
        }
        fun profileAction(page: String) {
            val tag = "profile-action:$page"
            awaitUi { screen.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            screen.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().performTouchInput { click() }
        }
        fun enter() {
            screen.onNodeWithTag("status-environment", true).performTouchInput { click() }
            profileAction("Files")
            waitForText("/workspace")
        }
        fun backToFiles() {
            screen.onNode(hasContentDescription(label(R.string.settings_back)) and hasAnyAncestor(isDialog())).performClick()
            waitForText("/workspace")
        }
        val id = vm.state.value.current.id
        send(1, "周末去海边，帮我看看第一版行程。", "上午十点，在栈桥集合。")
        send(2, "调整了出发时间，保留两版。", "下午两点，从灯塔出发。")
        awaitUi { vm.currentProject.value?.threadId == id }
        assertTrue(runBlocking { vm.environments.catalog() }.containers.isEmpty())
        assertNull(vm.state.value.current.environmentId)
        val binding = requireNotNull(vm.currentProject.value)
        screen.onNodeWithTag("status-environment", true).performTouchInput { click() }
        profileAction("Terminal")
        waitForText(label(R.string.project_no_terminal))
        dialogButton(android.R.string.ok)
        profileAction("Files")
        waitForText(label(R.string.project_empty))
        tapTag("project-copy")
        waitForText(label(R.string.project_picker))
        capture("01-attachments")
        tapTag("project-source:1:0")
        tapTag("project-save")
        waitForText(screen.activity.getString(R.string.project_saved, "行程.txt"))
        tapTag("project-copy")
        tapTag("project-source:3:0")
        tapTag("project-save")
        waitForText(label(R.string.project_keep_both))
        capture("02-conflict")
        tapTag("project-keep")
        waitForText(screen.activity.getString(R.string.project_saved, "行程 (2).txt"))
        capture("03-files")
        val before = runBlocking { vm.fileProjects!!.list(binding) { true } }.associateBy { it.receipt.name }
        assertEquals(setOf("行程.txt", "行程 (2).txt"), before.keys)

        screen.activityRule.scenario.onActivity { owner.viewModelStore.clear() }
        screen.activityRule.scenario.recreate()
        mountPanelHost()
        assertEquals(id, vm.state.value.current.id)
        enter()
        for ((name, text) in listOf("行程.txt" to "上午十点，在栈桥集合。", "行程 (2).txt" to "下午两点，从灯塔出发。")) {
            tapTag("project-file:$name")
            waitForText(text)
            val receipt = before.getValue(name).receipt
            screen.onNodeWithText(receipt.destination).assertExists()
            screen.onNodeWithText(receipt.operationId).assertExists()
            screen.onNodeWithText(receipt.sourceRef).assertExists()
            screen.onNodeWithText(receipt.digest).assertExists()
            if (name == "行程 (2).txt") capture("04-receipt")
            backToFiles()
        }
        assertEquals(binding, vm.currentProject.value)
        assertEquals(2, vm.state.value.current.messages.count { it.role == Role.User })
    }

    @Test fun fileDetailsBackKeepsTheReadingPositionInALongDirectory() {
        awaitUi(::InitialProjectNotEnabled) { vm.currentProject.value?.enabled == true }
        val peer = ThreadChatStore(requireNotNull(vm.threadStore).root)
        val initial = peer.load()
        val dir = Files.createDirectories(files.resolve("restored-attachments"))
        val messages = List(28) { i ->
            val name = "picked-note$i.txt"
            Files.write(dir.resolve(name), "Reading note $i".toByteArray())
            Message(role = Role.User, text = "Note $i", attachments = listOf(Attachment("note-$i", name,
                "content://${app.packageName}.images/restored/$name", mimeType = "text/plain")))
        }
        val history = Conversation(title = "Reading list", messages = messages)
        val saved = initial.copy(history = listOf(history), drafts = initial.drafts + (history.id to Draft("Unsent note")))
        screen.activityRule.scenario.onActivity { owner.viewModelStore.clear() }
        assertTrue(peer.write(HistoryChanges().full(saved), fromChat = true))
        val binding = requireNotNull(peer.projectBinding(history.id))
        val store = FileProjectStore(app, peer)
        val rows = runBlocking {
            for (message in messages) {
                val source = ProjectAttachment(message.id, message.sourceId, 0, message.attachments.single())
                val copy = store.prepare(binding, source) { true }
                assertTrue(store.copy(copy, false) { true } is CopyResult.Saved)
            }
            store.list(binding) { true }
        }
        assertEquals(messages.size, rows.size)
        screen.activityRule.scenario.recreate()
        mountPanelHost()
        screen.onNodeWithContentDescription(label(R.string.header_sidebar)).performClick()
        screen.onNodeWithText(history.title).performClick()
        awaitUi { vm.currentProject.value == binding }
        workspace()
        tap("Files")
        val directory = screen.onNodeWithTag("project-directory")
        awaitUi { directory.isDisplayed() }
        val target = rows[16].receipt
        val row = screen.onNodeWithTag("project-file:${target.name}")
        fun offset() = directory.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        directory.performScrollToIndex(16)
        directory.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, 31f)) }
        val before = offset()
        assertTrue(before > 0f)
        val top = row.assertIsDisplayed().getUnclippedBoundsInRoot().top
        row.performTouchInput { click() }
        waitForText(label(R.string.workspace_file_read_only))
        screen.onNodeWithText(target.operationId).assertExists()
        screen.onNode(hasContentDescription(label(R.string.settings_back)) and hasAnyAncestor(isDialog()))
            .assertIsDisplayed().performTouchInput { click() }
        awaitUi { directory.isDisplayed() }
        val after = offset()
        println("directory row=${target.name} before=$before after=$after top=$top visible=${row.isDisplayed()}")
        assertEquals(before, after, 0f)
        assertEquals(top, row.assertIsDisplayed().getUnclippedBoundsInRoot().top)
        assertEquals(binding, vm.currentProject.value)
        assertEquals("Unsent note", vm.state.value.draft.text)
        assertEquals(rows, runBlocking { store.list(binding) { true } })
    }

    @Test fun quickFilesStayClosedWhenTheSameProjectIsReattached() =
        checkFilesVisit(profile = false)

    @Test fun profileFilesDoNotFollowAProjectReattachedBeforeRedraw() =
        checkFilesVisit(profile = true)

    private fun checkFilesVisit(profile: Boolean) {
        awaitUi(::InitialProjectNotEnabled) { vm.currentProject.value?.enabled == true }
        val initial = requireNotNull(vm.currentProject.value)
        val root = requireNotNull(vm.threadStore).root
        val peer = ThreadChatStore(root).also { it.load() }
        val draft = vm.state.value.draft
        val filesTag = if (profile) "profile-action:Files" else "panel-action:Files"
        fun openFiles() {
            val action = screen.onNodeWithTag(filesTag)
            if (profile) action.performScrollTo()
            action.assertIsEnabled().assertIsDisplayed().performTouchInput { click() }
            waitForText(label(R.string.project_empty))
            screen.onNodeWithTag("project-directory").assertIsDisplayed()
        }
        if (profile) {
            screen.onNodeWithTag("status-environment", true).performTouchInput { click() }
            awaitUi { screen.onAllNodes(hasTestTag(filesTag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        } else workspace()
        openFiles()
        fun detach() = peer.selectProjectEnvironment(initial, null, filesOnly = false).binding
        val restored = if (profile) {
            // Both commits can arrive before the next frame. The project ID alone is unchanged.
            screen.runOnIdle { peer.selectProjectEnvironment(detach(), null, filesOnly = true).binding }
        } else {
            val off = detach()
            awaitUi(::ClearBindingNotObserved) { vm.currentProject.value == off }
            screen.onNodeWithTag(filesTag).assertIsNotEnabled()
            screen.onNode(isDialog()).assertDoesNotExist()
            peer.selectProjectEnvironment(off, null, filesOnly = true).binding
        }
        assertEquals(initial.copy(generation = initial.generation + 2), restored)
        awaitUi(::RestoredBindingNotObserved) { vm.currentProject.value == restored }
        screen.onNodeWithTag(filesTag).assertIsEnabled()
        screen.onNode(isDialog()).assertDoesNotExist()
        screen.onNodeWithTag("project-directory").assertDoesNotExist()
        openFiles()
        assertEquals(initial.threadId, vm.state.value.current.id)
        assertEquals(draft, vm.state.value.draft)
        val fresh = ThreadChatStore(root)
        assertEquals(draft, fresh.load().drafts[initial.threadId])
        assertEquals(restored, fresh.projectBinding(initial.threadId))
    }

    @Test fun drawerKeepsUnsentDraftAndHistoryProjectSeparate() {
        awaitUi(::InitialProjectNotEnabled) { vm.currentProject.value?.enabled == true }
        val pending = requireNotNull(vm.currentProject.value)
        val root = requireNotNull(vm.threadStore).root
        val peer = ThreadChatStore(root)
        val initial = peer.load()
        assertEquals(pending.threadId, initial.unsent?.id)
        val history = Conversation(title = "Juniper", messages = listOf(Message(role = Role.User, text = "Past turn")))
        val saved = initial.copy(history = listOf(history), drafts = initial.drafts + (history.id to Draft("Old reply")))
        lateinit var trace: DrawerTrace
        screen.activityRule.scenario.onActivity {
            trace = DrawerTrace(it, peer)
            owner.viewModelStore.clear()
        }
        assertTrue(peer.write(HistoryChanges().full(saved), fromChat = true))
        val other = requireNotNull(peer.projectBinding(history.id))
        assertNotEquals(pending.environmentId, other.environmentId)
        trace.mark("recreate")
        screen.activityRule.scenario.recreate()
        trace.mark("returned")
        mountPanelHost(trace)

        val editor = screen.onNode(hasTestTag("chat-draft-editor") and hasSetTextAction())
        fun checkChat(thread: String, draft: String, enabled: Boolean, onTimeout: WaitFailure, first: DrawerTrace? = null) {
            awaitUi(first?.diagnose(onTimeout) ?: onTimeout) {
                // waitUntil advances Compose. Drain the next Android frame too, including a deferred host mount.
                shadowOf(Looper.getMainLooper()).idleFor(ShadowChoreographer.getFrameDelay())
                val project = vm.currentProject.value
                val current = vm.state.value.current.id == thread
                first?.sample(vm, current, project?.let { it.threadId == thread }, project?.let { it.enabled == enabled })
                current && project?.threadId == thread && project.enabled == enabled
            }
            editor.assertTextContains(draft)
            val name = label(if (enabled) R.string.project_files_only else R.string.panel_unbound)
            screen.onNodeWithTag("status-environment", true)
                .assertContentDescriptionEquals("${label(R.string.panel_work)}, $name")
            workspace()
            if (enabled) act("Files").assertIsEnabled() else act("Files").assertIsNotEnabled()
            closeWorkspace()
        }
        fun drawer() = screen.onNodeWithContentDescription(label(R.string.header_sidebar)).performClick()

        checkChat(pending.threadId, "Panel draft", true, ::RecreatedDraftNotObserved, trace)
        editor.performTextReplacement("Pending text")
        drawer()
        screen.onNodeWithText(history.title).assertIsDisplayed().performClick()
        checkChat(history.id, "Old reply", true, ::DrawerHistoryNotObserved)
        workspace()
        tap("Environment", ::PickerActionNotEnabled)
        dialogButton(R.string.panel_clear_binding)
        val detached = other.copy(enabled = false, generation = other.generation + 1)
        awaitUi(::ClearBindingNotObserved) { vm.currentProject.value == detached }
        act("Files").assertIsNotEnabled()
        closeWorkspace()
        editor.performTextReplacement("Edited reply")
        drawer()
        screen.onNodeWithTag("drawer-new-chat").performClick()
        checkChat(pending.threadId, "Pending text", true, ::ParkedDraftNotObserved)
        drawer()
        screen.onNodeWithText(history.title).assertIsDisplayed().performClick()
        checkChat(history.id, "Edited reply", false, ::DetachedHistoryNotObserved)
        val fresh = ThreadChatStore(root)
        val reopened = fresh.load()
        assertEquals("Pending text", reopened.drafts[pending.threadId]?.text)
        assertEquals("Edited reply", reopened.drafts[history.id]?.text)
        assertEquals(pending, fresh.projectBinding(pending.threadId))
        assertEquals(detached, fresh.projectBinding(history.id))
        assertEquals(history.messages, reopened.history.single().messages)
        println(trace.summary())
    }

    @Test fun staleClearInOpenPickerPromptsForNewChoiceEvenAfterPeerReturnsToSameProject() {
        awaitUi(::InitialProjectNotEnabled) { vm.currentProject.value?.enabled == true }
        val initial = requireNotNull(vm.currentProject.value)
        val peer = ThreadChatStore(requireNotNull(vm.threadStore).root).also { it.load() }
        workspace()
        tap("Environment", ::PickerActionNotEnabled)
        val clear = screen.onNodeWithText(label(R.string.panel_clear_binding)).assertIsEnabled()
        val click = requireNotNull(clear.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        val restored = screen.runOnIdle {
            val off = peer.selectProjectEnvironment(initial, null, filesOnly = false)
            val back = peer.selectProjectEnvironment(off.binding, null, filesOnly = true)
            // Deliver the old button event before the picker has recomposed.
            assertTrue(click())
            back.binding
        }
        waitForText(label(R.string.project_binding_changed), ::StaleChoiceWarningMissing)
        awaitUi(::RestoredBindingNotObserved) { vm.currentProject.value == restored }
        assertEquals(restored, peer.projectBinding(initial.threadId))
        clear.assertIsEnabled().performClick()
        awaitUi(::ClearBindingNotObserved) { vm.currentProject.value?.enabled == false }
        assertEquals(restored.copy(enabled = false, generation = restored.generation + 1),
            peer.projectBinding(initial.threadId))
        act("Files").assertIsNotEnabled()
    }

    @Test fun settingsFollowsPeerSelectionAndEditingTheDraftNeverReplaysIt() {
        val legacy = runBlocking {
            val catalog = vm.environments
            catalog.saveContainer(null, "Local system", null)
            catalog.createEnvironment(catalog.catalog().containers.single().id, "Peer project")
            catalog.catalog().environments.single()
        }
        awaitUi(::InitialProjectNotEnabled) { vm.currentProject.value?.enabled == true }
        val original = requireNotNull(vm.currentProject.value)
        val id = original.threadId
        val root = requireNotNull(vm.threadStore).root
        val peer = ThreadChatStore(root).also { it.load() }
        val peerChoice = peer.selectProjectEnvironment(original, legacy.id, filesOnly = false)
        awaitUi(::FirstPeerBindingNotObserved) {
            vm.currentProject.value == peerChoice.binding && vm.state.value.current.environmentId == legacy.id
        }
        workspace()
        tap("Settings", ::SettingsActionNotEnabled)
        waitForText(label(R.string.project_description), ::ProjectDescriptionMissing)
        screen.onNodeWithContentDescription(label(R.string.env_binding)).assertIsOff().performClick()
        awaitUi(::FilesOnlyBindingNotObserved) {
            vm.currentProject.value?.enabled == true && vm.state.value.current.environmentId == null
        }
        val active = requireNotNull(vm.currentProject.value)
        assertEquals(original.copy(generation = original.generation + 2), active)
        assertEquals(active, peer.projectBinding(id))
        assertNull(peer.load().unsent?.environmentId)
        // Another change can arrive immediately after our successful selection.
        // A fresh draft save must leave that newer decision intact.
        val last = peer.selectProjectEnvironment(active, legacy.id, filesOnly = false)
        screen.runOnIdle { vm.setDraft("Text after switching") }
        awaitUi(::LatestPeerBindingNotObserved) {
            vm.currentProject.value == last.binding && vm.state.value.current.environmentId == legacy.id
        }
        awaitUi(::EditedDraftNotPersisted) { peer.load().drafts[id]?.text == "Text after switching" }
        val cold = ThreadChatStore(root)
        val saved = cold.load()
        assertEquals(legacy.id, requireNotNull(saved.unsent).environmentId)
        assertEquals("Text after switching", saved.drafts[id]?.text)
        assertEquals(last, cold.projectEnvironment(id))
    }

    @Test fun quickPanelRejectsARevisedAttachmentAndSettingsCanDetachAndRestoreTheSameProject() {
        val path = Files.createDirectories(files.resolve("restored-attachments")).resolve("picked-test.txt")
        Files.write(path, "File bytes remain the same".toByteArray())
        screen.runOnIdle {
            vm.addAttachment(Attachment("a", "source.txt", "content://${app.packageName}.images/restored/picked-test.txt"))
        }
        screen.seedStoppedReply(vm, "First draft", search = "禁用", imageTool = "禁用")
        awaitUi { !vm.state.value.isGenerating && vm.currentProject.value?.enabled == true }
        val original = requireNotNull(vm.currentProject.value)
        val message = vm.state.value.current.messages.first()
        fun hit(tag: String) {
            awaitUi { screen.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            screen.onNodeWithTag(tag).performClick()
        }
        fun backInWindow() {
            screen.onNode(hasContentDescription(label(R.string.settings_back)) and hasAnyAncestor(isDialog())).performClick()
        }
        workspace()
        tap("Settings")
        waitForText(label(R.string.project_description))
        screen.onNodeWithText(label(R.string.env_none)).assertDoesNotExist()
        screen.onNodeWithContentDescription(label(R.string.env_unbinding)).performClick()
        awaitUi { vm.currentProject.value?.enabled == false }
        backInWindow()
        act("Files").assertIsNotEnabled()
        tap("Environment")
        screen.onNode(hasText(label(R.string.project_files_only)) and hasAnyAncestor(isDialog())).performClick()
        awaitUi { vm.currentProject.value?.enabled == true }
        val current = requireNotNull(vm.currentProject.value)
        assertEquals(original.environmentId, current.environmentId)
        assertTrue(current.generation > original.generation)
        tap("Files")
        hit("project-copy")
        hit("project-source:1:0")
        waitForText(label(R.string.project_confirm))
        screen.runOnIdle { assertTrue(vm.editMessage(message.id, "Revised after confirmation opened")) }
        waitForText(label(R.string.project_changed))
        screen.onNodeWithTag("project-save").assertDoesNotExist()
        assertTrue(runBlocking { vm.fileProjects!!.list(current) { true } }.isEmpty())
        hit("project-source:1:0")
        hit("project-save")
        waitForText(screen.activity.getString(R.string.project_saved, "source.txt"))
        hit("project-file:source.txt")
        waitForText("File bytes remain the same")
        backInWindow()
        backInWindow()
        closeWorkspace()
    }

    @Test fun boundWorkspaceOpensItsOwnFilesDirectlyAndHonorsLegacyDenials() {
        open()
        waitForText(label(R.string.panel_missing_app))
        for (id in listOf("Create", "Browser")) {
            screen.onNodeWithTag("panel-switch:" + id).assertIsNotEnabled()
            act(id).assertIsNotEnabled().assertTextContains(label(R.string.panel_missing_app))
        }
        screen.runOnUiThread { screen.activity.onBackPressedDispatcher.onBackPressed() }
        workspace()
        awaitUi { vm.currentProject.value?.enabled == true }
        act("Files").assertIsEnabled()
        tap("Environment")
        screen.onNodeWithText(label(R.string.panel_clear_binding)).performClick()
        awaitUi { vm.currentProject.value?.enabled == false }
        act("Terminal").assertIsNotEnabled()
        act("Files").assertIsNotEnabled()
        tap("Environment")
        screen.onNode(hasText(label(R.string.project_files_only)) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        screen.onNode(hasText(label(R.string.env_edit)) and hasAnyAncestor(isDialog())).assertHasClickAction()
        dialogButton(android.R.string.ok)
        tap("Settings")
        screen.onNodeWithText(label(R.string.settings_environments)).assertIsDisplayed()
        waitForText(label(R.string.container_add))
        screen.onNode(hasText(label(R.string.container_add)) and hasClickAction()).performClick()
        saveRuntimeName("Fixture container")
        screen.onNodeWithContentDescription(label(R.string.env_add)).assertIsDisplayed().assertIsEnabled().performClick()
        saveRuntimeName("Fixture environment")
        screen.onNode(hasContentDescription(label(R.string.settings_back)) and hasAnyAncestor(isDialog())).performClick()
        tap("Environment")
        waitForText("Fixture environment")
        dialogButton(android.R.string.ok)

        // Reopen the shipped panel with a new Activity, ViewModel and catalog reader on the same private files.
        screen.activityRule.scenario.onActivity { owner.viewModelStore.clear() }
        screen.activityRule.scenario.recreate()
        mountPanelHost()
        workspace()
        tap("Environment")
        waitForText("Fixture environment")
        val store = vm.environments
        val env = runBlocking { store.catalog().environments.single() }
        val root = files.resolve("proot-v1/workspaces").resolve(env.workspaceId)
        Files.write(Files.createDirectory(root.resolve("docs")).resolve("guide.txt"), "Synthetic fixture".toByteArray())
        screen.onNode(hasText("Fixture environment") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        awaitUi { vm.state.value.current.environmentId == env.id }
        val strip = hasTestTag("status-environment") and hasContentDescription("Work environment, Fixture environment")
        awaitUi { screen.onAllNodes(strip, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        screen.onNode(strip, useUnmergedTree = true).assertIsDisplayed()

        tap("Files")
        screen.onNodeWithTag("panel-directory-path").assertIsDisplayed().assertTextEquals("/workspace")
        waitForText("docs")
        act("folder:docs").performClick()
        waitForText("guide.txt")
        screen.onNodeWithTag("panel-directory-path").assertTextEquals("/workspace/docs")
        screen.onNodeWithContentDescription(label(R.string.settings_back)).performClick()
        act("Path").assertDoesNotExist()
        assertEquals("/workspace", runBlocking { store.catalog().environments.single().guestCwd })
        tap("Terminal")
        waitForText(label(R.string.env_missing_tools))
        screen.onNodeWithText(label(R.string.panel_terminal_unavailable)).assertIsDisplayed()
        dialogButton(android.R.string.ok)
        act("Permissions").assertDoesNotExist()
        seedLegacyDenial()
        act("Files").assertIsNotEnabled()
        val saved = screen.runOnIdle { decodeWorkspace(encodeWorkspace(vm.backupSnapshot())) }
        val unsent = requireNotNull(saved.unsent)
        assertTrue(unsent.panelActionsDenied)
        assertEquals(env.id, unsent.environmentId)
    }

    @Test fun selectedWorkspaceTextCanBeSavedOrDiscardedAndAConflictKeepsBothVersions() {
        // The Android editor requires directory-relative POSIX file operations. Windows-host
        // Robolectric uses the host filesystem rather than emulating those operations.
        org.junit.Assume.assumeTrue(Files.newDirectoryStream(files).use { it is SecureDirectoryStream<*> })
        val store = vm.environments
        val env = runBlocking {
            store.saveContainer(null, "Fixture container", null)
            store.createEnvironment(store.catalog().containers.single().id, "Text workspace")
            store.catalog().environments.single()
        }
        val root = files.resolve("proot-v1/workspaces").resolve(env.workspaceId)
        val note = Files.write(root.resolve("note.md"), "\uFEFFone\r\ntwo\r\n".toByteArray())
        Files.write(root.resolve("binary.dat"), byteArrayOf(65, 0, 66))
        val readOnly = Files.write(root.resolve("read-only.txt"), "Readable only".toByteArray())
        Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("r--------"))

        workspace()
        tap("Environment")
        waitForText("Text workspace")
        screen.onNode(hasText("Text workspace") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        // Files is also enabled for the default file-only project while binding is in flight.
        val strip = hasTestTag("status-environment") and hasContentDescription("${label(R.string.panel_work)}, ${env.name}")
        awaitUi {
            vm.state.value.current.environmentId == env.id &&
                screen.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() &&
                screen.onNode(strip, useUnmergedTree = true).isDisplayed()
        }
        tap("Files")
        screen.onNodeWithTag("panel-directory-path").assertIsDisplayed().assertTextEquals("/workspace")
        waitForText("note.md")
        screen.onNodeWithTag("workspace-file-text").assertDoesNotExist()
        tap("file:note.md")
        val editor = screen.onNodeWithTag("workspace-file-editor")
        fun edit(body: String, expected: String? = null) {
            waitForText(label(R.string.workspace_file_edit))
            dialogButton(R.string.workspace_file_edit)
            awaitUi { screen.onAllNodesWithTag("workspace-file-editor").fetchSemanticsNodes().isNotEmpty() }
            editor.assertIsFocused()
            if (expected != null) editor.assertTextContains(expected)
            editor.performTextReplacement(body)
        }
        fun preview(body: String) {
            val text = hasTestTag("workspace-file-text") and hasText(body)
            awaitUi { screen.onAllNodes(text).fetchSemanticsNodes().isNotEmpty() }
            screen.onNode(text).assertTextEquals(body)
        }
        fun back() = screen.onNodeWithContentDescription(label(R.string.settings_back)).performClick()
        preview("one\ntwo\n")
        Files.write(note, "\uFEFFnew before editing\r\n".toByteArray())
        edit("saved\ntext\n", "new before editing\n")
        dialogButton(R.string.settings_save)
        preview("saved\ntext\n")
        val saved = "\uFEFFsaved\r\ntext\r\n".toByteArray()
        assertArrayEquals(saved, Files.readAllBytes(note))
        back()
        tap("file:note.md")
        preview("saved\ntext\n")
        edit("discard this")
        dialogButton(android.R.string.cancel)
        dialogButton(R.string.model_settings_drop)
        preview("saved\ntext\n")
        assertArrayEquals(saved, Files.readAllBytes(note))

        edit("my unsaved draft")
        val stamp = Files.getLastModifiedTime(note)
        val external = "\uFEFFother\r\ntext\r\n".toByteArray()
        Files.write(note, external)
        Files.setLastModifiedTime(note, stamp)
        dialogButton(R.string.settings_save)
        waitForText(label(R.string.workspace_file_conflict))
        editor.assertTextContains("my unsaved draft")
        assertArrayEquals(external, Files.readAllBytes(note))
        back()
        dialogButton(R.string.model_settings_keep)
        editor.assertTextContains("my unsaved draft")
        dialogButton(android.R.string.cancel)
        dialogButton(R.string.model_settings_drop)
        preview("other\ntext\n")
        edit("retry this")
        val mode = Files.getPosixFilePermissions(note)
        Files.setPosixFilePermissions(note, PosixFilePermissions.fromString("r--------"))
        dialogButton(R.string.settings_save)
        waitForText(label(R.string.workspace_file_save_failed))
        editor.assertTextContains("retry this")
        assertArrayEquals(external, Files.readAllBytes(note))
        Files.setPosixFilePermissions(note, mode)
        dialogButton(R.string.settings_save)
        preview("retry this")
        back()

        tap("file:read-only.txt")
        preview("Readable only")
        screen.onNodeWithText(label(R.string.workspace_file_read_only)).assertIsDisplayed()
        screen.onNodeWithText(label(R.string.workspace_file_edit)).assertDoesNotExist()
        back()
        tap("file:binary.dat")
        waitForText(label(R.string.workspace_file_metadata))
        screen.onNodeWithText(label(R.string.workspace_file_edit)).assertDoesNotExist()
        back()
        back()
        act("Path").assertDoesNotExist()
        act("file:note.md").assertDoesNotExist()
    }

    private fun installCalendarAndBrowser() {
        val manager = shadowOf(screen.activity.packageManager)
        val component = ComponentName("fixture.systemapps", "fixture.systemapps.ManualActivity")
        manager.addActivityIfNotPresent(component).exported = true
        fun register(action: String, configure: IntentFilter.() -> Unit) {
            val filter = IntentFilter(action).apply { addCategory(Intent.CATEGORY_DEFAULT); configure() }
            manager.addIntentFilterForActivity(component, filter)
        }
        register(Intent.ACTION_INSERT) { addDataScheme("content"); addDataType("vnd.android.cursor.dir/event") }
        register(Intent.ACTION_VIEW) { addDataScheme("content"); addDataAuthority("com.android.calendar", null) }
        register(Intent.ACTION_VIEW) { addDataScheme("https"); addCategory(Intent.CATEGORY_BROWSABLE) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w401dp-h872dp-night-376dpi")
    fun chatToolboxKeepsHeaderAndControlRailsAlignedWhenScrolled() {
        installCalendarAndBrowser()
        val catalog = mcpFile(screen.activity.assistantFeatureDirectory(), vm.state.value.current.assistantId)
        val server = runBlocking {
            vm.environments.saveContainer(null, "Panel container", null)
            vm.environments.createEnvironment(vm.environments.catalog().containers.single().id, "Panel environment")
            val added = catalog.update { it.add(listOf(McpDefinition("Panel local", null))) }.servers.single()
            catalog.update { it.trust(added.id, true) }.servers.single()
        }
        workspace()
        tap("Environment")
        screen.onNode(hasText("Panel environment") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        // The name comes from the binding. The dot arrives independently after the file layout check.
        awaitUi {
            screen.onAllNodes(hasTestTag("workspace-label") and hasText("Panel environment"), true)
                .fetchSemanticsNodes().isNotEmpty() &&
                screen.onAllNodesWithTag("workspace-status", true).fetchSemanticsNodes().isNotEmpty()
        }
        assertNotNull(vm.state.value.current.environmentId)
        for (id in listOf("Path", "Info", "Permissions")) act(id).assertDoesNotExist()
        screen.onNodeWithTag("workspace-status", true).assertIsDisplayed()

        fun bounds(tag: String) = screen.onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot()
        fun near(expected: Float, actual: Dp) = assertEquals(expected, actual.value, .8f)
        act("Settings").assertIsEnabled()
        val files = bounds("panel-action:Files")
        val terminal = bounds("panel-action:Terminal")
        near(30f, files.left - bounds("panel-action:Settings").left)
        near(30f, terminal.left - files.left)
        near(0f, terminal.top - files.top)
        for (id in listOf("Settings", "Files", "Terminal")) {
            val target = bounds("panel-action:$id")
            near(30f, target.right - target.left)
            near(30f, target.bottom - target.top)
            val icon = screen.onNode(hasAnyAncestor(hasTestTag("panel-action:$id")) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription), true).getUnclippedBoundsInRoot()
            near(16f, icon.right - icon.left)
            near(16f, icon.bottom - icon.top)
        }

        screen.onNode(hasTestTag("workspace-label") and hasText("Panel environment"), true).assertIsDisplayed()
        act("Environment").assertTextContains(label(R.string.status_switch))
        closeWorkspace()
        open()
        val page = bounds("chat-tools-page")
        val heading = bounds("chat-tools-heading")
        val title = bounds("chat-tools-title")
        near(0f, (title.left + title.right - page.left - page.right) / 2)
        near(34f, heading.bottom - heading.top)
        near(4f, page.top - heading.bottom)
        val localTag = "chat-tools-group:agent-tools"
        val localHeader = bounds(localTag)
        near(32f, localHeader.bottom - localHeader.top)
        near(14f, localHeader.top - bounds("chat-tools-section:shell").bottom)
        val toggle = screen.onNodeWithTag("panel-switch:Time")
        toggle.performScrollTo().assertIsOff().performClick().assertIsOn()
        act("Time").assertIsEnabled()
        screen.onNodeWithTag("panel-switch:AskUser").assertIsNotEnabled()
        screen.onNodeWithTag(localTag).assertTextContains(screen.activity.getString(R.string.panel_manual_only, 1, 5))
        val timeText = screen.onNodeWithText(label(R.string.panel_time), useUnmergedTree = true).getUnclippedBoundsInRoot()
        near(42f, timeText.left - page.left)
        val hit = bounds("panel-switch:Time")
        val track = bounds("panel-track:Time")
        near(48f, hit.right - hit.left)
        near(48f, hit.bottom - hit.top)
        near(12f, page.right - track.right)
        val count = screen.onNodeWithText(screen.activity.getString(R.string.panel_manual_only, 1, 5), useUnmergedTree = true).getUnclippedBoundsInRoot()
        near(0f, count.right - track.right)
        val create = bounds("panel-switch:Create")
        val calendar = bounds("panel-switch:Calendar")
        near(56f, calendar.top - create.top)
        near(0f, calendar.right - hit.right)
        toggle.performScrollTo()
        val painted = paintedSwitchSize("Time")
        val density = screen.density.density
        assertEquals(44f * density, painted.first.toFloat(), 3f)
        assertEquals(26f * density, painted.second.toFloat(), 3f)

        val mcp = act(server.id)
        mcp.performScrollTo().assertIsOff()
        val tools = screen.onNodeWithText("1 tool", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val serverTrack = bounds("panel-track:" + server.id)
        near(8f, serverTrack.left - tools.right)
        near(0f, track.right - serverTrack.right)
        mcp.performClick()
        awaitUi { screen.onAllNodes(hasTestTag("panel-action:" + server.id) and isOn()).fetchSemanticsNodes().isNotEmpty() }
        act("Mcp").assertTextContains("1/1")
        near(0f, (bounds("chat-tools-title").left + bounds("chat-tools-title").right - title.left - title.right) / 2)
        screen.onNodeWithTag("composer-panel-dismiss").performTouchInput { click(percentOffset(.5f, .05f)) }
        screen.onNodeWithTag("chat-tools-page").assertDoesNotExist()
        assertEquals(Draft(text = "Panel draft"), vm.state.value.draft)
        println("Tool panel: density=$density, fontScale=" + screen.density.fontScale +
            ", viewport width=" + (page.right - page.left) + ", row pitch=" + (calendar.top - create.top) +
            ", painted track=$painted px, header=" + (localHeader.bottom - localHeader.top) +
            ", label inset=" + (timeText.left - page.left) + ", actions pitch=" + (terminal.left - files.left))
    }

    // Measure the actual enabled track in the rendered window, including its rounded ends.
    private fun paintedSwitchSize(id: String): Pair<Int, Int> {
        val bounds = screen.onNodeWithTag("panel-track:" + id, useUnmergedTree = true).assertIsDisplayed()
            .fetchSemanticsNode().boundsInWindow
        return screen.runOnIdle {
            val image = screen.activity.window.decorView.drawToBitmap()
            val left = bounds.left.roundToInt()
            val midY = bounds.center.y.roundToInt()
            val fill = image.getPixel((bounds.left + bounds.width / 4).roundToInt(), midY)
            assertNotEquals(image.getPixel(left - 3, midY), fill)
            val pixels = android.graphics.Rect()
            for (y in bounds.top.roundToInt() - 3 .. bounds.bottom.roundToInt() + 3) {
                for (x in left - 3 .. bounds.right.roundToInt() + 3) {
                    if (image.getPixel(x, y) == fill) pixels.union(x, y, x + 1, y + 1)
                }
            }
            pixels.width() to pixels.height()
        }
    }

    @Test @Config(qualifiers = "en-rUS-w407dp-h700dp")
    fun toolSectionsShareOneOpaqueSurfaceInDarkAndLightThemes() {
        installCalendarAndBrowser()
        fun composerFill(): Int {
            val box = screen.onNodeWithTag("composer-capsule", true).fetchSemanticsNode().boundsInWindow
            return screen.runOnIdle {
                screen.activity.window.decorView.drawToBitmap().getPixel(
                    (box.left + 4 * screen.density.density).roundToInt(), box.center.y.roundToInt())
            }
        }
        fun textInk(labelId: Int): Int {
            val layouts = mutableListOf<TextLayoutResult>()
            screen.onNodeWithText(label(labelId), useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            return layouts.single().layoutInput.style.color.toArgb()
        }
        val editorFill = composerFill()
        assertComposerGlassTint(editorFill, "Editor before the opaque tools page")
        open()
        val darkFill = composerFill()
        assertEquals("Tools panel backing", 0xFF282C31.toInt(), darkFill)
        screen.onNodeWithTag("chat-tools-card:environment", true).assertDoesNotExist()
        fun workspaceInk(expectedFill: Int): Int {
            closeTools()
            workspace()
            val header = screen.onNodeWithTag("chat-tools-section:workspace", true)
            header.assert(hasAnyAncestor(hasTestTag("workspace-page")))
            val at = header.fetchSemanticsNode().boundsInWindow
            val actualFill = screen.runOnIdle {
                screen.activity.window.decorView.drawToBitmap().getPixel(at.right.roundToInt() - 6, at.center.y.roundToInt())
            }
            assertEquals(expectedFill, actualFill)
            val ink = textInk(R.string.panel_network_access)
            closeWorkspace()
            open()
            return ink
        }
        fun sectionFill(id: String): Int {
            val header = screen.onNodeWithTag("chat-tools-group:$id", true).performScrollTo()
            header.assert(hasAnyAncestor(hasTestTag("chat-tools-section:$id")))
            screen.onNodeWithTag("chat-tools-card:$id", true).assertDoesNotExist()
            val box = header.fetchSemanticsNode().boundsInWindow
            val x = screen.onNodeWithTag("chat-tools-page").fetchSemanticsNode().boundsInWindow.left.roundToInt()
            val y = box.center.y.roundToInt()
            return screen.runOnIdle {
                val image = screen.activity.window.decorView.drawToBitmap()
                val fill = image.getPixel(x + 2, y)
                assertEquals("Group flows into the outer gutter", fill, image.getPixel(x - 4, y))
                fill
            }
        }
        fun checkScrolledFeather(fill: Int) {
            val list = screen.onNodeWithTag("chat-tools-page")
            val density = screen.density.density
            val target = screen.onNodeWithTag("panel-track:Create", true).performScrollTo()
            val viewportTop = list.fetchSemanticsNode().boundsInWindow.top
            val track = target.fetchSemanticsNode().boundsInWindow
            list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, track.top - viewportTop + 4f * density) }
            screen.waitForIdle()
            val visibleTrack = target.fetchSemanticsNode().boundsInWindow
            assertTrue("Painted switch spans the feather: $visibleTrack, top=$viewportTop",
                visibleTrack.top <= viewportTop + 1f && visibleTrack.bottom > viewportTop + 9f * density)
            val node = list.fetchSemanticsNode()
            assertTrue(node.config[SemanticsProperties.VerticalScrollAxisRange].value() >= 7f * density)
            val x = node.boundsInWindow.left.roundToInt()
            val y = node.boundsInWindow.top.roundToInt() + 1
            screen.runOnIdle {
                val image = screen.activity.window.decorView.drawToBitmap()
                assertEquals("Gutter beside the active feather", fill, image.getPixel(x - 4, y))
                val inner = image.getPixel(x + 2, y)
                // A dithered gradient can move a channel by one level across adjacent pixels.
                for (shift in listOf(0, 8, 16)) {
                    assertEquals("Scrolled header feather uses the composer backing",
                        ((fill ushr shift) and 255).toFloat(), ((inner ushr shift) and 255).toFloat(), 1f)
                }
                // Sample the solid leading side of the checked track, away from its trailing thumb.
                val trackX = (visibleTrack.left + visibleTrack.width * .25f).roundToInt()
                fun differenceAt(y: Int) = abs(android.graphics.Color.red(image.getPixel(trackX, y)) - android.graphics.Color.red(fill))
                val inside = differenceAt((viewportTop + 9f * density).roundToInt())
                assertTrue("Track $track → $visibleTrack at header $viewportTop: edge=${differenceAt(y)}, inside=$inside, density=$density",
                    differenceAt(y) < inside)
            }
        }
        for (id in listOf("shell", "agent-tools", "web", "image")) assertEquals(darkFill, sectionFill(id))
        screen.onNodeWithTag("panel-switch:Time", true).assert(hasAnyAncestor(hasTestTag("chat-tools-section:agent-tools")))
        val darkPlain = textInk(R.string.panel_time)
        val darkHeading = textInk(R.string.panel_agent_tools)
        enable("Time")
        val darkSelected = textInk(R.string.panel_time)
        val workspaceFill = 0xFF333840.toInt()
        assertTrue("Workspace options keep their own backing and contrast",
            ColorUtils.calculateContrast(workspaceInk(workspaceFill), workspaceFill) >= 4.5)
        for (color in listOf(darkPlain, darkHeading, darkSelected)) {
            assertTrue("Tool panel text contrast against the dark editor fill", ColorUtils.calculateContrast(color, darkFill) >= 4.5)
        }
        enable("Create")
        checkScrolledFeather(darkFill)
        screen.onNodeWithTag("panel-switch:Time").assertExists()
        assertEquals(darkFill, sectionFill("agent-tools"))
        screen.onNodeWithTag("chat-tools-option:image:" + CUSTOM_IMAGE_TOOL, true).assert(hasAnyAncestor(hasTestTag("chat-tools-section:image")))
        val styles = MessageStyleStore.shared(screen.activity)
        val original = styles.style.value
        try {
            screen.runOnIdle { styles.update { it.copy(tone = MessageTone.Light) } }
            val lightFill = sectionFill("image")
            assertEquals("Tools panel retains the light-message backing", 0xFFE9ECEF.toInt(), lightFill)
            for (id in listOf("web", "shell", "agent-tools")) assertEquals(lightFill, sectionFill(id))
            checkScrolledFeather(lightFill)
            val selectedInk = textInk(R.string.panel_time)
            screen.onNodeWithTag("panel-switch:Time").performScrollTo().assertIsOn().performClick().assertIsOff()
            val plainInk = textInk(R.string.panel_time)
            val secondaryInk = textInk(R.string.panel_agent_tools)
            assertNotEquals("Enabled control keeps its accent", selectedInk, plainInk)
            assertEquals(0xFFF0F2F5.toInt(), darkPlain)
            assertEquals(0xFFC1C6CC.toInt(), darkHeading)
            assertEquals(0xFF171D28.toInt(), plainInk)
            assertEquals(0xFF444E5F.toInt(), secondaryInk)
            assertEquals(0xFF9FCDF4.toInt(), darkSelected)
            assertEquals(0xFF245E93.toInt(), selectedInk)
            val contrast = listOf(plainInk, secondaryInk, selectedInk, workspaceInk(lightFill))
                .map { ColorUtils.calculateContrast(it, lightFill) }
            assertTrue("Plain, secondary, selected and unavailable text contrast: $contrast", contrast.all { it >= 4.5 })
            val row = act("Time").performScrollTo().fetchSemanticsNode().boundsInWindow
            val dp = screen.density.density
            val iconContrast = screen.runOnIdle {
                val frame = screen.activity.window.decorView.drawToBitmap()
                val left = (row.left + 12f * dp).roundToInt()
                val top = (row.center.y - 10f * dp).roundToInt()
                val size = (20f * dp).roundToInt()
                (left until left + size).maxOf { x -> (top until top + size).maxOf { y ->
                    ColorUtils.calculateContrast(frame.getPixel(x, y), lightFill)
                } }
            }
            assertTrue("Painted time icon/background contrast: $iconContrast", iconContrast >= 3.0)
            println("Light message style, text contrast (plain/secondary/selected/unavailable)=$contrast; icon=$iconContrast")
            screen.onNodeWithTag("composer-panel-dismiss").performTouchInput { click(percentOffset(.5f, .05f)) }
            screen.onNodeWithTag("chat-tools-page").assertDoesNotExist()
            val composer = composerFill()
            assertTrue("Light glass uses the same tonal container",
                ColorUtils.calculateContrast(composer, lightFill) <= 1.12 && android.graphics.Color.blue(composer) > android.graphics.Color.red(composer))
        } finally {
            screen.runOnIdle { styles.update { original } }
        }
        assertEquals("Panel draft", vm.state.value.draft.text)
    }

    @Test fun askCardsKeepDraftAndDeliverOnceOnlyToTheirOriginalTurn() {
        val peer = QuestionPeer { exchange ->
            when (exchange.prompt) {
                "Chat A" -> if (exchange.answer == null) JSONObject().put("input_tokens", 41).put("total_tokens", 53)
                    else JSONObject().put("total_tokens", 517)
                "B again" -> if (exchange.answer == null) JSONObject().put("prompt_tokens", 19).put("total_tokens", 25)
                    else JSONObject().put("prompt_tokens", 117).put("total_tokens", 129)
                else -> null
            }
        }
        chatStream = { protocol, request, reply -> when (protocol) {
            ChatProtocol.ResponsesHttp -> peer.transport.stream(request, reply)
            ChatProtocol.ChatCompletionsHttp -> peer.transport.streamChatCompletions(request, reply)
            else -> error("Unexpected transport")
        } }
        val model = ProviderModel("ask-model", "Fixture", profile = ModelProfile(abilities = setOf("tools")))
        fun provider(id: String, protocol: ChatProtocol) = newProvider(Mode.Chat).copy(id = id, name = id,
            protocol = protocol.label, baseUrl = "https://$id.invalid/v1", models = listOf(model))
        val a = provider("questions-a", ChatProtocol.ResponsesHttp)
        val b = provider("questions-b", ChatProtocol.ChatCompletionsHttp)
        fun choose(p: Provider) = screen.runOnIdle { vm.providers.configure(Mode.Chat, RemoteModel(p.id, model.id), emptyMap()) }
        screen.runOnIdle { for (p in listOf(a, b)) vm.providers.save(p, "fixture-only", null) }
        choose(a)
        fun localSwitch() = screen.onNodeWithTag("panel-switch:AskUser")
        fun openFromComposer() {
            // With no software IME the empty composer is folded. A real draft reveals its toolbar.
            if (screen.onAllNodesWithContentDescription(label(R.string.chat_stickers)).fetchSemanticsNodes().isEmpty())
                screen.onNodeWithTag("chat-draft-editor").performTextReplacement("Unsent panel draft")
            open()
        }
        fun localPanel() {
            openFromComposer()
            localSwitch().performScrollTo().assertIsDisplayed()
        }
        fun back() {
            // The center of the full-screen scrim can lie behind the open panel.
            screen.onNodeWithTag("composer-panel-dismiss").performTouchInput { click(percentOffset(.5f, .06f)) }
            awaitUi { screen.onAllNodesWithTag("chat-draft-editor").fetchSemanticsNodes().size == 1 }
        }
        fun send(text: String) {
            screen.onNodeWithTag("chat-draft-editor").performTextReplacement(text)
            screen.onNodeWithContentDescription("发送消息").assertIsEnabled().performClick()
        }
        fun newChat() {
            screen.onNodeWithContentDescription(screen.activity.getString(R.string.header_sidebar)).performClick()
            screen.onNodeWithTag("drawer-new-chat").performClick()
        }
        fun visit(title: String) {
            screen.onNodeWithContentDescription(screen.activity.getString(R.string.header_sidebar)).performClick()
            screen.onNode(hasText(title) and hasAnyAncestor(hasTestTag("drawer-conversation-list"))).performScrollTo().performClick()
            awaitUi { vm.state.value.current.title == title }
        }
        fun form() = screen.onNodeWithTag("ask-form")
        fun option(label: String) = screen.onNode(hasText(label) and hasClickAction() and hasAnyAncestor(hasTestTag("ask-form")))
        fun submit() = screen.onNodeWithTag("ask-submit")
        fun currentReadyTicket() = screen.runOnIdle {
            val chat = vm.state.value.current
            val reply = chat.messages.last()
            vm.questions.pending.value.values.single {
                it.ticket.turn.chatId == chat.id && it.ticket.turn.replyId == reply.id
            }.also { assertTrue(it.ready) }.ticket
        }
        fun expectQuestion(prompt: String) { waitForText("Choose for $prompt"); form().assertExists(); submit().assertIsNotEnabled() }
        fun expectError(prompt: String) = awaitUi {
            val reply = vm.state.value.current.messages.lastOrNull()
            reply?.prompt == prompt && reply.status == Generation.Error
        }
        fun checkCurrentInput(prompt: String, reported: Long? = null, total: Long? = null) {
            val rounds = peer.sent.filter { it.prompt == prompt }
            val body = rounds.last().body
            val expected = requireNotNull(estimateRequestInput(body, completions = body.has("messages"))).total
            val ratio = screen.activity.getString(R.string.context_used_of, (reported ?: expected).toString(), label(R.string.context_unknown_limit))
            screen.onNodeWithTag("header-assistant-avatar", useUnmergedTree = true)
                .assert(hasStateDescription(label(if (reported != null) R.string.context_reported else R.string.context_estimated) + " · " + ratio))
            screen.openInteractionContext()
            screen.onNodeWithTag("context-usage-summary").performScrollTo().performTouchInput { click() }
            screen.onNodeWithText(screen.activity.getString(R.string.context_usage_request_number, rounds.size)).assertIsDisplayed()
            screen.onNodeWithTag("usage-estimate").assertTextContains("≈$expected")
            screen.onNodeWithTag("usage-reported-input").assertTextContains(reported?.toString() ?: "Not reported")
            val difference = screen.onNodeWithTag("usage-input-difference")
            if (reported == null) difference.assertDoesNotExist() else {
                val delta = reported - expected
                difference.assertTextContains(if (delta > 0) "+$delta" else delta.toString())
            }
            if (rounds.size > 1) assertNotEquals(expected, estimateRequestInput(rounds.first().body, body.has("messages"))!!.total)
            val totalRow = screen.onNodeWithTag("usage-reported-total")
            if (total == null) totalRow.assertDoesNotExist() else totalRow.assertTextContains(total.toString())
            screen.onNodeWithText(label(R.string.context_request_timeline)).performScrollTo().performTouchInput { click() }
            screen.onNodeWithText("Request 1").assertExists()
            screen.onNodeWithText("Tool call 1").performScrollTo().assertIsDisplayed()
            screen.onNodeWithTag("timeline-1-${R.string.timeline_body}-0").assertDoesNotExist()
            if (rounds.size == 2) {
                screen.onNodeWithText("Request 2").performScrollTo().assertIsDisplayed()
                screen.onNodeWithTag("timeline-2-${R.string.timeline_body}-0").performScrollTo().assertIsDisplayed()
                screen.onNodeWithTag("timeline-2-${R.string.timeline_tool}-1").assertDoesNotExist()
            } else screen.onNodeWithText("Request 2").assertDoesNotExist()
            screen.contextBack()
            screen.onNodeWithTag("context-usage-details").assertExists()
            screen.contextBack()
            screen.closeInteractionContext()
        }
        fun checkExchange(prompt: String, host: String, choice: String, completions: Boolean) {
            val requests = peer.sent.filter { it.prompt == prompt }
            assertEquals(2, requests.size)
            assertTrue(requests.all { it.host == host })
            val tool = requests.first().body.getJSONArray("tools")
            assertEquals(1, tool.length())
            val definition = tool.getJSONObject(0)
            assertEquals(ASK_USER, (if (completions) definition.getJSONObject("function") else definition).getString("name"))
            val finished = requests.last()
            assertEquals(choice, finished.answer!!.getJSONObject("answers").getJSONObject("pick").getString("value"))
            val input = finished.body.getJSONArray(if (completions) "messages" else "input")
            val original = input.getJSONObject(input.length() - 2)
            val result = input.getJSONObject(input.length() - 1)
            if (completions) {
                assertEquals("shared-call", original.getJSONArray("tool_calls").getJSONObject(0).getString("id"))
                assertEquals("tool", result.getString("role"))
                assertEquals("shared-call", result.getString("tool_call_id"))
            } else {
                val call = (0 until input.length() - 1).map(input::getJSONObject).single { it.optString("type") == "function_call" }
                assertEquals("function_call_output", result.getString("type"))
                assertEquals("shared-call", call.getString("call_id"))
                assertEquals("shared-call", result.getString("call_id"))
            }
        }

        localPanel(); localSwitch().performScrollTo().assertIsOff().performClick().assertIsOn(); back()
        send("Chat A"); expectQuestion("Chat A"); checkCurrentInput("Chat A", reported = 41, total = 53)
        assertEquals(3, vm.state.value.current.messages.last().replySteps.size)
        // The real unanswered form is before both tail steps. Its action must still be reachable.
        screen.onNodeWithText("Show 1 more step").assertDoesNotExist()
        form().performScrollTo().assertIsDisplayed()
        screen.tapInChat(option("Blue")).assertIsSelected()
        val aId = vm.state.value.current.id
        val replyId = vm.state.value.current.messages.last().id
        newChat(); choose(b)
        send("Chat B"); expectQuestion("Chat B"); checkCurrentInput("Chat B")
        assertEquals(listOf(0, 0), vm.questions.pending.value.keys.map { it.slot })
        assertEquals(2, vm.questions.pending.value.keys.distinctBy { it.turn.chatId }.size)
        screen.tapInChat(option("Green"))
        visit("Chat A")
        option("Blue").assertIsSelected()
        submit().assertIsEnabled()
        val aTicket = currentReadyTicket()
        visit("Chat B")
        submit().assertIsEnabled()
        val bTicket = currentReadyTicket()
        assertNotEquals(aTicket.turn.chatId, bTicket.turn.chatId)
        // Exercise the card's delayed action with its original ticket after its UI node detaches.
        screen.runOnIdle { vm.questions.submit(aTicket) }
        assertEquals(bTicket, currentReadyTicket())
        assertTrue(peer.sent.none { it.answer != null })
        option("Green").assertIsSelected()
        screen.tapInChat(screen.onNodeWithTag("ask-cancel"))
        awaitUi { vm.state.value.current.messages.last().status == Generation.Stopped }
        assertEquals(ToolCallState.Incomplete, vm.state.value.current.messages.last().toolCalls.single().state)
        assertEquals(1, peer.sent.count { it.prompt == "Chat B" })
        assertEquals(1, vm.questions.pending.value.size)

        visit("Chat A"); option("Blue").assertIsSelected(); screen.tapInChat(submit())
        screen.runOnIdle { vm.questions.submit(aTicket) }
        waitForText("Finished Chat A")
        val finishedA = vm.state.value.current
        assertEquals(aId, finishedA.id)
        assertEquals(listOf(Role.User, Role.Assistant), finishedA.messages.map { it.role })
        assertEquals(replyId, finishedA.messages.last().id)
        assertEquals(ToolCallState.Completed, finishedA.messages.last().toolCalls.single().state)
        assertEquals(listOf(ReplyStep.Tool(0), ReplyStep.Thought(1, 0, 0, 6), ReplyStep.Thought(2, 0, 8, 14),
            ReplyStep.Thought(3, 0, 14, 19)), finishedA.messages.last().replySteps)
        screen.tapInChat(screen.onNodeWithText("Show 4 more steps"))
        val receipt = screen.onNodeWithTag("step-inline-detail:tool:0", useUnmergedTree = true)
        receipt.assertDoesNotExist()
        screen.tapInChat(screen.onNodeWithTag("step-inline-toggle:tool:0"))
        screen.onNode(hasText("Blue") and hasAnyAncestor(hasTestTag("step-inline-detail:tool:0")),
            useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        screen.tapInChat(screen.onNodeWithTag("step-inline-toggle:tool:0"))
        receipt.assertDoesNotExist()
        checkCurrentInput("Chat A", total = 517)
        checkExchange("Chat A", "questions-a.invalid", "Blue", false)

        visit("Chat B"); send("B stop"); expectQuestion("B stop")
        screen.tapInChat(option("Blue"))
        val stoppedTicket = currentReadyTicket()
        screen.onNodeWithContentDescription("停止生成").performClick()
        awaitUi { vm.state.value.current.messages.last().status == Generation.Stopped }
        send("B again"); expectQuestion("B again"); checkCurrentInput("B again", reported = 19, total = 25)
        submit().assertIsNotEnabled()
        screen.tapInChat(option("Green")).assertIsSelected()
        val nextTicket = currentReadyTicket()
        assertEquals(stoppedTicket.turn.chatId, nextTicket.turn.chatId)
        assertNotEquals(stoppedTicket.turn.replyId, nextTicket.turn.replyId)
        screen.runOnIdle { vm.questions.submit(stoppedTicket) }
        assertEquals(nextTicket, currentReadyTicket())
        assertEquals(1, peer.sent.count { it.prompt == "B stop" })
        assertEquals(1, peer.sent.count { it.prompt == "B again" })
        screen.tapInChat(submit().assertIsEnabled())
        waitForText("Finished B again")
        checkCurrentInput("B again", reported = 117, total = 129)
        checkExchange("B again", "questions-b.invalid", "Green", true)
        val continued = vm.state.value.current.messages.last()
        assertEquals("BeforeAfter", continued.thought)
        assertEquals(listOf(ReplyStep.Thought(0, 0, 0, 6), ReplyStep.Tool(0), ReplyStep.Thought(1, 0, 6, 11)), continued.replySteps)

        send("Revoke"); expectQuestion("Revoke"); screen.tapInChat(option("Blue"))
        seedLegacyDenial()
        expectError("Revoke")
        assertEquals(label(R.string.ask_disabled), vm.state.value.current.messages.last().error)
        assertEquals(1, peer.sent.count { it.prompt == "Revoke" })
        send("Denied"); expectError("Denied")
        assertFalse(peer.sent.single { it.prompt == "Denied" }.body.has("tools"))
        openFromComposer(); restoreActions(); back()
        localPanel(); localSwitch().performScrollTo().assertIsOn().performClick(); back()
        send("Off"); expectError("Off")
        assertFalse(peer.sent.single { it.prompt == "Off" }.body.has("tools"))
        assertTrue(vm.questions.pending.value.isEmpty())
        assertEquals(2, peer.sent.count { it.answer != null })
    }

    @Test fun localToolsRequireAManualHandoffAndRespectDenial() {
        installCalendarAndBrowser()
        // Manual actions must remain reachable even when this provider cannot use chat tool modes.
        val model = vm
        screen.runOnIdle {
            model.providers.save(deepSeekProvider, "", null)
            model.providers.configure(Mode.Chat, deepSeekProvider.models.first().id, emptyMap())
        }
        open()
        screen.onNodeWithTag("chat-tools-option:web:模型内置搜索").assertIsNotEnabled()
        val beforeModes = screen.runOnIdle { vm.state.value.draft }
        screen.onNodeWithTag("chat-tools-track:web", true).performScrollTo().assertIsNotEnabled().performTouchInput { swipeRight() }
        screen.onNodeWithTag("chat-tools-track:image", true).performScrollTo().assertIsNotEnabled().performTouchInput { click() }
        assertEquals(beforeModes, screen.runOnIdle { vm.state.value.draft })
        act("AskUser").assertIsNotEnabled()
        act("Time").assertIsNotEnabled()
        screen.onNodeWithTag("chat-tools-group:agent-tools").assertTextContains(screen.activity.getString(R.string.panel_manual_only, 0, 5))
        for (id in listOf("Time", "Create", "Calendar", "Browser")) enable(id)
        val assistant = screen.runOnIdle { decodeWorkspace(encodeWorkspace(model.backupSnapshot())).assistants.single() }
        assertEquals(ManualPanelTool.entries.toSet() - ManualPanelTool.AskUser, assistant.manualPanelTools)
        screen.onNodeWithTag("chat-tools-group:agent-tools").assertTextContains(screen.activity.getString(R.string.panel_manual_only, 4, 5))
        tap("Time")
        screen.onNodeWithTag("panel-current-time").assertIsDisplayed()
        dialogButton(android.R.string.ok)
        tap("Create")
        dialogButton(android.R.string.cancel)
        val host = shadowOf(screen.activity)
        assertNull(host.nextStartedActivity)
        tap("Create")
        dialogButton(R.string.panel_open_app)
        val create = host.nextStartedActivity
        assertEquals(Intent.ACTION_INSERT, create.action)
        assertEquals(CalendarContract.Events.CONTENT_URI, create.data)
        tap("Calendar")
        dialogButton(R.string.panel_open_app)
        val view = host.nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, view.action)
        assertEquals("time", view.data!!.pathSegments.first())
        tap("Browser")
        val input = screen.onNode(hasSetTextAction() and hasAnyAncestor(isDialog()))
        input.performTextReplacement("file:///example")
        screen.onNodeWithText(label(R.string.panel_open_app)).assertIsNotEnabled()
        input.performTextReplacement("HTTPS://fixture.invalid/guide")
        assertNull(host.nextStartedActivity)
        dialogButton(R.string.panel_open_app)
        assertEquals("https://fixture.invalid/guide", host.nextStartedActivity.dataString)
        seedLegacyDenial()
        for (id in listOf("Create", "Calendar", "Browser")) act(id).assertIsNotEnabled()
        assertNull(host.nextStartedActivity)
        restoreActions()
        act("Create").assertIsEnabled()
        assertNull(host.nextStartedActivity)
    }

    @Test fun configuredMcpAndManagementRemainScopedToTheCurrentAssistant() {
        val owner = vm.state.value.current.assistantId
        val root = screen.activity.assistantFeatureDirectory()
        val file = mcpFile(root, owner)
        val other = screen.runOnIdle {
            assertTrue(vm.addAssistant("Other assistant"))
            vm.state.value.assistants.last().id
        }
        val server = runBlocking {
            mcpFile(root, other).update { it.add(listOf(McpDefinition("Other assistant fixture", null))) }
            val catalog = file.update { it.add(listOf(McpDefinition("Fixture local", null), McpDefinition("Fixture remote", "https://fixture.invalid/mcp"))) }
            file.update { it.trust(catalog.servers.first().id, true) }.servers.first()
        }
        open()
        screen.onNodeWithTag("tools-search-field").assertDoesNotExist()
        waitForText("Fixture local")
        val selection = act(server.id)
        selection.performScrollTo().assertIsOff().performClick()
        awaitUi { runBlocking { file.read().servers.first().enabled } }
        awaitUi { screen.onAllNodes(hasTestTag("panel-action:" + server.id) and isOn()).fetchSemanticsNodes().isNotEmpty() }
        selection.assertIsOn()
        waitForText("Fixture remote")
        screen.onNodeWithText(label(R.string.mcp_config_only)).performScrollTo().assertIsDisplayed()
        tap("Mcp")
        waitForText(label(R.string.mcp_import))
        screen.onNode(hasText("Fixture remote") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        screen.onNodeWithText("Other assistant fixture").assertDoesNotExist()
        screen.onNodeWithContentDescription(label(R.string.settings_back)).performClick()
        // Leaving management reloads this assistant's catalog from disk.
        awaitUi { screen.onAllNodes(hasTestTag("panel-action:" + server.id) and isOn()).fetchSemanticsNodes().isNotEmpty() }
        act(server.id).performScrollTo().assertIsOn()
        screen.onNodeWithTag("composer-panel-dismiss").performTouchInput { click(percentOffset(.5f, .05f)) }
        screen.onNodeWithTag("chat-tools-page").assertDoesNotExist()
        assertEquals(Draft(text = "Panel draft"), vm.state.value.draft)
    }
}

// Passive observations of the first wait only. Never collect a flow or drive a clock here.
private class DrawerTrace(before: MainActivity, peer: ThreadChatStore) {
    private val old = WeakReference(before)
    private val source = peer.projectRevision
    private val start = System.nanoTime()
    private val events = mutableListOf<String>()
    private lateinit var activity: MainActivity
    lateinit var expectedOwner: ViewModelStoreOwner
    @Volatile private var mountedOwner: Boolean? = null
    @Volatile private var disposed = false
    private var polls = 0
    private var firstObserver = 0
    private var last: Sample? = null

    private data class Sample(
        val current: Boolean, val projectThread: Boolean?, val enabled: Boolean?,
        val sameSource: Boolean, val observers: Int?, val replaced: Boolean,
    )

    private fun window() = "state=" + activity.lifecycle.currentState +
        ",attached=" + (activity.window.peekDecorView()?.isAttachedToWindow == true)

    @Synchronized fun mark(event: String) {
        if (events.size < 12) events += "${(System.nanoTime() - start) / 1_000_000}ms#$polls:$event"
    }

    @Synchronized fun summary() =
        "drawer first wait: $events, polls=$polls, firstPositivePoll=$firstObserver, last=$last"

    fun installing(host: MainActivity) {
        activity = host
        mark("install new=${host !== old.get()} ${window()}")
    }

    @Composable fun ObserveMount() {
        val local = LocalViewModelStoreOwner.current
        DisposableEffect(local) {
            mountedOwner = local === expectedOwner
            disposed = false
            mark("commit owner=$mountedOwner ${window()}")
            onDispose {
                disposed = true
                mark("dispose")
            }
        }
    }

    @Synchronized fun sample(vm: HubViewModel, current: Boolean, projectThread: Boolean?, enabled: Boolean?) {
        val publication = vm.threadStore?.projectRevision
        val observed = publication?.subscriptionCount?.value
        polls++
        if (firstObserver == 0 && (observed ?: 0) > 0) firstObserver = polls
        val now = Sample(current, projectThread, enabled, publication === source, observed, vm.editorReplaced.value)
        if (last != now) mark(now.toString())
        last = now
    }

    // CI's short logger drops messages. Keep each independent observation and the original cause.
    private class SameActivity(t: Throwable) : Exception(t)
    private class WindowDetached(t: Throwable) : Exception(t)
    private class BelowStarted(t: Throwable) : Exception(t)
    private class NoTestCommit(t: Throwable) : Exception(t)
    private class OwnerMismatch(t: Throwable) : Exception(t)
    private class TestDisposed(t: Throwable) : Exception(t)
    private class TestOwnerMounted(t: Throwable) : Exception(t)
    private class DifferentPublication(t: Throwable) : Exception(t)
    private class NoPositiveSample(t: Throwable) : Exception(t)
    private class PositiveThenZero(t: Throwable) : Exception(t)
    private class PositiveAtLastPoll(t: Throwable) : Exception(t)
    private class EditorReplaced(t: Throwable) : Exception(t)
    private class CurrentChatMismatch(t: Throwable) : Exception(t)
    private class MissingProject(t: Throwable) : Exception(t)
    private class ProjectChatMismatch(t: Throwable) : Exception(t)
    private class EnabledMismatch(t: Throwable) : Exception(t)

    fun diagnose(failure: WaitFailure): WaitFailure = { message, original ->
        var cause = original
        last?.let {
            if (!it.current) cause = CurrentChatMismatch(cause)
            if (it.projectThread == null) cause = MissingProject(cause)
            if (it.projectThread == false) cause = ProjectChatMismatch(cause)
            if (it.enabled == false) cause = EnabledMismatch(cause)
            if (it.replaced) cause = EditorReplaced(cause)
            cause = when {
                !it.sameSource -> DifferentPublication(cause)
                firstObserver == 0 -> NoPositiveSample(cause)
                it.observers == 0 -> PositiveThenZero(cause)
                else -> PositiveAtLastPoll(cause)
            }
        }
        cause = when {
            mountedOwner == null -> NoTestCommit(cause)
            disposed -> TestDisposed(cause)
            mountedOwner == false -> OwnerMismatch(cause)
            else -> TestOwnerMounted(cause)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            mark("timeout ${window()}")
            if (activity.lifecycle.currentState < Lifecycle.State.STARTED) cause = BelowStarted(cause)
            if (activity.window.peekDecorView()?.isAttachedToWindow != true) cause = WindowDetached(cause)
        }
        if (activity === old.get()) cause = SameActivity(cause)
        failure("$message, ${summary()}", cause)
    }
}
