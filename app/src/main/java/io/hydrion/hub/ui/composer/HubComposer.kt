package io.hydrion.hub.ui.composer

import android.content.res.Configuration
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseOutCubic
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationSource
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.roundToIntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import io.hydrion.hub.R
import io.hydrion.hub.provider.ChatTriggerLabel
import io.hydrion.hub.provider.ChatTriggerText
import io.hydrion.hub.ui.chrome.ChatBackdrop
import io.hydrion.hub.ui.pickerModelLabelBounds
import io.hydrion.hub.provider.ChatModelPickerState
import io.hydrion.hub.provider.pickerBubbleHighlight
import io.hydrion.hub.provider.chatModelPickerPreImeBack
import io.hydrion.hub.model.Attachment
import io.hydrion.hub.model.MessageSticker
import io.hydrion.hub.ui.messages.MessageStickerArt
import io.hydrion.hub.model.HubState
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.LocalAssistant
import io.hydrion.hub.model.Mode
import io.hydrion.hub.ui.pickerCapsuleBounds
import io.hydrion.hub.ui.messages.BitmapPreview
import io.hydrion.hub.ui.messages.PicturePreview
import io.hydrion.hub.ui.messages.rememberAttachmentPreview
import io.hydrion.hub.ui.messages.rememberGeneratedPreview
import io.hydrion.hub.ui.stickers.StickerDock
import io.hydrion.hub.ui.stickers.StickerPanel
import io.hydrion.hub.ui.stickers.editEmoji
import io.hydrion.hub.ui.theme.HubShapes
import io.hydrion.hub.ui.theme.HubStyle
import io.hydrion.hub.ui.theme.capsuleEdge
import io.hydrion.hub.ui.theme.ChatLabelWeight
import io.hydrion.hub.ui.theme.ChatMessageWeight
import io.hydrion.hub.ui.theme.forChatText
import io.hydrion.hub.ui.ThreadPageSearch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.math.roundToInt

private data class PanelEditorReturn(val value: TextFieldValue, val imeHeight: Int)

private enum class ToolsPanel { Closed, WaitingForIme, Open }

internal val HubState.composerAssistantName: String
    get() = assistants.find { it.id == current.assistantId }?.name?.takeIf { it.isNotBlank() } ?: LocalAssistant.Default.name

private val FoldedTextStart = ChatFieldMetrics.FoldedTextStart
private val OpenTextStart = 15.dp
private val OpenTextEnd = 16.dp
private val FoldedTextTop = 5.dp
private val FoldedEditorMinHeight = 49.25.dp
private val OpenTextTop = 16.dp
private val TextBottom = 4.dp

private const val DraftLineResizeMillis = 165
private const val AttachmentResizeMillis = 80
private const val AttachmentRevealDelayMillis = 64
private const val AttachmentFadeMillis = 112
private const val AttachmentToolbarMillis = 144

private val ComposerGlyphSize = 18.dp
private val ComposerGlyphStroke = 2.dp
private val ComposerGlyphFineStroke = 1.5.dp
private val ToolbarGlyphGapReduction = 3.dp

internal data class ComposerMotionInput(
    val height: Int, val source: Int, val target: Int, val editing: Boolean, val hardwareOnly: Boolean,
    val imeVisible: Boolean = true,
)

@Composable
internal fun rememberComposerShape(input: () -> ComposerMotionInput): State<Float> {
    val readInput by rememberUpdatedState(input)
    val progress = remember { Animatable(0f) }
    LaunchedEffect(progress) {
        val motion = ComposerMotion()
        snapshotFlow { readInput() }.map { sample ->
            // Read the rendered value outside snapshotFlow so tween frames don't retrigger the input.
            motion.update(
                sample.height, sample.source, sample.target, sample.editing, sample.hardwareOnly,
                progress.value, sample.imeVisible,
            )
        }.distinctUntilChanged().collectLatest { goal ->
            when (goal) {
                is ComposerMorph.Tween -> progress.animateTo(goal.end, tween(goal.millis, easing = LinearEasing))
                is ComposerMorph.At -> progress.snapTo(goal.fraction)
                is ComposerMorph.FollowAfterBlur -> {
                    progress.snapTo(goal.fraction)
                    // collectLatest cancels the fallback when travel or the editing direction changes.
                    delay(ComposerMorph.FollowAfterBlur.IdleTimeoutMillis)
                    progress.animateTo(0f, tween(ComposerMorph.Tween.LoseFocus.millis, easing = LinearEasing))
                }
            }
        }
    }
    return progress.asState()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HubComposer(
    vm: HubViewModel,
    state: HubState,
    modelLabel: ChatTriggerLabel,
    modelAvailable: Boolean,
    fast: Boolean,
    onConfigure: () -> Unit,
    onSend: (fromDictation: Boolean) -> Unit,
    modifier: Modifier = Modifier,
    toolsAvailable: Boolean = true,
    allowImeReturn: Boolean = true,
    pageSearch: ThreadPageSearch? = null,
    timelineSearch: ThreadPageSearch? = pageSearch,
    timelineFraction: Float = if (pageSearch == null) 0f else 1f,
    workspacePanel: WorkspacePanelState = rememberWorkspacePanel(state.current.id),
    viewingProfile: Boolean = false,
    imePush: ComposerImePush? = null,
    stickers: StickerDock = remember(state.current.id) { StickerDock() },
    stickerSpace: Dp = 0.dp,
    chatPicker: ChatModelPickerState? = null,
    modelEditorBridge: ModelEditorComposerBridge? = null,
    chatTools: ToolsPageState? = null,
    findOpen: State<Boolean>? = null,
    onFindInPage: (() -> Unit)? = null,
    modelClock: PanelTravelClock? = null,
    modelHeaderBottom: Float = 0f,
    backdrop: ChatBackdrop? = null,
    stickerBackdrop: ChatBackdrop? = backdrop,
    panelContent: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val darkComposer = colors.isDarkComposer
    val darkChat = colors.darkChatPanel
    val glyphAccent = colors.composerControlInk
    val glyphLine = if (darkComposer) glyphAccent else colors.onSurfaceVariant
    val chat = state.current.mode == Mode.Chat
    val assistantName = remember(state.current.assistantId, state.assistants) { state.composerAssistantName }
    val chatDraftHint = stringResource(R.string.chat_message_hint, assistantName)
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val density = LocalDensity.current
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val imeVisible = WindowInsets.isImeVisible
    val nav = WindowInsets.navigationBars.getBottom(density)
    val current = imePush?.layoutInsets ?: WindowInsets.ime
    val source = WindowInsets.imeAnimationSource
    val target = WindowInsets.imeAnimationTarget
    val hasImeHeight by remember(current, density, nav) { derivedStateOf { current.getBottom(density) > nav } }
    val hasImeTarget by remember(target, density, nav) { derivedStateOf { target.getBottom(density) > nav } }
    val hiding by remember(source, target, density, nav) {
        derivedStateOf { source.getBottom(density) > nav && target.getBottom(density) <= nav }
    }
    val opening by remember(source, target, density, nav) {
        derivedStateOf { target.getBottom(density) > maxOf(nav, source.getBottom(density)) }
    }
    val tools = chatTools?.takeIf { state.current.mode == Mode.Chat }
    val browsing = chatPicker?.modelListNavigation == true
    val controlsOpen = chatPicker?.hasControls == true
    val attachmentsPanel = tools?.takeIf { it.active && it.page == ComposerActionsPage.Attachments }
    val morphingEditor = panelContent != null || attachmentsPanel != null
    val panelRequested = browsing || tools?.targetOpen == true
    val modelPanel = morphingEditor && tools?.active != true
    val panelClock = if (modelPanel) modelClock else tools?.clock
    val pageProgress = if (morphingEditor) panelClock?.progress ?: 0f else 0f
    val imeReturn = remember(state.current.id, state.current.mode, morphingEditor) { ComposerImeReturn() }
    val editorFocus = remember { FocusRequester() }
    val draft = state.draft
    // An unsent conversation shares its draft and insertion point between Chat and Image.
    var fieldValue by remember(state.current.id) {
        mutableStateOf(TextFieldValue(draft.text))
    }
    val editorValue = if (fieldValue.text == draft.text) fieldValue else fieldValue.copy(text = draft.text, composition = null)
    var focused by remember { mutableStateOf(false) }
    var sawKeyboard by remember { mutableStateOf(false) }
    var sawHideAnimation by remember { mutableStateOf(false) }
    var toolsPanel by remember(state.current.id, state.current.mode) { mutableStateOf(ToolsPanel.Closed) }
    val toolsRequested = toolsPanel != ToolsPanel.Closed
    fun cancelPendingTools() {
        if (toolsPanel == ToolsPanel.WaitingForIme) toolsPanel = ToolsPanel.Closed
    }
    var importError by remember(state.current.id) { mutableStateOf<String?>(null) }
    val launchPicker = rememberAttachmentPicker(vm) { importError = it }
    val capturePhoto = rememberAttachmentCamera(vm) { importError = it }
    fun pick(mime: String = if (state.current.mode == Mode.Image) "image/*" else "*/*") {
        cancelPendingTools()
        imeReturn.cancel()
        launchPicker(mime)
    }

    fun openActions(page: ComposerActionsPage) {
        stickers.close()
        if (tools == null || tools.active) return
        imeReturn.cancel()
        chatPicker?.dismiss()
        tools.open(page)
    }

    fun collapse() {
        cancelPendingTools()
        imeReturn.cancel()
        focusManager.clearFocus()
        keyboard?.hide()
    }
    val findingInChat = chat && pageSearch == null && findOpen?.value == true
    if (findingInChat) {
        // A blur can deliver the collapsed value before the focus callback. Keep only the
        // last focused range for this draft, and settle the transfer after both callbacks.
        var range by remember(state.current.id, draft) { mutableStateOf<TextRange?>(null) }
        SideEffect {
            if (focused) {
                range = editorValue.selection.takeUnless { it.collapsed }
            } else {
                val selected = range
                if (selected != null && fieldValue.text == draft.text && fieldValue.selection.collapsed) {
                    fieldValue = fieldValue.copy(selection = selected, composition = null)
                }
                range = null
            }
        }
    }
    val parkedInput = remember(pageSearch) { editorValue.copy(composition = null).takeIf { pageSearch != null } }
    var savedSelection by remember(state.current.id) { mutableStateOf<TextFieldValue?>(null) }
    // Sample the outgoing editor and actual window before its focus node detaches. Requesting
    // focus starts the destination input connection without an intervening hide/show request.
    var previousSearch by remember(state.current.id) { mutableStateOf<ThreadPageSearch?>(null) }
    var transferFocus by remember(pageSearch) {
        mutableStateOf((hasImeHeight || imeVisible) && !hiding &&
            (if (pageSearch != null) focused else previousSearch?.focused == true))
    }
    SideEffect { previousSearch = pageSearch }
    if (pageSearch != null) {
        SideEffect {
            savedSelection = parkedInput
            if (parkedInput != null && parkedInput.text == draft.text) fieldValue = parkedInput
        }
    }
    var raisedDraft by remember(state.current.id, state.current.mode) { mutableStateOf<PanelEditorReturn?>(null) }
    val returningToEditor = !viewingProfile && !panelRequested && !controlsOpen && raisedDraft != null && (panelClock?.nearEditor != false || !morphingEditor)
    var requestedDraftFocus by remember(state.current.id, state.current.mode) { mutableStateOf(false) }
    val writableDraft = !viewingProfile && !controlsOpen && (!morphingEditor || returningToEditor)
    val profileInput = remember(state.current.id, state.current.mode) { mutableStateOf<PanelEditorReturn?>(null) }
    if (!viewingProfile && !controlsOpen && !morphingEditor && raisedDraft == null) {
        // Cache the actual invoking editor, before a panel takes focus or asks the IME to hide.
        val insetPx = (current.getBottom(density) - nav).coerceAtLeast(0)
        val editingWithIme = pageSearch == null && focused && !hiding && (insetPx > 0 || imeVisible || hasImeTarget)
        SideEffect {
            // The keyboard can reach zero between tapping the header and composing the profile.
            profileInput.value = if (editingWithIme) PanelEditorReturn(editorValue.copy(composition = null), insetPx) else null
            val inset = { (current.getBottom(density) - nav).coerceAtLeast(0) }
            tools?.clock?.prepareEditor(focused && insetPx > 0, inset)
            modelClock?.prepareEditor(focused && insetPx > 0, inset)
        }
    }
    fun openEffort(picker: ChatModelPickerState) {
        stickers.close()
        // Capture synchronously. The IME can reach zero before the next composition.
        val height = (current.getBottom(density) - nav).coerceAtLeast(0)
        if (focused && !hiding && (height > 0 || imeVisible || hasImeTarget)) {
            raisedDraft = PanelEditorReturn(editorValue.copy(composition = null), height)
        }
        if (workspacePanel.active) workspacePanel.close()
        picker.openFromEditor(raisedDraft?.imeHeight ?: 0)
    }
    // Tuning and the full browser are one visit. Only the final dismissal can restore
    // the invoking draft. A search field opened during this visit does not own that return.
    LaunchedEffect(panelRequested, controlsOpen, viewingProfile) {
        if (viewingProfile) {
            raisedDraft = profileInput.value
            requestedDraftFocus = false
            collapse()
        } else if (controlsOpen) {
            requestedDraftFocus = false
            modelClock?.prepareEditor(false) { 0 }
            collapse()
        } else if (panelRequested) {
            if (panelClock != null && panelClock.entryImeHeight > 0 && raisedDraft == null) {
                raisedDraft = PanelEditorReturn(editorValue.copy(composition = null), panelClock.entryImeHeight)
            }
            requestedDraftFocus = false
            collapse()
        } else if (morphingEditor) {
            // End a possible search input session before returning to the original editor.
            collapse()
        }
    }
    LaunchedEffect(returningToEditor, morphingEditor, controlsOpen, allowImeReturn, viewingProfile) {
        if (controlsOpen || viewingProfile) return@LaunchedEffect
        val origin = raisedDraft ?: return@LaunchedEffect
        val saved = origin.value
        if (returningToEditor && !requestedDraftFocus && allowImeReturn && windowFocused && saved.text == editorValue.text) {
            fieldValue = editorValue.copy(selection = saved.selection, composition = null)
            requestedDraftFocus = true
            editorFocus.requestFocus()
            keyboard?.show()
        }
        if (!morphingEditor && !panelRequested) {
            if (requestedDraftFocus && allowImeReturn) withTimeoutOrNull(1_000) {
                snapshotFlow { current.getBottom(density) - nav }.first { it >= origin.imeHeight * .97f }
            }
            raisedDraft = null
        }
    }
    val imeActive = imeVisible || hasImeHeight || hasImeTarget
    val hiddenAfterEditing = sawKeyboard && !imeActive
    val configuration = LocalConfiguration.current
    val hardwareKeyboard = configuration.keyboard == Configuration.KEYBOARD_QWERTY &&
        configuration.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO
    val resolver = LocalContext.current.contentResolver
    val hardwareKeyboardOnly = remember(resolver, hardwareKeyboard, windowFocused) {
        hardwareKeyboard && Settings.Secure.getInt(resolver, "show_ime_with_hard_keyboard", 0) == 0
    }
    val pickerOpen = chatPicker?.page != null
    val hardwareOnly = hardwareKeyboardOnly && !pickerOpen && !hiddenAfterEditing && !sawHideAnimation
    SideEffect {
        if (fieldValue.text != draft.text) fieldValue = editorValue
        // Composing spans belong to the outgoing IME session; keep the draft text and selection.
        if ((viewingProfile || controlsOpen || morphingEditor) && fieldValue.composition != null) fieldValue = fieldValue.copy(composition = null)
        if (focused && hasImeHeight) sawKeyboard = true
        if (hiding && hasImeHeight) sawHideAnimation = true
    }
    val editorActive = if (pageSearch == null) focused else pageSearch.focused || transferFocus
    val editing = editorActive && !toolsRequested && !hiddenAfterEditing && (windowFocused || sawKeyboard && imeActive)
    // A delayed click or text callback must still belong to this draft-editing session.
    val haptics = LocalHapticFeedback.current
    val draftSession = remember(imeReturn) { mutableStateOf(true) }
    DisposableEffect(draftSession) { onDispose { draftSession.value = false } }
    fun acceptsDraftInput(): Boolean {
        val conversation = vm.state.value.current
        val draftAccepting = !morphingEditor && tools?.active != true || returningToEditor && requestedDraftFocus
        return !viewingProfile && pageSearch == null && draftSession.value && draftAccepting && conversation.id == state.current.id &&
            conversation.mode == state.current.mode && chatPicker?.page == null
    }
    fun editDraftMedia(change: () -> Unit) {
        val before = vm.state.value.draft
        change()
        val after = vm.state.value.draft
        if (after.stickers != before.stickers || after.attachments != before.attachments) {
            haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
        }
    }
    fun updateDraft(updated: TextFieldValue) {
        fieldValue = updated
        if (updated.text != vm.state.value.draft.text) {
            vm.setDraft(updated.text)
            chatPicker?.dismissEffort()
        }
    }
    // Attachments and tool settings belong to the same unsubmitted message as the recording.
    val dictation = key(state.current.id, chat, draft.attachments, draft.stickers, draft.search, draft.imageTool) {
        rememberChatDictation(
            conversationId = state.current.id,
            enabled = chat && allowImeReturn && !viewingProfile && !morphingEditor && !toolsRequested,
            readDraft = {
                fieldValue.takeIf { acceptsDraftInput() && vm.state.value.draft == draft && it.text == draft.text }
            },
            onResult = { updated, send ->
                if (acceptsDraftInput() && vm.state.value.draft == draft) {
                    updateDraft(updated)
                    if (send && modelAvailable && !vm.state.value.isGenerating) onSend(true)
                }
            },
        )
    }
    fun updateEditor(updated: TextFieldValue) {
        if (stickers.visible || dictation.isActive || !acceptsDraftInput()) return
        // Close clears focus before Find leaves composition. The field can send a deselection
        // of its last rendered text after a newer edit or cursor move in the same frame.
        if (findingInChat && !findOpen.value && updated.selection.collapsed && updated.text == editorValue.text) {
            fieldValue = fieldValue.copy(composition = null)
        } else {
            updateDraft(updated)
        }
    }
    val dictating = dictation.isActive
    val stickerAllowed = chat && allowImeReturn && !viewingProfile && !morphingEditor && pageSearch == null &&
        timelineFraction == 0f && !workspacePanel.active && !pickerOpen && !dictating && !toolsRequested
    LaunchedEffect(stickers, stickerAllowed) { if (!stickerAllowed) stickers.close() }
    val stickerOpen = stickerAllowed && stickers.visible
    SideEffect {
        imePush?.editorReady = !stickerOpen && chat && focused && windowFocused && allowImeReturn && pageSearch == null &&
            !morphingEditor && !toolsRequested && !pickerOpen && !dictating
    }
    ComposerImeReturnEffect(
        controller = imeReturn,
        enabled = !stickerOpen && allowImeReturn && !viewingProfile && !returningToEditor && !pickerOpen && !toolsRequested && !hardwareKeyboardOnly && !morphingEditor,
        editorFocused = focused, windowFocused = windowFocused && !dictation.prompting,
        imeShown = imeVisible || hasImeHeight, dismissing = hiding && imePush?.expansion != 1f, opening = opening,
        clearAfterDismissal = hiddenAfterEditing && !toolsRequested && !morphingEditor,
        selection = ComposerEditorSelection(editorValue.text, editorValue.selection.start, editorValue.selection.end),
        onRestore = {
            sawKeyboard = hasImeHeight
            sawHideAnimation = false
            if (!focused) editorFocus.requestFocus()
            imeReturn.selectionFor(editorValue.text)?.let { range ->
                val saved = TextRange(range.start, range.end)
                if (editorValue.selection != saved) {
                    fieldValue = editorValue.copy(selection = saved, composition = null)
                }
            }
            keyboard?.show()
        },
        onDismissed = { focusManager.clearFocus() },
    )
    if (toolsPanel == ToolsPanel.WaitingForIme) {
        AwaitToolsImeDismissal(imeActive, windowFocused && allowImeReturn && toolsAvailable && !pickerOpen) { present ->
            if (toolsPanel == ToolsPanel.WaitingForIme) toolsPanel = if (present) ToolsPanel.Open else ToolsPanel.Closed
        }
    }
    BackHandler(enabled = stickerOpen || dictating || toolsPanel == ToolsPanel.WaitingForIme || (focused && !toolsRequested && !pickerOpen && !morphingEditor)) {
        when {
            stickerOpen -> stickers.close()
            dictating -> dictation.cancel()
            toolsPanel == ToolsPanel.WaitingForIme -> cancelPendingTools()
            else -> collapse()
        }
    }
    val shapeProgress = rememberComposerShape {
        ComposerMotionInput(
            (current.getBottom(density) - nav).coerceAtLeast(0),
            (source.getBottom(density) - nav).coerceAtLeast(0),
            (target.getBottom(density) - nav).coerceAtLeast(0),
            editing, hardwareOnly, imeVisible,
        )
    }
    // Legacy keyboards may jump straight to zero before the flow collector sees the final inset.
    val expansion = if (stickerOpen || stickers.waitingForIme) 1f else imePush?.expansion ?: if (hasImeHeight || hasImeTarget || hardwareOnly) shapeProgress.value else 0f
    if (chatPicker != null) {
        // The same picker owns the floating controls and the full model browser.
        DisposableEffect(chatPicker) {
            onDispose {
                chatPicker.controlsProgress = 0f
                chatPicker.editorBounds = null
                chatPicker.editorTextBounds = null
                chatPicker.dismiss()
            }
        }
    }
    val hasTray = draft.attachments.isNotEmpty() || draft.stickers.isNotEmpty()
    val hasContent = draft.text.isNotEmpty() || hasTray
    val pickerEntryCount = if (attachmentsPanel != null) remember { draft.attachments.size } else null
    val returningWithAttachment = pickerEntryCount != null && !panelRequested && draft.attachments.size > pickerEntryCount
    val attachmentTransition = updateTransition(chat && hasTray, label = "Chat attachments")
    val trayPresence by attachmentTransition.animateFloat({
        tween(AttachmentToolbarMillis, delayMillis = if (targetState) 0 else 32)
    }, label = "Attachment toolbar") { if (it) 1f else 0f }
    val trayAlpha by attachmentTransition.animateFloat({
        if (targetState) tween(AttachmentFadeMillis, delayMillis = AttachmentRevealDelayMillis) else snap()
    }, label = "First attachment reveal") { if (it) 1f else 0f }
    val draftRows = rememberDraftRowMotion(if (chat) draft.text.isNotEmpty() else hasContent).fraction
    val pending by vm.awaitingSends.collectAsState(initial = emptySet())
    val waitingForSave = chat && state.current.id in pending && !state.isGenerating
    val rowGate = if (waitingForSave) 1f else if (chat) maxOf(trayPresence, draftRows) else draftRows
    val movingTrayEdge = attachmentTransition.currentState != attachmentTransition.targetState
    // Fold into the model label once and use that same label as the full browser's origin.
    val controlsMotion = remember(chatPicker) { Animatable(0f) }
    LaunchedEffect(controlsMotion, pickerOpen) {
        val goal = if (pickerOpen) 1f else 0f
        val remaining = kotlin.math.abs(goal - controlsMotion.value)
        if (remaining > 0f) controlsMotion.animateTo(goal, tween((245 * remaining).roundToInt(), easing = LinearEasing))
    }
    val controlsTravel = controlsMotion.value
    val compact = FastOutSlowInEasing.transform(controlsTravel)
    SideEffect { chatPicker?.controlsProgress = compact }
    // Let the sides clear the list before its labels fade in. Vertical travel keeps
    // using the sheet clock, so reversing it also reverses this short width transition.
    val compactShell = compact * (1f - FastOutSlowInEasing.transform((pageProgress / .56f).coerceAtMost(1f)))
    val chatToolbar = maxOf(expansion, rowGate)
    var lastToolbar by remember { mutableFloatStateOf(chatToolbar) }
    val restoringDock = !morphingEditor && raisedDraft != null
    if (!morphingEditor && !restoringDock) SideEffect { lastToolbar = chatToolbar }
    val actionRow = when {
        returningWithAttachment -> maxOf(lastToolbar, trayPresence)
        morphingEditor || restoringDock -> lastToolbar
        else -> chatToolbar
    }
    val contentProgress = if (morphingEditor) panelClock?.contentProgress ?: 0f else 0f
    val toolbar = actionRow * (1f - contentProgress)
    val draftFade = if (morphingEditor) Modifier.graphicsLayer { alpha = (1f - contentProgress / .45f).coerceIn(0f, 1f) } else Modifier
    val overlay: Any? = if (chatPicker == null || !allowImeReturn) null
        else chatPicker.page ?: tools?.takeIf { it.targetOpen }
    val editorTap = Modifier.dismissOnEditorTap(
        owner = overlay,
        onSingleTap = null,
        onFirstDown = {
            val liveText = vm.state.value.draft.text
            if (fieldValue.text == liveText) fieldValue else fieldValue.copy(text = liveText, composition = null)
        },
        onDoubleTap = { original ->
            if (vm.state.value.current.id == state.current.id && (chatPicker?.page != null || tools?.targetOpen == true)) {
                if (original.text == vm.state.value.draft.text && original.text == fieldValue.text) {
                    fieldValue = fieldValue.copy(selection = original.selection)
                }
                chatPicker?.dismiss()
                tools?.close()
            }
        },
    )
    val canSend = (modelAvailable || state.current.mode == Mode.Image) &&
        draft.hasInput
    val active = state.isGenerating
    val onAction: () -> Unit = {
        if (acceptsDraftInput() && vm.state.value.isGenerating == active && (active || !vm.awaitingSend(state.current.id))) {
            if (active) {
                vm.stop()
                if (!vm.state.value.isGenerating) haptics.performHapticFeedback(HapticFeedbackType.ToggleOff)
            } else if (canSend) {
                stickers.close()
                collapse()
                onSend(false)
            }
        }
    }
    // Share the parked width with Timeline search so a page swipe never resizes the dock.
    // Opening the status panel widens it independently without moving the footer.
    val dockInset = if (chat) ChatFieldMetrics.restingInset(rowGate) else 35.dp
    val restingInset = if (chat) lerp(dockInset, HubStyle.PageMargin, workspacePanel.progress) else dockInset
    val expandedSide = if (chat) HubStyle.ExpandedChatComposerInset else 12.25.dp
    // A single pixel past contact starts the whole animation. Keep the vertical layout
    // following the IME, even when the finger is held still or pushed back to the edge.
    val narrow = imePush?.narrowOnContact
    val widthExpansion = if (narrow == null) expansion else {
        val width = remember(imePush) { Animatable(1f) }
        LaunchedEffect(width, narrow) { width.animateTo(if (narrow) 0f else 1f, tween(140)) }
        minOf(expansion, width.value)
    }
    val normalSide = lerp(restingInset, expandedSide, widthExpansion)
    val restingGap = ChatFieldMetrics.dockGap(dockInset, with(density) { nav.toDp() }, chat)
    val normalGap = lerp(restingGap, 12.25.dp, expansion)
    var lastEditorSide by remember { mutableStateOf(normalSide) }
    var lastEditorGap by remember { mutableStateOf(normalGap) }
    var parkedDraft by remember { mutableStateOf(false) }
    var entrySide by remember { mutableStateOf(normalSide) }
    val widthReturn = remember { Animatable(1f) }
    LaunchedEffect(morphingEditor) {
        if (morphingEditor) widthReturn.snapTo(0f)
        else if (widthReturn.value < 1f) widthReturn.animateTo(1f, tween(150))
    }
    // The model browser opens out of its own label. Clear the list edges as before,
    // without carrying the narrower draft into the provider list or its return target.
    val panelSide = if (modelPanel) lerp(lastEditorSide, minOf(lastEditorSide, HubStyle.PageMargin),
        compact * rowGate) else lastEditorSide
    val editorInset = when {
        morphingEditor -> lerp(panelSide, expandedSide, pageProgress)
        restoringDock -> lastEditorSide
        else -> lerp(entrySide, normalSide, widthReturn.value)
    }
    val panelGap = if (parkedDraft) lastEditorGap else 8.dp
    val entryImeHeight = raisedDraft?.imeHeight ?: if (morphingEditor) panelClock?.entryImeHeight ?: 0 else 0
    val editorGap = when {
        !morphingEditor && !restoringDock -> normalGap
        entryImeHeight > 0 -> {
            val followingIme = panelRequested && panelClock?.passedIme == false || !panelRequested && requestedDraftFocus
            val fraction = if (followingIme) ((current.getBottom(density) - nav).toFloat() / entryImeHeight).coerceIn(0f, 1f) else 0f
            lerp(panelGap, lastEditorGap, fraction)
        }
        else -> lerp(lastEditorGap, panelGap, pageProgress)
    }
    SideEffect {
        if (morphingEditor) entrySide = lastEditorSide
        else if (!restoringDock) {
            lastEditorSide = editorInset
            lastEditorGap = normalGap
            parkedDraft = hasContent && !imeActive && !hardwareOnly
        }
    }
    val foldedHeight = if (chat) ChatFieldMetrics.SingleRowHeight else FoldedEditorMinHeight
    val editorMinHeight = lerp(foldedHeight, 46.5.dp, toolbar)
    val controlRowHeight = 47.75.dp
    val editorTextStyle = if (chat) MaterialTheme.typography.bodyLarge.forChatText(ChatMessageWeight) else MaterialTheme.typography.bodyLarge
    val textTop = lerp(FoldedTextTop, OpenTextTop, toolbar)
    // The toolbar stays docked while wrapping reveals the next line below the first.
    // Let keyboard, page and panel transitions continue to own their own geometry.
    val draftLineResize = if (chat && focused && expansion == 1f && timelineFraction == 0f &&
        !morphingEditor && !pickerOpen && !dictating) {
        Modifier.animateContentSize(tween(DraftLineResizeMillis, easing = EaseOutCubic), Alignment.TopStart)
    } else Modifier
    val bottomGap = lerp(editorGap, restingGap, compact * (1f - pageProgress))
    val mediaRowHeight = 48.dp
    val minimumEditorHeight = mediaRowHeight + controlRowHeight
    ComposerDockColumn(modifier, editorInset, bottomGap, modelLabel, compactShell,
        stickerSpace, minimumEditorHeight) { sideInset, editorWidth, editorHeight ->
        importError?.takeIf { !morphingEditor && !controlsOpen }?.let { error ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(error, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = colors.error)
                IconButton(onClick = { importError = null }) {
                    Icon(Icons.Outlined.Close, "关闭附件提示", Modifier.size(16.dp))
                }
            }
        }
        val rounded = !morphingEditor && (dictating || toolbar == 0f || compact >= .9f)
        val shape = RoundedCornerShape(lerp(24.dp, 28.dp, if (rounded) 0f else toolbar))
        val canDrag = !stickerOpen && chat && allowImeReturn && !viewingProfile && !morphingEditor && pageSearch == null && !workspacePanel.active &&
            !dictating && !pickerOpen && !toolsRequested && windowFocused
        val editorGestures = Modifier.pullUpToEdit(canDrag && !hasContent && !imeActive && toolbar == 0f) {
            if (acceptsDraftInput() && !workspacePanel.active && vm.state.value.draft == draft) {
                editorFocus.requestFocus()
                if (!hardwareKeyboardOnly) keyboard?.show()
            }
        }
        val glassFace = colors.surfaceContainerHigh.takeIf {
            chat && darkChat && backdrop != null && pageProgress == 0f && compact == 0f
        }
        val promptInk = remember(glassFace) { Modifier.glassPromptInk(glassFace) }
        MorphingComposerSurface(
            editorGestures = if (imePush != null && chatPicker != null)
                editorGestures.pushComposerOnContact(imePush, PaddingValues(0.dp), enabled = canDrag,
                    direct = true, toolbarOnly = hasContent) { chatPicker.composerBounds }
            else editorGestures,
            modifier = if (chatPicker == null) Modifier else Modifier.pickerCapsuleBounds().onGloballyPositioned {
                chatPicker.composerBounds = IntRect(it.positionInWindow().round(), it.size)
            },
            extraInset = sideInset - expandedSide,
            shape = shape,
            backdrop = backdrop,
            panelProgress = pageProgress,
            fraction = timelineFraction,
            searching = pageSearch != null,
            hasSearch = timelineSearch != null,
            search = {
                if (timelineSearch != null) TimelineSearchField(timelineSearch, R.string.timeline_search_hint,
                    opened = expansion, active = pageSearch != null, transferFocus = transferFocus,
                    captionAlpha = (2f * timelineFraction - 1f).coerceAtLeast(0f), glassFace = glassFace)
            },
        ) {
            ComposerPanelBody(panelClock, panelRequested, returningToEditor, sideInset, expandedSide, bottomGap,
                when {
                    modelPanel -> restingGap - panelGap
                    entryImeHeight > 0 -> 0.dp
                    else -> lastEditorGap - panelGap
                }, 34.dp,
                returningWithAttachment = returningWithAttachment,
                headerBottom = if (modelPanel) modelHeaderBottom else 0f,
                handleId = if (modelPanel) "model" else if (attachmentsPanel != null) "attachments" else "tools",
                dismiss = { if (modelPanel) chatPicker?.systemBack() else tools?.close() },
                panel = if (attachmentsPanel != null && onFindInPage != null) ({
                    AttachmentActionsPanel(attachmentsPanel.interactive, attachmentsPanel::close,
                        onCamera = { attachmentsPanel.close(); imeReturn.cancel(); capturePhoto() },
                        onImages = { attachmentsPanel.close(); pick("image/*") },
                        onUpload = { attachmentsPanel.close(); pick() },
                        onFind = { attachmentsPanel.close(); onFindInPage() },
                    )
                }) else panelContent) {
                EffortDockBody(chatPicker, modelLabel, darkComposer, editorWidth, compact, pageProgress) {
                    val panelDraft = stickerSpace > 0.dp && chat && !morphingEditor && !dictating
                    // On short landscape windows the tray and text can share a row. Keep
                    // the same text field and scroll its contents above the action row.
                    val inlineTray = panelDraft && hasTray && editorHeight < minimumEditorHeight + mediaRowHeight
                    val trayWidth = if (inlineTray) minOf(220.dp, editorWidth * .42f) else 0.dp
                    val remove: (String) -> Unit = { id ->
                        if (!morphingEditor && tools?.active != true && chatPicker?.page == null && compact == 0f) {
                            editDraftMedia { vm.removeAttachment(id) }
                        }
                    }
                    @Composable fun chatTray(slot: Modifier) {
                        DraftAttachmentTray(draft.attachments, chat = true, hasText = draft.text.isNotEmpty(),
                            modifier = slot.graphicsLayer { alpha = trayAlpha }, onRemove = remove,
                            stickers = draft.stickers, removeSticker = { id ->
                                if (acceptsDraftInput() && compact == 0f) editDraftMedia { vm.removeSticker(id) }
                            })
                    }
                    if (!dictating && !inlineTray) {
                        // Measure the input and toolbar first, including in short windows above the IME.
                        val tray = Modifier.weight(1f, fill = false).fillMaxWidth().then(
                            if (morphingEditor) draftFade.clearAndSetSemantics { }.revealHeight(1f - contentProgress, 0.dp)
                            else Modifier
                        )
                        if (chat) {
                            // Keep the measured slot as it closes, but only paint the live draft.
                            Box(tray.animateContentSize(tween(AttachmentResizeMillis), Alignment.CenterStart)) {
                                if (hasTray) chatTray(Modifier.fillMaxWidth())
                            }
                        } else if (draft.attachments.isNotEmpty()) {
                            DraftAttachmentTray(draft.attachments, chat = false, hasText = draft.text.isNotEmpty(),
                                modifier = tray, onRemove = remove)
                        }
                    }
                    val editorLimit = if (panelDraft && hasTray && !inlineTray)
                        Modifier.heightIn(max = editorHeight - mediaRowHeight) else Modifier
                    Box(Modifier.fillMaxWidth().then(editorLimit)) {
                        // Keep the native input connection alive beneath the one-line voice controls.
                        val editorLayer = if (dictating) Modifier.height(48.dp)
                            .clearAndSetSemantics { }.drawWithContent { } else Modifier
                        Column(editorLayer.then(draftFade)) {
                            ComposerEditorSlot(
                                editorFocus = editorFocus, modelEditorBridge = modelEditorBridge,
                                readDraft = { fieldValue },
                                restoreSelection = { fieldValue = fieldValue.copy(selection = it, composition = null) },
                                interactive = allowImeReturn,
                                dismissForModelEditor = ::collapse,
                                onEditorFocusChanged = { nowFocused ->
                                    if (nowFocused && !focused) {
                                        if (stickers.visible) stickers.close(keyboard = true)
                                        sawKeyboard = false
                                        sawHideAnimation = false
                                    }
                                    focused = nowFocused
                                },
                                modifier = if (panelDraft) Modifier.weight(1f, fill = false) else Modifier,
                            ) { draftFocusModifier ->
                                LaunchedEffect(editorFocus, pageSearch) {
                                    if (pageSearch != null) return@LaunchedEffect
                                    if (transferFocus && allowImeReturn) editorFocus.requestFocus()
                                    transferFocus = false
                                    savedSelection?.takeIf { it.text == fieldValue.text }?.let { fieldValue = it }
                                    savedSelection = null
                                }
                                val inputLabel = stringResource(R.string.chat_message_input)
                                val inputHint = if (chat) chatDraftHint else "描述想生成的图片"
                                BasicTextField(
                                    value = editorValue,
                                    enabled = pageSearch == null,
                                    readOnly = !writableDraft,
                                    onValueChange = ::updateEditor,
                                    modifier = Modifier.fillMaxWidth().padding(
                                        start = lerp(FoldedTextStart, OpenTextStart, toolbar) + trayWidth,
                                        end = lerp(FoldedTextStart, OpenTextEnd, toolbar)
                                    ).chatModelPickerPreImeBack(pickerOpen && !browsing && !morphingEditor) { chatPicker?.systemBack() }
                                        .then(draftFocusModifier)
                                        .testTag("chat-draft-editor")
                                        .semantics { contentDescription = inputLabel },
                                    textStyle = editorTextStyle.copy(
                                        color = if (darkChat) HubStyle.DarkChatInk else colors.onSurface,
                                        letterSpacing = if (chat) 0.1.sp else editorTextStyle.letterSpacing,
                                    ),
                                    cursorBrush = SolidColor(colors.primary),
                                    maxLines = if (hasContent || focused) ChatFieldMetrics.MaxLines else 1,
                                    decorationBox = { editor ->
                                        Box(Modifier.fillMaxWidth()
                                            .trackPickerEditor(chatPicker)
                                            .heightIn(min = editorMinHeight)
                                            .padding(top = textTop, bottom = TextBottom),
                                            contentAlignment = Alignment.CenterStart) {
                                            val visibleTextLine = if (chatPicker != null)
                                                Modifier.testTag("composer-editable-text").then(editorTap)
                                            else Modifier
                                            Box(Modifier.fillMaxWidth().then(draftLineResize).trackPickerEditor(chatPicker, textOnly = true)
                                                .then(visibleTextLine).offset(x = (FoldedTextStart - OpenTextStart) * timelineFraction * toolbar,
                                                    y = 3.dp * timelineFraction * toolbar), contentAlignment = Alignment.CenterStart) {
                                                if (editorValue.text.isEmpty()) {
                                                    val hintStyle = if (chat) ChatFieldMetrics.hintStyle()
                                                        else editorTextStyle.copy(fontSize = 17.sp)
                                                    val hintColor = if (chat || !darkChat) composerHintColor() else HubStyle.ComposerHint
                                                    PanelPromptText(inputHint, color = hintColor, style = hintStyle,
                                                        modifier = Modifier.align(ChatFieldMetrics.hintAlignment(toolbar))
                                                            .panelPromptOrigin().then(promptInk), fromEditor = true)
                                                }
                                                editor()
                                            }
                                        }
                                    },
                                )
                                if (inlineTray) chatTray(Modifier.align(Alignment.CenterStart)
                                    .width(trayWidth).heightIn(max = mediaRowHeight))
                            }
                            Spacer(Modifier.height(controlRowHeight * toolbar))
                        }
                        val toolbarInteractive = chatToolbar >= .6f && !morphingEditor && !pickerOpen
                        if (dictating) {
                            DictationBar(
                                level = { dictation.level },
                                onCancel = dictation::cancel, onSave = dictation::save, onSend = dictation::send,
                                canSend = modelAvailable && !state.isGenerating, waiting = dictation.waiting,
                                resultReady = dictation.resultReady,
                                // Hit test even the silent space between actions, above the live editor.
                                modifier = Modifier.fillMaxWidth().height(48.dp).pointerInput(Unit) {
                                    awaitPointerEventScope { while (true) awaitPointerEvent() }
                                },
                            )
                        } else ToolsToolbarMorph(
                            progress = 0f, toolsOpen = false, trackModel = chatPicker != null,
                            hasClearableTools = false, generating = active, canSend = canSend && !waitingForSave, chat = chat,
                            onAttach = {
                                if (acceptsDraftInput()) {
                                    if (tools != null && onFindInPage != null) openActions(ComposerActionsPage.Attachments) else pick()
                                }
                            }, onSend = onAction, onClear = {}, onBack = {},
                            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                                .height(lerp(editorMinHeight, controlRowHeight, actionRow))
                                .graphicsLayer {
                                    translationY = size.height * contentProgress
                                    scaleX = 1f - .36f * contentProgress
                                    scaleY = scaleX
                                    // Clear the bottom tools before the shrinking surface clips the glyphs.
                                    alpha = (1f - contentProgress) * (1f - 4f * timelineFraction).coerceAtLeast(0f)
                                }.testTag("composer-action-row")
                                .padding(start = ToolbarTouchOutset, end = ToolbarTouchOutset + if (chat) 2.dp else 0.dp),
                        ) { leading, trailing ->
                            if (actionRow > 0f) {
                                val reveal = Modifier.graphicsLayer {
                                    // Clear the second row before it crosses the folded prompt.
                                    alpha = if (movingTrayEdge && draft.text.isEmpty()) ((actionRow - .5f) * 2f).coerceIn(0f, 1f)
                                        else actionRow
                                    translationX = -8.dp.toPx() * (1f - actionRow)
                                }.then(if (toolbarInteractive) Modifier else Modifier.clearAndSetSemantics { })
                                Row(leading.then(reveal), verticalAlignment = Alignment.CenterVertically) {
                                    val glyph = Modifier.offset(x = -ToolbarGlyphGapReduction)
                                    if (chat) {
                                        val label = stringResource(if (stickerOpen) R.string.sticker_keyboard else R.string.chat_stickers)
                                        ComposerIconButton(label, onClick = {
                                            if (acceptsDraftInput() && stickerAllowed && vm.state.value.draft == draft) {
                                                if (stickers.visible) {
                                                    stickers.close(keyboard = true)
                                                    editorFocus.requestFocus()
                                                    if (!hardwareKeyboardOnly) keyboard?.show()
                                                } else {
                                                    val height = (current.getBottom(density) - nav).coerceAtLeast(0)
                                                    stickers.open(with(density) { height.toDp() })
                                                    collapse()
                                                    fieldValue = editorValue.copy(composition = null)
                                                }
                                                haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                                            }
                                        }, enabled = toolbarInteractive && stickerAllowed, modifier = Modifier.testTag("chat-sticker-button")) {
                                            if (stickerOpen) Icon(Icons.Outlined.Keyboard, null, glyph.size(22.dp), tint = glyphAccent)
                                            else Icon(painterResource(R.drawable.ic_chat_stickers), null, glyph, tint = glyphAccent)
                                        }
                                    } else {
                                        ComposerIconButton(stringResource(R.string.panel_open_image_tools), onClick = {
                                            if (toolsPanel == ToolsPanel.WaitingForIme) cancelPendingTools()
                                            else {
                                                imeReturn.cancel()
                                                toolsPanel = if (imeActive) ToolsPanel.WaitingForIme else ToolsPanel.Open
                                                if (imeActive) keyboard?.hide()
                                            }
                                        }, enabled = toolbarInteractive && toolsAvailable) {
                                            val track = if (darkComposer && !toolsAvailable) HubStyle.ComposerHint else glyphLine
                                            ToolGlyph(track, if (toolsAvailable) glyphAccent else track, glyph)
                                        }
                                        Box(Modifier.width(ToolbarActionSlot).height(48.dp).clearAndSetSemantics {
                                            contentDescription = "工作区终端"
                                            role = Role.Button
                                            disabled()
                                        }, contentAlignment = Alignment.Center) {
                                            TerminalGlyph(glyphAccent, glyphLine, Modifier.offset(x = -ToolbarGlyphGapReduction * 2))
                                        }
                                    }
                                }
                                Box(Modifier.weight(1f).then(reveal), contentAlignment = Alignment.CenterEnd) {
                                    val presses = remember { MutableInteractionSource() }
                                    val modelText = remember(chatPicker) { ModelLabelMeasurement() }
                                    val trigger = if (chatPicker == null) Modifier else {
                                        DisposableEffect(chatPicker) { onDispose { chatPicker.triggerBounds = null } }
                                        Modifier.testTag("chat-model-trigger").onGloballyPositioned {
                                            modelText.trigger = it
                                            chatPicker.triggerBounds = IntRect(it.positionInWindow().round(), it.size)
                                            modelText.record(chatPicker)
                                        }
                                    }
                                    val labelStartPadding = if (chat) 0.dp else 21.dp
                                    val labelEndPadding = if (chat) 6.dp else 4.dp
                                    val labelArrangement = remember(chat, density) {
                                        val inset = with(density) { 6.dp.roundToPx() }
                                        val alignment = if (!chat) Alignment.End else Alignment.Horizontal { size, space, direction ->
                                            // Shift only into spare space after measurement; long labels keep their full width.
                                            val slack = (space - size).coerceAtLeast(0)
                                            val shift = minOf(inset, slack)
                                            if (direction == LayoutDirection.Ltr) slack - shift else shift
                                        }
                                        Arrangement.spacedBy(2.dp, alignment)
                                    }
                                    val actionLabel = if (chatPicker != null) stringResource(R.string.chat_controls_select_model)
                                        else "配置模型"
                                    val closePickerLabel = stringResource(R.string.chat_picker_close)
                                    val labelStyle = if (chat) MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, fontWeight = ChatLabelWeight)
                                        else MaterialTheme.typography.labelLarge
                                    val measurer = rememberTextMeasurer()
                                    val modelWordGap = if (modelLabel.effort == null) 0 else remember(measurer, labelStyle) {
                                        measurer.measure(" ", labelStyle, maxLines = 1, softWrap = false).size.width
                                    }
                                    val triggerWidth = if (chatPicker != null) {
                                        val width = remember(measurer, modelLabel, labelStyle, fast, density) {
                                            // Keep the usual press margin when space allows. Only the text insets
                                            // consume scarce room between the Control Panel button and microphone.
                                            (25.dp + with(density) { modelLabel.width(measurer, labelStyle, modelWordGap).toDp() } + if (fast) 17.dp else 0.dp)
                                                .coerceAtLeast(44.dp)
                                        }
                                        Modifier.width(width)
                                    } else Modifier
                                    Row(trailing, verticalAlignment = Alignment.CenterVertically) {
                                        Row(
                                            Modifier.weight(1f, fill = false).then(trigger).clip(CircleShape).semantics {
                                                contentDescription = if (pickerOpen) closePickerLabel else actionLabel
                                                stateDescription = modelLabel.text
                                            }.clickable(interactionSource = presses,
                                                indication = if (chatPicker == null) LocalIndication.current else null,
                                                enabled = toolbarInteractive, role = Role.Button) {
                                                cancelPendingTools()
                                                if (chatPicker != null) {
                                                    openEffort(chatPicker)
                                                } else {
                                                    collapse()
                                                    onConfigure()
                                                }
                                            }.heightIn(min = 44.dp).then(triggerWidth)
                                                .padding(start = labelStartPadding, end = labelEndPadding),
                                            horizontalArrangement = labelArrangement,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            if (fast) {
                                                Icon(Icons.Outlined.Bolt, "快速", Modifier.size(15.dp), tint = glyphAccent)
                                            }
                                            Box(Modifier.weight(1f, fill = false)) {
                                                if (chatPicker != null) {
                                                    val pressed = presses.collectIsPressedAsState()
                                                    Spacer(Modifier.matchParentSize().clip(CircleShape).drawBehind {
                                                        if (pressed.value) drawRect(colors.pickerBubbleHighlight)
                                                    })
                                                }
                                                val textBounds = if (chatPicker != null)
                                                    Modifier.testTag("chat-model-source-label").onGloballyPositioned {
                                                        modelText.label = it
                                                        modelText.record(chatPicker)
                                                    } else Modifier
                                                if (chatPicker != null) ChatTriggerText(modelLabel, darkComposer, labelStyle, modelWordGap,
                                                    if (compact > 0f) Modifier else Modifier.pickerModelLabelBounds().then(textBounds))
                                                else Text(modelLabel.name, style = labelStyle, color = glyphAccent,
                                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                        }
                                        if (waitingForSave) {
                                            // Keep the second tap on Send separate from cancelling the local save.
                                            ComposerIconButton(stringResource(R.string.stop_pending_chat_send), onClick = {
                                                if (acceptsDraftInput() && vm.awaitingSend(state.current.id)) vm.stop()
                                            }, enabled = toolbarInteractive, modifier = Modifier.padding(end = ToolbarTouchOutset),
                                                slotWidth = 48.dp) {
                                                Box(Modifier.size(13.dp).background(colors.onSurface, RoundedCornerShape(2.dp)))
                                            }
                                        } else if (chat) {
                                            ComposerIconButton(
                                                label = stringResource(R.string.chat_dictate),
                                                onClick = {
                                                    chatPicker?.dismissEffort()
                                                    dictation.start()
                                                    if (dictation.prompting) {
                                                        imeReturn.onSpeechPrompt(ComposerEditorSelection(
                                                            fieldValue.text, fieldValue.selection.start, fieldValue.selection.end))
                                                    }
                                                },
                                                enabled = toolbarInteractive && allowImeReturn,
                                                modifier = Modifier.padding(end = ToolbarTouchOutset).testTag("chat-composer-dictate"),
                                                slotWidth = 48.dp,
                                            ) {
                                                Icon(painterResource(R.drawable.ic_chat_microphone), contentDescription = null,
                                                    modifier = Modifier.size(24.dp), tint = glyphAccent)
                                            }
                                        }
                                    }
                                }
                            } else Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
    if (stickerSpace > 0.dp) {
        if (stickerOpen) {
            StickerPanel(stickers, stickerBackdrop, Modifier.fillMaxWidth().height(stickerSpace),
                edit = { emoji ->
                    if (stickers.visible && acceptsDraftInput() && fieldValue.text == vm.state.value.draft.text) {
                        val edited = fieldValue.editEmoji(emoji)
                        if (edited != fieldValue) {
                            updateDraft(edited)
                            haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                        }
                    }
                },
                thread = state.current.id, catalog = vm.chatStickers,
                insertSticker = { item ->
                    if (stickers.visible && acceptsDraftInput() && !vm.awaitingSend(state.current.id)) {
                        editDraftMedia { vm.addSticker(item) }
                    }
                },
                isCurrent = { stickers.visible && acceptsDraftInput() })
        } else Spacer(Modifier.height(stickerSpace))
    }
    if (state.current.mode == Mode.Image && toolsPanel == ToolsPanel.Open) {
        ImageComposerTools(
            draft = draft,
            modelLabel = modelLabel.text,
            onPickReference = {
                toolsPanel = ToolsPanel.Closed
                pick()
            },
            onConfigure = {
                toolsPanel = ToolsPanel.Closed
                collapse()
                onConfigure()
            },
            onDismiss = { toolsPanel = ToolsPanel.Closed },
        )
    }
}

// During a configuration return, attachments and multi-line drafts reveal with the existing
// toolbar gate instead of adding their entire measured height on the first unfolded frame.
private fun Modifier.revealHeight(fraction: Float, folded: Dp) = clipToBounds().layout { child, constraints ->
    val measured = child.measure(constraints)
    val start = minOf(folded.roundToPx(), measured.height)
    val height = constraints.constrainHeight(start + ((measured.height - start) * fraction).roundToInt())
    layout(measured.width, height) { measured.place(0, 0) }
}

// Keep current text bounds relative to the trigger, including model changes while the picker is open.
private class ModelLabelMeasurement {
    var trigger: LayoutCoordinates? = null
    var label: LayoutCoordinates? = null

    fun record(picker: ChatModelPickerState) {
        val button = trigger?.takeIf { it.isAttached } ?: return
        val text = label?.takeIf { it.isAttached } ?: return
        val visible = button.localBoundingBoxOf(text).roundToIntRect()
            .intersect(IntRect(0, 0, button.size.width, button.size.height))
        if (visible.width > 0 && visible.height > 0) picker.modelLabelInTrigger = visible
    }
}

@Composable
private fun ComposerIconButton(label: String, onClick: () -> Unit, enabled: Boolean = true,
                               modifier: Modifier = Modifier, slotWidth: Dp = ToolbarActionSlot, glyph: @Composable () -> Unit) {
    Box(modifier.width(slotWidth).height(48.dp).clip(CircleShape)
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .semantics { contentDescription = label }, contentAlignment = Alignment.Center) { glyph() }
}

private fun DrawScope.narrowGlyphX(x: Float) = center.x + (x - center.x) * 0.90f

@Composable
private fun ToolGlyph(trackColor: Color, thumbColor: Color, modifier: Modifier) {
    Canvas(modifier.size(ComposerGlyphSize)) {
        val trackWidth = ComposerGlyphFineStroke.toPx()
        val thumbWidth = ComposerGlyphStroke.toPx()
        val margin = narrowGlyphX(trackWidth / 2)
        fun slider(row: Float, thumb: Float) {
            val y = row.dp.toPx()
            val x = narrowGlyphX(thumb.dp.toPx())
            drawLine(trackColor, Offset(margin, y), Offset(size.width - margin, y), trackWidth, StrokeCap.Round)
            drawLine(thumbColor, Offset(x, y - 1.8.dp.toPx()), Offset(x, y + 1.8.dp.toPx()), thumbWidth, StrokeCap.Round)
        }
        slider(3.5f, 11.5f)
        slider(9f, 5.5f)
        slider(14.5f, 10.5f)
    }
}

@Composable
private fun TerminalGlyph(promptColor: Color, underlineColor: Color, modifier: Modifier) {
    Canvas(modifier.size(ComposerGlyphSize)) {
        fun point(x: Float, y: Float) = Offset(narrowGlyphX(x.dp.toPx()), y.dp.toPx())
        val stroke = ComposerGlyphStroke.toPx()
        drawLine(promptColor, point(1f, 4f), point(6f, 9f), stroke, StrokeCap.Round)
        drawLine(promptColor, point(6f, 9f), point(1f, 14f), stroke, StrokeCap.Round)
        drawLine(underlineColor, point(9f, 14f), point(17f, 14f), ComposerGlyphFineStroke.toPx(), StrokeCap.Round)
    }
}

private val Attachment.hasImagePreview: Boolean
    get() = imageKey != null || (uri != null && mimeType?.startsWith("image/") == true)

@Composable
private fun DraftAttachmentTray(
    attachments: List<Attachment>, chat: Boolean, hasText: Boolean, modifier: Modifier,
    onRemove: (String) -> Unit,
    stickers: List<MessageSticker> = emptyList(), removeSticker: (String) -> Unit = {},
) {
    val bottom = if (chat || hasText && attachments.any { it.hasImagePreview }) 0.dp else 3.dp
    BoxWithConstraints(modifier.padding(start = 8.dp, end = 8.dp, top = if (chat) 8.dp else 3.dp, bottom = bottom)) {
        val previewWidth = maxWidth
        val previewHeight = minOf(120.dp, maxHeight)
        LazyRow(Modifier.fillMaxWidth().testTag("draft-attachments"),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            items(attachments, key = { it.id }) { attachment ->
                val itemMotion = if (chat) Modifier.animateItem(
                    fadeInSpec = tween(AttachmentFadeMillis, delayMillis = AttachmentRevealDelayMillis),
                    placementSpec = tween(AttachmentToolbarMillis), fadeOutSpec = null,
                ) else Modifier
                DraftAttachment(attachment, previewWidth, previewHeight, chat, itemMotion) { onRemove(attachment.id) }
            }
            items(stickers, key = { "sticker:" + it.id }) { sticker ->
                Box(Modifier.size(minOf(previewHeight, 84.dp)).testTag("draft-sticker-" + sticker.code)) {
                    MessageStickerArt(sticker, Modifier.matchParentSize().padding(4.dp))
                    IconButton({ removeSticker(sticker.id) }, Modifier.align(Alignment.TopEnd).size(32.dp)
                        .testTag("remove-draft-sticker-" + sticker.code)) {
                        Icon(Icons.Rounded.Close, stringResource(R.string.sticker_draft_remove, sticker.code),
                            Modifier.size(24.dp).background(Color.Black.copy(.75f), CircleShape).padding(2.dp),
                            tint = Color.White)
                    }
                }
            }
        }
    }
}

@Composable
private fun DraftAttachment(
    attachment: Attachment, maxWidth: Dp, maxHeight: Dp, chat: Boolean,
    modifier: Modifier, onRemove: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    if (attachment.hasImagePreview) {
        val key = attachment.imageKey
        val preview = if (key != null) {
            rememberGeneratedPreview(key, attachment.width ?: 1024, attachment.height ?: 1024, maxEdge = 480)
        } else {
            rememberAttachmentPreview(requireNotNull(attachment.uri))
        }
        // Imported files often have no stored dimensions. The decoded bitmap includes EXIF rotation.
        val bitmap = (preview as? PicturePreview.Ready)?.bitmap
        val w = bitmap?.width ?: attachment.width ?: 1
        val h = bitmap?.height ?: attachment.height ?: 1
        val ratio = if (w > 0 && h > 0) w.toFloat() / h else 1f
        // Give the remove action room even on very thin panoramas or portraits.
        val width = minOf(maxWidth, maxOf(32.dp, maxHeight * ratio))
        val height = minOf(maxHeight, maxOf(32.dp, maxWidth / ratio))
        Box(modifier.size(width, height)
            .testTag("draftImage:${attachment.id}").clip(if (chat) RoundedCornerShape(16.dp) else HubShapes.Small)) {
            BitmapPreview(preview, if (key != null) "参考图缩略图" else "图片附件", Modifier.matchParentSize(), fit = true)
            IconButton(onClick = onRemove, modifier = Modifier.align(Alignment.TopEnd).size(32.dp)) {
                if (chat) {
                    Box(Modifier.size(24.dp).background(Color.Black.copy(alpha = .75f), CircleShape),
                        contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Close, stringResource(R.string.chat_remove_draft_attachment, attachment.name),
                            Modifier.size(21.dp), tint = Color.White)
                    }
                } else {
                    Box(Modifier.size(22.dp).capsuleEdge().background(Color.Black.copy(alpha = .68f), CircleShape),
                        contentAlignment = Alignment.Center) {
                        Icon(Icons.Outlined.Close, "移除 ${attachment.name}", Modifier.size(15.dp), tint = Color.White)
                    }
                }
            }
        }
        return
    }
    if (chat) {
        Row(modifier.testTag("draftFile:${attachment.id}").heightIn(min = 40.dp).padding(start = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            val glyph = if (attachment.isArchivePreview) R.drawable.ic_draft_archive else R.drawable.lucide_file_text
            Icon(painterResource(glyph), null, Modifier.size(12.dp), tint = colors.onSurfaceVariant)
            Spacer(Modifier.width(2.dp))
            Text(attachment.name, modifier = Modifier.widthIn(max = 140.dp),
                style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.sp),
                color = colors.onSurface, overflow = TextOverflow.Ellipsis, maxLines = 1)
            IconButton(onClick = onRemove, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Rounded.Close, stringResource(R.string.chat_remove_draft_attachment, attachment.name),
                    Modifier.size(21.dp), tint = colors.onSurface)
            }
        }
        return
    }
    Row(
        modifier.capsuleEdge(HubShapes.Small).background(colors.surfaceContainerHighest, HubShapes.Small)
            .clip(HubShapes.Small).padding(start = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(Icons.Outlined.AttachFile, null, Modifier.size(15.dp))
        Text(
            attachment.name,
            modifier = Modifier.widthIn(max = 140.dp),
            style = MaterialTheme.typography.labelMedium,
            overflow = TextOverflow.Ellipsis,
            maxLines = 1,
        )
        IconButton(onClick = onRemove, modifier = Modifier.size(36.dp)) {
            Icon(Icons.Outlined.Close, "移除 ${attachment.name}", Modifier.size(15.dp))
        }
    }
}

private val archiveExtensions = setOf("zip", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar")
private val archiveMimeTypes = setOf("application/zip", "application/x-zip-compressed", "application/gzip",
    "application/x-gzip", "application/x-tar", "application/x-bzip2", "application/x-xz",
    "application/x-7z-compressed", "application/vnd.rar", "application/x-rar-compressed")
private val Attachment.isArchivePreview: Boolean
    get() = name.substringAfterLast('.', "").lowercase() in archiveExtensions || mimeType?.lowercase() in archiveMimeTypes
