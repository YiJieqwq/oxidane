package io.hydrion.hub.ui

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.hydrion.hub.model.Conversation
import io.hydrion.hub.model.WorkspaceLoad
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.Mode
import io.hydrion.hub.provider.ChatModelPicker
import io.hydrion.hub.provider.ChatModelBrowsePage
import io.hydrion.hub.provider.ChatModelPickerBack
import io.hydrion.hub.provider.chatModelPickerPreImeBack
import io.hydrion.hub.provider.ChatModelPickerState
import io.hydrion.hub.provider.ChatPickerEasing
import io.hydrion.hub.provider.ConfigureSheet
import io.hydrion.hub.provider.route
import io.hydrion.hub.provider.chatTriggerLabel
import io.hydrion.hub.provider.chatSpeedControls
import io.hydrion.hub.provider.chatProtocol
import io.hydrion.hub.provider.ProviderSettings
import io.hydrion.hub.ui.chrome.ChatHeaderLayout
import io.hydrion.hub.ui.chrome.Header
import io.hydrion.hub.ui.chrome.ProfileEntry
import io.hydrion.hub.ui.chrome.ThreadProfile
import io.hydrion.hub.ui.chrome.ThreadProfileState
import io.hydrion.hub.ui.chrome.rememberChatBackdrop
import io.hydrion.hub.ui.chrome.ConversationTimelinePage
import io.hydrion.hub.ui.chrome.TimelineRailHost
import io.hydrion.hub.ui.chrome.rememberTimelineRailSetting
import io.hydrion.hub.ui.chrome.InteractionContextWindow
import io.hydrion.hub.ui.chrome.ThreadOverview
import io.hydrion.hub.ui.composer.PanelWindow
import io.hydrion.hub.ui.settings.AssistantDetail
import io.hydrion.hub.ui.settings.AssistantTab
import io.hydrion.hub.ui.settings.ContainerSettings
import io.hydrion.hub.ui.chrome.ContextWindowOverlay
import io.hydrion.hub.ui.chrome.ContextWindowState
import io.hydrion.hub.ui.chrome.contextWindowInput
import io.hydrion.hub.ui.chrome.conversationEnvironmentName
import io.hydrion.hub.ui.chrome.contextUsage
import io.hydrion.hub.ui.chrome.contextTurnIndex
import io.hydrion.hub.ui.chrome.visibleHistoryEstimate
import io.hydrion.hub.model.isActive
import io.hydrion.hub.ui.composer.ChatToolsPage
import io.hydrion.hub.ui.composer.AgentPermissionRows
import io.hydrion.hub.ui.composer.ComposerActionsPage
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.interaction.MutableInteractionSource
import io.hydrion.hub.ui.composer.composerAssistantName
import io.hydrion.hub.ui.composer.ComposerImePush
import io.hydrion.hub.ui.composer.pushComposerOnContact
import io.hydrion.hub.ui.composer.pushToolsOnContact
import io.hydrion.hub.ui.composer.HubComposer
import io.hydrion.hub.ui.stickers.rememberStickerDock
import io.hydrion.hub.ui.stickers.StickerPreviewWindow
import io.hydrion.hub.ui.composer.connectionInfo
import io.hydrion.hub.ui.composer.HeaderStatus
import io.hydrion.hub.ui.composer.HeaderStatusPanel
import io.hydrion.hub.ui.composer.workspaceReady
import io.hydrion.hub.ui.composer.rememberWorkspacePanel
import io.hydrion.hub.ui.composer.rememberToolsPageState
import io.hydrion.hub.ui.composer.ModelEditorComposerBridge
import io.hydrion.hub.ui.messages.ProvideMessageStyle
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.timelineScheme
import io.hydrion.hub.ui.messages.MessageTone
import io.hydrion.hub.ui.messages.containsVisibleBody
import io.hydrion.hub.ui.messages.MessageList
import io.hydrion.hub.ui.messages.matchingMessages
import androidx.compose.ui.res.stringResource
import io.hydrion.hub.R
import io.hydrion.hub.ui.messages.rememberPlainTextCopier
import io.hydrion.hub.ui.sidebar.DrawerActions
import io.hydrion.hub.ui.sidebar.DrawerHit
import io.hydrion.hub.ui.sidebar.ConversationDrawer
import io.hydrion.hub.ui.sidebar.WorkspaceDrawer
import io.hydrion.hub.ui.theme.HydrionTheme
import io.hydrion.hub.ui.theme.HubStyle
import io.hydrion.hub.ui.theme.ProviderTheme
import io.hydrion.hub.ui.theme.forChatText
import io.hydrion.hub.ui.settings.rememberThreadExport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal data class ConversationFind(
    val open: Boolean = false,
    val query: String = "",
    val messageId: String? = null,
    // Reopening the same result must scroll again even when its message and query are unchanged.
    val jump: Long = 0,
) : java.io.Serializable {
    fun matchIndex(matches: List<String>): Int = messageId?.let(matches::indexOf) ?: 0

    fun openHit(conversation: Conversation, hit: DrawerHit): ConversationFind {
        if (conversation.id != hit.id) return this
        val needle = hit.needle ?: return ConversationFind()
        val message = conversation.messages.find { it.id == hit.messageId } ?: return ConversationFind()
        return if (message.containsVisibleBody(needle)) ConversationFind(true, needle, message.id, jump + 1) else ConversationFind()
    }
}

@Composable
fun HydrionApp() {
    HydrionTheme {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onBackground) {
            ProvideTouchFeedback {
                ProvideMessageStyle { StickerPreviewWindow { Workspace(viewModel()) } }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Workspace(vm: HubViewModel) {
    val providers = vm.providers
    val state by vm.state.collectAsStateWithLifecycle()
    val load by vm.workspaceLoad.collectAsStateWithLifecycle()
    val replaced by vm.editorReplaced.collectAsStateWithLifecycle()
    // Do not expose a temporary default chat while the previous assistant is being restored.
    if (load == WorkspaceLoad.Reading) return
    if (replaced) {
        ReplacedWorkspace(vm.draftsForRecovery(state))
        return
    }
    if (load == WorkspaceLoad.Unavailable && vm.needsThreadReopen) {
        Box(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.thread_commit_uncertain))
        }
        return
    }
    LifecycleStartEffect(vm) {
        onStopOrDispose { vm.closeIdleSocket() }
    }
    // Keep drawer motion in the workspace when the conversation's keyed content is replaced.
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val drawerScope = rememberCoroutineScope()
    val catalog by providers.catalog.collectAsStateWithLifecycle()
    val current = state.current
    val exportThread = rememberThreadExport(vm)
    val contextWindow = remember(current.id, current.mode) { ContextWindowState() }
    var editTimeline by remember(current.id, current.mode) { mutableStateOf(false) }
    val profile = remember(current.id, current.mode) { ThreadProfileState() }
    val pager = key(current.id) { rememberPagerState { if (current.mode == Mode.Chat) 2 else 1 } }
    val swipeOwner = remember(pager) { ChatSwipeOwner(pager) }
    val timelineSearch = key(current.id) { rememberThreadPageSearch() }
    val timelineRail = rememberTimelineRailSetting()
    var environmentSettings by key(current.id) { rememberSaveable { mutableStateOf(false) } }
    var interactionContext by key(current.id, current.mode) { rememberSaveable { mutableStateOf(false) } }
    fun openThreadPage(destination: Int) {
        contextWindow.open = false
        drawerScope.launch { pager.animateScrollToPage(destination) }
    }
    val selection = remember(catalog, current.mode) { catalog.selection(current.mode) }
    val chatPicker = remember(current.id, current.mode) { ChatModelPickerState() }
    val ime = WindowInsets.ime
    val stickers = rememberStickerDock(current.id, current.mode)
    val imePush = remember(chatPicker, ime) { ComposerImePush(ime) }
    imePush.ObserveReturn()
    val toolsPage = if (current.mode == Mode.Chat) rememberToolsPageState(current.id) else null
    val toolsActive = toolsPage?.active == true
    val workspacePanel = rememberWorkspacePanel(current.id)
    val workspaceActive = workspacePanel.active
    val composerBridge = remember(current.id, current.mode) { ModelEditorComposerBridge() }
    val editTransition = remember { MutableTransitionState(false) }
    var editVisit by remember { mutableStateOf<ModelEditVisit?>(null) }
    val page = rememberTransition(editTransition, label = "Model configuration")
    val pageCover = page.animateFloat({ tween(ModelEditorMotionMillis, easing = ChatPickerEasing) },
        label = "Page travel and fade") { if (it) 1f else 0f }
    val navigation = WindowInsets.navigationBars
    val density = LocalDensity.current
    val keyboard = LocalSoftwareKeyboardController.current
    val view = LocalView.current
    val returning = editVisit != null && !editTransition.targetState
    val modelBrowse = rememberModelBrowseMotion(chatPicker, returning)
    val blockEditorFocus = editVisit != null && !returning
    var assistantEditor by key(current.id) { rememberSaveable { mutableStateOf<String?>(null) } }
    var initialAgentTab by key(current.id) { rememberSaveable { mutableStateOf(AssistantTab.Basic) } }
    var shortcutOnly by key(current.id) { rememberSaveable { mutableStateOf(false) } }
    var editContextLimit by key(current.id) { rememberSaveable { mutableStateOf(false) } }
    fun configureAgent(id: String, tab: AssistantTab = AssistantTab.Basic, atLimit: Boolean = false) {
        interactionContext = false
        contextWindow.open = false
        initialAgentTab = tab
        shortcutOnly = profile.active && (tab == AssistantTab.Prompt || tab == AssistantTab.Memory)
        editContextLimit = atLimit
        assistantEditor = id
    }
    var settings by rememberSaveable { mutableStateOf(false) }
    var configure by rememberSaveable { mutableStateOf(false) }
    var find by key(current.id) { rememberSaveable { mutableStateOf(ConversationFind()) } }
    var drawerHit by remember { mutableStateOf<DrawerHit?>(null) }
    LaunchedEffect(current.id, drawerHit) {
        val hit = drawerHit ?: return@LaunchedEffect
        if (hit.id == current.id) {
            val result = find.openHit(current, hit)
            // A same-thread result reuses the pager. Its message and FindBar belong on the chat page.
            if (result.open && pager.settledPage != 0) pager.scrollToPage(0)
            find = result
            drawerHit = null
        } else if (vm.state.value.current.id != hit.id) {
            drawerHit = null
        }
    }
    val hits = remember(find.query, current.messages) { matchingMessages(state, find.query) }
    val index = find.matchIndex(hits)
    var renameId by rememberSaveable { mutableStateOf<String?>(null) }
    var deleteId by rememberSaveable { mutableStateOf<String?>(null) }
    val sendScope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    // The button and a completed edge swipe share one open event. Skip restored state.
    LaunchedEffect(drawer, haptics) {
        snapshotFlow { drawer.isOpen }.drop(1).collect { open ->
            if (open) haptics.performHapticFeedback(HapticFeedbackType.GestureEnd)
        }
    }
    val focus = LocalFocusManager.current
    val timelines = rememberSaveableStateHolder()
    val drawerActions = remember(vm, timelines) {
        DrawerActions(vm::hasDrawerDraft, vm::setPinned, vm::moveConversations, vm::duplicateConversation,
            delete = { ids -> ids.forEach(timelines::removeState); vm.deleteConversations(ids) },
            vm::copyAssistant, vm::groupAssistant, vm::canRemoveAssistant, vm::removeEmptyAssistant, vm::setArchived)
    }
    val snackbar = remember { SnackbarHostState() }
    val notice by vm.notice.collectAsStateWithLifecycle()
    val errors by vm.errors.collectAsStateWithLifecycle()
    LaunchedEffect(notice) {
        notice?.let { snackbar.showSnackbar(it); vm.clearNotice() }
    }

    fun closeDrawer() { drawerScope.launch { drawer.close() } }
    fun leaveDrawer(action: () -> Unit) {
        focus.clearFocus()
        // Switching modes can change the sheet width and replace its active drag anchors.
        drawerScope.launch {
            drawer.close()
            action()
        }
    }
    fun newChat() {
        focus.clearFocus()
        vm.newConversation()
    }
    val drawerOpening = drawer.isOpen || (current.mode == Mode.Chat && drawer.targetValue == DrawerValue.Open)
    val contextCovered = drawerOpening || editTimeline || environmentSettings || settings || toolsActive || chatPicker.page != null || editVisit != null ||
        assistantEditor != null || renameId != null || deleteId != null || configure
    LaunchedEffect(contextWindow, contextCovered) { if (contextCovered) contextWindow.open = false }
    LaunchedEffect(workspacePanel, contextCovered, contextWindow.open, profile.active) {
        if (contextCovered || contextWindow.open || profile.active) workspacePanel.dismissCovered()
    }
    BackHandler(enabled = !settings && (drawerOpening || find.open)) {
        if (drawerOpening) closeDrawer() else find = ConversationFind()
    }

    if (toolsPage != null && toolsActive && !workspaceActive && !settings) ChatModelPickerBack(toolsPage::close)

    if (settings) {
        // The settings screen owns back navigation between its nested editors.
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
            ProviderTheme { ProviderSettings(providers, onBack = { settings = false }) }
        }
    } else {
        WorkspaceDrawer(
            mode = current.mode, drawer = drawer, onClose = ::closeDrawer, workspaceCovered = blockEditorFocus,
            modifier = if (current.mode == Mode.Chat) swipeOwner.observe else Modifier,
            gesturesEnabled = !profile.active && (current.mode != Mode.Chat ||
                // Timeline owns ordinary swipes, but a drawer opened from its header still needs
                // Material's drag and scrim gestures to dismiss it without changing pages.
                !workspaceActive && !toolsActive && !modelBrowse.active && !chatPicker.hasControls &&
                    (swipeOwner.isChat || drawerOpening)),
            drawerContent = { width, visible ->
                ConversationDrawer(
                    width = width,
                    containerColor = when {
                        current.mode != Mode.Chat -> MaterialTheme.colorScheme.surfaceContainerLow
                        LocalMessageStyle.current.tone == MessageTone.Dark -> HubStyle.ChatDrawerBackground
                        else -> MaterialTheme.colorScheme.background
                    },
                    allHistory = { state.history }, drawerVisible = visible,
                    assistants = state.assistants, assistantId = current.assistantId, assistantsReady = load == WorkspaceLoad.Ready,
                    onSelectAssistant = { id -> leaveDrawer { vm.selectAssistant(id) } },
                    onRenameAssistant = vm::renameAssistant, currentId = current.id, onNew = { leaveDrawer(vm::newConversation) },
                    onOpen = { id -> leaveDrawer { vm.openConversation(id) } },
                    onSettings = { closeDrawer(); settings = true }, onAssistantSettings = { configureAgent(it) },
                    onRename = { renameId = it }, onPin = vm::togglePin, onDelete = { deleteId = it }, actions = drawerActions,
                    onHit = { hit -> leaveDrawer {
                        vm.openConversation(hit.id)
                        drawerHit = hit.takeIf { it.id == vm.state.value.current.id }
                    } }
                )
            }
        ) {
            val composerCatalog = catalog
            val selectedEntry = remember(composerCatalog, current.mode) { composerCatalog.selectedEntry(current.mode) }
            val assistant = state.assistants.find { it.id == current.assistantId }
            val contextMessages = vm.contextMessages(current)
            val turnIndex = remember(contextMessages) { contextTurnIndex(contextMessages) }
            val turn = turnIndex?.let(contextMessages::get)
            // Keep the original row for the request meter. Only the visible history follows streamed edits.
            val liveTurn = turnIndex?.takeIf { turn?.status?.isActive == true }?.let(current.messages::get)
            val meter = vm.inputReading(current.id, turn)
            val input = key(meter) { meter?.collectAsStateWithLifecycle()?.value }
            val reading = remember(current.mode, current.modelRoutes, selectedEntry, turn, input) {
                contextUsage(current, selectedEntry, turn, input)
            }
            val project by vm.currentProject.collectAsStateWithLifecycle()
            val environmentName = if (current.environmentId != null)
                key(vm.environments.revision.collectAsStateWithLifecycle().value) {
                    conversationEnvironmentName(current, vm.environments::getEnvironment)
                } else if (project?.let { it.threadId == current.id && it.enabled } == true)
                    stringResource(R.string.project_files_only) else null
            val ready = workspaceReady(vm, workspacePanel, current.environmentId)
            val connection = connectionInfo(selectedEntry, turn, input)
            val threadAgent = assistant?.takeIf { current.mode == Mode.Chat && load == WorkspaceLoad.Ready }
            val modelToolsEnabled = selectedEntry?.second?.chatProtocol() == null
            val configureThreadAgent: ((AssistantTab) -> Unit)? = threadAgent?.let { owner ->
                { tab -> configureAgent(owner.id, tab) }
            }
            val exportCurrent: (() -> Unit)? = if (current.mode == Mode.Chat && vm.threadStore != null &&
                load == WorkspaceLoad.Ready && state.history.any { it.id == current.id }) ({ exportThread(current.id) }) else null
            val manageContext = threadAgent?.let { owner -> { configureAgent(owner.id, atLimit = true) } }
            // Legacy IMEs can remove the entire inset between composition and layout.
            // Place the host using the same inset frame that determines the composer shape.
            val imeInsets = imePush.layoutInsets
            val hostImeInsets = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R)
                WindowInsets(bottom = imeInsets.getBottom(LocalDensity.current)) else imeInsets
            val workspaceInput = when {
                workspacePanel.expanded -> workspacePanel.touches.workspace(Modifier, workspacePanel::close)
                    .chatModelPickerPreImeBack(true, workspacePanel::close)
                else -> Modifier
            }
            val detailBackActive = pager.settledPage > 0 && !profile.active && !workspaceActive && !contextCovered && !contextWindow.open && !find.open
            val search = timelineSearch.takeIf { pager.settledPage == 1 }
            ConversationSurface(
                Modifier.fillMaxSize().then(workspaceInput)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                    .contextWindowInput(contextWindow),
                contentAlignment = Alignment.TopCenter
            ) {
                val panelClock = when {
                    toolsActive -> toolsPage?.clock
                    modelBrowse.active -> modelBrowse.clock
                    else -> null
                }
                val tuning = chatPicker.hasControls
                val covered = panelClock != null
                val allowNavigation = !contextCovered && !find.open && !modelBrowse.active && !profile.active
                val allowSwipe = allowNavigation && !contextWindow.open && !workspaceActive
                val changingPage by remember(pager) { derivedStateOf { pager.changingPage } }
                val chatBackdrop = rememberChatBackdrop()
                // Only the sticker glass samples the conversation before its edge fades.
                val stickerBackdrop = if (chatBackdrop != null && stickers.visible &&
                    current.mode == Mode.Chat && current.messages.isNotEmpty()) {
                    rememberChatBackdrop()
                } else null
                val stickerSpace = stickers.space(hostImeInsets, navigation)
                ChatComposerLayers(
                    ime = imeInsets,
                    modifier = Modifier.fillMaxSize().behindToolsPage(profile.active)
                        .then(if (chatPicker.page == ChatModelPickerState.Page.Controls) chatPicker.effortTouches else Modifier)
                        .then(if (changingPage) Modifier.clearAndSetSemantics { } else Modifier),
                    sharePageIme = current.mode == Mode.Chat,
                    // A quick switch back can leave the old closing IME endpoint live for a few frames.
                    // Keep the transcript on the dock until the keyboard actually takes over.
                    replacingIme = stickers.visible || stickers.waitingForIme,
                    stickerHeaderBottom = if (stickerSpace > 0.dp) contextWindow.anchor.bottom else null,
                    viewingProfile = profile.active,
                    pickerEntryImePx = if (tuning || modelBrowse.active || chatPicker.drawingBubble || chatPicker.controlsVisible)
                        chatPicker.editorImePx else null,
                    panelEntryImePx = if (covered) panelClock?.entryImeHeight ?: 0 else null, dockKey = chatPicker,
                    trackPickerAnchor = { editVisit == null && (chatPicker.page != null || modelBrowse.active || chatPicker.drawingBubble) },
                    picker = if (current.mode == Mode.Chat && !toolsActive && !workspaceActive) {
                        { ChatModelPicker(providers, chatPicker, chatOverride = current.modelRoutes?.get(Mode.Chat),
                            headerBottom = contextWindow.anchor.bottom,
                            suspended = editVisit != null, hideForReturn = returning,
                            modelBrowseProgress = { modelBrowse.progress }, modifier = Modifier.fillMaxSize().windowInsetsPadding(hostImeInsets)) }
                    } else null,
                    panelDismissLayer = if (panelClock != null) ({
                        val label = stringResource(R.string.chat_tools_back)
                        val backdrop = Modifier.fillMaxSize().drawBehind {
                            val from = if (toolsActive) 0f else .33f * chatPicker.controlsProgress
                            drawRect(Color.Black.copy(alpha = from + (.45f - from) * panelClock.progress))
                        }.testTag("composer-panel-dismiss")
                            .pushToolsOnContact(toolsPage.takeIf { toolsActive && !workspaceActive }) { chatPicker.composerBounds }
                        Spacer(backdrop.clickable(
                            interactionSource = remember { MutableInteractionSource() }, indication = null, onClickLabel = label
                        ) {
                            when {
                                toolsActive -> toolsPage?.close()
                                else -> chatPicker.dismiss()
                            }
                        })
                    }) else if (tuning || chatPicker.controlsVisible) ({
                        val label = stringResource(R.string.chat_picker_close)
                        val hit = if (tuning) Modifier.testTag("effort-dismiss")
                            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null,
                                onClickLabel = label, onClick = chatPicker::dismiss) else Modifier
                        Spacer(Modifier.fillMaxSize().drawBehind {
                            drawRect(Color.Black.copy(alpha = .33f * chatPicker.controlsProgress))
                        }.then(hit))
                    }) else null,
                    aboveComposer = if (!contextCovered && !profile.active) ({
                        if (workspaceActive) {
                            HeaderStatusPanel(vm, workspacePanel, environmentName, connection, contextWindow.anchor.bottom)
                        } else if (current.mode == Mode.Chat) {
                            ContextWindowOverlay(contextWindow, Modifier.fillMaxSize()) { scroll ->
                                ThreadOverview(current, state.composerAssistantName, environmentName, reading, scroll,
                                    configureAgent = threadAgent?.let { owner -> { configureAgent(owner.id) } },
                                    rename = if (state.modeLocked) ({ contextWindow.open = false; renameId = current.id }) else null,
                                    manageEnvironment = if (load == WorkspaceLoad.Ready) ({
                                        contextWindow.open = false
                                        environmentSettings = true
                                    }) else null, manageContext = manageContext)
                            }
                        }
                    }) else null,
                    composer = {
                        // Read navigation inside the editor slot. Replacing the slot as a page moves would
                        // detach the focused BasicTextField before its selection can be parked.
                        val awayFromChat = search != null
                        val bottomBars = WindowInsets.safeDrawing
                        Box {
                            val dockPadding = if (stickerSpace > 0.dp) {
                                val panel = WindowInsets(bottom = with(density) { stickerSpace.roundToPx() })
                                val gap = hostImeInsets.union(bottomBars.only(WindowInsetsSides.Bottom)).exclude(panel)
                                Modifier.windowInsetsPadding(gap)
                            } else Modifier.windowInsetsPadding(hostImeInsets).windowInsetsPadding(bottomBars.only(WindowInsetsSides.Bottom))
                            Column(dockPadding) {
                                key(current.id) {
                                    errors[current.id]?.let { detail -> ComposerError(detail) { vm.clearError(current.id) } }
                                    // Keep the editor at the same composition position in both modes.
                                    val chipLabel = catalog.chatTriggerLabel(
                                        selectedEntry.takeIf { current.mode == Mode.Chat }, selection.label, chatPicker.previewFor(selectedEntry?.route),
                                    )
                                    HubComposer(vm, state, chipLabel, selection.available,
                                        backdrop = chatBackdrop,
                                        stickerBackdrop = stickerBackdrop ?: chatBackdrop,
                                        imePush = imePush,
                                        stickers = stickers, stickerSpace = stickerSpace,
                                        modelHeaderBottom = contextWindow.anchor.bottom,
                                        workspacePanel = workspacePanel,
                                        viewingProfile = profile.active,
                                        fast = remember(selectedEntry, selection.parameters) {
                                            selectedEntry?.let { (model, provider) ->
                                                model.chatSpeedControls(provider, selection.parameters).selected != null
                                            } == true
                                        },
                                        chatPicker = chatPicker.takeIf { current.mode == Mode.Chat },
                                        modelEditorBridge = composerBridge,
                                        chatTools = toolsPage,
                                        findOpen = remember(current.id) { derivedStateOf { find.open } },
                                        onFindInPage = { find = find.copy(open = true) },
                                        modelClock = modelBrowse.clock,
                                        panelContent = when {
                                            toolsPage != null && toolsActive && toolsPage.page == ComposerActionsPage.Tools -> ({
                                                ChatToolsPage(vm, state.draft, modelToolsEnabled, configureThreadAgent,
                                                    Modifier.testTag("chat-tools-surface"), toolsPage::close)
                                            })
                                            modelBrowse.active -> ({
                                                ChatModelBrowsePage(providers, chatPicker, chatOverride = current.modelRoutes?.get(Mode.Chat),
                                                    suspended = editVisit != null, hideForReturn = returning, settled = modelBrowse.interactive,
                                                    restoreSearchIme = returning && editVisit?.let {
                                                        it.conversationId == current.id && it.editor.imeVisible
                                                    } == true,
                                                    onEditModel = edit@{ route, browse ->
                                                        val origin = vm.state.value
                                                        if (editVisit != null || origin.current.id != current.id) return@edit
                                                        val visibleBottom = view.height - ime.getBottom(density)
                                                        val dockTravel = (visibleBottom - (chatPicker.composerBounds?.top ?: visibleBottom)).coerceAtLeast(0)
                                                        val editor = composerBridge.captureAndDismiss() ?: return@edit
                                                        editVisit = ModelEditVisit(route, current.id, origin.draft, browse, editor, dockTravel.toFloat())
                                                        editTransition.targetState = true
                                                    })
                                            })
                                            else -> null
                                        },
                                        pageSearch = search,
                                        timelineSearch = timelineSearch.takeIf { current.mode == Mode.Chat },
                                        timelineFraction = if (current.mode == Mode.Chat) pager.chromeFraction else 0f,
                                        allowImeReturn = !awayFromChat && !blockEditorFocus && !drawerOpening && !configure && !find.open &&
                                            renameId == null && deleteId == null && assistantEditor == null,
                                        onConfigure = { focus.clearFocus(); configure = true },
                                        onSend = { fromDictation ->
                                            // Dictation has already written the final transcript to the live draft.
                                            val submitted = vm.state.value
                                            if (submitted.current.id == current.id && submitted.current.mode == current.mode) {
                                                // After off-thread validation, observe and reserve the draft on the same UI turn.
                                                sendScope.launch(Dispatchers.Main) {
                                                    sendDraft(vm, providers, submitted, composerCatalog, fromDictation) {
                                                        haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                                    }?.let { vm.reportError(current.id, it) }
                                                }
                                            }
                                        })
                                }
                            }
                            PageTouchShield(changingPage)
                        }
                    },
                ) { timelineDock ->
                    Scaffold(
                        modifier = Modifier.fillMaxSize().behindToolsPage(panelClock != null || tuning)
                            .chatPageSwipe(pager, current.mode == Mode.Chat && allowSwipe),
                        contentWindowInsets = WindowInsets(0, 0, 0, 0),
                        topBar = {
                            Column {
                                Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))) {
                                    Header(
                                        mode = current.mode, locked = state.modeLocked, title = current.title, pinned = current.pinned,
                                        contextUsage = reading, contextWindow = contextWindow, page = pager.settledPage,
                                        backdrop = chatBackdrop, profile = profile, timelineRail = timelineRail,
                                        onEditTimeline = if (pager.settledPage == 1 && allowNavigation && state.modeLocked &&
                                            !current.archived && !state.isGenerating && load == WorkspaceLoad.Ready && vm.threadStore != null) ({
                                            keyboard?.hide()
                                            focus.clearFocus()
                                            editTimeline = true
                                        }) else null,
                                        onControls = if (toolsPage != null && pager.settledPage == 0 && allowNavigation) ({
                                            contextWindow.open = false
                                            toolsPage.open()
                                        }) else null,
                                        status = { room ->
                                            HeaderStatus(environmentName, ready, connection, workspacePanel, room,
                                                onProfile = { profile.show(ProfileEntry.Title) }) {
                                                contextWindow.open = false
                                            }
                                        },
                                        onPage = { openThreadPage(it) },
                                        onExportThread = exportCurrent,
                                        assistant = assistant,
                                        onMode = vm::setMode, onNew = ::newChat,
                                        onDrawer = { focus.clearFocus(); drawerScope.launch { drawer.open() } },
                                        onRename = { renameId = current.id }, onPin = { vm.togglePin(current.id) },
                                        onFind = { find = find.copy(open = true) }, onDelete = { deleteId = current.id }
                                    )
                                    PageTouchShield(changingPage)
                                }
                                if (find.open) FindBar(find.query, { find = find.copy(query = it, messageId = null) }, index, hits.size,
                                    previous = {
                                        if (hits.isNotEmpty()) find = find.copy(messageId = hits[if (index <= 0) hits.lastIndex else index - 1])
                                    },
                                    next = {
                                        if (hits.isNotEmpty()) find = find.copy(messageId = hits[(index + 1) % hits.size])
                                    },
                                    onClose = { find = ConversationFind(); focus.clearFocus() })
                            }
                        },
                        bottomBar = { Spacer(Modifier.height(timelineDock)) },
                        snackbarHost = { SnackbarHost(snackbar) }
                    ) { bars ->
                        ConversationPages(pager, allowSwipe && !swipeOwner.isChat, bars, modifier = chatBackdrop?.source ?: Modifier, timeline = {
                            CompositionLocalProvider(
                                LocalThreadPageSearch provides timelineSearch.takeIf {
                                    pager.settledPage == 1 && !pager.isScrollInProgress
                                },
                                LocalTimelinePreviewTotal provides { timelineSearch.totalTurns = it },
                            ) {
                                TimelineRailHost(timelineRail, shakeEnabled = detailBackActive && !changingPage && !interactionContext) {
                                    ConversationTimelinePage(current, assistant, vm)
                                }
                            }
                        }) {
                            val chatTouch = Modifier.pushComposerOnContact(imePush, bars,
                                enabled = allowSwipe && !changingPage && pager.settledPage == 0,
                                dock = { chatPicker.composerBounds })
                            if (current.messages.isNotEmpty()) {
                                timelines.SaveableStateProvider(current.id) {
                                    MessageList(vm, state, find.query, hits.getOrNull(index), find.jump, floatingBars = bars,
                                        modifier = chatTouch,
                                        stickerSource = stickerBackdrop?.source,
                                        headerBottomGap = if (find.open) FindBarVerticalPadding else ChatHeaderLayout.TopPadding,
                                        composerBoundsInWindow = { chatPicker.composerBounds.takeUnless { covered } })
                                }
                            } else if (current.mode == Mode.Chat) {
                                Spacer(chatTouch.fillMaxSize())
                            } else if (current.mode == Mode.Image && !state.modeLocked &&
                                !state.draft.hasInput) {
                                RecentImageConversations(
                                    history = state.history,
                                    onOpen = { id -> focus.clearFocus(); vm.openConversation(id) },
                                    modifier = Modifier.fillMaxSize().padding(bars)
                                )
                            }
                        }
                    }
                }
                // Side pages leave the first Back to the IME. If Back reaches the activity
                // while the IME is still visible, finish dismissing it without navigating.
                val imeVisible = WindowInsets.isImeVisible
                // This belongs to the screen, not the moving keyboard or editor.
                if (current.mode == Mode.Chat && stickerSpace == 0.dp && !imeVisible && imeInsets.getBottom(density) <= navigation.getBottom(density)
                    && panelClock == null && editVisit == null && !find.open && !profile.active) {
                    Box(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().height(28.dp)
                        .clipToBounds(), contentAlignment = Alignment.Center) {
                        val timeline = pager.settledPage == 1
                        PageIndicator("thread-indicator", stringResource(if (timeline) R.string.status_back
                            else R.string.conversation_timeline), (-pager.getOffsetDistanceInPages(0)).coerceIn(0f, 1f),
                            Modifier.size(56.dp, 28.dp), ink = timelineScheme(LocalMessageStyle.current.tone).onSurface) {
                            if (tuning) chatPicker.dismiss()
                            else if (!changingPage) openThreadPage(if (timeline) 0 else 1)
                        }
                    }
                }
                BackHandler(enabled = detailBackActive) {
                    if (imeVisible || ime.getBottom(density) > navigation.getBottom(density)) {
                        keyboard?.hide()
                        focus.clearFocus()
                    } else openThreadPage(0)
                }
                if (profile.active) {
                    ThreadProfile(vm, profile, workspacePanel, current, assistant ?: io.hydrion.hub.model.LocalAssistant.Default,
                        if (state.modeLocked) current.title else stringResource(
                            if (current.mode == Mode.Chat) R.string.header_new_chat else R.string.header_image_mode),
                        environmentName, ready, connection, reading,
                        onRename = if (state.modeLocked) ({ renameId = current.id }) else null,
                        configureAgent = configureThreadAgent,
                        historyTokens = if (current.mode == Mode.Chat && reading.tokens == null)
                            visibleHistoryEstimate(contextMessages, liveTurn) else null,
                        onPin = if (state.modeLocked) ({ vm.togglePin(current.id) }) else null,
                        onExportThread = exportCurrent,
                        permissions = if (toolsPage != null) ({
                            AgentPermissionRows(vm, state.draft, modelToolsEnabled)
                        }) else null)
                }
            }
            assistantEditor?.let { id ->
                val ownsThread = threadAgent?.id == id
                AssistantDetail(vm, id, initialTab = initialAgentTab, openAtContextLimit = editContextLimit,
                    shortcutOnly = shortcutOnly,
                    onThreadContext = if (ownsThread) ({
                        editContextLimit = false
                        interactionContext = true
                    }) else null) {
                    interactionContext = false
                    assistantEditor = null
                }
                if (interactionContext && ownsThread) {
                    InteractionContextWindow(reading, visibleHistoryEstimate(contextMessages, liveTurn), manageContext) {
                        interactionContext = false
                    }
                }
            }
        }
    }

    editVisit?.let { visit ->
        var earlyBack by remember(visit) { mutableStateOf(false) }
        fun startReturn() {
            // Transfer a live form input connection to search under the outgoing page.
            if (!visit.editor.imeVisible || visit.conversationId != vm.state.value.current.id) {
                keyboard?.hide()
                focus.clearFocus(force = true)
            }
            vm.restoreModelPickerDraft(visit.conversationId, visit.draft)
            editTransition.targetState = false
        }
        ModelEditorOverlay(providers, visit, returning, pageCover,
            composerBounds = { chatPicker.composerBounds }) {
            if (editTransition.targetState) {
                if (editTransition.isIdle) startReturn() else earlyBack = true
            }
        }
        if (earlyBack) LaunchedEffect(visit) {
            // A second back during entry queues one return after the configuration fully covers the source.
            snapshotFlow { editTransition.isIdle }.first { it }
            if (editTransition.targetState) startReturn()
            earlyBack = false
        }
        LaunchedEffect(visit, editTransition.targetState, current.id) {
            if (editTransition.targetState) return@LaunchedEffect
            // A return to another live conversation installs its picker/bridge on the next composition.
            if (current.id != visit.conversationId && vm.state.value.current.id == visit.conversationId) return@LaunchedEffect
            if (current.id == visit.conversationId) {
                chatPicker.restoreBrowsing(visit.browse)
                // The draft owns only its selection. PanelModelSearch owns the keyboard.
                composerBridge.restore(visit.editor.copy(imeVisible = false, focusedInput = null))
                snapshotFlow { editTransition.isIdle && chatPicker.pendingBrowseRestore == null }.first { it }
            } else snapshotFlow { editTransition.isIdle }.first { it }
            editVisit = null
        }
    }

    if (editTimeline) TimelineContextPanel(vm, current) { editTimeline = false }
    if (environmentSettings) PanelWindow({ environmentSettings = false }) { ContainerSettings(vm) { environmentSettings = false } }
    if (configure) ConfigureSheet(providers, current.mode) { configure = false }
    fun titleFor(id: String) = if (id == current.id) current.title else state.history.firstOrNull { it.id == id }?.title.orEmpty()
    renameId?.let { id ->
        var value by rememberSaveable(id) { mutableStateOf(titleFor(id)) }
        // Let Material size the content without a second, platform-controlled wrap-content width.
        AlertDialog(onDismissRequest = { renameId = null }, properties = DialogProperties(usePlatformDefaultWidth = false),
            title = { Text(stringResource(R.string.drawer_rename)) }, text = {
            OutlinedTextField(value, { value = it }, label = { Text(stringResource(R.string.drawer_title)) }, singleLine = true)
        }, confirmButton = {
            TextButton(onClick = { vm.rename(id, value.trim()); renameId = null }, enabled = value.isNotBlank()) { Text(stringResource(R.string.settings_save)) }
        }, dismissButton = { TextButton(onClick = { renameId = null }) { Text(stringResource(R.string.settings_cancel)) } })
    }
    deleteId?.let { id ->
        AlertDialog(onDismissRequest = { deleteId = null }, title = { Text(stringResource(R.string.drawer_delete)) },
            text = { Text(stringResource(R.string.drawer_delete_one, titleFor(id))) },
            confirmButton = { TextButton(onClick = { timelines.removeState(id); vm.deleteConversation(id); deleteId = null }) {
                Text(stringResource(R.string.drawer_delete), color = MaterialTheme.colorScheme.error)
            } }, dismissButton = { TextButton(onClick = { deleteId = null }) { Text(stringResource(R.string.settings_cancel)) } })
    }
}

@Composable
private fun ComposerError(detail: String, onDismiss: () -> Unit) {
    val copyText = rememberPlainTextCopier()
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).testTag("composer-error"),
        shape = MaterialTheme.shapes.medium, color = Color(0xFF9C1724), contentColor = Color.White
    ) {
        Row(Modifier.padding(start = 12.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("消息发送失败", style = MaterialTheme.typography.titleSmall)
                Text(detail, style = MaterialTheme.typography.bodySmall, maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = { copyText(detail) }) {
                Icon(Icons.Outlined.ContentCopy, "复制错误", Modifier.size(18.dp))
            }
            IconButton(onClick = onDismiss) { Icon(Icons.Outlined.Close, "关闭错误提示", Modifier.size(18.dp)) }
        }
    }
}

@Composable
private fun RecentImageConversations(
    history: List<Conversation>, onOpen: (String) -> Unit, modifier: Modifier
) {
    val recent = remember(history) {
        history.asSequence().filter { it.mode == Mode.Image && !it.archived }.take(3).toList()
    }
    BoxWithConstraints(modifier, contentAlignment = Alignment.BottomCenter) {
        val count = (maxHeight.value / 46f).toInt().coerceIn(0, recent.size)
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            recent.take(count).forEach { conversation ->
                Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small)
                    .clickable(onClickLabel = "打开会话") { onOpen(conversation.id) }
                    .heightIn(min = 46.dp).padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(Icons.Outlined.Image,
                        contentDescription = null, modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(conversation.title, style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

private val FindBarVerticalPadding = 2.dp

@Composable
private fun FindBar(query: String, onQuery: (String) -> Unit, index: Int, count: Int,
                    previous: () -> Unit, next: () -> Unit, onClose: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = FindBarVerticalPadding)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.shapes.large)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        OutlinedTextField(query, onQuery, Modifier.weight(1f).testTag("chat-find-editor"),
            textStyle = LocalTextStyle.current.forChatText(), singleLine = true,
            placeholder = { Text(stringResource(R.string.chat_find_in_page), style = LocalTextStyle.current.forChatText()) })
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (query.isNotBlank()) Text(if (count == 0) "0/0" else "${index + 1}/$count",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row {
                IconButton(previous, enabled = count > 1, modifier = Modifier.size(36.dp)) { Icon(Icons.Outlined.ExpandLess, stringResource(R.string.chat_find_previous)) }
                IconButton(next, enabled = count > 1, modifier = Modifier.size(36.dp)) { Icon(Icons.Outlined.ExpandMore, stringResource(R.string.chat_find_next)) }
            }
        }
        IconButton(onClose, Modifier.size(38.dp)) { Icon(Icons.Outlined.Close, stringResource(R.string.chat_find_close)) }
    }
}
