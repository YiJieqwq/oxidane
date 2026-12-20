package io.hydrion.hub.ui.messages

import android.app.Application
import android.content.Context
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.hydrion.hub.R
import io.hydrion.hub.model.AppRestoreStore
import io.hydrion.hub.model.CHAT_PROTOCOL_PARAMETER
import io.hydrion.hub.model.Conversation
import io.hydrion.hub.model.Draft
import io.hydrion.hub.model.Generation
import io.hydrion.hub.model.HistoryChanges
import io.hydrion.hub.model.HistoryFile
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.LocalAssistant
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.Mode
import io.hydrion.hub.model.RemoteModel
import io.hydrion.hub.model.ThreadChatStore
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.ChatTriggerLabel
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.provider.externalModelId
import io.hydrion.hub.model.Role
import io.hydrion.hub.model.SavedWorkspace
import io.hydrion.hub.ui.composer.HubComposer
import io.hydrion.hub.ui.sidebar.DrawerActions
import io.hydrion.hub.ui.sidebar.DrawerHistoryPage
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EditedMessageBranchTest {
    @get:Rule val screen = createAndroidComposeRule<ComponentActivity>()

    @Test fun cancelThenSendInBranchAndOpenSourceHistoryCard() {
        val host = screen.activity
        val directory = Files.createTempDirectory(host.cacheDir.toPath(), "edited-branch-").toFile()
        val isolated = object : Application() {
            init { attachBaseContext(host.applicationContext) }
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = directory
            override fun getNoBackupFilesDir() = File(directory, "no-backup")
            override fun getSharedPreferences(name: String, mode: Int) = host.getSharedPreferences(directory.name, mode)
        }
        val model = ProviderModel("shared", "Shared fixture")
        val protocol = ChatProtocol.ResponsesHttp
        val providerA = Provider("previous", Mode.Chat, "Provider A", protocol.label, "https://source.invalid/v1", listOf(model))
        val providerB = Provider("selected", Mode.Chat, "Provider B", "local", "", listOf(model))
        val originalRoute = RemoteModel(providerA.id, model.id)
        val recorded = mapOf(CHAT_PROTOCOL_PARAMETER to protocol.name, "model" to model.externalModelId)
        val question = Message(role = Role.User, model = model.name, remoteModel = originalRoute,
            parameters = recorded, text = "Initial question")
        val answer = Message(role = Role.Assistant, model = model.name, remoteModel = originalRoute,
            parameters = recorded, text = "Original answer", replyTo = question.id,
            prompt = question.text, promptSourceId = question.sourceId)
        val later = question.copy(id = "later", sourceId = "later", text = "Later question")
        val source = Conversation(title = "Source fixture", messages = listOf(question, answer, later),
            contextStart = later.id, modelRoutes = mapOf(Mode.Chat to RemoteModel(providerB.id, model.id)))
        val draft = Draft("Unsent source draft")
        val edited = "Independent question"
        fun label(id: Int) = host.getString(id)
        try {
            // The normal editor reads the thread store. Also keep the original legacy-file
            // check, so cancelling must leave both the live history and the old file intact.
            val fixture = SavedWorkspace(history = listOf(source), drafts = mapOf(source.id to draft))
            val disk = HistoryFile(isolated)
            disk.save(fixture)
            val threads = ThreadChatStore(AppRestoreStore.current(isolated).threads(isolated.filesDir))
            check(threads.write(HistoryChanges().full(fixture)))
            val vm = screen.runOnIdle {
                ViewModelProvider(host, ViewModelProvider.AndroidViewModelFactory(isolated))[HubViewModel::class.java]
            }
            screen.waitUntil(5_000) { vm.state.value.history.any { it.id == source.id } }
            val before = screen.runOnIdle {
                vm.providers.save(providerA, "", null)
                vm.providers.save(providerB, "", null)
                vm.openConversation(source.id)
                vm.state.value.current
            }
            var historyOpen by mutableStateOf(false)
            screen.setContent {
                val state by vm.state.collectAsState()
                val chat = state.current
                val target = chat.messages.first()
                var sheet by remember(chat.id) { mutableStateOf<TurnSheet?>(null) }
                MaterialTheme {
                    Column {
                        UserTurn(target, chat, "", vm, state.isGenerating) { _, action -> sheet = action }
                        val catalog by vm.providers.catalog.collectAsState()
                        val currentModel = catalog.selectedModel(Mode.Chat)
                        HubComposer(vm, state, ChatTriggerLabel(currentModel?.name.orEmpty()), currentModel != null,
                            fast = false, onConfigure = {}, onSend = {})
                    }
                    sheet?.let { ChatTurnOverlay(target, chat, vm, state.isGenerating, it) { next -> sheet = next } }
                    if (historyOpen) {
                        val actions = remember(vm) {
                            DrawerActions(vm::hasDrawerDraft, vm::setPinned, vm::moveConversations, vm::duplicateConversation,
                                vm::deleteConversations, vm::copyAssistant, vm::groupAssistant, vm::canRemoveAssistant, vm::removeEmptyAssistant)
                        }
                        DrawerHistoryPage(state.history, chat.id, LocalAssistant.Default, false, actions,
                            onBack = { historyOpen = false }, onOpen = { id -> vm.openConversation(id); historyOpen = false },
                            onRename = {}, onPin = vm::togglePin)
                    }
                }
            }
            val inEditor = hasAnyAncestor(hasTestTag("user-edit-overlay"))
            val editor = hasSetTextAction() and inEditor
            fun edit(text: String) {
                screen.onNodeWithTag("message-user-bubble").performClick()
                screen.onNode(editor and hasText(question.text)).performTextReplacement(text)
            }
            fun cancelEdit() {
                screen.onNode(inEditor and hasContentDescription(label(R.string.settings_cancel)) and hasClickAction())
                    .assertIsDisplayed().performClick()
                screen.onNodeWithTag("user-edit-overlay").assertDoesNotExist()
            }
            fun menuText(text: String) = screen.onNode(hasAnyAncestor(isPopup()) and hasText(text))
            fun branchSend() = screen.onNode(hasAnyAncestor(isPopup()) and
                hasText(label(R.string.turn_send_in_branch)) and hasClickAction())
            fun openRoutes() {
                screen.onNodeWithTag("user-edit-branch").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
                branchSend().assertExists()
            }
            fun dismissRoutes() {
                InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                screen.waitUntil(5_000) { screen.onAllNodes(isPopup()).fetchSemanticsNodes().isEmpty() }
                screen.onNode(editor).assertExists()
            }
            val storedHistory = disk.path.readBytes()
            val storedWorkspace = threads.load()
            edit("Discarded edit")
            cancelEdit()
            screen.runOnIdle {
                assertEquals(before, vm.state.value.history.single())
                assertEquals(draft, vm.state.value.draft)
            }

            screen.onNode(hasSetTextAction() and hasText(draft.text)).assertIsDisplayed()
            assertArrayEquals(storedHistory, disk.path.readBytes())
            assertEquals(storedWorkspace, threads.load())
            val selectedLabel = host.getString(R.string.turn_branch_model, "Provider B · Shared fixture")
            edit("draw a fixture")
            val image = requireNotNull(vm.providers.catalog.value.selectedEntry(Mode.Image))
            val imageLabel = host.getString(R.string.turn_branch_image_model, "${image.second.name} · ${image.first.name}")
            openRoutes()
            menuText(imageLabel).performScrollTo().assertIsDisplayed()
            dismissRoutes()
            screen.onNode(editor).performTextReplacement(edited)
            // Inspect the reopened menu: a closed popup cannot prove the image route disappeared.
            openRoutes()
            menuText(imageLabel).assertDoesNotExist()
            menuText(selectedLabel).performScrollTo().assertIsDisplayed()
            screen.runOnIdle { vm.providers.save(providerB.copy(enabled = false), "", null) }
            menuText(label(R.string.model_settings_unavailable)).performScrollTo().assertIsDisplayed()
            branchSend().assertIsNotEnabled()
            screen.onNode(editor and hasText(edited)).assertExists()
            screen.runOnIdle {
                assertEquals(before, vm.state.value.current)
                assertEquals(draft, vm.state.value.draft)
                assertEquals(1, vm.state.value.history.size)
                vm.providers.save(providerB, "", null)
            }
            menuText(selectedLabel).performScrollTo().assertIsDisplayed()
            // The source context starts later. An independent prefix can still be answered.
            screen.onNodeWithText(label(R.string.turn_save_send)).assertDoesNotExist()
            branchSend().performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
            screen.waitUntil(15_000) { vm.state.value.current.id != source.id && !vm.state.value.isGenerating }
            val branch = screen.runOnIdle { vm.state.value.current }
            assertEquals(source.title + " (1)", branch.title)
            assertEquals(listOf(Role.User, Role.Assistant), branch.messages.map { it.role })
            assertEquals(edited, branch.messages.first().text)
            assertEquals(branch.messages.first().id, branch.messages.last().replyTo)
            assertEquals(Generation.Completed, branch.messages.last().status)
            assertTrue(branch.messages.last().text.contains(edited))
            assertNull(branch.contextStart)
            screen.onNodeWithText(edited).assertIsDisplayed()

            screen.runOnIdle { historyOpen = true }
            val sourceCard = hasAnyAncestor(hasTestTag("history-row-${source.id}")) and hasText(source.title) and hasClickAction()
            screen.onNode(sourceCard).performClick()
            screen.onNodeWithText(question.text).assertIsDisplayed()
            screen.runOnIdle {
                assertEquals(before, vm.state.value.current)
                assertEquals(draft, vm.state.value.draft)
                assertEquals(branch, vm.state.value.history.single { it.id == branch.id })
                vm.setContextStart(null)
            }
            val oldLabel = "Provider A · Shared fixture"
            edit("Another edit")
            openRoutes()
            menuText(selectedLabel).performScrollTo().assertIsDisplayed()
            dismissRoutes()
            screen.onNodeWithText(host.getString(R.string.turn_save_send_model, oldLabel)).performScrollTo().assertIsDisplayed()
            screen.onNodeWithText(label(R.string.turn_save_send)).assertIsEnabled()
            screen.runOnIdle { vm.providers.remove(providerA.id) }
            screen.onNodeWithText(label(R.string.turn_save_send)).assertIsNotEnabled()
            screen.onNodeWithText(label(R.string.turn_resend_unavailable)).performScrollTo().assertIsDisplayed()
            screen.onNode(editor and hasText("Another edit")).assertExists()
            openRoutes()
            menuText(selectedLabel).performScrollTo().assertIsDisplayed()
            branchSend().assertIsEnabled()
            dismissRoutes()
            screen.runOnIdle {
                assertEquals(question, vm.state.value.current.messages.first())
                assertEquals(draft, vm.state.value.draft)
                vm.providers.save(providerA, "", null)
            }
            cancelEdit()
            screen.onNode(hasSetTextAction() and hasText(draft.text)).assertIsDisplayed()
            screen.onNodeWithTag("message-user-bubble").performTouchInput { longClick() }
            screen.onNodeWithText(label(R.string.turn_resend)).performScrollTo().performClick()
            screen.onNodeWithText(oldLabel, substring = true).assertIsDisplayed()
            screen.onNode(hasAnyAncestor(isDialog()) and hasText(label(R.string.settings_cancel)) and hasClickAction())
                .assertIsDisplayed().performClick()
            screen.runOnIdle { assertEquals(draft, vm.state.value.draft) }
        } finally {
            screen.activityRule.scenario.close()
            host.deleteSharedPreferences(directory.name)
            directory.deleteRecursively()
        }
    }
}
