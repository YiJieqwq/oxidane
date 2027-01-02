@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package io.hydrion.hub.ui.composer

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.PixelCopy
import android.view.View
import android.view.Window
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.unit.roundToIntRect
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role as UiRole
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.util.concurrent.atomic.AtomicInteger
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import io.hydrion.hub.MainActivity
import io.hydrion.hub.ui.TouchRecorder
import io.hydrion.hub.R
import io.hydrion.hub.localtools.NoteType
import io.hydrion.hub.localtools.memoryFile
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.*
import io.hydrion.hub.ui.assertChatTextStyle
import io.hydrion.hub.ui.assertComposerGlassTint
import io.hydrion.hub.ui.assertFlatChatEdges
import io.hydrion.hub.ui.assertHeaderGlassTint
import io.hydrion.hub.ui.assertGlassEditor
import io.hydrion.hub.ui.withChatFinish
import io.hydrion.hub.ui.openConversationTimeline
import io.hydrion.hub.ui.returnFromTimeline
import io.hydrion.hub.ui.HydrionApp
import io.hydrion.hub.ui.chrome.ContextUsage
import io.hydrion.hub.ui.chrome.ContextWindowState
import io.hydrion.hub.ui.chrome.Header
import io.hydrion.hub.ui.chrome.HeaderSurface
import io.hydrion.hub.ui.chrome.profileFrost
import io.hydrion.hub.ui.chrome.rememberChatBackdrop
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.MessageStyle
import io.hydrion.hub.ui.messages.MessageStyleStore
import io.hydrion.hub.ui.messages.MessageTone
import io.hydrion.hub.ui.settings.StyleEditorState
import io.hydrion.hub.ui.settings.assistantFeatureDirectory
import java.io.File
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w393dp-h851dp-night-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposerPanelJourneyTest {
    private val ui = createAndroidComposeRule<MainActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(IsolatedMessageStyles()).around(ui)
    private lateinit var vm: HubViewModel
    private lateinit var host: View
    private var hides = 0
    private var shows = 0
    private val haptics = TouchRecorder()
    private val pulses get() = haptics.pulses
    private val keyboardTaps get() = pulses.count { it == HapticFeedbackType.KeyboardTap }
    private val ticks get() = pulses.count { it == HapticFeedbackType.SegmentTick }
    private val ime = object : SoftwareKeyboardController {
        override fun hide() { hides++ }
        override fun show() { shows++ }
    }
    private val draft = "Which model should we try?"
    private val selection = TextRange(6, 11)
    private val stickerButton get() = ui.onNodeWithContentDescription(ui.activity.getString(R.string.chat_stickers))

    private fun tag(id: String) = ui.onNodeWithTag(id, useUnmergedTree = true)
    private fun bounds(id: String) = tag(id).fetchSemanticsNode().boundsInRoot
    private fun drawn(id: String): Rect {
        val layout = tag(id).fetchSemanticsNode().layoutInfo
        return ui.runOnUiThread {
            val c = layout.coordinates
            Rect(c.localToRoot(Offset.Zero), c.localToRoot(Offset(c.size.width.toFloat(), c.size.height.toFloat())))
        }
    }
    private val shell get() = bounds("composer-capsule")
    private val editor get() = ui.onNode(hasTestTag("chat-draft-editor") and hasSetTextAction())
    private fun back() = ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }

    private fun startAttachmentProvider() {
        // Each simulated install has its own filesDir even when Robolectric reuses the JVM.
        val context = ui.activity.applicationContext
        requireNotNull(context.contentResolver.acquireContentProviderClient("${context.packageName}.images")).close()
    }

    private val fixtureOwner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }

    @After fun closeOfflineCatalog() = ui.runOnUiThread { fixtureOwner.viewModelStore.clear() }

    @Before fun loadOfflineCatalog() {
        // The default AndroidViewModel factory can outlive a Robolectric Application. Keep
        // this catalog, thread and workspace binding on the current simulated installation.
        vm = ui.runOnIdle {
            val factory = object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = HubViewModel(ui.activity.application) as T
            }
            ViewModelProvider(fixtureOwner, factory)[HubViewModel::class.java]
        }
        ui.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.workspaceLoad.value == WorkspaceLoad.Ready
        }
        val replyId = ui.seedStoppedReply(vm, "Can we compare a few models?", "Offline demo", search = "禁用", imageTool = "禁用")
        ui.runOnIdle {
            check(vm.editMessage(replyId, "The list has three sample providers. Open Models to browse them."))
            vm.rename(vm.state.value.current.id, "Model comparison")
            for ((id, label) in listOf("a" to "OpenAI examples", "b" to "Research lab", "c" to "Local archive")) {
                val names = listOf("GPT-4.1", "GPT-4o mini", "GPT reasoning", "Atlas", "Orion", "Nova")
                val models = List(18) { n -> ProviderModel("model-$n",
                    if (id == "c" && n == 17) "Single offline example" else "${names[n % names.size]} · ${n + 1}") }
                vm.providers.save(Provider(id, Mode.Chat, label, "local", "", models), "", null)
                vm.providers.setChatModelFavorite(RemoteModel(id, models[0].id), true)
            }
            vm.providers.configure(Mode.Chat, RemoteModel("a", "model-0"), emptyMap())
            vm.setDraft(draft)
            ui.activity.setContent {
                host = LocalView.current
                CompositionLocalProvider(LocalViewModelStoreOwner provides fixtureOwner,
                    LocalHapticFeedback provides haptics,
                    LocalSoftwareKeyboardController provides ime) { HydrionApp() }
            }
        }
    }

    private fun keyboard(heightDp: Int, navigationDp: Int? = null) = ui.runOnUiThread {
        val height = (heightDp * host.resources.displayMetrics.density).roundToInt()
        ViewCompat.dispatchApplyWindowInsets(host, keyboardInsets(height, navigationDp))
    }

    private fun keyboardInsets(height: Int, navigationDp: Int?): WindowInsetsCompat {
        val density = host.resources.displayMetrics.density
        val base = ViewCompat.getRootWindowInsets(host) ?: WindowInsetsCompat.CONSUMED
        val frame = WindowInsetsCompat.Builder(base)
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, height))
            .setVisible(WindowInsetsCompat.Type.ime(), height > 0)
        if (navigationDp != null) frame.setInsets(WindowInsetsCompat.Type.navigationBars(),
            Insets.of(0, 0, 0, (navigationDp * density).roundToInt())).setVisible(WindowInsetsCompat.Type.navigationBars(), true)
        return frame.build()
    }

    // Editor selection handles can have a separate popup root.
    private val chatRoot get() = ui.onNode(isRoot() and hasAnyDescendant(hasTestTag("composer-capsule")), true)

    private fun interactiveKeyboard(): InteractiveKeyboard {
        editor.performClick()
        keyboard(300, 24)
        return ui.runOnIdle {
            Shadow.extract<InteractiveKeyboard>(ui.activity.window.insetsController).apply {
                height = (300 * ui.density.density).roundToInt()
                content = ui.activity.findViewById(android.R.id.content)
                insets = { keyboardInsets(it, 24) }
            }
        }
    }

    private var pixels: Bitmap? = null
    private fun windowFrame(dialog: Window? = null): Bitmap {
        val status = AtomicInteger(-1)
        val frame = ui.runOnUiThread {
            val window = dialog ?: ui.activity.window
            val view = window.decorView
            val frame = pixels?.takeIf { it.width == view.width && it.height == view.height }
                ?: Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { pixels = it }
            PixelCopy.request(window, frame, status::set, Handler(Looper.getMainLooper()))
            frame
        }
        ui.waitUntil(5_000) { status.get() >= 0 }
        check(status.get() == PixelCopy.SUCCESS)
        return frame
    }

    private fun capture(name: String, sampled: Bitmap? = null, directory: String = "HYDRION_PANEL_PREVIEW_DIR") {
        val path = System.getenv(directory)?.let { File(it).apply { mkdirs() } } ?: return
        val frame = sampled ?: windowFrame()
        File(path, "$name.png").outputStream().use { frame.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun backingPixel(box: Rect, frame: Bitmap = windowFrame()): Int = frame.getPixel(
        (box.left + 4 * ui.density.density).roundToInt(), box.center.y.roundToInt())

    private val workspaceBacking = 0xFF1B1B1B.toInt()
    private val lightMessageBacking = 0xFFE9ECEF.toInt()
    private val expressiveBacking = 0xFF282C31.toInt()
    private val darkGlassOutline = 0xFF393E44.toInt()
    private val lightGlassOutline = 0xFFC5CAD1.toInt()
    private val controlRim = 0xFF414141.toInt()
    private val editorHint = 0xFFC1C6CC.toInt()

    private fun textLayout(node: SemanticsNodeInteraction): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }

    private fun textColor(node: SemanticsNodeInteraction) = textLayout(node).layoutInput.style.color.toArgb()

    private fun tapOutside(at: Offset) = ui.onRoot().performTouchInput { click(at) }

    private fun fillTimeline() {
        repeat(12) { turn ->
            val replyId = ui.seedStoppedReply(vm, "Offline question ${turn + 1}", "Offline demo", search = "禁用", imageTool = "禁用")
            ui.runOnIdle { check(vm.editMessage(replyId, "Offline answer ${turn + 1}.\nA second line for the viewport.")) }
        }
        ui.runOnIdle { vm.setDraft(draft) }
    }

    private fun openPanel(panel: String) {
        if (panel == "tools") tag("header-more").performSemanticsAction(SemanticsActions.OnLongClick)
        else {
            tag("chat-model-trigger").performClick()
            if (!ui.mainClock.autoAdvance) {
                // Let the floating controls finish their reveal before tapping the model name.
                val clock = ui.mainClock
                clock.advanceTimeByFrame()
                val finish = clock.currentTime + PickerBubbleMotionMillis
                do {
                    clock.advanceTimeByFrame()
                    ui.waitForIdle()
                } while (clock.currentTime < finish)
            }
            tag("chat-model-select").assertIsDisplayed().performClick()
        }
    }

    private fun scrollMax(id: String) = tag(id).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].maxValue()

    @Test fun chatDraftFileAndPhotoPreviewsScrollAndRemoveIndependently() {
        startAttachmentProvider()
        val context = ui.activity.applicationContext
        val copies = File(context.cacheDir, "copies").apply { mkdirs() }
        val photoFile = File.createTempFile("composer-square-", ".png", copies)
        try {
            val bitmap = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
            val leftColor = Color.rgb(90, 164, 176)
            val rightColor = Color.rgb(241, 185, 100)
            try {
                val canvas = Canvas(bitmap)
                canvas.drawColor(leftColor)
                val ink = Paint(Paint.ANTI_ALIAS_FLAG)
                ink.color = rightColor
                canvas.drawRect(64f, 0f, 128f, 128f, ink)
                ink.color = Color.rgb(252, 228, 202)
                canvas.drawCircle(69f, 43f, 19f, ink)
                photoFile.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { bitmap.recycle() }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.images", photoFile)
            val photo = Attachment("square", "Sample square.png", uri = uri.toString(), mimeType = "image/png")
            val file = Attachment("notes", "Field notes.zip", mimeType = "application/zip")
            val tail = Attachment("tail", "Last page.pdf", mimeType = "application/pdf")
            val longFile = tail.copy(id = "long", name = "Reference dataset with a long descriptive title ".repeat(4) + ".pdf")
            val tray = tag("draft-attachments")
            val dp = ui.density.density
            val messages = ui.runOnIdle { vm.state.value.current.messages }
            fun remove(item: Attachment) = ui.onNode(
                hasContentDescription(context.getString(R.string.chat_remove_draft_attachment, item.name)) and hasClickAction())
            fun readPixel(frame: Bitmap, box: Rect, x: Float, y: Float) = frame.getPixel(
                (box.left + x * box.width).roundToInt(), (box.top + y * box.height).roundToInt())

            editor.performClick().performTextInputSelection(selection)
            keyboard(260)
            ui.runOnIdle { vm.addAttachment(file) }
            val fileBox = tag("draftFile:${file.id}").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            assertTrue("File preview has a 40dp touch row", fileBox.height >= 40f * dp - 1f)
            val filename = ui.onNodeWithText(file.name, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            val removeFile = remove(file).assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            assertTrue("File icon, name and remove action stay on one row",
                filename.left > fileBox.left && filename.right <= removeFile.left && filename.center.y in removeFile.top..removeFile.bottom)
            val fileFrame = windowFrame()
            // Compare to the bare glass beside the file at the same height.
            val row = (fileBox.top + 3f * dp).roundToInt()
            val backing = fileFrame.getPixel((fileBox.right + 3f * dp).roundToInt(), row)
            assertEquals("File name sits directly on the composer", backing,
                fileFrame.getPixel(filename.center.x.roundToInt(), row))
            capture("draft-file-ime", fileFrame)
            remove(file).performTouchInput { click() }
            tray.assertDoesNotExist()
            editor.assertIsFocused().assertTextEquals(draft)

            ui.runOnIdle { vm.addAttachment(photo) }
            val previewTag = "draftImage:${photo.id}"
            val decoded = hasContentDescription("图片附件") and hasAnyAncestor(hasTestTag(previewTag))
            ui.waitUntil(10_000) { ui.onAllNodes(decoded, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            val preview = tag(previewTag).assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            assertEquals("Square preview reaches its reference size", 120f * dp, preview.width, 1f)
            assertEquals("Square thumbnail preserves its aspect ratio", preview.width, preview.height, 1f)
            assertTrue("Text field remains below the image", editor.fetchSemanticsNode().boundsInWindow.top >= preview.bottom)
            val photoFrame = windowFrame()
            assertEquals(leftColor, readPixel(photoFrame, preview, .1f, .6f))
            assertEquals(rightColor, readPixel(photoFrame, preview, .9f, .6f))
            val close = remove(photo).assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            assertTrue("Photo remove is accessible from its upper right corner",
                close.center.x in preview.center.x..preview.right && close.center.y in preview.top..preview.center.y)
            val closeSurface = photoFrame.getPixel(close.center.x.roundToInt(), (close.center.y - 8f * dp).roundToInt())
            assertTrue("Dark close surface contrasts with the photo under it", ColorUtils.calculateContrast(closeSurface, rightColor) >= 3.0)
            capture("draft-square-ime", photoFrame)

            ui.runOnIdle { listOf(longFile, file, tail).forEach(vm::addAttachment) }
            tray.performScrollToIndex(1)
            val longName = ui.onNodeWithText(longFile.name, useUnmergedTree = true).assertIsDisplayed()
            val layout = mutableListOf<TextLayoutResult>()
            longName.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
            assertEquals(1, layout.single().lineCount)
            assertTrue("Only the painted filename is shortened", layout.single().isLineEllipsized(0))
            assertTrue("Multiple attachments overflow the tray",
                tray.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange].maxValue() > 0f)
            tray.performScrollToIndex(3)
            remove(tail).assertIsDisplayed().performTouchInput { click() }
            ui.runOnIdle { assertEquals(listOf(photo, longFile, file), vm.state.value.draft.attachments) }
            tray.performScrollToIndex(0)
            remove(photo).assertIsDisplayed().performTouchInput { click() }
            ui.runOnIdle {
                assertEquals(listOf(longFile, file), vm.state.value.draft.attachments)
                assertEquals(messages, vm.state.value.current.messages)
            }
            editor.assertIsFocused().assertTextEquals(draft)
            assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        } finally { photoFile.delete() }
    }

    private fun sampleAttachmentTravel(capturePrefix: String? = null, action: () -> Unit): List<Rect> {
        val clock = ui.mainClock
        val frames = mutableListOf(shell)
        clock.autoAdvance = false
        try {
            if (capturePrefix != null) capture("$capturePrefix-00")
            action()
            repeat(32) { i ->
                clock.advanceTimeByFrame()
                frames += shell
                if (capturePrefix != null && (i < 16 || i == 31))
                    capture("$capturePrefix-" + (i + 1).toString().padStart(2, '0'))
            }
        } finally { clock.autoAdvance = true }
        if (capturePrefix != null) System.getenv("HYDRION_PANEL_PREVIEW_DIR")?.let { directory ->
            File(directory, "$capturePrefix.csv").writeText(buildString {
                appendLine("frame,left_px,top_px,right_px,bottom_px,height_px")
                frames.forEachIndexed { index, box ->
                    appendLine("$index,${box.left},${box.top},${box.right},${box.bottom},${box.height}")
                }
            })
        }
        return frames
    }

    private fun assertAttachmentTravel(label: String, frames: List<Rect>) {
        val heights = frames.map { it.height }
        val travel = heights.last() - heights.first()
        val dp = ui.density.density
        assertTrue("$label endpoints: $heights", abs(travel) > 40f * dp)
        val steps = heights.zipWithNext { before, after -> (after - before) * if (travel >= 0) 1f else -1f }
        assertTrue("$label should pass through several intermediate heights: $heights",
            heights.distinct().size >= 5)
        assertTrue("$label should keep travelling in the intended direction: $heights", steps.all { it >= -1f })
        assertTrue("$label should not jump most of the total distance in a single frame: $heights",
            steps.max() <= abs(travel) * .5f + 1f)
    }

    private fun takeFixturePhoto(color: Int = Color.rgb(56, 117, 132)): Intent {
        startAttachmentProvider()
        ui.onNodeWithText(ui.activity.getString(R.string.chat_attach_camera)).performTouchInput { click() }
        val activity = shadowOf(ui.activity)
        val request = requireNotNull(activity.nextStartedActivityForResult).intent
        assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, request.action)
        @Suppress("DEPRECATION") val output = requireNotNull(request.getParcelableExtra<Uri>(MediaStore.EXTRA_OUTPUT))
        val bitmap = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(color)
            ui.activity.contentResolver.openOutputStream(output)!!.use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
        return request
    }

    @Test fun blankChatReturnsSmoothlyToTheFoldedCapsuleAfterRemovingTheCameraResult() {
        ui.runOnIdle { vm.setDraft("") }
        val folded = shell
        val messages = ui.runOnIdle { vm.state.value.current.messages }
        editor.assertIsNotFocused()
        tag("chat-composer-attach").performTouchInput { click() }
        val request = takeFixturePhoto()
        tag("chat-attachments-page").assertDoesNotExist()
        assertEquals("The camera opened from the keyboard-hidden folded dock", folded, shell)
        val beforeShow = shows
        val adding = sampleAttachmentTravel {
            ui.runOnUiThread { shadowOf(ui.activity).receiveResult(request, Activity.RESULT_OK, Intent()) }
        }
        val attachment = ui.runOnIdle { vm.state.value.draft.attachments.single() }
        val close = ui.onNodeWithContentDescription(ui.activity.getString(R.string.chat_remove_draft_attachment, attachment.name))
        tag("draftImage:${attachment.id}").assertIsDisplayed()
        val removing = sampleAttachmentTravel("draft-last-photo-remove") {
            close.performTouchInput { click() }
            assertTrue("Removal commits when tapped", vm.state.value.draft.attachments.isEmpty())
        }
        // Capture both complete paths before diagnosing a failure in either direction.
        assertAttachmentTravel("photo removed from the parked dock", removing)
        assertAttachmentTravel("camera result added to the parked dock", adding)
        assertEquals("Same empty capsule bounds on return", folded, removing.last())
        assertEquals(beforeShow, shows)
        assertEquals("", editor.assertIsNotFocused().fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        tag("draft-attachments").assertDoesNotExist()
        tag("chat-composer-send").assertIsNotEnabled()
        assertEquals(messages, vm.state.value.current.messages)
    }

    private data class PhotoPaint(val contrast: Int, val whitePixels: Int)
    private data class PhotoFrame(val height: Float, val paint: PhotoPaint)

    /** Sample the synthetic magenta photo and the white cross separately, within the current tray. */
    private fun photoPaint(bitmap: Bitmap, preview: Rect, shellTop: Float): PhotoPaint {
        val dp = ui.density.density
        val sampleX = preview.center.x.roundToInt()
        val crossX = (preview.right - 16 * dp).roundToInt()
        val radius = (8 * dp).roundToInt()
        var contrast = 0
        var white = 0
        val firstY = (shellTop + 3 * dp).roundToInt()
        val lastY = (preview.bottom - 2 * dp).roundToInt()
        for (y in firstY..lastY) {
            val color = bitmap.getPixel(sampleX, y)
            contrast = maxOf(contrast, Color.red(color) - Color.green(color))
            for (x in crossX - radius..crossX + radius) {
                val c = bitmap.getPixel(x, y)
                if (minOf(Color.red(c), Color.green(c), Color.blue(c)) > 220) white++
            }
        }
        return PhotoPaint(contrast, white)
    }

    @Test fun focusedEmptyDraftSeparatesPhotoPaintFromTraySize() = checkFastPhotoTray(focusedEmpty = true)

    @Test fun parkedTextDraftSeparatesPhotoPaintFromTraySize() = checkFastPhotoTray(focusedEmpty = false)

    private fun checkFastPhotoTray(focusedEmpty: Boolean) {
        val clock = ui.mainClock
        // Prime the decoder with an actual camera result; this isolates animation time from image IO.
        tag("chat-composer-attach").performTouchInput { click() }
        val request = takeFixturePhoto(Color.rgb(250, 48, 190))
        ui.runOnUiThread { shadowOf(ui.activity).receiveResult(request, Activity.RESULT_OK, Intent()) }
        val photo = ui.runOnIdle { vm.state.value.draft.attachments.single() }
        val photoTag = "draftImage:${photo.id}"
        val decoded = hasContentDescription("图片附件") and hasAnyAncestor(hasTestTag(photoTag))
        ui.waitUntil(10_000) { ui.onAllNodes(decoded, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        if (focusedEmpty) {
            editor.performTextReplacement("")
            editor.performClick()
            keyboard(260)
            editor.assertIsFocused()
        } else editor.assertIsNotFocused()
        val preview = tag(photoTag).assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        val expanded = shell
        fun remove(item: Attachment) = ui.onNodeWithContentDescription(
            ui.activity.getString(R.string.chat_remove_draft_attachment, item.name)).performTouchInput { click() }
        fun controls() = listOf(editor.fetchSemanticsNode().boundsInWindow.center.y,
            bounds("chat-composer-attach").center.y, bounds("chat-composer-send").center.y)
        val controlYs = controls()
        val mode = if (focusedEmpty) "focused" else "parked"
        fun frame(phase: String, number: Int): PhotoFrame {
            val box = shell
            assertEquals("Stationary dock bottom", expanded.bottom, box.bottom, 1f)
            assertEquals("Stationary dock width", expanded.width, box.width, 1f)
            controls().zip(controlYs).forEach { (actual, expected) ->
                assertEquals("$mode $phase $number: input and lower buttons stay in place", expected, actual, 1f)
            }
            val bitmap = windowFrame()
            capture("draft-fast-$mode-$phase-${number.toString().padStart(2, '0')}", bitmap)
            return PhotoFrame(box.height, photoPaint(bitmap, preview, box.top))
        }
        fun frames(phase: String, count: Int, action: () -> Unit): List<PhotoFrame> {
            val start = frame(phase, 0)
            action()
            val result = listOf(start) + List(count) { i -> clock.advanceTimeByFrame(); frame(phase, i + 1) }
            System.getenv("HYDRION_PANEL_PREVIEW_DIR")?.let { directory ->
                File(directory, "draft-fast-$mode-$phase.csv").writeText(buildString {
                    appendLine("frame,height_px,photo_red_minus_green,cross_white_pixels")
                    result.forEachIndexed { i, f -> appendLine("$i,${f.height},${f.paint.contrast},${f.paint.whitePixels}") }
                })
            }
            return result
        }
        clock.autoAdvance = false
        try {
            val removing = frames("remove", 10) { remove(photo) }
            val fullInk = removing.first().paint.contrast
            assertTrue("Fixture must paint both photo and X: ${removing.first()}", fullInk >= 195 && removing.first().paint.whitePixels > 0)
            assertTrue("The very next draw drops both the image and X: $removing",
                removing.drop(1).all { it.paint.contrast <= 5 && it.paint.whitePixels == 0 })
            val compact = shell.height
            assertTrue("Removal still animates the shell independently: $removing",
                removing.drop(1).any { it.height > compact + 1 && it.height < expanded.height - 1 })
            assertEquals("Tray reaches compact height by the seventh frame: $removing", compact, removing[7].height, 1f)
            val adding = frames("add", 17) { ui.runOnUiThread { vm.addAttachment(photo) } }
            assertTrue("Shell grows before painting the thumbnail: $adding", adding.any {
                it.height in (compact + 2)..(expanded.height - 2) && it.paint.contrast <= 5 && it.paint.whitePixels == 0
            })
            assertEquals("Tray reaches expanded height by the eighth frame: $adding", expanded.height, adding[8].height, 1f)
            assertTrue("Fully sized shell contains more than one intermediate photo opacity: $adding",
                adding.filter { abs(it.height - expanded.height) <= 1 && it.paint.contrast in 6 until fullInk - 3 }
                    .map { it.paint.contrast }.distinct().size >= 2)
            assertTrue("Fade reaches original pixels and X: $adding",
                abs(adding.last().paint.contrast - fullInk) <= 2 && adding.last().paint.whitePixels > 0)
        } finally { clock.autoAdvance = true }
        if (focusedEmpty) editor.assertIsFocused() else {
            editor.assertIsNotFocused().assertTextEquals(draft)
            val second = photo.copy(id = "second-camera-fixture", name = "Second picture.png")
            ui.runOnIdle { vm.addAttachment(second) }
            val secondBox = tag("draftImage:${second.id}").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            assertTrue("Both fixture squares fit in the visible row", secondBox.left >= preview.right)
            assertTrue(photoPaint(windowFrame(), secondBox, shell.top).contrast >= 195)
            clock.autoAdvance = false
            try {
                remove(second)
                clock.advanceTimeByFrame()
                val bitmap = windowFrame()
                assertEquals("Removing one of two equally tall photos keeps the same shell", expanded, shell)
                assertEquals("Removed square leaves no painted residue", PhotoPaint(0, 0), photoPaint(bitmap, secondBox, shell.top))
                val remaining = photoPaint(bitmap, preview, shell.top)
                assertTrue("The other image and X keep full opacity", remaining.contrast >= 195 && remaining.whitePixels > 0)
            } finally { clock.autoAdvance = true }
        }
        assertEquals(listOf(photo), vm.state.value.draft.attachments)
        assertEquals(if (focusedEmpty) "" else draft, vm.state.value.draft.text)
    }

    private fun draftLayout(): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        editor.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }

    @Test fun naturalDraftWrapAndBackspaceResizeOnlyTheUpperEdge() {
        editor.performClick()
        keyboard(260)
        // Derive the one-line limit from the actual font and available width.
        val probe = "今天想沿着河边散步看看傍晚的云和刚刚开花的树".repeat(3)
        editor.performTextReplacement(probe)
        val measured = draftLayout()
        assertTrue(measured.lineCount > 1)
        val firstLine = probe.take(measured.getLineEnd(0))
        editor.performTextReplacement(firstLine.dropLast(1))
        val single = shell
        val controls = listOf("chat-composer-attach", "chat-model-trigger", "chat-composer-send").associateWith(::bounds)
        val clock = ui.mainClock
        fun travel(phase: String, edit: () -> Unit): List<Rect> {
            val frames = mutableListOf(shell)
            val prefix = "chat-draft-wrap-$phase"
            capture("$prefix-00")
            edit()
            repeat(18) { i ->
                clock.advanceTimeByFrame()
                val box = shell
                frames += box
                assertEquals("Dock bottom during $phase", single.bottom, box.bottom, 1f)
                assertEquals(single.left, box.left, 1f)
                assertEquals(single.right, box.right, 1f)
                for ((tag, expected) in controls) assertEquals("$tag during $phase", expected, bounds(tag))
                if (i < 10 && phase != "within-line") capture("$prefix-${(i + 1).toString().padStart(2, '0')}")
            }
            System.getenv("HYDRION_PANEL_PREVIEW_DIR")?.let { dir ->
                File(dir, "$prefix.csv").writeText("frame,top_px,bottom_px,height_px\n" +
                    frames.mapIndexed { i, r -> "$i,${r.top},${r.bottom},${r.height}" }.joinToString("\n"))
            }
            return frames
        }
        fun assertEased(phase: String, frames: List<Rect>) {
            val heights = frames.map { it.height }
            val start = heights.first()
            val end = heights.last()
            val sign = if (end > start) 1 else -1
            assertTrue("$phase needs visibly distinct intermediate heights: $heights",
                heights.filter { (it - start) * sign > 1 && (end - it) * sign > 1 }.distinct().size >= 2)
            assertTrue("$phase progresses toward its endpoint: $heights", heights.zipWithNext().all { (a, b) ->
                (b - a) * sign >= -1f && abs(b - a) < abs(end - start) * .75f
            })
        }
        clock.autoAdvance = false
        try {
            val within = travel("within-line") { editor.performTextInput(firstLine.last().toString()) }
            assertEquals(1, draftLayout().lineCount)
            assertTrue("Typing within a line leaves all bounds unchanged", within.all { it == single })
            val up = travel("grow") { editor.performTextInput(probe[firstLine.length].toString()) }
            assertEquals(2, draftLayout().lineCount)
            assertTrue("Only the upper edge moves upward", up.last().top < single.top - 4f)
            assertEased("Wrapping", up)
            val down = travel("shrink") { editor.performKeyInput { pressKey(Key.Backspace) } }
            assertEquals(1, draftLayout().lineCount)
            assertEquals(single, down.last())
            assertEased("Backspace", down)
        } finally { clock.autoAdvance = true }
        editor.assertIsFocused().assertTextEquals(firstLine)
        assertEquals(TextRange(firstLine.length), editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        assertEquals(firstLine, vm.state.value.draft.text)
    }

    @Test fun draftResizeCanReverseBeforeItsEndpoint() {
        editor.performClick()
        keyboard(260)
        val first = "First"
        val twoLines = "$first\nSecond"
        editor.performTextReplacement(twoLines)
        val tall = shell
        editor.performTextReplacement(first)
        val short = shell
        val clock = ui.mainClock
        clock.autoAdvance = false
        try {
            editor.performTextInput("\nSecond")
            var height = short.height
            for (frame in 1..18) {
                clock.advanceTimeByFrame()
                height = shell.height
                if (height > short.height + (tall.height - short.height) * .25f) break
            }
            assertTrue("Reverse while still growing: $height between ${short.height} and ${tall.height}",
                height > short.height + 1 && height < tall.height - 1)
            editor.performTextReplacement(first)
            val returning = List(18) { clock.advanceTimeByFrame(); shell.height }
            assertTrue("Reversal does not finish the previous growth: $height → $returning", returning.max() < tall.height - 1)
            assertTrue("Reversal animates from the current height: $returning",
                returning.any { it > short.height && it < tall.height })
            assertEquals(short, shell)
        } finally { clock.autoAdvance = true }
        assertEquals(first, vm.state.value.draft.text)
    }

    @Test fun fiveLineDraftScrollsInsideTheStationaryComposer() {
        editor.performClick()
        keyboard(260)
        val five = (1..5).joinToString("\n") { "短$it" }
        val long = five + "\n" + (6..8).joinToString("\n") { "长$it " + "W".repeat(12) }
        editor.performTextReplacement(five)
        assertEquals(5, draftLayout().lineCount)
        val fiveBox = shell
        val field = tag("composer-editable-text").fetchSemanticsNode().boundsInWindow
        editor.performTextInput(long.removePrefix(five))
        assertEquals(8, draftLayout().lineCount)
        assertEquals("The editor scrolls internally after line five", fiveBox, shell)
        assertEquals(field, tag("composer-editable-text").fetchSemanticsNode().boundsInWindow)
        // Only the last three lines have ink in this x-range. Read the actual pixels after scrolling.
        val layout = draftLayout()
        val left = (field.left + (0..4).maxOf(layout::getLineRight) + 4 * ui.density.density).roundToInt()
        val right = (field.left + (5..7).minOf(layout::getLineRight) - 2 * ui.density.density).roundToInt()
        assertTrue(right > left)
        fun wideLineInk(position: String): Int {
            ui.waitForIdle()
            val frame = windowFrame()
            capture("chat-draft-five-lines-$position", frame)
            var ink = 0
            for (y in field.top.toInt() until field.bottom.toInt()) for (x in left..right) {
                val color = frame.getPixel(x, y)
                if (minOf(Color.red(color), Color.green(color), Color.blue(color)) > 160) ink++
            }
            return ink
        }
        fun scrollTo(start: Boolean) = tag("composer-editable-text").performTouchInput {
            val top = Offset(centerX, height * .06f)
            val bottom = Offset(centerX, height * .94f)
            swipe(if (start) top else bottom, if (start) bottom else top, durationMillis = 340)
        }
        assertTrue("Caret at end reveals the long tail lines", wideLineInk("initial-end") > 20)
        scrollTo(start = true)
        assertEquals("Dragging to the five short opening lines scrolls the tail away", 0, wideLineInk("start"))
        scrollTo(start = false)
        assertTrue("Dragging back shows the long tail lines again", wideLineInk("end") > 20)
        assertEquals(fiveBox, shell)
        editor.assertIsFocused().assertTextEquals(long)
        assertEquals(TextRange(long.length), editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
    }

    @Test fun immediateCameraResultDoesNotJumpAtThePanelToEditorHandoff() {
        ui.runOnIdle { vm.setDraft("") }
        val folded = shell
        tag("chat-composer-attach").performTouchInput { click() }
        tag("chat-attachments-handle").assertIsDisplayed()
        val attachmentFrame = windowFrame()
        assertEquals("Attachments use the chat fill", expressiveBacking, backingPixel(shell, attachmentFrame))
        assertEquals("Attachment tray is opaque all the way to its edge", expressiveBacking,
            attachmentFrame.getPixel(shell.center.x.roundToInt(), shell.top.roundToInt()))
        val clock = ui.mainClock
        val heights = mutableListOf(shell.height)
        val handle = ui.onAllNodesWithTag("chat-attachments-handle", useUnmergedTree = true)
        var handoff = -1
        clock.autoAdvance = false
        try {
            val request = takeFixturePhoto()
            tag("chat-attachments-handle").assertExists()
            ui.runOnUiThread { shadowOf(ui.activity).receiveResult(request, Activity.RESULT_OK, Intent()) }
            assertEquals("Camera result is committed before the panel finishes closing", 1, vm.state.value.draft.attachments.size)
            repeat(56) {
                clock.advanceTimeByFrame()
                heights += shell.height
                if (handoff < 0 && handle.fetchSemanticsNodes().isEmpty()) handoff = heights.lastIndex
            }
        } finally { clock.autoAdvance = true }
        val full = heights.last()
        val attachmentTravel = full - folded.height
        assertTrue("Camera photo expands the empty editor", attachmentTravel > 100f * ui.density.density)
        assertTrue("The handle disappeared during the sampled frames: handoff=$handoff", handoff in 1 until heights.lastIndex)
        val nearHandoff = heights.drop((handoff - 2).coerceAtLeast(0))
        assertTrue("No full-size snap at or following handoff=$handoff since heights=$heights",
            nearHandoff.zipWithNext { a, b -> abs(b - a) }.all { it < attachmentTravel * .5f })
        val attachment = vm.state.value.draft.attachments.single()
        tag("draftImage:${attachment.id}").assertIsDisplayed()
        ui.onNodeWithContentDescription(ui.activity.getString(R.string.chat_remove_draft_attachment, attachment.name))
            .performTouchInput { click() }
        tag("draft-attachments").assertDoesNotExist()
        assertEquals(folded, shell)
        assertGlassEditor(windowFrame(), shell.roundToIntRect(), "Editor after attachments")
    }

    @Test fun editingADraftKeepsTheImeAndSelectionWhileItsFileTrayResizes() {
        editor.performClick().performTextInputSelection(selection)
        keyboard(260)
        editor.assertIsFocused()
        val oldDock = shell
        val showBefore = shows
        val hideBefore = hides
        val file = Attachment("motion-file", "Notes.zip", mimeType = "application/zip")
        val adding = sampleAttachmentTravel { ui.runOnUiThread { vm.addAttachment(file) } }
        val remove = ui.onNodeWithContentDescription(ui.activity.getString(R.string.chat_remove_draft_attachment, file.name))
        val removing = sampleAttachmentTravel { remove.performTouchInput { click() } }
        assertAttachmentTravel("file added above the focused editor", adding)
        assertAttachmentTravel("file removed above the focused editor", removing)
        for (frame in adding + removing) {
            assertEquals("IME dock bottom", oldDock.bottom, frame.bottom, 1f)
            assertEquals("IME dock width", oldDock.width, frame.width, 1f)
        }
        assertEquals(oldDock, removing.last())
        editor.assertIsFocused().assertTextEquals(draft)
        assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        assertEquals(showBefore, shows)
        assertEquals(hideBefore, hides)
        editor.performTextReplacement("Still editable")
        tag("chat-composer-send").assertIsEnabled()
        tag("draft-attachments").assertDoesNotExist()
    }

    @Test fun mixedAttachmentTrayReversesBeforeItSettlesAndKeepsTheFile() {
        val file = Attachment("mixed-file", "Still here.txt", mimeType = "text/plain")
        val photo = Attachment("mixed-photo", "Second image.png", imageKey = "mixed-fixture", width = 128, height = 128)
        val close = ui.onNodeWithContentDescription(ui.activity.getString(R.string.chat_remove_draft_attachment, photo.name))
        editor.performClick().performTextInputSelection(selection)
        keyboard(260)
        ui.runOnIdle { vm.addAttachment(file) }
        tag("draftFile:${file.id}").assertIsDisplayed()
        val fileDock = shell
        ui.runOnIdle { vm.addAttachment(photo) }
        close.assertIsDisplayed()
        val photoDock = shell
        val travel = photoDock.height - fileDock.height
        assertTrue("Tall photo contributes height to the mixed tray", travel > 30f * ui.density.density)
        val clock = ui.mainClock
        clock.autoAdvance = false
        try {
            close.performTouchInput { click() }
            assertEquals(listOf(file), vm.state.value.draft.attachments)
            val retreat = mutableListOf(photoDock.height)
            // Reverse a few frames into the exit, before either child swaps the tray's settled extent.
            for (i in 1..32) {
                clock.advanceTimeByFrame()
                retreat += shell.height
                if (retreat.last() <= photoDock.height - travel * .25f) break
            }
            val reversing = retreat.last()
            assertTrue("Must reverse from a visible intermediate height: $retreat",
                reversing > fileDock.height + 1f && reversing < photoDock.height - 1f)
            ui.runOnUiThread { vm.addAttachment(photo) }
            val recovery = mutableListOf(reversing)
            repeat(32) {
                clock.advanceTimeByFrame()
                recovery += shell.height
            }
            assertTrue("Re-add must grow back through intermediate heights: $recovery",
                recovery.any { it > reversing + 1f && it < photoDock.height - 1f })
            assertTrue("Interrupted growth must not jump to either endpoint: $recovery",
                recovery.zipWithNext { a, b -> abs(b - a) }.all { it < travel * .5f + 1f })
            assertEquals(photoDock, shell)
            assertEquals(listOf(file, photo), vm.state.value.draft.attachments)
        } finally { clock.autoAdvance = true }
        val finalRemoval = sampleAttachmentTravel { close.performTouchInput { click() } }
        assertAttachmentTravel("tall photo removed from a mixed tray", finalRemoval)
        assertEquals(fileDock, finalRemoval.last())
        tag("draftFile:${file.id}").assertIsDisplayed()
        tag("draftImage:${photo.id}").assertDoesNotExist()
        assertEquals(listOf(file), vm.state.value.draft.attachments)
        editor.assertIsFocused().assertTextEquals(draft)
        assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun verticalEffortTakesOverBothStatusPagesAndOnlyCommitsOnRelease() {
        val route = RemoteModel("demo-chat", "demo-reason")
        ui.runOnIdle {
            vm.providers.configure(Mode.Chat, route, mapOf("effort" to "Low", "speed" to "Standard"))
            vm.setDraft("今晚去哪里看极光比较好呢？")
        }
        editor.performClick().performTextInputSelection(selection)
        keyboard(290, 24)
        val before = vm.state.value.draft
        val trigger = tag("chat-model-trigger")
        val rail = tag("chat-model-effort")
        val buttons = bounds("composer-action-row")
        val dp = ui.density.density
        fun restored() {
            editor.assertIsFocused().assertTextEquals(before.text)
            assertEquals(before, vm.state.value.draft)
            assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
            assertEquals(buttons, bounds("composer-action-row"))
        }
        fun checkLevel(title: String, stored: String) {
            tag("chat-model-effort-title").assertTextEquals(title)
            rail.assert(hasStateDescription(title))
            tag("chat-model-select").assert(hasStateDescription("Hydrion $title"))
            assertEquals(stored, ui.runOnIdle { vm.providers.selection(Mode.Chat).parameters["effort"] })
            assertEquals(before, vm.state.value.draft)
            editor.assertIsNotDisplayed()
            tag("chat-composer-send").assertIsNotDisplayed()
            tag("composer-environment").assertDoesNotExist()
        }
        pulses.clear()
        tag("status-environment").performTouchInput { longClick() }
        tag("workspace-page").assertIsDisplayed()
        assertEquals(listOf(HapticFeedbackType.LongPress), pulses)
        val hideBefore = hides
        trigger.performSemanticsAction(SemanticsActions.OnClick) { it() }
        rail.assertIsDisplayed()
        assertEquals(hideBefore + 1, hides)
        keyboard(0, 24)
        tag("workspace-page").assertDoesNotExist()
        checkLevel("低", "Low")
        val track = bounds("chat-model-effort")
        val card = bounds("chat-model-card")
        val info = bounds("chat-effort-details")
        assertTrue("Clear center between the labels and rail", track.left - info.right > 64 * dp)
        assertEquals(info.center.y, track.center.y, 1f)
        assertEquals(11.5f * dp, shell.top - card.bottom, 2f)
        assertEquals("Centered label", card.center.x, shell.center.x, 1f)
        assertTrue("One compact row", shell.width < card.width && shell.height <= 49 * dp)
        capture("effort-ime", directory = "OXIDANE_STATUS_PREVIEW_DIR")
        assertTrue("Vertical track at the trailing edge: $track, $card",
            track.width >= 48 * dp && track.height > track.width * 2 && track.right == card.right)
        val details = listOf("chat-model-fast", "chat-model-reset").map(::bounds)
        assertTrue(details.all { it.right <= track.left && it.width >= 48 * dp - 1 && it.height >= 48 * dp - 1 })
        assertFalse(details[0].overlaps(details[1]))
        val showBefore = shows
        tag("effort-dismiss").performTouchInput { click(center) }
        editor.assertIsFocused()
        assertEquals(showBefore + 1, shows)
        keyboard(290, 24)
        restored()
        tag("header-status").assertIsDisplayed()
        tag("workspace-page").assertDoesNotExist()
        tag("status-network").performTouchInput { longClick() }
        tag("connection-page").assertIsDisplayed()
        trigger.performTouchInput { click() }
        keyboard(0, 24)
        tag("workspace-page").assertDoesNotExist()
        assertEquals(track, bounds("chat-model-effort"))
        pulses.clear()
        rail.performTouchInput { down(bottomCenter - Offset(0f, 3f)); moveTo(center) }
        checkLevel("中", "Low")
        rail.performTouchInput { moveTo(topCenter + Offset(0f, 3f)) }
        checkLevel("高", "Low")
        rail.performTouchInput { cancel() }
        checkLevel("低", "Low")
        assertEquals(0, ticks)
        rail.performTouchInput { swipe(bottomCenter - Offset(0f, 3f), topCenter + Offset(0f, 3f), 380) }
        checkLevel("高", "High")
        assertEquals(1, ticks)
        rail.performTouchInput { down(center); moveTo(bottomCenter); down(1, topCenter); up(1); up() }
        checkLevel("高", "High")
        assertEquals(1, ticks)
        rail.performTouchInput { click(center) }
        checkLevel("中", "Medium")
        assertEquals(2, ticks)
        rail.performTouchInput { click(center) }
        checkLevel("中", "Medium")
        assertEquals(2, ticks)
        rail.performSemanticsAction(SemanticsActions.SetProgress) { it(0f) }
        checkLevel("低", "Low")
        tag("chat-model-fast").performTouchInput { click() }
        ui.runOnIdle { assertEquals("Fast", vm.providers.selection(Mode.Chat).parameters["speed"]) }
        checkLevel("低", "Low")
        assertEquals(4, ticks)
        capture("effort-fast", directory = "OXIDANE_STATUS_PREVIEW_DIR")
        tag("chat-model-reset").performTouchInput { click() }
        checkLevel("中", "Medium")
        assertEquals(5, ticks)
        tag("chat-model-reset").performTouchInput { click() }
        assertEquals(5, ticks)
        tag("chat-model-fast").assertIsOff()
        back()
        tag("chat-picker-bubble").assertDoesNotExist()
        tag("workspace-page").assertDoesNotExist()
        keyboard(290, 24)
        restored()
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun effortSecondFingerOnReadoutLiftsFirst() = interruptEffort("chat-effort-readout", secondUpFirst = true)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun effortFirstFingerLiftsBeforeReadout() = interruptEffort("chat-effort-readout", secondUpFirst = false)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun effortSecondFingerInGapLiftsFirst() = interruptEffort(null, secondUpFirst = true)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun effortFirstFingerLiftsBeforeGap() = interruptEffort(null, secondUpFirst = false)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun effortBothFingersOnRailCancelInEitherOrder() {
        interruptEffort("chat-model-effort", secondUpFirst = false)
        interruptEffort("chat-model-effort", secondUpFirst = true)
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun effortSecondFingerCannotTapAnActionOrReviveTheDrag() {
        val route = RemoteModel("demo-chat", "demo-reason")
        ui.runOnIdle { vm.providers.configure(Mode.Chat, route, mapOf("effort" to "Low", "speed" to "Standard")) }
        editor.performClick().performTextInputSelection(selection)
        keyboard(290, 24)
        tag("chat-model-trigger").performTouchInput { click() }
        keyboard(0, 24)
        val original = vm.providers.selection(Mode.Chat)
        val track = bounds("chat-model-effort")
        for (action in listOf("chat-model-fast", "chat-model-reset", "chat-model-select")) {
            val other = tag(action).assertIsEnabled().fetchSemanticsNode().boundsInRoot.center
            // One input batch, with no recomposition between the two downs.
            chatRoot.performTouchInput {
                down(track.center)
                moveTo(track.topCenter + Offset(0f, 9f))
                down(1, other)
                up(1)
                advanceEventTime(240)
                moveTo(track.center)
            }
            tag("chat-model-select").assert(hasStateDescription("Hydrion 低"))
            tag("chat-model-effort").assert(hasStateDescription("低"))
            chatRoot.performTouchInput { up() }
            assertEquals(action, original, ui.runOnIdle { vm.providers.selection(Mode.Chat) })
        }
        tag("effort-dismiss").performTouchInput { click(center) }
        keyboard(290, 24)
        editor.assertIsFocused().assertTextEquals(draft)
        assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
    }

    private fun interruptEffort(target: String?, secondUpFirst: Boolean) {
        val route = RemoteModel("demo-chat", "demo-reason")
        ui.runOnIdle { vm.providers.configure(Mode.Chat, route, mapOf("effort" to "Low", "speed" to "Standard")) }
        val draftBefore = vm.state.value.draft
        fun stored() = ui.runOnIdle { vm.providers.selection(Mode.Chat).parameters["effort"] }
        tag("chat-model-trigger").performTouchInput { click() }
        val rail = tag("chat-model-effort")
        val track = bounds("chat-model-effort")
        val details = bounds("chat-effort-details")
        val other = target?.let { bounds(it).center } ?: Offset((details.right + track.left) / 2, track.center.y)
        assertEquals(target == "chat-model-effort", track.contains(other))
        if (target == null) assertTrue(other.x > details.right && other.x < track.left)
        val high = track.topCenter + Offset(0f, 9f)
        val low = track.bottomCenter - Offset(0f, 9f)
        chatRoot.performTouchInput { down(low); moveTo(high, 240) }
        rail.assert(hasStateDescription("高"))
        assertEquals("Low", stored())
        chatRoot.performTouchInput { down(1, other) }
        val onContact = rail.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        chatRoot.performTouchInput {
            advanceEventTime(32)
            up(if (secondUpFirst) 1 else 0)
            advanceEventTime(240)
            if (secondUpFirst) {
                moveTo(track.center, 64)
                moveTo(high, 64)
            }
            up(if (secondUpFirst) 0 else 1)
        }
        assertEquals("A cancelled preview must not be saved", "Low", stored())
        assertEquals("Cancel on second down, before either up", "低", onContact)
        rail.assert(hasStateDescription("低"))
        tag("chat-model-select").assert(hasStateDescription("Hydrion 低"))
        assertEquals(draftBefore, vm.state.value.draft)
        chatRoot.performTouchInput { down(low); moveTo(high, 200); up() }
        assertEquals("High", stored())
        chatRoot.performTouchInput { click(Offset((details.right + track.left) / 2, track.center.y)) }
        tag("chat-picker-bubble").assertDoesNotExist()
        editor.assertTextEquals(draftBefore.text)
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun aCustomEffortFitsTheDockAndChangingModelKeepsTheKeyboardParked() {
        fun preview(id: String) = capture("hud-$id", directory = "OXIDANE_STATUS_PREVIEW_DIR")
        val levels = listOf("Low", "Medium", "High", "Persistent")
        val model = ProviderModel("astra", "6.3 Astra", listOf(
            Capability("effort", "Effort", levels),
            Capability("speed", "Speed", listOf("Standard", "Fast")),
        ))
        val primary = RemoteModel("fixture", model.id)
        val second = RemoteModel("fixture", "mini")
        val message = "再写一句试试"
        ui.runOnIdle { vm.newConversation() }
        val id = ui.seedStoppedReply(vm, "怎么用一句话写海边的傍晚？", "Oxidane", search = "禁用", imageTool = "禁用")
        ui.runOnIdle {
            check(vm.editMessage(id, "最后一班渡轮，把晚霞折成了两半。"))
            vm.rename(vm.state.value.current.id, "海边的傍晚")
            val provider = Provider(primary.providerId, Mode.Chat, "本地演示", "local", "",
                listOf(model, model.copy(id = second.modelId, name = "Astra Mini")))
            vm.providers.save(provider, "", null)
            vm.providers.catalog.value.favorites.toList().forEach { vm.providers.setChatModelFavorite(it, false) }
            vm.providers.setChatModelFavorite(primary, true)
            vm.providers.setChatModelFavorite(second, true)
            check(vm.providers.setDefault(Mode.Chat, primary))
            vm.providers.configure(Mode.Chat, primary, mapOf("effort" to levels.last()))
            vm.setDraft(message)
        }
        ui.runOnUiThread {
            val bars = WindowInsetsCompat.Type.statusBars()
            val inset = WindowInsetsCompat.Builder(keyboardInsets(0, 24))
                .setInsets(bars, Insets.of(0, 144, 0, 0)).setVisible(bars, true).build()
            ViewCompat.dispatchApplyWindowInsets(host, inset)
        }
        val footer = bounds("thread-indicator")
        val original = shell
        val started = shows
        val messages = vm.state.value.current.messages
        val oldSend = bounds("chat-composer-send").center
        preview("draft")
        val clock = ui.mainClock
        if (System.getenv("OXIDANE_STATUS_PREVIEW_DIR") != null) clock.autoAdvance = false
        try {
            tag("chat-model-trigger").performTouchInput { click() }
            if (!clock.autoAdvance) repeat(19) {
                clock.advanceTimeByFrame()
                ui.waitForIdle()
                preview("enter-$it")
            }
        } finally { clock.autoAdvance = true }
        val select = tag("chat-model-select")
        val rail = tag("chat-model-effort")
        val fast = tag("chat-model-fast")
        select.assert(hasStateDescription("6.3 Astra Persistent"))
        val wide = shell
        val chips = listOf("chat-effort-readout", "chat-model-fast", "chat-model-reset").map(::bounds)
        val frame = windowFrame()
        val fill = 0xFF25262A.toInt()
        for (chip in chips) {
            assertEquals("Opaque backing for each label", fill, backingPixel(chip, frame))
            assertNotEquals("Rounded corners", fill, frame.getPixel(chip.left.toInt() + 3, chip.top.toInt() + 3))
        }
        for ((upper, lower) in chips.zipWithNext()) {
            assertTrue(lower.top - upper.bottom >= 6f * ui.density.density - 1f)
            assertNotEquals("No shared sheet behind the capsules", fill,
                frame.getPixel(upper.center.x.toInt(), ((lower.top + upper.bottom) / 2).toInt()))
        }
        assertEquals(footer, bounds("thread-indicator"))
        assertEquals(original.center.x, wide.center.x, 1f)
        val railBox = bounds("chat-model-effort")
        assertTrue(railBox.top > bounds("floating-header").bottom)
        val layouts = mutableListOf<TextLayoutResult>()
        for (part in listOf(model.name, levels.last())) {
            ui.onNode(hasText(part) and hasAnyAncestor(hasTestTag("chat-model-source-label")), true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        }
        assertEquals(2, layouts.size)
        assertTrue(layouts.all { it.lineCount == 1 && !it.isLineEllipsized(0) })
        tag("chat-model-reset").performTouchInput { click() }
        rail.assert(hasStateDescription("低"))
        assertTrue(shell.width < wide.width)
        val edge = 27 * ui.density.density
        val range = railBox.height - 2 * edge
        rail.performTouchInput { down(Offset(centerX, height - edge)) }
        for (step in 0..18) {
            rail.performTouchInput { moveTo(Offset(centerX, height - edge - range * step / 18), 32) }
            assertEquals("Low", vm.providers.selection(Mode.Chat).parameters["effort"])
            assertEquals(railBox, bounds("chat-model-effort"))
            assertEquals(wide.center, shell.center)
            preview("drag-$step")
        }
        rail.performTouchInput { up() }
        rail.assert(hasStateDescription(levels.last()))
        for ((index, effort) in levels.withIndex()) {
            rail.performTouchInput { click(Offset(centerX, height - edge - range * index / levels.lastIndex)) }
            ui.runOnIdle { assertEquals(effort, vm.providers.selection(Mode.Chat).parameters["effort"]) }
            assertEquals(railBox, bounds("chat-model-effort"))
            assertEquals(wide.center, shell.center)
            preview("level-$index")
            fast.performTouchInput { click() }.assertIsOn()
            preview("fast-$index")
            fast.performTouchInput { click() }.assertIsOff()
        }
        assertEquals(wide, shell)
        select.performTouchInput { click(center) }
        tag("chat-model-search-field").assertIsNotFocused()
        preview("models")
        assertEquals("Browser and rail both leave the title clear", railBox.top, shell.top, 1f)
        tag("chat-model-favorite-option:fixture/mini").performTouchInput { click() }
        rail.assertIsDisplayed()
        assertEquals(second, vm.providers.catalog.value.active[Mode.Chat])
        assertEquals(footer, bounds("thread-indicator"))
        preview("mini")
        tag("chat-model-reset").performTouchInput { click() }
        rail.assert(hasStateDescription("低"))
        assertEquals(primary, vm.providers.catalog.value.active[Mode.Chat])
        // The dimmed chat must never receive a tap at the editor's previous send position.
        assertTrue(oldSend.y > railBox.bottom && !shell.contains(oldSend))
        chatRoot.performTouchInput { click(oldSend) }
        editor.assertIsNotFocused().assertTextEquals(message)
        assertEquals(started, shows)
        assertEquals(messages, vm.state.value.current.messages)
        assertEquals(original, shell)
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h560dp-night-xxhdpi")
    fun shortWindowTuningKeepsTheFullRailAndMovesCustomOptionsToTheBrowser() {
        val choices = listOf("Off", "Low", "Medium", "High", "Max")
        val model = ProviderModel("custom", "Local model with a very long display name", listOf(
            Capability("effort", "Effort", choices),
            Capability("format", "Format", listOf("Short", "Extended")),
            Capability("tone", "Tone", listOf("Formal", "Casual")),
            Capability("style", "Style", listOf("Plain", "Rich")),
        ))
        val route = RemoteModel("offline-rail", model.id)
        ui.runOnIdle {
            vm.providers.save(Provider(route.providerId, Mode.Chat, "Sandbox", "local", "", listOf(model)), "", null)
            vm.providers.configure(Mode.Chat, route, mapOf("effort" to "Low"))
        }
        editor.performClick().performTextInputSelection(selection)
        keyboard(285, 24)
        val showBefore = shows
        tag("chat-model-trigger").performTouchInput { click() }
        keyboard(0, 24)
        val rail = tag("chat-model-effort")
        val track = bounds("chat-model-effort")
        assertTrue(track.height > track.width * 3 && track.bottom <= shell.top)
        assertEquals(48f * ui.density.density, shell.height, 1f)
        tag("chat-model-reset").assertIsDisplayed()
        tag("chat-model-option-style").assertDoesNotExist()
        capture("effort-small", directory = "OXIDANE_STATUS_PREVIEW_DIR")
        assertEquals("Low", vm.providers.selection(Mode.Chat).parameters["effort"])
        rail.performTouchInput { swipeUp() }
        rail.assert(hasStateDescription("Max"))
        assertEquals(track, bounds("chat-model-effort"))
        assertEquals("Max", vm.providers.selection(Mode.Chat).parameters["effort"])
        rail.performTouchInput { swipeDown() }
        rail.assert(hasStateDescription("Off"))
        tag("chat-model-select").performTouchInput { click() }
        tag("chat-model-list").assertIsDisplayed()
        tag("chat-model-extra-options").performScrollToNode(hasTestTag("chat-model-option-style"))
        tag("chat-model-option-style").performTouchInput { click() }
        ui.onNodeWithText("Rich").performClick()
        rail.assert(hasStateDescription("Off"))
        assertEquals("Rich", vm.providers.selection(Mode.Chat).parameters["style"])
        assertEquals(showBefore, shows)
        back()
        editor.assertIsFocused().assertTextEquals(draft)
        assertEquals(showBefore + 1, shows)
        keyboard(285, 24)
        assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
    }

    @Test fun dismissingEffortDuringHandoffCannotBringBackTheOldStatusPage() {
        val trigger = tag("chat-model-trigger")
        tag("status-network").performTouchInput { longClick() }
        tag("connection-page").assertIsDisplayed()
        val clock = ui.mainClock
        val centerX = shell.center.x
        val start = bounds("workspace-page").height
        var previous = start
        fun next() {
            clock.advanceTimeByFrame()
            ui.waitForIdle()
            val height = ui.onAllNodesWithTag("workspace-page", true).fetchSemanticsNodes()
                .singleOrNull()?.boundsInRoot?.height ?: 0f
            assertTrue("Closing the picker must not reopen the status page: $previous → $height", height <= previous)
            assertEquals(centerX, shell.center.x, 1f)
            previous = height
        }
        clock.autoAdvance = false
        try {
            trigger.performTouchInput { click() }
            repeat(12) { next() }
            tag("chat-picker-bubble").assertIsDisplayed()
            assertEquals("Closing the status page must finish before the card appears", 0f, previous, 0f)
            tag("effort-dismiss").performTouchInput { click(center) }
            repeat(18) { next() }
            assertEquals(0f, previous, 0f)
        } finally { clock.autoAdvance = true }
        tag("chat-picker-bubble").assertDoesNotExist()
        tag("header-status").assertIsDisplayed()
        editor.assertTextEquals(draft)
    }

    @Test fun defaultAssistantUsesTheWhiteLauncherAndKeepsCustomAvatars() {
        val id = ui.runOnIdle { vm.state.value.assistants.single().id }
        fun colours(): Pair<Int, Int> {
            val box = bounds("header-assistant-avatar").roundToIntRect()
            val frame = windowFrame()
            var white = 0
            var blue = 0
            for (y in box.top until box.bottom) for (x in box.left until box.right) {
                val px = frame.getPixel(x, y)
                if (px == Color.WHITE) white++
                if (Color.blue(px) > 200 && Color.blue(px) - Color.red(px) > 52) blue++
            }
            val area = box.width * box.height
            return white * 100 / area to blue * 100 / area
        }
        val launcher = colours()
        assertTrue("White mask and blue foreground visible: $launcher", launcher.first > 15 && launcher.second > 18)
        ui.runOnIdle { check(vm.updateAssistant(id, "北辰", "✦", "", null)) }
        tag("header-assistant-avatar").assertContentDescriptionEquals("北辰")
        assertTrue("Explicit glyph overrides the launcher", colours().first < 5)
        ui.runOnIdle { check(vm.updateAssistant(id, "北辰", "", "", null)) }
        assertEquals("Clearing the override restores the default", launcher, colours())
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun tappingDimmedTextDismissesWithoutOpeningItsEditorOrStartingTheKeyboard() {
        fillTimeline()
        val question = ui.runOnIdle { vm.state.value.current.messages.first { it.text == "Offline question 6" } }
        val view = tag("message-timeline")
        view.performScrollToKey(question.id)
        fun bubble() = ui.onNode(hasTestTag("message-user-bubble") and
            hasAnyAncestor(hasTestTag("message-turn-${question.id}")), useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val delta = bubble().center.y - (shell.top - 115f * ui.density.density)
        view.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, delta) }
        val original = bubble()
        val before = windowFrame().copy(Bitmap.Config.ARGB_8888, false)
        val showBefore = shows
        tag("chat-model-trigger").performTouchInput { click() }
        val info = bounds("chat-effort-details")
        val rail = bounds("chat-model-effort")
        val point = Offset((original.left + rail.left) / 2, original.center.y)
        assertTrue("Tap a message between both surfaces: $original, $info, $rail", original.contains(point) &&
            point.x in info.right..rail.left && point.y in rail.top..rail.bottom)
        val after = windowFrame()
        var samples = 0
        for (x in original.left.toInt() until rail.left.toInt() - 8) {
            for (y in original.top.toInt() until original.bottom.toInt()) {
                val old = Color.red(before.getPixel(x, y))
                if (old < 235) continue
                val darkened = Color.red(after.getPixel(x, y))
                assertTrue("The same text stays visible under the scrim", darkened in (old * .55f).toInt()..(old * .85f).toInt())
                samples++
            }
        }
        assertTrue("Sampled visible message ink", samples > 40)
        capture("effort-gap", after, "OXIDANE_STATUS_PREVIEW_DIR")
        chatRoot.performTouchInput { click(point) }
        tag("chat-model-card").assertDoesNotExist()
        ui.onNode(hasSetTextAction() and hasText(question.text)).assertDoesNotExist()
        assertEquals(original, bubble())
        assertEquals(showBefore, shows)
        assertEquals(draft, vm.state.value.draft.text)
    }

    @Test fun openingEffortProtectsAttachmentTargetsBeforeTheDraftHasFaded() {
        val file = Attachment("notes", "Field notes.zip", mimeType = "application/zip")
        ui.runOnIdle { vm.addAttachment(file) }
        val remove = ui.onNode(hasContentDescription(
            ui.activity.getString(R.string.chat_remove_draft_attachment, file.name)) and hasClickAction())
        val target = remove.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center
        val before = vm.state.value.draft
        val clock = ui.mainClock
        clock.autoAdvance = false
        try {
            tag("chat-model-trigger").performTouchInput { click() }
            repeat(3) { clock.advanceTimeByFrame(); ui.waitForIdle() }
            tag("effort-dismiss").assertIsDisplayed()
            assertTrue("The old attachment is still within the moving composer", shell.contains(target))
            chatRoot.performTouchInput { click(target) }
        } finally { clock.autoAdvance = true }
        ui.waitForIdle()
        assertEquals(before, vm.state.value.draft)
        tag("chat-picker-bubble").assertDoesNotExist()
        remove.assertIsDisplayed()
        editor.assertTextEquals(draft)
    }

    @Test fun fixedModelKeepsAnInertTrackAndAUsableModelTarget() {
        tag("chat-model-trigger").performTouchInput { click() }
        val rail = tag("chat-model-effort").assertIsDisplayed()
        val semantics = rail.fetchSemanticsNode().config
        assertFalse(SemanticsActions.SetProgress in semantics)
        assertFalse(SemanticsProperties.ProgressBarRangeInfo in semantics)
        val track = bounds("chat-model-effort")
        val before = vm.providers.catalog.value
        rail.performTouchInput { swipeDown(); click(topCenter + Offset(0f, 3f)) }
        assertEquals(before, vm.providers.catalog.value)
        assertEquals(track, bounds("chat-model-effort"))
        tag("chat-model-effort-title").assertTextEquals("Default")
        tag("chat-effort-readout").performTouchInput { click() }
        tag("chat-model-fast").assertIsNotEnabled().performTouchInput { click() }
        tag("chat-model-reset").assertIsNotEnabled().performTouchInput { click() }
        assertEquals(track, bounds("chat-model-effort"))
        tag("chat-model-select").performTouchInput { click() }
        tag("chat-model-results").assertIsDisplayed()
        assertEquals(before, vm.providers.catalog.value)
        assertEquals(draft, vm.state.value.draft.text)
        back()
        tag("chat-model-results").assertDoesNotExist()
        editor.assertTextEquals(draft)
    }

    @Test fun floatingEffortFadesInPlaceAtMaxAndReopensWithTheModelDockCentered() {
        val model = ProviderModel("motion-flash", "V4.1 Flash", listOf(Capability("effort", "Effort", listOf("Low", "High", "Max"))))
        val provider = deepSeekProvider.copy(id = "motion-fixture", models = listOf(model))
        tag("header-actions-capsule").performTouchInput { click() }
        ui.onNodeWithText(ui.activity.getString(R.string.drawer_new)).performClick()
        ui.onNodeWithContentDescription(ui.activity.getString(R.string.turn_previous)).assertDoesNotExist()
        ui.runOnIdle {
            assertTrue(vm.state.value.current.messages.isEmpty())
            vm.setDraft(draft)
            vm.providers.save(provider, "", null)
            vm.providers.configure(Mode.Chat, RemoteModel(provider.id, model.id), emptyMap())
        }
        val trigger = tag("chat-model-trigger")
        val rail = tag("chat-model-effort")
        trigger.performTouchInput { click(center) }
        tag("chat-model-select").assertIsDisplayed()
        rail.performTouchInput { click(Offset(centerX, height * .03f)) }
        tag("chat-model-effort-title").assertTextEquals("Max")
        val open = bounds("chat-picker-bubble")
        val dockCenter = shell.center.x
        assertTrue(open.bottom < shell.top)
        assertEquals(dockCenter, open.center.x, 1f)
        tag("chat-model-select").assert(hasStateDescription("${model.name} Max"))
        tag("composer-model-tray").assertDoesNotExist()
        tag("composer-environment").assertDoesNotExist()
        val track = bounds("chat-model-effort")
        val dp = ui.density.density
        val knob = Offset(track.center.x, track.top + 27f * dp)
        val areas = mapOf(
            "thumb" to Rect(knob, 18f * dp),
            "rail" to Rect(track.center.x - 2f * dp, knob.y + 19f * dp, track.center.x + 2f * dp, track.bottom - 18 * dp),
            "level" to bounds("chat-model-effort-title"),
        )
        fun painted(area: Rect, image: Bitmap, name: String): Rect {
            val found = android.graphics.Rect()
            for (y in area.top.toInt() until area.bottom.roundToInt()) {
                for (x in area.left.toInt() until area.right.roundToInt()) {
                    val pixel = image.getPixel(x, y)
                    val r = Color.red(pixel)
                    val g = Color.green(pixel)
                    val b = Color.blue(pixel)
                    val ink = if (name == "rail" || name == "level") b - g > 30 && b - r > 12
                        else minOf(r, g, b) > 100 && maxOf(r, g, b) - minOf(r, g, b) < 24
                    if (ink) found.union(x, y, x + 1, y + 1)
                }
            }
            return Rect(found.left.toFloat(), found.top.toFloat(), found.right.toFloat(), found.bottom.toFloat())
        }
        val fullFrame = windowFrame()
        capture("effort-max-open", fullFrame)
        val original = areas.mapValues { (name, area) -> painted(area, fullFrame, name) }
        assertTrue("All controls have visible ink at rest: $original", original.values.none { it.isEmpty })
        assertEquals(30f * dp, original.getValue("thumb").width, 3f)
        val clock = ui.mainClock
        clock.autoAdvance = false
        try {
            tag("effort-dismiss").performTouchInput { click(center) }
            clock.advanceTimeByFrame()
            tag("chat-model-card").assertDoesNotExist() // the outgoing drawing has no active controls
            var intensity = Color.red(fullFrame.getPixel(knob.x.roundToInt(), knob.y.roundToInt()))
            repeat(3) {
                clock.advanceTimeBy(32)
                ui.waitForIdle()
                assertEquals(dockCenter, shell.center.x, 1f)
                assertEquals("The HUD must fade without sweeping across the chat", open, bounds("chat-picker-bubble"))
                val frame = windowFrame()
                capture("effort-max-close-$it", frame)
                val now = Color.red(frame.getPixel(knob.x.roundToInt(), knob.y.roundToInt()))
                assertTrue("Thumb fades at its original location: $intensity → $now", now in 1 until intensity)
                intensity = now
            }
            // Finish restoring the toolbar before requesting a second visit.
            clock.advanceTimeBy(300)
            ui.waitForIdle()
            tag("chat-picker-bubble").assertDoesNotExist()
            trigger.performTouchInput { click(center) }
            clock.advanceTimeBy(96)
            tag("chat-model-card").assertIsDisplayed()
        } finally { clock.autoAdvance = true }
        tag("chat-model-effort-title").assertTextEquals("Max")
        rail.performTouchInput { swipe(Offset(centerX, height * .03f), Offset(centerX, height * .97f), 320) }
        tag("chat-model-effort-title").assertTextEquals("Low")
        tag("effort-dismiss").performTouchInput { click(center) }
        trigger.performTouchInput { click(center) }
        tag("chat-model-effort-title").assertTextEquals("Low")
    }

    private fun dragList(list: SemanticsNodeInteraction, upward: Boolean) {
        val name = if (upward) "up" else "down"
        list.performTouchInput { down(Offset(centerX, height * if (upward) .78f else .22f)) }
        try {
            repeat(14) { i ->
                list.performTouchInput { moveBy(Offset(0f, height * if (upward) -.035f else .035f)) }
                ui.waitForIdle()
                capture("models-drag-$name-" + i.toString().padStart(2, '0'))
            }
        } finally {
            list.performTouchInput { advanceEventTime(150); up() }
        }
    }

    // Sample the shell itself at an inset that misses both its children and the border.
    // This observes the composited Android frame while the Compose clock is paused.
    private data class ShellInk(val fill: Int, val height: Int)
    private fun shellInk(): ShellInk {
        // The browser widens from a label, so the unscaled list may paint in the
        // old sample margin. Follow the painted rim as it blends into the panel.
        val small = shell.height <= 49f * ui.density.density
        val x = shell.left.roundToInt() + if (small) (10 * ui.density.density).roundToInt() else 1
        val bitmap = windowFrame()
        val color = bitmap.getPixel(x, shell.center.y.roundToInt())
        // Allow for the moving shell's antialiased corners. Check flat, stationary edges separately.
        fun sameSurface(pixel: Int) = abs(Color.red(pixel) - Color.red(color)) <= 7 &&
            abs(Color.green(pixel) - Color.green(color)) <= 7 && abs(Color.blue(pixel) - Color.blue(color)) <= 7
        var run = 0
        var longest = 0
        for (y in bitmap.height / 4 until bitmap.height) {
            run = if (sameSurface(bitmap.getPixel(x, y))) run + 1 else 0
            longest = maxOf(longest, run)
        }
        return ShellInk(color, longest)
    }

    @Test fun modelsPullFromComposerReverseThenKeepSearchProvidersFavoritesAndEditorPosition() {
        val clock = ui.mainClock
        val original = shell
        val header = bounds("floating-header")
        editor.performTextInputSelection(selection)
        tag("chat-model-trigger").performClick()
        tag("chat-model-select").assertIsDisplayed()
        ui.waitForIdle()
        val modelDock = shell
        val parkedInk = shellInk().height
        assertTrue("Painted dock height $parkedInk in $modelDock", parkedInk > modelDock.height / 2)
        clock.autoAdvance = false
        try {
            tag("chat-model-select").performClick()
            repeat(9) { i ->
                clock.advanceTimeByFrame()
                ui.waitForIdle()
                capture("reverse-" + i.toString().padStart(2, '0'))
            }
            capture("model-interrupt")
            tag("chat-model-list").assertExists()
            val half = shell
            assertTrue("Width grows from the model label: $modelDock → $half", half.width > modelDock.width)
            assertEquals(original.bottom, half.bottom, 1f)
            val middleRail = drawn("chat-model-providers")
            val middleLabel = drawn("chat-model-source-label")
            val beforeBack = shellInk()
            val intermediate = beforeBack.height
            assertTrue("The drawn shell must grow: $parkedInk → $intermediate", intermediate > parkedInk + 20)
            back()
            assertEquals("The rail keeps its pose at reversal", middleRail, drawn("chat-model-providers"))
            assertEquals("The model label keeps its pose at reversal", middleLabel, drawn("chat-model-source-label"))
            assertEquals("Back keeps both the current height and paint", beforeBack, shellInk())
            clock.advanceTimeByFrame()
            ui.waitForIdle()
            assertEquals("The rim remains on the reversal frame", half, shell)
            assertEquals("A stale opening tick must not grow the shell after Back",
                intermediate.toFloat(), shellInk().height.toFloat(), 3f)
            repeat(6) { i ->
                clock.advanceTimeByFrame()
                ui.waitForIdle()
                capture("reverse-" + (i + 9).toString().padStart(2, '0'))
            }
            val retreatingRail = drawn("chat-model-providers")
            assertTrue("The strip retreats through the lower edge", retreatingRail.top > middleRail.top)
            assertTrue("The strip shrinks back towards its center", retreatingRail.width < middleRail.width && retreatingRail.height < middleRail.height)
            assertEquals("The retreating label stays centered", original.center.x, shell.center.x, 1f)
            assertTrue("The drawn shell recedes from $intermediate", shellInk().height < intermediate)
        } finally { clock.autoAdvance = true }
        tag("chat-model-list").assertDoesNotExist()
        assertEquals(original, shell)
        tag("chat-model-trigger").performClick()
        tag("chat-model-select").assertIsDisplayed()
        ui.waitForIdle()
        clock.autoAdvance = false
        try {
            capture("models-00")
            tag("chat-model-select").performClick()
            repeat(22) { i ->
                clock.advanceTimeByFrame()
                ui.waitForIdle()
                capture("models-" + (i + 1).toString().padStart(2, '0'))
            }
        } finally { clock.autoAdvance = true }
        val open = shell
        val scale = host.resources.displayMetrics.density
        assertEquals(12f * scale, open.left, 1f)
        assertEquals(original.bottom, open.bottom, 1f)
        checkEnvironmentHidden()
        assertEquals("The long list uses the whole panel cap", windowFrame().height * .8f, open.height, 2f)
        assertTrue(open.top > header.bottom && open.height > original.height * 2)
        assertEquals(header, bounds("floating-header"))
        tag("chat-model-search-field").assertIsNotFocused()
        val title = bounds("chat-model-heading")
        val queryBounds = bounds("chat-model-search-field")
        val rail = bounds("chat-model-providers")
        val results = tag("chat-model-results")
        results.performScrollToIndex(0)
        ui.onNodeWithText("Favorites").assertIsDisplayed()
        dragList(results, upward = true)
        dragList(results, upward = false)
        assertEquals(title, bounds("chat-model-heading"))
        tag("chat-model-list-back").assertDoesNotExist()
        tag("chat-model-title").assertDoesNotExist()
        tag("chat-model-providers").performScrollToNode(hasTestTag("chat-model-provider:c"))
        tag("chat-model-provider:c").performTouchInput { click(center) }
        tag("chat-model-option:c/model-0").assertIsDisplayed()
        results.performScrollToNode(hasTestTag("chat-model-option:c/model-17"))
        tag("chat-model-option:c/model-17").assertIsDisplayed()
        capture("models-last")
        assertEquals(title, bounds("chat-model-heading"))
        assertEquals(queryBounds, bounds("chat-model-search-field"))
        assertEquals(rail, bounds("chat-model-providers"))
        val search = tag("chat-model-search-field")
        val beforeBookmark = shows
        tag("chat-model-bookmark").performTouchInput { click(center) }
        ui.onNodeWithText("Favorites").assertIsDisplayed()
        search.assertIsNotFocused()
        assertEquals(beforeBookmark, shows)

        search.performClick().assertIsFocused().performTextReplacement("Single offline example")
        tag("chat-model-option:c/model-17").assertIsDisplayed()
        val short = shell
        val shortList = bounds("chat-model-results")
        assertTrue("One match should use less space than a full window", short.height < open.height / 2)
        assertEquals(0f, scrollMax("chat-model-results"), 0f)
        assertEquals(shortList.bottom, bounds("chat-model-providers").top, 1f)
        capture("models-short")
        search.performTextReplacement("no-matching-model")
        tag("chat-model-search-empty").assertIsDisplayed()
        assertTrue(shell.height < short.height)
        assertEquals(rail, bounds("chat-model-providers"))
        tag("chat-model-provider:c").assertIsNotEnabled()
        capture("models-empty")
        val bookmarkKeyboard = shows
        tag("chat-model-bookmark").performTouchInput { click(center) }
        ui.onNodeWithText("Favorites").assertIsDisplayed()
        assertEquals("", search.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        assertEquals(bookmarkKeyboard, shows)
        println("Model shell px: parked=$original long=$open one=$short, density=$scale")
        search.performTextReplacement("GPT")
        keyboard(250)
        ui.waitForIdle()
        assertTrue(shell.bottom < open.bottom - 150f)
        assertEquals("Title stays parked as search IME rises", title.top, bounds("chat-model-heading").top, 24f)
        search.assertTextContains("GPT")
        keyboard(0)
        val rowTag = "chat-model-option:b/model-6"
        results.performScrollToNode(hasTestTag(rowTag))
        val beforeEdit = bounds(rowTag).top
        tag(rowTag).performTouchInput { longClick(center) }
        tag("chat-model-config").assertIsDisplayed()
        back()
        search.assertTextContains("GPT").assertIsNotFocused()
        assertEquals(beforeEdit, bounds(rowTag).top, 2f)
        val showBeforeExit = shows
        capture("models-before-close")
        clock.autoAdvance = false
        try {
            back()
            repeat(23) { i ->
                clock.advanceTimeByFrame()
                ui.waitForIdle()
                capture("models-close-" + i.toString().padStart(2, '0'))
            }
        } finally { clock.autoAdvance = true }
        editor.assertTextEquals(draft).assertIsNotFocused()
        assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        assertEquals(showBeforeExit, shows)
    }

    private fun longPressModel(route: RemoteModel) {
        val row = "chat-model-option:" + route.providerId + "/" + route.modelId
        tag("chat-model-results").performScrollToNode(hasTestTag(row))
        tag(row).performTouchInput { longClick(center) }
        tag("chat-model-config").assertIsDisplayed()
    }

    private fun modelField(label: Int) = ui.onNode(hasContentDescription(ui.activity.getString(label)) and hasSetTextAction())
    private fun modelText(label: Int) = ui.onNodeWithText(ui.activity.getString(label))
    private fun modelOption(label: Int, role: UiRole) = ui.onNode(hasText(ui.activity.getString(label)) and
        SemanticsMatcher.expectValue(SemanticsProperties.Role, role))

    private fun reloadModels() = ui.runOnIdle { ProviderStore(vm.getApplication<android.app.Application>()).backupCatalog() }

    private fun assertRoundModelMark(option: SemanticsNodeInteraction) {
        val box = option.fetchSemanticsNode().boundsInWindow
        val density = ui.density.density
        val pixels = windowFrame()
        fun sample(dx: Float, dy: Float) = pixels.getPixel((box.left + (12 + dx) * density).roundToInt(),
            (box.center.y + dy * density).roundToInt())
        val background = sample(15f, 0f)
        fun ink(x: Float, y: Float) = ColorUtils.calculateContrast(sample(x, y), background) > 1.5
        assertTrue("The mark paints its upper arc", (7..10).any { ink(0f, -it.toFloat()) })
        for (x in listOf(-8f, 8f)) for (y in listOf(-8f, 8f))
            assertFalse("The circular mark leaves its corners clear", ink(x, y))
    }

    @Test fun longPressModelEditorSavesThreeTabsAndDiscardsLaterChanges() {
        val profile = ModelProfile(type = ModelType.Chat, externalId = "orchard-v1", input = setOf("text", "image"),
            output = setOf("text"), abilities = setOf("reasoning"), levels = listOf("Low", "High"),
            defaultLevel = "Low", sampling = "keep", replayField = "existing_field", budget = 3, imageBudget = 2,
            headers = mapOf("X-Sample" to "orchard"), requestBody = """{"temperature":0.25}""", contextWindowTokens = 4096)
        val model = ProviderModel("stable", "Orchard", listOf(Capability("effort", "Effort", profile.levels)), profile)
        val provider = Provider("orchard", Mode.Chat, "Orchard lab", ChatProtocol.ChatCompletionsHttp.label,
            "https://orchard.invalid/v1", listOf(model))
        val route = RemoteModel(provider.id, model.id)
        ui.runOnIdle { vm.providers.save(provider, "", null) }
        fun saved(store: ProviderStore) = store.backupCatalog().providers.single { it.id == provider.id }.models.single()
        fun request() = vm.providers.catalog.value.let { catalog ->
            val owner = catalog.providers.single { it.id == provider.id }
            catalog.chatCompletionsRequest(owner, owner.models.single(),
                listOf(Message(role = Role.User, text = "Count the trees")), "offline-fixture")
        }
        val before = request()
        assertEquals("low", before.body.getString("reasoning_effort"))
        openPanel("models")
        tag("chat-model-search-field").performTextReplacement("orchard")
        longPressModel(route)
        val titleY = modelText(R.string.model_edit).fetchSemanticsNode().boundsInRoot.top
        capture("model-editor-basic")
        modelField(R.string.model_id).performTextReplacement("orchard-v2")
        pulses.clear()
        ui.onNodeWithContentDescription(ui.activity.getString(R.string.model_copy_id)).performClick()
        haptics.expect(HapticFeedbackType.Confirm)
        modelField(R.string.model_name).performTextReplacement("Orchard notes")
        val video = modelOption(R.string.model_io_video, UiRole.Checkbox)
        val pdf = ui.onNode(hasText("PDF") and SemanticsMatcher.expectValue(SemanticsProperties.Role, UiRole.Checkbox))
        video.performScrollTo().assertIsOff()
        assertRoundModelMark(video)
        video.performTouchInput { click(percentOffset(.85f, .5f)) }.assertIsOn()
        assertRoundModelMark(video)
        pdf.performScrollTo().assertIsOff().performClick().assertIsOn()
        video.performScrollTo().assertIsOn().performClick().assertIsOff()
        modelField(R.string.model_window).performScrollTo().assertTextContains("4096")
        assertEquals(titleY, modelText(R.string.model_edit).fetchSemanticsNode().boundsInRoot.top, 1f)
        modelOption(R.string.model_tab_reasoning, UiRole.Tab).performClick()
        modelText(R.string.model_dialect).assertIsDisplayed()
        capture("model-editor-reasoning")
        modelText(R.string.model_default_level).performScrollTo().performClick()
        modelOption(R.string.model_low, UiRole.RadioButton).assertIsSelected()
        modelOption(R.string.model_high, UiRole.RadioButton).performClick()
        modelOption(R.string.model_tab_advanced, UiRole.Tab).performClick()
        modelText(R.string.model_budget).assertIsDisplayed()
        capture("model-editor-advanced")
        modelText(R.string.model_interpreter).assertDoesNotExist()
        modelField(R.string.model_header_name).assertTextContains("X-Sample")
        modelText(R.string.model_json_body).performScrollTo().assertIsDisplayed()
        modelOption(R.string.model_remote_images, UiRole.Switch).performScrollTo().assertIsOff().performClick().assertIsOn()
        assertEquals(model, saved(vm.providers))
        ui.onNodeWithContentDescription(ui.activity.getString(R.string.model_save)).performClick()
        tag("chat-model-search-field").assertTextContains("orchard")
        val edited = model.copy(name = "Orchard notes", profile = profile.copy(
            externalId = "orchard-v2", input = profile.input + "pdf", defaultLevel = "High", imageLinks = true))
        assertEquals(edited, saved(vm.providers))
        val persisted = edited.copy(profile = edited.profile.copy(headers = mapOf("X-Sample" to "")))
        assertEquals(persisted, reloadModels().providers.single { it.id == provider.id }.models.single())
        val after = request()
        assertEquals(before.url, after.url)
        assertEquals(before.headers, after.headers)
        assertEquals(before.body.put("model", "orchard-v2").put("reasoning_effort", "high").toString(), after.body.toString())
        assertEquals("3", after.parameters["request_budget"])
        assertEquals("2", after.parameters["image_budget"])

        longPressModel(route)
        modelField(R.string.model_id).assertTextContains("orchard-v2")
        modelField(R.string.model_name).assertTextContains("Orchard notes")
        video.performScrollTo().assertIsOff()
        pdf.performScrollTo().assertIsOn()
        modelOption(R.string.model_tab_reasoning, UiRole.Tab).performClick()
        modelText(R.string.model_default_level).performScrollTo().performClick()
        modelOption(R.string.model_high, UiRole.RadioButton).assertIsSelected()
        modelOption(R.string.model_low, UiRole.RadioButton).assertIsNotSelected()
        modelOption(R.string.model_low, UiRole.RadioButton).performClick()
        modelOption(R.string.model_tab_advanced, UiRole.Tab).performClick()
        modelOption(R.string.model_remote_images, UiRole.Switch).performScrollTo().assertIsOn().performClick().assertIsOff()
        modelOption(R.string.model_tab_basic, UiRole.Tab).performClick()
        modelOption(R.string.model_type_embed, UiRole.RadioButton).performScrollTo().performClick()
        modelText(R.string.model_output).assertDoesNotExist()
        modelOption(R.string.model_tab_reasoning, UiRole.Tab).performClick()
        modelText(R.string.model_for_chat).assertIsDisplayed()
        back()
        modelText(R.string.model_settings_drop).performClick()
        tag("chat-model-search-field").assertTextContains("orchard")
        assertEquals(edited, saved(vm.providers))
        assertEquals(persisted, reloadModels().providers.single { it.id == provider.id }.models.single())
        assertEquals(after.body.toString(), request().body.toString())
        assertEquals(draft, vm.state.value.draft.text)
    }

    @Test @Config(qualifiers = "zh-rCN-w360dp-h740dp-night-xhdpi")
    fun legacyModelEditsKeepTheirStoredShapeAndRespectTheActiveTransport() {
        val legacy = ProviderModel("classic", "Orchard classic", profile = ModelProfile(budget = 2))
        val local = Provider("orchard-local", Mode.Chat, "Orchard local", "local", "", listOf(legacy))
        val blocked = legacy.copy(profile = legacy.profile.copy(codeInterpreter = true))
        val online = Provider("orchard-online", Mode.Chat, "Orchard online", ChatProtocol.ResponsesHttp.label,
            "https://orchard.invalid/v1", listOf(blocked))
        ui.runOnIdle {
            vm.providers.save(local, "", null)
            vm.providers.save(online, "", null)
        }
        val original = vm.providers.backupCatalog()
        assertEquals(original, decodeCatalog(encodeCatalog(original).toString()))
        assertEquals(original, reloadModels())
        openPanel("models")
        tag("chat-model-search-field").performTextReplacement("orchard")
        longPressModel(RemoteModel(local.id, legacy.id))
        modelOption(R.string.model_tab_advanced, UiRole.Tab).performClick()
        modelText(R.string.model_interpreter).performScrollTo().assertIsOff()
        ui.onNodeWithContentDescription(ui.activity.getString(R.string.model_save)).performClick()
        assertEquals(original, reloadModels())
        val catalog = vm.providers.catalog.value
        assertEquals("2", catalog.localRequest(legacy, "trees", requests = 2, provider = local).parameters["request_budget"])
        assertTrue(runCatching { catalog.localRequest(legacy, "trees", requests = 3, provider = local) }.isFailure)

        fun wire() = vm.providers.catalog.value.let { current ->
            val owner = current.providers.single { it.id == online.id }
            current.responsesRequest(owner, owner.models.single(), listOf(Message(role = Role.User, text = "trees")), "offline-fixture")
        }
        assertTrue(runCatching { wire() }.isFailure)
        longPressModel(RemoteModel(online.id, blocked.id))
        modelOption(R.string.model_tab_advanced, UiRole.Tab).performClick()
        modelText(R.string.model_interpreter_unsupported).performScrollTo().assertIsDisplayed()
        modelText(R.string.model_interpreter).performScrollTo().assertIsOn().performClick()
        modelText(R.string.model_interpreter).assertDoesNotExist()
        ui.onNodeWithContentDescription(ui.activity.getString(R.string.model_save)).performClick()
        assertFalse(wire().body.has("tools"))
        assertEquals(legacy, reloadModels().providers.single { it.id == local.id }.models.single())
    }

    private fun checkModelPanelDensity(narrow: Boolean, captureName: String) {
        val model = ProviderModel("astra", "6.2 Astra", profile = ModelProfile(type = ModelType.Chat,
            input = linkedSetOf("text", "image", "audio", "video", "pdf"), output = setOf("text"),
            abilities = setOf("tools", "reasoning"), levels = listOf("Low", "High"), contextWindowTokens = 128_000))
        val provider = Provider("fixture", Mode.Chat, "Example", "local", "", listOf(model))
        val route = RemoteModel(provider.id, model.id)
        ui.runOnIdle {
            vm.providers.catalog.value.favorites.toList().forEach { vm.providers.setChatModelFavorite(it, false) }
            vm.providers.save(provider, "", null)
            vm.providers.configure(Mode.Chat, route, emptyMap())
            vm.providers.setChatModelFavorite(route, true)
        }
        openPanel("model")
        val dp = ui.density.density
        val search = bounds("chat-model-search-box")
        val grip = bounds("chat-model-grip")
        val handle = bounds("chat-model-handle")
        val follow = tag("chat-model-follow-default").assertIsEnabled()
        val rowTag = "chat-model-favorite-option:fixture/astra"
        val inside = hasAnyAncestor(hasTestTag(rowTag))
        fun item(matcher: SemanticsMatcher) = ui.onNode(inside and matcher, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val type = item(hasText(ui.activity.getString(R.string.browse_chat)))
        val context = item(hasContentDescription(ui.activity.getString(R.string.browse_context, 128_000)))
        val rowHeight = bounds(rowTag).height / dp
        val tagDelta = (context.center.y - type.center.y) / dp
        val topGap = (grip.top - shell.top) / dp
        val lowerGap = (search.top - grip.bottom) / dp
        val frame = windowFrame()
        val x = (search.right - 54f * dp).roundToInt()
        val fill = frame.getPixel(x, (search.bottom - 6f * dp).roundToInt())
        val edge = frame.getPixel(x, search.top.roundToInt())
        val surface = frame.getPixel((shell.left + 8f * dp).roundToInt(), search.center.y.roundToInt())
        capture(captureName)
        val centerDistance = if (narrow) null else {
            val first = drawn("chat-model-option:demo-chat/demo-reason")
            val second = drawn("chat-model-option:demo-chat/demo-quick")
            (second.center.y - first.center.y) / dp
        }
        println("density=$dp narrow=$narrow row=$rowHeight dp, adjacent centers=$centerDistance dp, tag center delta=$tagDelta dp, grip gaps=$topGap/$lowerGap dp, " +
            "search fill/edge/backing=${Integer.toHexString(fill)}/${Integer.toHexString(edge)}/${Integer.toHexString(surface)}")
        assertEquals(8f, topGap, .5f)
        assertEquals(8f, lowerGap, .5f)
        if (centerDistance != null) assertTrue("One-line model rows are 71–73dp apart: $centerDistance", centerDistance in 71f..73f)
        assertEquals(100f, handle.width / dp, 1f)
        assertEquals(40f, handle.height / dp, 1f)
        assertEquals(40f, grip.width / dp, 1f)
        assertEquals(4f, grip.height / dp, 1f)
        val followBounds = follow.fetchSemanticsNode().boundsInRoot
        assertTrue(followBounds.top >= search.bottom && kotlin.math.abs(followBounds.width - search.width) <= 9f * dp)
        assertTrue(rowHeight >= 48f && bounds("$rowTag:favorite").height / dp >= 48f)
        assertTrue(if (narrow) tagDelta > 12f else kotlin.math.abs(tagDelta) < 2f)
        assertEquals("Models shell", expressiveBacking, surface)
        val darkerFill = 0xFF1C2025.toInt()
        assertEquals("Recessed model search", darkerFill, fill)
        assertEquals("Unfocused search edge", 0xFF393E44.toInt(), edge)
        val row = bounds(rowTag)
        tag(rowTag).assertIsSelected()
        assertEquals("Selected chat model", 0xFF1B1B1B.toInt(),
            frame.getPixel((row.left + 3f * dp).roundToInt(), row.center.y.roundToInt()))
        val hint = ui.onNodeWithText(ui.activity.getString(R.string.chat_panel_model_search_hint), useUnmergedTree = true)
        assertTrue("Placeholder against the recessed fill", ColorUtils.calculateContrast(textColor(hint), fill) >= 4.5)
        for (cx in listOf(search.left + 24f * dp, bounds("chat-model-bookmark").center.x)) {
            val icon = Rect(Offset(cx, search.center.y), 9f * dp)
            val brightest = (icon.top.toInt() until icon.bottom.toInt()).maxOf { y ->
                (icon.left.toInt() until icon.right.toInt()).maxOf { px -> Color.red(frame.getPixel(px, y)) }
            }
            assertTrue("The dark search field keeps both glyphs legible", brightest >= 200)
        }
        // The upper middle of the 48dp search field overlaps the preserved drag target.
        val overlap = Offset(search.center.x, search.top + 3f * dp)
        assertTrue(handle.contains(overlap))
        val opened = shell
        val root = ui.onRoot()
        root.performTouchInput { down(overlap); moveTo(overlap + Offset(0f, 48f * dp), 160) }
        assertEquals(opened.top + 48f * dp, shell.top, 3f)
        root.performTouchInput { cancel() }
        assertEquals(opened, shell)
        root.performTouchInput { click(overlap) }
        tag("chat-model-search-field").assertIsFocused()
        val focusedEdge = windowFrame().getPixel(x, bounds("chat-model-search-box").top.roundToInt())
        assertTrue("Focus still highlights the outline", ColorUtils.calculateLuminance(focusedEdge) > ColorUtils.calculateLuminance(edge) + .12)
        tag("chat-model-search-field").performTextReplacement("6.2")
        tag("chat-model-bookmark").assertIsNotSelected().performTouchInput { click(center) }
        tag("chat-model-search-field").assertTextEquals("")
        tag("chat-model-bookmark").assertIsSelected()
        tag("chat-model-results").performScrollToIndex(0)
        follow.performTouchInput { click(center) }
        tag("chat-model-card").assertIsDisplayed()
        assertNull(ui.runOnIdle { vm.state.value.current.modelRoutes?.get(Mode.Chat) })
        tag("chat-model-select").performClick()
        tag("chat-model-follow-default").assertIsNotEnabled()
        back()
        openPanel("tools")
        val toolsGrip = bounds("chat-tools-grip")
        assertEquals(topGap, (toolsGrip.top - shell.top) / dp, 1f)
        assertEquals(lowerGap, (bounds("chat-tools-heading").top - toolsGrip.bottom) / dp, 1f)
    }

    @Test fun modelPanelFitsRichTagsAndKeepsBothHeaderTargets() = checkModelPanelDensity(false, "model-density")

    @Test @Config(qualifiers = "zh-rCN-w407dp-h904dp-night-xxhdpi")
    fun modelPanelSpacingAt480Dpi() = checkModelPanelDensity(false, "model-density-480")

    @Test @Config(qualifiers = "en-rUS-w320dp-h740dp-night-xhdpi", fontScale = 1.5f)
    fun modelPanelWrapsRichTagsAtLargeFontWithoutLosingActions() = checkModelPanelDensity(true, "model-density-narrow")

    @Test fun modelsUseTheLightContainerPaletteAndKeepSelection() {
        val styles = MessageStyleStore.shared(ui.activity)
        val original = styles.style.value
        try {
            ui.runOnIdle { styles.update { it.copy(tone = MessageTone.Light) } }
            openPanel("model")
            tag("chat-model-search-field").assertIsDisplayed()
            ui.waitForIdle()
            val dp = ui.density.density
            val field = bounds("chat-model-search-box")
            val box = shell
            val selected = tag("chat-model-favorite-option:a/model-0").assertIsSelected().fetchSemanticsNode().boundsInRoot
            val other = tag("chat-model-favorite-option:b/model-0").assertIsNotSelected().fetchSemanticsNode().boundsInRoot
            val frame = windowFrame()
            val x = (field.right - 54f * dp).roundToInt()
            assertEquals(lightMessageBacking, backingPixel(box, frame))
            assertEquals(Color.WHITE, frame.getPixel(x, (field.bottom - 6f * dp).roundToInt()))
            assertEquals(0xFFC5CAD1.toInt(), frame.getPixel(x, field.top.roundToInt()))
            fun rowFill(row: Rect) = frame.getPixel((row.left + 3f * dp).roundToInt(), row.center.y.roundToInt())
            assertEquals(lightMessageBacking, rowFill(other))
            assertNotEquals(rowFill(other), rowFill(selected))
            capture("models-light-message", frame)
            back()
            editor.assertTextEquals(draft)
        } finally { ui.runOnIdle { styles.update { original } } }
    }

    @Test fun aModelScrollsOutAtFullWidthAboveAndShrinksGraduallyBelow() {
        ui.runOnIdle { vm.providers.configure(Mode.Chat, RemoteModel("b", "model-9"), emptyMap()) }
        tag("chat-model-trigger").performClick()
        tag("chat-model-select").performClick()
        val title = bounds("chat-model-heading")
        val search = bounds("chat-model-search-field")
        val rail = bounds("chat-model-providers")
        val list = tag("chat-model-results")
        val viewport = bounds("chat-model-results")
        val row = tag("chat-model-option:b/model-9")
        val density = host.resources.displayMetrics.density
        fun seam(y: Float): Int = windowFrame().getPixel(title.center.x.roundToInt(), (title.bottom + y * density).roundToInt())
        assertEquals("There is no stationary stripe at the start of the list", seam(.5f), seam(5.5f))
        list.performScrollToKey("model:1:b/model-9")
        assertEquals(8f * density, viewport.top - title.bottom, 1f)
        val searchBox = bounds("chat-model-search-box")
        assertEquals(16f * density, searchBox.left - shell.left, 1f)
        assertEquals(48f * density, searchBox.height, 1f)
        assertEquals(searchBox.bottom, title.bottom, 1f)
        val bookmark = bounds("chat-model-bookmark")
        assertEquals(searchBox.right, bookmark.right, 1f)
        assertTrue(search.right <= bookmark.left + 1f)
        val frame = windowFrame()
        val left = searchBox.left.roundToInt()
        val y = (searchBox.top + 3f * density).roundToInt()
        val outside = frame.getPixel(left - 2, y)
        val inside = frame.getPixel(left + (28 * density).roundToInt(), y)
        assertNotEquals(outside, inside)
        assertEquals("Curved search corner leaves the shell visible", outside, frame.getPixel(left + density.roundToInt(), y))
        assertEquals("14 dp corner reaches the fill", inside, frame.getPixel(left + (10 * density).roundToInt(), y))
        fun shadeAt(dp: Float): Int = Color.red(frame.getPixel(title.center.x.roundToInt(), (title.bottom + dp * density).roundToInt()))
        assertEquals("Scrolled empty padding retains the shell color", shadeAt(.5f), shadeAt(5.5f))
        // Unclipped viewport coordinates let us distinguish shrinking a row from simply cropping it.
        fun drawn(): Rect {
            val layout = row.fetchSemanticsNode().layoutInfo
            return ui.runOnIdle {
                val corners = layout.coordinates
                Rect(corners.localToRoot(Offset.Zero),
                    corners.localToRoot(Offset(layout.width.toFloat(), layout.height.toFloat())))
            }
        }
        fun placeAt(y: Float, frame: String): Rect {
            val delta = drawn().top - y
            list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, delta) }
            ui.waitForIdle()
            capture(frame)
            return drawn().also { assertEquals(y, it.top, 3f * density) }
        }
        // The selected tile is darker than the bare panel in the outer gutter.
        fun selectionDepth(image: Bitmap, row: Rect, y: Int): Int {
            val surface = image.getPixel((viewport.left - 4f * density).roundToInt(), y)
            val painted = image.getPixel(row.center.x.roundToInt(), y)
            return Color.red(surface) - Color.red(painted)
        }
        fun selectionInk(row: Rect) = selectionDepth(windowFrame(), row, (row.top + 2f * density).roundToInt())
        val middle = placeAt(viewport.center.y, "scroll-middle")
        val middleInk = selectionInk(middle)
        val upper = placeAt(viewport.top - 8f * density, "scroll-top")
        assertEquals(middle.width, upper.width, 1f)
        val crossing = windowFrame()
        fun edgeInk(atDp: Float) = selectionDepth(crossing, upper, (viewport.top + density * atDp).roundToInt())
        assertTrue("Only scrolling content fades at the upper edge: ${edgeInk(1f)}, ${edgeInk(6f)}", edgeInk(1f) in 0 until edgeInk(6f))
        val near = placeAt(viewport.bottom - 21f * density, "scroll-near")
        val nearInk = selectionInk(near)
        val edge = placeAt(viewport.bottom - 8f * density, "scroll-edge")
        val edgeInk = selectionInk(edge)
        assertTrue("Selection fades into the shell: $middleInk, $nearInk, $edgeInk",
            middleInk > nearInk && nearInk > edgeInk && edgeInk >= 0)
        assertTrue("Lower edge widths: ${middle.width}, ${near.width}, ${edge.width}",
            middle.width > near.width && near.width > edge.width)
        assertEquals(near.width, placeAt(viewport.bottom - 21f * density, "scroll-return").width, 2f)
        assertEquals(middle.width, placeAt(viewport.center.y, "scroll-restored").width, 1f)
        assertEquals(title, bounds("chat-model-heading"))
        assertEquals(search, bounds("chat-model-search-field"))
        assertEquals(rail, bounds("chat-model-providers"))
    }

    @Test @Config(qualifiers = "zh-rCN-w393dp-h851dp-night-xhdpi")
    fun toolsFollowClosingImeWithoutMovingHeaderAndScrollBeneathTheTitle() {
        editor.performClick().performTextInputSelection(selection)
        keyboard(260)
        ui.waitForIdle()
        val raised = shell
        val actionWidth = drawn("composer-action-row").width
        val header = bounds("floating-header")
        val titleChip = bounds("conversation-chip")
        val tail = tag("message-turn-" + vm.state.value.current.messages.last().id).fetchSemanticsNode()
        val messageBounds = ui.runOnIdle { tail.boundsInRoot }
        val dismissals = hides
        val clock = ui.mainClock
        clock.autoAdvance = false
        try {
            capture("tools-00")
            tag("header-more").performSemanticsAction(SemanticsActions.OnLongClick)
            val path = mutableListOf<Pair<Float, Float>>()
            var sawOverlap = false
            val readings = mutableListOf<String>("frame,ime_dp,bottom_px,top_minus_bottom_px,row_minus_bottom_px")
            repeat(42) { i ->
                val height = if (i < 20) 260 * (19 - i) / 20 else 0
                keyboard(height)
                clock.advanceTimeByFrame()
                ui.waitForIdle()
                capture("tools-" + (i + 1).toString().padStart(2, '0'))
                val box = shell
                val row = drawn("chat-tools-group:shell")
                readings += "${i+1},$height,${box.bottom},${box.top-box.bottom},${row.top-box.bottom}"
                if (height >= 65) {
                    assertEquals("The whole editor descends at its original height", raised.height, box.height, 2f)
                    assertEquals(raised.width, box.width, 1f)
                }
                if (height in 26..39 && box.height > raised.height + 2f) {
                    assertEquals("Only the shell opens during overlap", actionWidth, drawn("composer-action-row").width, 1f)
                    sawOverlap = true
                }
                if (height == 0) path += box.height to (row.top - box.bottom)
            }
            assertTrue("Sampled the shell growing before the IME landed", sawOverlap)
            val end = path.last()
            val mid = path.filter { (it.first - raised.height) / (end.first - raised.height) in .52f.. .95f }
            assertTrue("Mid rows continue moving with the shell: $mid", mid.size >= 3 &&
                mid.zipWithNext().all { (first, next) -> next.second < first.second - 1f })
            System.getenv("HYDRION_PANEL_PREVIEW_DIR")?.let { File(it, "ime-motion.csv").writeText(readings.joinToString("\n")) }
        } finally { clock.autoAdvance = true }
        val expanded = shell
        assertTrue(hides > dismissals)
        assertEquals(titleChip, bounds("conversation-chip"))
        assertEquals(messageBounds, ui.runOnIdle { tail.boundsInRoot })
        assertTrue(expanded.bottom > raised.bottom + 150f && expanded.top < raised.top)
        assertEquals(raised.width, expanded.width, 1f)
        assertEquals(header, bounds("floating-header"))
        tag("tools-search-field").assertDoesNotExist()
        tag("chat-tools-back").assertDoesNotExist()
        val title = bounds("chat-tools-heading")
        tag("chat-tools-option:image:禁用").performScrollTo().assertIsDisplayed()
        assertEquals(title, bounds("chat-tools-heading"))
        tag("chat-tools-group:shell").performScrollTo().assertIsDisplayed()
        val showBeforeExit = shows
        clock.autoAdvance = false
        try {
            tapOutside(titleChip.center)
            var started = false
            var inset = 0
            repeat(40) { i ->
                if (shows > showBeforeExit) started = true
                if (started) {
                    inset = (inset + 22).coerceAtMost(260)
                    keyboard(inset)
                }
                clock.advanceTimeByFrame()
                ui.waitForIdle()
                capture("tools-close-" + i.toString().padStart(2, '0'))
                if (inset > 0) assertEquals("Rising editor keeps the invoking width", raised.width, shell.width, 1f)
                if (inset >= 110) assertEquals("Rising editor keeps the invoking height", raised.height, shell.height, 2f)
            }
            assertTrue("Closing restores the invoking editor's IME", started)
        } finally { clock.autoAdvance = true }
        editor.assertTextEquals(draft).assertIsFocused()
        tag("context-window").assertDoesNotExist()
        assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        assertEquals(raised, shell)
    }

    @Test @Config(qualifiers = "zh-rCN-w393dp-h851dp-night-xhdpi")
    fun emptyEditorPromptTravelsIntoModelSearchAndAnEarlyBackRestoresTheEditor() {
        ui.runOnIdle { vm.setDraft("") }
        editor.performClick()
        keyboard(260)
        ui.waitForIdle()
        val raised = shell
        val hint = ui.activity.getString(R.string.chat_message_hint, vm.state.value.composerAssistantName)
        ui.onNodeWithText(hint, useUnmergedTree = true).assertIsDisplayed()
        val clock = ui.mainClock
        val showBefore = shows
        fun begin() {
            tag("chat-model-trigger").performClick()
            keyboard(0)
            tag("chat-model-select").assertIsDisplayed()
        }
        begin()
        val atControls = shell
        assertTrue(atControls.height < raised.height && atControls.width < raised.width)
        assertTrue(atControls.bottom > raised.bottom)
        clock.autoAdvance = false
        try {
            tag("chat-model-select").performClick()
            repeat(4) { clock.advanceTimeByFrame(); ui.waitForIdle() }
            assertTrue("Browser grows straight out of the label", shell.height >= atControls.height)
            assertEquals(atControls.center.x, shell.center.x, 1f)
            back()
            clock.advanceTimeBy(64)
            keyboard(260)
            clock.advanceTimeBy(360)
        } finally { clock.autoAdvance = true }
        editor.assertIsFocused()
        assertTrue(shows > showBefore)
        tag("chat-model-grip").assertDoesNotExist()
        ui.onNodeWithText(hint, useUnmergedTree = true).assertIsDisplayed()
        begin()
        clock.autoAdvance = false
        try {
            capture("hint-model-00")
            tag("chat-model-select").performClick()
            repeat(40) { i ->
                clock.advanceTimeByFrame()
                ui.waitForIdle()
                capture("hint-model-" + (i + 1).toString().padStart(2, '0'))
            }
        } finally { clock.autoAdvance = true }
        tag("chat-model-search-field").assertIsNotFocused()
        ui.onNodeWithText(ui.activity.getString(R.string.chat_panel_model_search_hint), useUnmergedTree = true).assertIsDisplayed()
        assertEquals("", ui.runOnIdle { vm.state.value.draft.text })
    }

    @Test fun sidePagesEditTheirOwnSearchAndLeaveTheHomeDraftSelectionAndViewportIntact() {
        fillTimeline()
        editor.performClick()
        keyboard(250)
        val view = tag("message-timeline")
        // Leave enough messages below this reading position for the larger, keyboard-hidden viewport.
        val rows = ui.runOnIdle { vm.state.value.current.messages.toList() }
        view.performScrollToKey(rows[rows.size / 2].id)
        view.performTouchInput {
            down(Offset(centerX, height * .35f))
            moveBy(Offset(0f, height * .08f), 160)
            advanceEventTime(240)
            up()
        }
        editor.performTextInputSelection(selection)
        val anchor = ui.onAllNodes(SemanticsMatcher("message row") {
            SemanticsProperties.TestTag in it.config && it.config[SemanticsProperties.TestTag].startsWith("message-turn-")
        }, useUnmergedTree = true).fetchSemanticsNodes()
            .first { it.boundsInRoot.top > bounds("floating-header").bottom && it.boundsInRoot.bottom < shell.top }
        val anchorTag = anchor.config[SemanticsProperties.TestTag]
        val originalY = drawn(anchorTag).top
        val originalViewport = bounds("message-timeline")
        val originalComposer = shell
        val originalChat = vm.state.value.current.id
        val hideAtEntry = hides
        ui.openConversationTimeline()
        val page = "thread-timeline"
        tag(page).assertIsDisplayed()
        val field = tag("page-search-editor")
        field.assertIsFocused()
        assertEquals("Opening Timeline keeps the existing IME", hideAtEntry, hides)
        back()
        keyboard(0)
        tag(page).assertIsDisplayed()
        field.assertIsNotFocused()
        val docked = shell
        val showsBeforeIcon = shows
        tag("page-search-icon").assertHasNoClickAction().performTouchInput { click() }
        field.assertIsNotFocused()
        assertEquals("Magnifier never opens the keyboard", showsBeforeIcon, shows)
        field.performClick().assertIsFocused()
        keyboard(250)
        val opened = shell
        assertEquals("Empty search opens an editor and a control row", 94.25f * ui.density.density, opened.height, 1f)
        tag("timeline-filter").assertIsDisplayed().assertIsEnabled()
        field.performTextReplacement("xy")
        val single = shell
        assertTrue("Opened wider than the parked editor", single.width > docked.width)
        assertEquals("A short search fits the existing editor row", opened.height, single.height, 1f)
        val compactEditor = bounds("page-search-editor")
        val icon = bounds("page-search-icon")
        val counter = bounds("page-search-count")
        field.performTextReplacement("a long flower name ".repeat(7))
        val stacked = shell
        assertTrue("Wrap grows the composer upwards", stacked.height > single.height)
        assertEquals(single.bottom, stacked.bottom, 1f)
        val wrappedEditor = bounds("page-search-editor")
        assertEquals("Wrapping keeps the search text on its first-line inset", compactEditor.left, wrappedEditor.left, 1f)
        assertTrue("Text moves above the controls", wrappedEditor.top < icon.top)
        assertEquals(icon, bounds("page-search-icon"))
        assertEquals(counter, bounds("page-search-count"))
        val longQuery = "petal ".repeat(180)
        field.performTextReplacement(longQuery)
        val capped = shell
        field.performTextReplacement(longQuery + longQuery)
        assertEquals("Multiline text scrolls at its height cap", capped, shell)
        assertTrue(capped.height > stacked.height)
        tag(page).assertIsDisplayed()
        keyboard(0)
        field.assertTextContains(longQuery + longQuery)
        assertTrue("Query docks above navigation after IME hide", shell.bottom > single.bottom && shell.width < single.width)
        assertEquals("A five-line query stays readable when docked", capped.height, shell.height, 1f)
        // 2,160 characters exceed the filter completion limit even while docked.
        tag("timeline-filter").assertIsDisplayed().assertIsNotEnabled()
        field.performTextReplacement(longQuery)
        field.assertTextContains(longQuery)
        tag("timeline-filter").assertIsDisplayed().assertIsEnabled()
        println("$page search geometry (px), single=$single, wrapped=$stacked, at limit=$capped, parked=$shell")
        ui.runOnIdle { assertEquals(draft, vm.state.value.draft.text) }
        val beforeHome = shows
        ui.returnFromTimeline()
        tag(page).assertDoesNotExist()
        editor.assertIsNotFocused().assertTextContains(draft)
        assertEquals(beforeHome, shows)
        assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        val parkedY = drawn(anchorTag).top
        editor.performClick()
        keyboard(250)
        assertEquals("Home restores its raised viewport", originalViewport, bounds("message-timeline"))
        assertEquals("Home restores its raised composer", originalComposer, shell)
        assertEquals("Same visible message after returning (parked y=$parkedY)", originalY, drawn(anchorTag).top, 1.5f)
        assertEquals(originalChat, vm.state.value.current.id)
    }

    @Test fun raisedPanelsKeepTheVisibleMessageAtItsWindowPositionThroughImeReturn() {
        fillTimeline()
        editor.performClick()
        keyboard(260)
        editor.performTextInputSelection(selection)
        val tail = vm.state.value.current.messages.last().id
        val clock = ui.mainClock
        val excursions = mutableListOf<Float>()
        for (readingHistory in listOf(false, true)) {
            if (readingHistory) {
                val timeline = tag("message-timeline")
                val range = timeline.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
                val bottomPosition = ui.runOnIdle { range.value() }
                timeline.performTouchInput {
                    swipe(Offset(centerX, height * .20f), Offset(centerX, height * .51f), 540)
                }
                assertTrue("Swipe actually moved away from the bottom", ui.runOnIdle { range.value() } < bottomPosition)
            }
            val windowTop = bounds("floating-header").bottom
            val windowBottom = shell.top
            val anchor = if (!readingHistory) tag("message-turn-$tail").fetchSemanticsNode() else {
                val visible = ui.onAllNodes(SemanticsMatcher("message row") {
                    SemanticsProperties.TestTag in it.config && it.config[SemanticsProperties.TestTag].startsWith("message-turn-")
                }, useUnmergedTree = true).fetchSemanticsNodes()
                visible.first { it.boundsInRoot.top > windowTop && it.boundsInRoot.bottom < windowBottom &&
                    it.config[SemanticsProperties.TestTag] != "message-turn-$tail" }
            }
            val anchorTag = anchor.config[SemanticsProperties.TestTag]
            val coords = anchor.layoutInfo.coordinates
            fun y() = ui.runOnUiThread { coords.localToWindow(Offset.Zero).y }
            val origin = y()
            assertTrue("The tracked message is visible at entry", origin in windowTop..windowBottom)
            for (panel in listOf("tools", "model", "effort")) {
                val samples = mutableListOf<Float>()
                fun frame(count: Int = 1) {
                    repeat(count) {
                        clock.advanceTimeByFrame()
                        ui.waitForIdle()
                        samples += y()
                    }
                }
                clock.autoAdvance = false
                try {
                    if (panel == "effort") tag("chat-model-trigger").performTouchInput { click() }
                    else openPanel(panel)
                    frame()
                    var entering = origin
                    for (imeHeight in listOf(210, 150, 82, 36, 12, 0)) {
                        keyboard(imeHeight)
                        frame()
                        if (imeHeight == 150) entering = y()
                    }
                    frame(24)
                    if (panel == "effort") tag("chat-model-effort").assertIsDisplayed()
                    else tag("chat-$panel-grip").assertIsDisplayed()
                    val open = y()
                    val requests = shows
                    if (panel == "model") back() else tapOutside(bounds("conversation-chip").center)
                    frame()
                    val exitStart = y()
                    // The platform may deliver the first IME frame after the sheet has already retired.
                    if (panel == "tools" && !readingHistory) {
                        var remaining = 105
                        while (ui.onAllNodesWithTag("chat-tools-grip", true).fetchSemanticsNodes().isNotEmpty() && remaining-- > 0) frame()
                        tag("chat-tools-grip").assertDoesNotExist()
                    } else {
                        var remaining = 35
                        while (shows == requests && remaining-- > 0) frame()
                    }
                    assertTrue("$panel returned to its draft IME (readingHistory=$readingHistory)", shows > requests)
                    frame(4)
                    val hidden = y()
                    var midway = hidden
                    for (imeHeight in listOf(28, 70, 130, 200, 254, 258, 260)) {
                        keyboard(imeHeight)
                        frame(3)
                        if (imeHeight == 130) midway = y()
                    }
                    frame(8)
                    val stable = y()
                    val excursion = samples.maxOf { kotlin.math.abs(it - origin) }
                    println("$panel history=$readingHistory origin=$origin entering=$entering open=$open exit=$exitStart " +
                        "hidden=$hidden halfway=$midway stable=$stable maxDelta=$excursion px")
                    excursions += excursion
                } finally { clock.autoAdvance = true }
                editor.assertTextEquals(draft).assertIsFocused()
                assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
                assertEquals("Same message after handoff", origin, drawn(anchorTag).top, 1f)
                if (!readingHistory) {
                    clock.autoAdvance = false
                    try {
                        keyboard(210)
                        frame(4)
                        assertTrue("A later ordinary IME resize owns the bottom again", y() > origin + 30f)
                        keyboard(260)
                        frame(4)
                        assertEquals(origin, y(), 1f)
                    } finally { clock.autoAdvance = true }
                }
            }
        }
        assertTrue("Each visible message must stay within one pixel on every sampled frame: $excursions", excursions.all { it <= 1f })
    }

    @Test fun parkedPanelsSkipImeRestoreAndAnInterruptedReturnReleasesTheList() {
        fillTimeline()
        val tail = tag("message-turn-" + vm.state.value.current.messages.last().id).fetchSemanticsNode().layoutInfo.coordinates
        fun y() = ui.runOnUiThread { tail.localToWindow(Offset.Zero).y }
        val parked = y()
        val gap = shell.top - parked
        val clock = ui.mainClock
        for (panel in listOf("tools", "model")) {
            val requests = shows
            openPanel(panel)
            tag("chat-$panel-grip").assertIsDisplayed()
            assertEquals(parked, y(), 1f)
            back()
            editor.assertTextEquals(draft).assertIsNotFocused()
            assertEquals("Parked entry does not request a keyboard", requests, shows)
            assertEquals("Parked list returns to its own dock", parked, y(), 1f)
        }
        for (panel in listOf("tools", "model")) {
            editor.performClick()
            keyboard(260)
            editor.performTextInputSelection(selection)
            val raised = y()
            assertTrue(parked > raised + 150f)
            clock.autoAdvance = false
            try {
                fun frame() { clock.advanceTimeByFrame(); ui.waitForIdle() }
                openPanel(panel)
                frame()
                keyboard(0)
                repeat(26) { frame() }
                val requests = shows
                back()
                var remaining = 40
                while (shows == requests && remaining-- > 0) frame()
                assertTrue(shows > requests)
                // One IME refuses to show; the other starts and is dismissed part way through.
                if (panel == "model") {
                    keyboard(128)
                    repeat(6) { frame() }
                    assertEquals(raised, y(), 1f)
                    keyboard(0)
                }
                val positions = ArrayList<Float>()
                repeat(175) { frame(); positions += y() }
                tag("chat-$panel-grip").assertDoesNotExist()
                val settled = y()
                assertEquals("List follows the real editor after an abandoned return", gap, shell.top - settled, 1f)
                assertTrue("The interrupted return gives back the space without a one-frame jump",
                    positions.any { it > raised + 8f && it < settled - 8f })
            } finally { clock.autoAdvance = true }
            editor.assertTextEquals(draft)
        }
    }

    private enum class PushEnd { Release, Cancel, SecondPointer, LostControl, Fling }
    private enum class ShownLayout { Immediate, Delayed, Missing, AfterBack }

    @Test @Config(shadows = [InteractiveKeyboard::class], qualifiers = "en-rUS-w407dp-h900dp-night-xxhdpi")
    fun chatPushAnimatesAtFirstContactAndAtOriginWithoutAnotherMoveOrRelease() {
        val system = interactiveKeyboard()
        editor.performTextInputSelection(selection)
        val original = vm.state.value.draft
        val raised = shell
        val dp = ui.density.density
        val root = chatRoot
        val edge = Offset(raised.center.x, raised.top)
        val compact = raised.width - 2 * (35 - 12) * dp
        val clock = ui.mainClock
        fun heldWidths(depth: Float) = List(14) {
            clock.advanceTimeByFrame()
            val current = shell
            assertEquals(raised.center.x, current.center.x, 1f)
            assertEquals(raised.bottom + depth, current.bottom, 1f)
            assertEquals(raised.height, current.height, 1f)
            current.width
        }
        clock.autoAdvance = false
        try {
            root.performTouchInput { down(edge - Offset(0f, 90 * dp)); moveTo(edge, 140) }
            assertTrue(heldWidths(0f).all { it == raised.width })
            assertEquals(0, system.requests)
            root.performTouchInput { moveTo(edge + Offset(0f, 1f), 30) }
            val shrinking = heldWidths(1f)
            assertTrue("First pixel starts an animation: $shrinking", shrinking.take(5).any { it in (compact + 1)..(raised.width - 1) })
            assertTrue(shrinking.zipWithNext().all { (a, b) -> b <= a })
            assertEquals(compact, shrinking.last(), 1f)
            root.performTouchInput { moveTo(edge + Offset(0f, 48 * dp), 120) }
            assertTrue(heldWidths(48 * dp).all { abs(it - compact) <= 1f })
            root.performTouchInput { moveTo(edge, 120) }
            val opening = heldWidths(0f)
            assertTrue("Return while still pressed: $opening", opening.take(5).any { it in (compact + 1)..(raised.width - 1) })
            assertTrue(opening.zipWithNext().all { (a, b) -> b >= a })
            assertEquals(raised, shell)
            assertTrue(system.finishes.isEmpty())
            root.performTouchInput { advanceEventTime(200); up() }
        } finally {
            clock.autoAdvance = true
        }
        editor.assertIsFocused().assertTextEquals(draft)
        assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        assertEquals(original, vm.state.value.draft)
        assertEquals(listOf(true), system.finishes)
        assertEquals(raised, shell)
    }

    @Test @Config(shadows = [InteractiveKeyboard::class], qualifiers = "en-rUS-w407dp-h900dp-night-xxhdpi")
    fun chatPushReturningToTheEdgeAndReleasingInOneFrameFinishesWidening() {
        val system = interactiveKeyboard()
        val raised = shell
        val edge = Offset(raised.center.x, raised.top)
        val root = chatRoot
        root.performTouchInput {
            down(edge - Offset(0f, 170f))
            moveTo(edge + Offset(0f, 80f), 160)
        }
        val compact = shell.width
        assertEquals(35 * ui.density.density, shell.left, 1f)
        val clock = ui.mainClock
        clock.autoAdvance = false
        try {
            root.performTouchInput { moveTo(edge, 160); up() }
            val widths = List(14) {
                clock.advanceTimeByFrame()
                assertEquals(raised.bottom, shell.bottom, 1f)
                shell.width
            }
            assertTrue("No jump on release at the edge: $widths", widths.any { it > compact + 1 && it < raised.width - 1 })
            assertTrue(widths.zipWithNext().all { (a, b) -> a <= b })
            assertEquals(raised, shell)
        } finally { clock.autoAdvance = true }
        assertEquals(listOf(true), system.finishes)
        editor.assertIsFocused().assertTextEquals(draft)
    }

    @Test @Config(qualifiers = "en-rUS-w407dp-h900dp-night-xxhdpi")
    fun parkedComposerNarrowsAfterKeyboardDismissalAndKeepsTextFilesAndActions() {
        val file = Attachment("held-file", "Notes.zip", mimeType = "application/zip")
        val dp = ui.density.density
        val messages = vm.state.value.current.messages
        for ((text, attach) in listOf("1" to false, "1" to true, "" to true)) {
            ui.runOnIdle {
                vm.setDraft(text)
                if (attach && vm.state.value.draft.attachments.isEmpty()) vm.addAttachment(file)
            }
            val before = vm.state.value.draft
            editor.performClick()
            keyboard(300, 24)
            editor.assertIsFocused()
            val raised = shell
            assertEquals(12 * dp, raised.left, 1f)
            keyboard(0, 24)
            editor.assertIsNotFocused()
            val parked = shell
            assertEquals(35 * dp, parked.left, 1f)
            assertEquals(raised.center.x, parked.center.x, 1f)
            assertEquals(raised.height, parked.height, 1f)
            assertEquals(before, vm.state.value.draft)
            if (attach) tag("draft-attachments").assertIsDisplayed()
            for (key in listOf("chat-composer-attach", "chat-model-trigger", "chat-composer-dictate", "chat-composer-send")) {
                val action = tag(key).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue(key, action.left >= parked.left && action.right <= parked.right)
            }
            stickerButton.assertIsDisplayed()
            tag("chat-composer-send").assertIsEnabled()
            assertEquals(messages, vm.state.value.current.messages)
        }
    }

    @Test @Config(shadows = [InteractiveKeyboard::class], qualifiers = "en-rUS-w407dp-h900dp-night-xxhdpi")
    fun chatPushLateInsetsAtNineteenPercent() = checkLateInsetsPush(189)

    @Test @Config(shadows = [InteractiveKeyboard::class], qualifiers = "en-rUS-w407dp-h900dp-night-xxhdpi")
    fun chatPushImmediateInsetsAtNineteenPercent() = checkLateInsetsPush(189, layout = ShownLayout.Immediate)

    @Test @Config(shadows = [InteractiveKeyboard::class], qualifiers = "en-rUS-w407dp-h900dp-night-xxhdpi")
    fun chatPushLateInsetsJustBeforeHalf() = checkLateInsetsPush(497)

    @Test @Config(shadows = [InteractiveKeyboard::class], qualifiers = "en-rUS-w407dp-h900dp-night-xxhdpi")
    fun chatPushLateInsetsAtExactHalf() = checkLateInsetsPush(498, travel = 996)

    @Test @Config(shadows = [InteractiveKeyboard::class], qualifiers = "en-rUS-w407dp-h900dp-night-xxhdpi")
    fun chatPushLateInsetsJustOverHalf() = checkLateInsetsPush(498, hide = true)

    @Test @Config(shadows = [InteractiveKeyboard::class], qualifiers = "en-rUS-w407dp-h900dp-night-xxhdpi")
    fun chatPushLateInsetsOnCancel() = checkLateInsetsPush(600, PushEnd.Cancel)

    @Test @Config(shadows = [InteractiveKeyboard::class], qualifiers = "en-rUS-w407dp-h900dp-night-xxhdpi")
    fun chatPushLateInsetsOnSecondPointer() = checkLateInsetsPush(600, PushEnd.SecondPointer)

    @Test @Config(shadows = [InteractiveKeyboard::class], qualifiers = "en-rUS-w407dp-h900dp-night-xxhdpi")
    fun chatPushLateInsetsOnLostControl() = checkLateInsetsPush(600, PushEnd.LostControl)

    @Test @Config(shadows = [InteractiveKeyboard::class], qualifiers = "en-rUS-w407dp-h900dp-night-xxhdpi")
    fun chatPushLateInsetsOnShortFling() = checkLateInsetsPush(60, PushEnd.Fling, hide = true)

    @Test @Config(shadows = [InteractiveKeyboard::class], qualifiers = "en-rUS-w407dp-h900dp-night-xxhdpi")
    fun chatPushLateInsetsRespectAnExplicitBack() = checkLateInsetsPush(189, layout = ShownLayout.AfterBack)

    @Test @Config(shadows = [InteractiveKeyboard::class], qualifiers = "en-rUS-w407dp-h900dp-night-xxhdpi")
    fun chatPushLateInsetsGiveWayWhenTheSystemKeepsTheImeHidden() =
        checkLateInsetsPush(600, PushEnd.LostControl, layout = ShownLayout.Missing)

    private fun checkLateInsetsPush(
        depth: Int, end: PushEnd = PushEnd.Release, travel: Int = 995, hide: Boolean = false,
        layout: ShownLayout = ShownLayout.Delayed,
    ) {
        val text = "Synthetic draft\nSecond line"
        ui.runOnIdle { vm.setDraft(text) }
        keyboard(0, 24)
        val closedPageBottom = bounds("conversation-pages").bottom
        val system = interactiveKeyboard()
        val dp = ui.density.density
        ui.runOnIdle {
            system.height = travel + (24 * dp).roundToInt()
            system.deferShownInsets = layout != ShownLayout.Immediate
            ViewCompat.dispatchApplyWindowInsets(host, system.insets(system.height))
        }
        editor.performTextInputSelection(selection)
        val original = vm.state.value.draft
        val strip = checkComposerEdge()
        val pageBottom = bounds("conversation-pages").bottom
        val hideCount = hides
        val showCount = shows
        val edge = Offset(strip.center.x, strip.top)
        val root = chatRoot
        fun at(px: Int) = edge + Offset(0f, px.toFloat())
        root.performTouchInput {
            if (end == PushEnd.Fling) {
                // Keep the UP contiguous with the velocity samples (60 px per 16 ms at 3x).
                down(at(depth - 6 * 60))
                for (i in 5 downTo 0) moveTo(at(depth - i * 60), 16)
                up()
            } else {
                down(at(-281))
                // The device trace for 19% travels 281 px above + 189 px below the edge in 970 ms.
                for (i in 1..97) moveTo(at(-281 + ((281 + depth) * i / 97f).roundToInt()), 10)
            }
        }
        assertEquals(1, system.requests)
        if (end != PushEnd.Fling) {
            assertEquals(strip.top + depth, checkComposerEdge().top, 1f)
            editor.assertIsFocused()
        }
        val clock = ui.mainClock
        clock.autoAdvance = false
        try {
            if (end == PushEnd.LostControl) ui.runOnUiThread { requireNotNull(system.interrupt).invoke() }
            if (end != PushEnd.Fling) root.performTouchInput {
                when (end) {
                    PushEnd.Cancel -> cancel()
                    PushEnd.SecondPointer -> { down(1, edge); up(1); up(0) }
                    else -> { if (depth != 189) advanceEventTime(200); up() }
                }
            }
            fun frame() { clock.advanceTimeByFrame(); ui.waitForIdle() }
            for (i in 0..20) {
                if (system.applyShownInsets != null || system.finishes.isNotEmpty()) break
                frame()
            }
            val expected = if (end == PushEnd.LostControl) emptyList() else listOf(!hide)
            assertEquals("Native IME finish requests", expected, system.finishes)
            if (!hide && layout != ShownLayout.Immediate) {
                val restore = requireNotNull(system.applyShownInsets)
                repeat(2) {
                    frame()
                    editor.assertIsFocused()
                    assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
                    assertEquals(strip, checkComposerEdge())
                    assertEquals(pageBottom, bounds("conversation-pages").bottom, 1f)
                }
                if (layout == ShownLayout.AfterBack) {
                    back()
                    repeat(2) { frame() }
                    editor.assertIsNotFocused()
                }
                if (layout == ShownLayout.Missing) {
                    clock.advanceTimeBy(500)
                    frame()
                    assertEquals(closedPageBottom, bounds("conversation-pages").bottom, 1f)
                } else ui.runOnUiThread(restore)
            }
        } finally { clock.autoAdvance = true }
        ui.waitForIdle()
        assertEquals(hideCount + (if (layout == ShownLayout.AfterBack) 1 else 0), hides)
        assertEquals(showCount, shows)
        editor.assertTextEquals(text)
        assertEquals(original, vm.state.value.draft)
        if (hide || layout == ShownLayout.Missing || layout == ShownLayout.AfterBack) {
            editor.assertIsNotFocused()
            if (hide) assertNull(system.applyShownInsets)
        } else {
            editor.assertIsFocused()
            assertEquals(strip, checkComposerEdge())
            assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
            keyboard(0, 24)
            editor.assertIsNotFocused()
        }
    }

    @Test @Config(shadows = [InteractiveKeyboard::class])
    fun chatPushFollowsOnlyAfterContactAndReversesWithTheDraftAndSelection() {
        fillTimeline()
        val system = interactiveKeyboard()
        editor.performTextInputSelection(selection)
        val root = chatRoot
        val dp = ui.density.density
        val strip = checkComposerEdge()
        val raised = shell
        val finger = Offset(strip.center.x, strip.top)
        val before = vm.state.value.draft
        val initialHides = hides
        val range = tag("message-timeline").fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        val start = ui.runOnIdle { range.value() }
        fun move(depth: Int) {
            root.performTouchInput { moveTo(finger + Offset(0f, depth * dp), 80) }
            val offset = depth.coerceAtLeast(0) * dp
            assertEquals(strip.top + offset, checkComposerEdge().top, 1f)
            assertEquals(raised.top + offset, shell.top, 1f)
            assertEquals(raised.height, shell.height, 1f)
        }
        root.performTouchInput { down(finger - Offset(0f, 104 * dp)) }
        move(-16)
        assertEquals(0, system.requests)
        val atEdge = ui.runOnIdle { range.value() }
        assertTrue(atEdge < start)
        move(40)
        move(184)
        assertTrue("List keeps scrolling past contact", ui.runOnIdle { range.value() } < atEdge)
        move(72)
        root.performTouchInput { advanceEventTime(200); up() }
        assertEquals(strip, checkComposerEdge())
        assertEquals(1, system.requests)
        assertEquals(listOf(true), system.finishes)
        assertEquals(initialHides, hides)
        editor.assertIsFocused().assertTextEquals(draft)
        assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        assertEquals(before, vm.state.value.draft)
        tag("workspace-page").assertDoesNotExist()
    }

    @Test @Config(shadows = [InteractiveKeyboard::class])
    fun chatPushHoldsEmptyEditorOpenAtBottomAndFoldsOnlyOnRelease() {
        ui.runOnIdle { vm.newConversation(); vm.setDraft("") }
        keyboard(0, 24)
        val folded = shell
        val system = interactiveKeyboard()
        val strip = checkComposerEdge()
        val raised = shell
        val dp = ui.density.density
        val finger = Offset(strip.center.x, strip.top)
        val root = chatRoot
        assertTrue(raised.height > folded.height)
        root.performTouchInput {
            down(finger - Offset(0f, 100 * dp))
            moveTo(finger + Offset(0f, 285 * dp), 140)
        }
        assertEquals(strip.top + 276 * dp, checkComposerEdge().top, 1f)
        assertEquals(raised.height, shell.height, 1f)
        assertEquals(folded.width, shell.width, 1f)
        editor.assertIsFocused()
        assertTrue(system.finishes.isEmpty())
        val heights = mutableListOf<Float>()
        ui.mainClock.autoAdvance = false
        try {
            root.performTouchInput { advanceEventTime(200); up() }
            repeat(18) {
                ui.mainClock.advanceTimeByFrame()
                heights += shell.height
            }
        } finally { ui.mainClock.autoAdvance = true }
        assertTrue("Intermediate editor heights: $heights", heights.any { it > folded.height && it < raised.height })
        assertTrue("No rebound: $heights", heights.zipWithNext().all { (a, b) -> b <= a + 1f })
        assertEquals(listOf(false), system.finishes)
        editor.assertIsNotFocused()
        assertEquals(folded, shell)
    }

    @Test @Config(shadows = [InteractiveKeyboard::class])
    fun chatPushReleasesFromTheLastMoveWhenItsInsetIsStillPending() {
        val system = interactiveKeyboard()
        val strip = checkComposerEdge()
        val dp = ui.density.density
        val full = bounds("conversation-pages").bottom
        fun at(depth: Int) = Offset(strip.center.x, strip.top + depth * dp)
        val root = chatRoot
        val positions = mutableListOf<Float>()
        root.performTouchInput { down(at(-40)); moveTo(at(65), 120) }
        assertEquals(strip.top + 65 * dp, checkComposerEdge().top, 1f)
        ui.mainClock.autoAdvance = false
        try {
            system.holdFrame = true
            root.performTouchInput { moveTo(at(200), 130); up() }
            ui.runOnUiThread {
                system.holdFrame = false
                requireNotNull(system.applyFrame).invoke()
            }
            repeat(18) {
                ui.mainClock.advanceTimeByFrame()
                positions += bounds("conversation-pages").bottom
            }
        } finally { ui.mainClock.autoAdvance = true }
        assertTrue("Start from the finger, not the previous frame: $positions", positions.first() >= full + 200 * dp - 1f)
        assertTrue("No backtracking after release: $positions", positions.zipWithNext().all { (a, b) -> b >= a })
        assertEquals(listOf(false), system.finishes)
        editor.assertIsNotFocused().assertTextEquals(draft)
    }

    @Test @Config(shadows = [InteractiveKeyboard::class])
    fun chatPushCancelSecondPointerAndSystemInterruptionNeverDismiss() {
        val system = interactiveKeyboard()
        val strip = checkComposerEdge()
        val dp = ui.density.density
        val edge = Offset(strip.center.x, strip.top)
        val root = chatRoot
        val original = hides
        repeat(3) { pass ->
            root.performTouchInput {
                down(edge - Offset(0f, 60 * dp))
                moveTo(edge + Offset(0f, 210 * dp), 120)
            }
            assertEquals(strip.top + 210 * dp, checkComposerEdge().top, 1f)
            when (pass) {
                0 -> root.performTouchInput { cancel() }
                1 -> root.performTouchInput { down(1, edge); up(1); up(0) }
                else -> {
                    ui.runOnIdle { requireNotNull(system.interrupt).invoke() }
                    root.performTouchInput { up() }
                }
            }
            assertEquals(strip, checkComposerEdge())
            editor.assertIsFocused().assertTextEquals(draft)
            assertEquals(original, hides)
        }
        assertEquals(listOf(true, true), system.finishes)
    }

    @Test @Config(shadows = [InteractiveKeyboard::class])
    fun chatPushIgnoresAHorizontallyStartedStrokeAndLeavesHeaderStatusInCharge() {
        val system = interactiveKeyboard()
        val strip = checkComposerEdge()
        val dp = ui.density.density
        val start = Offset(strip.center.x, strip.top - 80 * dp)
        chatRoot.performTouchInput {
            down(start)
            moveTo(start - Offset(34 * dp, 0f), 80)
            moveTo(start + Offset(-36 * dp, 248 * dp), 180)
            advanceEventTime(200)
            up()
        }
        assertEquals(strip, checkComposerEdge())
        tag("status-environment").performTouchInput {
            down(center)
            moveBy(Offset(0f, 96 * dp), 160)
            advanceEventTime(200)
            up()
        }
        tag("workspace-page").assertIsDisplayed()
        assertEquals(0, system.requests)
        back()
        editor.assertIsFocused().assertTextEquals(draft)
        assertEquals(strip, checkComposerEdge())
    }

    @Test @Config(shadows = [InteractiveKeyboard::class])
    fun chatPushReturnsAtHalfAndHidesOnePixelBeyondIt() {
        val system = interactiveKeyboard()
        val strip = checkComposerEdge()
        val dp = ui.density.density
        val half = (system.height - 24 * dp) / 2f
        val edge = Offset(strip.center.x, strip.top)
        val root = chatRoot
        for (extra in -1..1) {
            root.performTouchInput {
                down(edge - Offset(0f, 60 * dp))
                moveTo(edge + Offset(0f, half + extra), 240)
            }
            assertEquals(strip.top + half + extra, checkComposerEdge().top, .01f)
            assertEquals(35 * dp, shell.left, 1f)
            val clock = ui.mainClock
            clock.autoAdvance = false
            try {
                root.performTouchInput { advanceEventTime(200); up() }
                val insets = List(18) { clock.advanceTimeByFrame(); shell.left }
                if (extra <= 0) {
                    assertTrue("Rebound widens in place: $insets", insets.zipWithNext().all { (a, b) -> b <= a + 1f })
                    assertTrue(insets.any { it > strip.left + 1 && it < 35 * dp - 1 })
                } else {
                    assertTrue("No flash of the wide editor on dismissal: $insets", insets.all { abs(it - 35 * dp) <= 1f })
                }
            } finally { clock.autoAdvance = true }
            ui.waitForIdle()
            assertEquals("Released at half plus $extra px", extra <= 0, system.finishes.last())
            if (extra <= 0) {
                editor.assertIsFocused()
                assertEquals(strip, checkComposerEdge())
            }
        }
        assertEquals(listOf(true, true, false), system.finishes)
        editor.assertIsNotFocused().assertTextEquals(draft)
    }

    @Test @Config(shadows = [InteractiveKeyboard::class])
    fun chatPushWithoutControlHidesOnlyOnCommittedRelease() {
        val system = interactiveKeyboard()
        system.deferControl = true
        val strip = checkComposerEdge()
        val dp = ui.density.density
        val edge = Offset(strip.center.x, strip.top)
        val root = chatRoot
        val original = hides
        for (depth in listOf(44, 190)) {
            root.performTouchInput {
                down(edge - Offset(0f, 60 * dp))
                moveTo(edge + Offset(0f, depth * dp), 120)
            }
            val held = checkComposerEdge()
            assertEquals(strip.center, held.center)
            assertEquals(strip.height, held.height, 1f)
            assertEquals(35 * dp, held.left, 1f)
            assertEquals(original, hides)
            assertFalse(requireNotNull(system.pending).isCanceled)
            root.performTouchInput { advanceEventTime(200); up() }
            ui.waitForIdle()
            assertTrue(requireNotNull(system.pending).isCanceled)
            assertEquals(original + if (depth == 190) 1 else 0, hides)
        }
        keyboard(0, 24)
        editor.assertIsNotFocused().assertTextEquals(draft)
        assertEquals(draft, vm.state.value.draft.text)
    }

    @Test @Config(shadows = [InteractiveKeyboard::class], qualifiers = "zh-rCN-w320dp-h760dp-night-xxhdpi")
    fun chatPushFastDownwardFlickClosesEarlyAndKeepsMultilineText() {
        val text = "一段没有发出去的草稿\n草稿的第二行"
        ui.runOnIdle { vm.setDraft(text) }
        val system = interactiveKeyboard()
        val strip = checkComposerEdge()
        val dp = ui.density.density
        fun at(depth: Int) = Offset(strip.center.x, strip.top + depth * dp)
        val root = chatRoot
        root.performTouchInput {
            down(at(-70))
            moveTo(at(246), 150)
            advanceEventTime(160)
            moveTo(at(224), 16)
            moveTo(at(200), 16)
            moveTo(at(110), 16)
            up()
        }
        assertEquals(strip, checkComposerEdge())
        assertEquals(listOf(true), system.finishes)
        root.performTouchInput {
            down(at(-80))
            moveTo(at(-50), 16)
            moveTo(at(-14), 16)
            moveTo(at(24), 16)
            moveTo(at(54), 16)
            up()
        }
        editor.assertIsNotFocused().assertTextEquals(text)
        assertEquals(listOf(true, false), system.finishes)
        assertEquals(text, vm.state.value.draft.text)
        tag("workspace-page").assertDoesNotExist()
    }

    @Test @Config(qualifiers = "zh-rCN-w393dp-h851dp-night-xxhdpi")
    fun pullWorkspaceFromAFoldedChatTracksTheFingerAndReversesWithoutActingOnRows() {
        ui.runOnIdle { vm.setDraft("") }
        val root = ui.onRoot()
        val dp = ui.density.density
        val closed = checkHeaderStatus()
        val folded = shell
        val point = bounds("status-environment").center
        val start = vm.state.value
        tag("status-environment").assertHasClickAction()
        tag("status-network").assertHasClickAction()
        tag("workspace-grip").assertDoesNotExist()

        fun press(p: Offset) = root.performTouchInput { down(p); advanceEventTime(240) }
        fun move(p: Offset, dy: Float): Float {
            root.performTouchInput { moveTo(p + Offset(0f, dy * dp), 96) }
            ui.waitForIdle()
            return ui.onAllNodesWithTag("workspace-page", true).fetchSemanticsNodes().singleOrNull()?.boundsInRoot?.height ?: 0f
        }
        fun release() = root.performTouchInput { advanceEventTime(250); up() }
        fun checkTravel(reveal: Float) {
            val progress = reveal / (120f * dp)
            val shift = progress * 18f * dp
            assertEquals("Left tracks the panel", folded.left - shift, shell.left, 1f)
            assertEquals("Right tracks the panel", folded.right + shift, shell.right, 1f)
            assertEquals("Editor stays docked", folded.bottom, shell.bottom, 1f)
            assertEquals("Empty editor stays folded", folded.height, shell.height, 1f)
            assertEquals(closed, checkHeaderStatus())
            val page = bounds("workspace-page")
            assertEquals("The width of the panel stays fixed", 10f * dp, page.left, 1f)
            assertEquals("Reveals from the top", bounds("status-heading").bottom, page.top, 1f)
            assertEquals("Only the exposed portion is visible", reveal, page.height, 1f)
        }
        press(point)
        val peek = move(point, 36f)
        checkTravel(peek)
        capture("workspace-peek")
        assertTrue("Opening starts on the strip ($peek vs ${closed.top}, dp=$dp)", peek > 12 * dp)
        ui.onNodeWithTag("panel-action:Environment").assertDoesNotExist()
        release()
        tag("workspace-page").assertDoesNotExist()
        assertEquals(closed, checkHeaderStatus())

        press(point)
        val first = move(point, 30f)
        val next = move(point, 65f)
        assertEquals("Drag is measured in screen coordinates", first + 35 * dp, next, 2f)
        checkTravel(next)
        capture("workspace-half")
        assertEquals(first, move(point, 30f), 2f)
        checkTravel(first)
        move(point, 90f)
        release()
        tag("status-heading").assert(SemanticsMatcher.keyIsDefined(SemanticsActions.Collapse))
        val raised = checkHeaderStatus()
        assertEquals("Shortcuts and two compact rows with padding", 120f, bounds("workspace-page").height / dp, 1f)
        ui.onNodeWithTag("panel-action:Environment").assertIsDisplayed()
        ui.onNodeWithTag("panel-action:Files").assertIsEnabled()
        capture("workspace-empty")
        val handle = bounds("status-heading").center
        press(handle)
        val a = move(handle, -32f)
        val b = move(handle, -72f)
        assertEquals(a - 40 * dp, b, 2f)
        checkTravel(b)
        move(handle, -22f)
        release()
        assertEquals(raised, checkHeaderStatus())
        press(handle)
        move(handle, -135f)
        release()
        tag("workspace-page").assertDoesNotExist()
        assertEquals(closed, checkHeaderStatus())
        assertEquals(folded, shell)
        assertEquals(start.draft, vm.state.value.draft)
        assertEquals(start.current, vm.state.value.current)
    }

    @Test @Config(qualifiers = "zh-rCN-w393dp-h851dp-night-xxhdpi")
    fun workspacePreservesTheEditorSelectionAndCanReturnToAnotherPanel() {
        val strip = tag("status-environment")
        editor.performClick().performTextInputSelection(selection)
        keyboard(260)
        val raised = checkHeaderStatus()
        val before = vm.state.value.draft
        strip.performTouchInput { longClick() }
        tag("panel-action:Environment").assertIsDisplayed()
        ui.onNodeWithText(ui.activity.getString(R.string.panel_http_secrets), true).performScrollTo().assertIsDisplayed()
        capture("workspace-ime")
        back()
        tag("workspace-page").assertDoesNotExist()
        assertEquals(raised, checkHeaderStatus())
        editor.assertIsFocused().assertTextEquals(draft)
        assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        keyboard(0)
        if (editor.fetchSemanticsNode().config[SemanticsProperties.Focused]) back()
        tag("chat-composer-attach").performClick()
        tag("chat-attachments-page").assertIsDisplayed()
        // Like the other header controls, the status targets are behind the attachment backdrop.
        tag("status-environment").performTouchInput { click() }
        tag("chat-attachments-page").assertDoesNotExist()
        tag("workspace-page").assertDoesNotExist()
        tag("status-environment").performTouchInput { longClick() }
        ui.onNodeWithTag("panel-action:Environment").assertIsDisplayed()
        tag("status-back").performTouchInput { click() }
        tag("workspace-page").assertDoesNotExist()
        editor.assertTextEquals(draft)
        assertEquals(before, vm.state.value.draft)
    }

    @Test fun horizontalStripSwipeStillPagesAndWorkspaceDoesNotReplaceTheTimelineQuery() {
        val strip = tag("header-status")
        fun swipeToTimeline() = strip.performTouchInput {
            swipe(Offset(width * .90f, centerY), Offset(width * .08f, centerY), 220)
        }

        swipeToTimeline()
        tag("thread-timeline").assertIsDisplayed()
        tag("workspace-page").assertDoesNotExist()
        tag("page-search-editor").performTextReplacement("models")
        // The project binding arrives asynchronously and changes the strip's intrinsic width.
        waitForEnvironment(ui.activity.getString(R.string.project_files_only))
        val dock = checkHeaderStatus()
        val start = bounds("status-environment").center
        ui.onRoot().performTouchInput {
            down(start)
            advanceEventTime(250)
            moveTo(start + Offset(0f, 160 * ui.density.density), 220)
            up()
        }
        tag("workspace-page").assertIsDisplayed()
        tag("panel-action:Environment").assertIsDisplayed()
        tag("status-back").performTouchInput { click() }
        assertEquals(dock, checkHeaderStatus())
        tag("page-search-editor").assertTextContains("models")
        ui.returnFromTimeline()
        tag("thread-timeline").assertDoesNotExist()
        editor.assertTextEquals(draft)

        tag("status-environment").performSemanticsAction(SemanticsActions.OnLongClick)
        swipeToTimeline()
        tag("workspace-page").assertIsDisplayed()
        back()
        tag("thread-timeline").assertDoesNotExist()
        editor.assertTextEquals(draft)
    }

    @Test fun workspaceStatusStaysOnTheIconWhenTheNameIsEllipsized() {
        val title = "Very long offline workspace ".repeat(4)
        // Component-level palette check. The chat journeys below use the real runtime check.
        for (ready in listOf(true, false, null)) {
            ui.runOnIdle {
                ui.activity.setContent {
                    androidx.compose.material3.Surface(
                        color = ComposeColor(workspaceBacking), contentColor = ComposeColor(0xFFEDEDED)
                    ) { WorkspaceLabel(title, ready) }
                }
            }
            val name = ui.onNodeWithText(title).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            if (ready == null) {
                tag("workspace-status").assertDoesNotExist()
            } else {
                val dot = bounds("workspace-status")
                val dp = ui.density.density
                val icon = bounds("workspace-icon")
                assertTrue(dot.right < name.left && dot.center.x > icon.center.x && dot.center.y > icon.center.y)
                assertEquals(icon.right - 1.5f * dp, dot.center.x, 1f)
                assertEquals(icon.bottom - 1.5f * dp, dot.center.y, 1f)
                assertEquals(4f * dp, dot.width, 1f)
                val pixel = windowFrame().getPixel(dot.center.x.roundToInt(), dot.center.y.roundToInt())
                assertEquals(if (ready) 0xFF73C878.toInt() else 0xFFFF7474.toInt(), pixel)
            }
        }
    }

    private fun checkEnvironmentHidden() {
        tag("composer-environment").assertDoesNotExist()
        tag("workspace-grip").assertDoesNotExist()
        tag("workspace-page").assertDoesNotExist()
        ui.onNodeWithTag("composer-environment").assertDoesNotExist()
    }

    private fun checkHeaderStatus(): Rect {
        tag("composer-environment").assertDoesNotExist()
        val strip = tag("header-status").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val identity = bounds("header-identity")
        assertTrue("Both statuses are inside the title capsule", identity.contains(strip.center))
        assertTrue("Status follows the title", bounds("conversation-chip").bottom <= strip.top + 1f)
        assertTrue("Status is above the editor", strip.bottom < shell.top)
        val page = ui.onAllNodesWithTag("workspace-page", true).fetchSemanticsNodes().singleOrNull()
        if (page != null) {
            val heading = bounds("status-heading")
            assertTrue("Details open below the header", heading.top >= identity.bottom - 1f)
            assertEquals("Details start after their heading", heading.bottom, page.boundsInRoot.top, 1f)
            assertTrue("Details leave the editor unobstructed", page.boundsInRoot.bottom <= shell.top + 1f)
        }
        return strip
    }

    private fun checkComposerEdge(): Rect {
        tag("composer-environment").assertDoesNotExist()
        return shell
    }

    private fun checkSendColors(enabled: Boolean, light: Boolean = false) {
        val send = tag("chat-composer-send")
        if (enabled) send.assertIsEnabled() else send.assertIsNotEnabled()
        val face = bounds("chat-composer-action-face").roundToIntRect()
        val button = bounds("chat-composer-send")
        assertEquals((if (light) 32f else 30f) * ui.density.density, face.width.toFloat(), 1f)
        assertTrue("Tap area surrounds the painted face", button.width > face.width && button.height > face.height)
        val bitmap = windowFrame()
        if (vm.state.value.current.mode == Mode.Image) {
            assertEquals(if (enabled) 0xFF2B67C5.toInt() else 0xFF234170.toInt(),
                bitmap.getPixel(face.left + face.width / 5, face.center.y))
            assertEquals(if (enabled) 0xFFF8FAFC.toInt() else 0xFF8D8D8D.toInt(),
                bitmap.getPixel(face.center.x, face.center.y))
            return
        }
        val fill = when {
            enabled -> if (light) 0xFF246CA8.toInt() else 0xFF367EBE.toInt()
            light -> 0xFFE1E5EA.toInt()
            else -> 0xFF3F444A.toInt()
        }
        val disabledInk = if (light) Color.argb(143, 0x25, 0x2A, 0x31) else Color.argb(143, 0xE6, 0xEB, 0xF2)
        val ink = if (enabled) Color.WHITE else ColorUtils.compositeColors(disabledInk, fill)
        assertEquals(fill, bitmap.getPixel(face.left + face.width / 5, face.center.y))
        val pixel = bitmap.getPixel(face.center.x, face.center.y)
        for (shift in listOf(16, 8, 0)) {
            assertEquals("M3 send glyph", ((ink ushr shift) and 255).toFloat(),
                ((pixel ushr shift) and 255).toFloat(), if (enabled) 0f else 1f)
        }
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun profileFrostContinuesTheBottomColoursWithoutReflectingThePortrait() {
        ui.runOnIdle {
            ui.activity.setContent {
                androidx.compose.foundation.Canvas(Modifier.size(400.dp, 474.dp).testTag("cover-ramp")
                    .profileFrost(true, 48.dp, overPhoto = true) { 1f }) {
                    // Blue fades to red at the lower edge. Green is outside the photo.
                    drawRect(ComposeColor.Green)
                    val bottom = 400.dp.toPx()
                    drawRect(androidx.compose.ui.graphics.Brush.verticalGradient(
                        listOf(ComposeColor.Blue, ComposeColor.Red), startY = 300.dp.toPx(), endY = bottom),
                        size = Size(size.width, bottom))
                }
            }
        }
        val area = bounds("cover-ramp")
        val dp = ui.density.density
        val frame = windowFrame()
        val samples = (300..470 step 5).map { y ->
            frame.getPixel(area.center.x.roundToInt(), (area.top + y * dp).roundToInt())
        }
        capture("cover-ramp", frame)
        val red = samples.map(Color::red)
        val blue = samples.map(Color::blue)
        println("Footer red=$red blue=$blue")
        assertTrue("Only the photo may tint the shortcuts", samples.all { Color.green(it) < 4 })
        assertTrue("Continue the lower edge into the shortcuts: $red", red.last() > 230 && red.first() < 12)
        assertTrue("No reflected colours: $blue", blue.zipWithNext().all { (a, b) -> b <= a + 2 })
        assertTrue("No sharp seam: $red", red.zipWithNext().all { (a, b) -> b in (a - 2)..(a + 21) })
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun profileFrostSoftensOnlyThePhotoFooterAndNavigation() {
        val glass = mutableStateOf(true)
        val reversed = mutableStateOf(false)
        val overPhoto = mutableStateOf(true)
        val showMore = mutableStateOf(true)
        val reveal = mutableFloatStateOf(1f)
        ui.runOnIdle {
            ui.activity.setContent {
                androidx.compose.foundation.Canvas(Modifier.size(400.dp, 474.dp).testTag("cover-sample")
                    .profileFrost(glass.value, 48.dp, overPhoto.value, showMore.value) { reveal.floatValue }) {
                    val first = if (reversed.value) ComposeColor.White else ComposeColor.Black
                    val second = if (reversed.value) ComposeColor.Black else ComposeColor.White
                    drawRect(first)
                    val x = 29.dp.toPx()
                    drawRect(second, topLeft = Offset(x, 0f), size = Size(90.dp.toPx(), size.height))
                    drawRect(second, topLeft = Offset(size.width / 2, 0f))
                    drawRect(first, topLeft = Offset(371.dp.toPx(), 0f), size = Size(29.dp.toPx(), 140.dp.toPx()))
                    // This sentinel below the picture must not tint the button strip.
                    drawRect(first, topLeft = Offset(260.dp.toPx(), 400.dp.toPx()))
                }
            }
        }
        val area = bounds("cover-sample")
        val dp = ui.density.density
        fun ramps(): List<Int> {
            ui.waitForIdle()
            val frame = windowFrame()
            fun red(x: Int, y: Int) = Color.red(frame.getPixel((area.left + x * dp).roundToInt(),
                (area.top + y * dp).roundToInt()))
            fun step(x: Int, y: Int) = red(x + 1, y) - red(x - 1, y)
            // At 400 dp, the mask starts at 296 and has full strength by 352.
            if (glass.value && reveal.floatValue == 1f) {
                val expected = if (reversed.value) 0 else 255
                assertTrue("Shortcut band samples the photo", abs(expected - red(310, 442)) < 5)
            }
            return listOf(step(200, 280), step(200, 324), step(200, 373), step(200, 438),
                step(29, 76), step(29, 120), -step(371, 76))
        }
        val normal = ramps()
        println("Portrait, transition, caption, actions, back, adjacent: $normal")
        assertTrue(normal[0] > 245 && normal[5] > 245)
        assertTrue(normal[1] in 80..190)
        assertTrue(listOf(2, 3, 4, 6).all { normal[it] in 0..54 })
        ui.runOnIdle { showMore.value = false }
        val noMenu = ramps()
        assertTrue("No stray blur where there is no menu", noMenu[6] > 245 && noMenu[4] in 0..54)
        ui.runOnIdle { reversed.value = true; showMore.value = true }
        val flipped = ramps()
        assertTrue("Samples update with the artwork: $flipped", normal.zip(flipped).all { (a, b) -> abs(a + b) < 5 })
        ui.runOnIdle { overPhoto.value = false }
        val pinned = ramps()
        assertTrue("No travelling blur spots below pinned buttons", pinned[4] < -245 && abs(pinned[3]) < 54)
        ui.runOnIdle { reveal.floatValue = 0f }
        assertTrue("Start on the sharp original header", ramps().all { it < -245 })
        ui.runOnIdle { reveal.floatValue = 1f; glass.value = false }
        assertTrue("No photo sampling in the solid finish", ramps().all { it < -245 })
    }

    private fun profileCapture(name: String) = capture("profile-" + name, directory = "OXIDANE_STATUS_PREVIEW_DIR")

    private fun captureProfilePull(stopMidway: Boolean = false) {
        val clock = ui.mainClock
        val dp = ui.density.density
        val page = tag("thread-profile")
        fun travel(label: String, y: Int, step: Int, count: Int, rest: Int = 20, hold: Int = 0) {
            clock.autoAdvance = false
            page.performTouchInput { down(Offset(200 * dp, y * dp)) }
            for (i in 1..count + hold + rest) {
                val before = clock.currentTime
                when {
                    i <= count -> page.performTouchInput { moveBy(Offset(0f, step * dp), 16) }
                    i <= count + hold -> page.performTouchInput { moveBy(Offset.Zero, 16) }
                    i == count + hold + 1 -> page.performTouchInput { up() }
                }
                if (clock.currentTime == before) clock.advanceTimeByFrame()
                check(clock.currentTime - before == 16L) { "Expected a 16 ms step, got ${clock.currentTime - before}" }
                ui.waitForIdle()
                profileCapture("$label-" + i.toString().padStart(2, '0'))
            }
            clock.autoAdvance = true
        }
        if (stopMidway) {
            travel("scroll", 420, -4, 23, rest = 3, hold = 10)
            return
        }
        travel("pull", 140, 6, 20)
        assertEquals(474f, drawn("profile-hero").height / dp, 1f)
        travel("stretch", 200, 8, 32, 40)
        assertEquals(474f, drawn("profile-hero").height / dp, 1f)
        travel("fold", 320, -6, 24)
        assertEquals(96f, drawn("profile-portrait").width / dp, 1f)
        travel("pin", 545, -4, 70, rest = 3, hold = 10)
        travel("unpin", 265, 4, 70, rest = 3, hold = 10)
        assertEquals(96f, drawn("profile-portrait").width / dp, 1f)
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun profileTitleRenamesOnlyThisConversationFromCircleCoverAndPinnedLayouts() {
        val prior = vm.state.value.current
        val assistant = vm.state.value.assistants
        ui.runOnIdle { profileInsets(false) }
        fun rename(text: String, pinned: Boolean = false) {
            val title = if (pinned) ui.onNode(hasText(vm.state.value.current.title) and hasClickAction() and
                hasAnyAncestor(hasTestTag("profile-pinned-title")), true) else tag("profile-title")
            title.assertIsDisplayed().performTouchInput { click() }
            ui.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextReplacement(text)
            ui.onNode(hasText(ui.activity.getString(R.string.settings_save)) and hasAnyAncestor(isDialog())).performClick()
            ui.waitForIdle()
            assertEquals(text, vm.state.value.current.title)
        }
        tag("conversation-chip").performTouchInput { click() }
        rename("First name")
        tag("profile-portrait").performTouchInput { click() }
        rename("A very long conversation name that must be ellipsized when the title is pinned")
        val dp = ui.density.density
        tag("thread-profile").performTouchInput {
            down(Offset(200 * dp, 484 * dp))
            moveBy(Offset(0f, -302 * dp), 240)
            advanceEventTime(240)
            up()
        }
        tag("profile-pinned-title").assertIsDisplayed()
        rename("Short name", pinned = true)
        tag("profile-pinned-title").assertIsDisplayed()
        tag("profile-title").performTouchInput { click() }
        ui.onNode(hasText(ui.activity.getString(R.string.settings_cancel)) and hasAnyAncestor(isDialog())).performClick()
        back()
        ui.onNode(hasText("Short name") and hasAnyAncestor(hasTestTag("conversation-chip")), true).assertIsDisplayed()
        assertEquals(prior.id, vm.state.value.current.id)
        assertEquals(prior.messages, vm.state.value.current.messages)
        assertEquals(assistant, vm.state.value.assistants)
        editor.assertTextEquals(draft)
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun profilePinAndExportTargetThisThreadAndCancelRemovesOnlyTheSnapshot() {
        val prior = vm.state.value.current
        tag("conversation-chip").performTouchInput { click() }
        fun choose(res: Int) {
            tag("profile-more").performTouchInput { click() }
            if (res == R.string.drawer_pin && System.getenv("OXIDANE_STATUS_PREVIEW_DIR") != null) {
                capture("profile-commands", ui.onNode(isPopup()).captureToImage().asAndroidBitmap(), "OXIDANE_STATUS_PREVIEW_DIR")
            }
            ui.onNode(hasText(ui.activity.getString(res)) and hasAnyAncestor(isPopup()))
                .assertIsEnabled().performTouchInput { click() }
        }
        choose(R.string.drawer_pin)
        assertTrue(ui.runOnIdle { vm.state.value.current.pinned })
        choose(R.string.drawer_unpin)
        assertFalse(ui.runOnIdle { vm.state.value.current.pinned })
        val host = shadowOf(ui.activity)
        choose(R.string.thread_export_current)
        var result: Intent? = null
        ui.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            result = host.nextStartedActivityForResult?.intent
            result != null
        }
        val request = requireNotNull(result)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, request.action)
        assertEquals("application/zip", request.type)
        val file = ui.activity.cacheDir.listFiles().orEmpty().single { it.name.startsWith("thread-choice-") }
        java.util.zip.ZipFile(file).use { zip ->
            val manifest = zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().use { it.readText() }
            assertEquals(prior.id, org.json.JSONObject(manifest).getString("thread"))
        }
        ui.runOnUiThread { host.receiveResult(request, Activity.RESULT_CANCELED, Intent()) }
        ui.waitForIdle()
        assertFalse(file.exists())
        tag("thread-profile").assertIsDisplayed()
        back()
        assertEquals(prior.messages, vm.state.value.current.messages)
        editor.assertTextEquals(draft)
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun chatArchiveIsInertAndTheRedDeleteStillRequiresConfirmation() {
        val before = vm.state.value.current
        tag("header-more").performTouchInput { click() }
        fun item(res: Int) = ui.onNode(hasText(ui.activity.getString(res)) and hasAnyAncestor(isPopup()))
        val archive = item(R.string.history_archive).assertIsNotEnabled()
        val delete = item(R.string.drawer_delete).assertIsEnabled()
        assertTrue(archive.fetchSemanticsNode().boundsInRoot.bottom <= delete.fetchSemanticsNode().boundsInRoot.top)
        val picture = ui.onNode(isPopup()).captureToImage().asAndroidBitmap()
        capture("profile-chat-menu", picture, "OXIDANE_STATUS_PREVIEW_DIR")
        val red = Color.rgb(255, 106, 99)
        val points = IntArray(picture.width * picture.height)
        picture.getPixels(points, 0, picture.width, 0, 0, picture.width, picture.height)
        assertTrue(points.count { it == red } > 24)
        archive.performTouchInput { click() }
        assertEquals(before, ui.runOnIdle { vm.state.value.current })
        delete.assertIsDisplayed().performTouchInput { click() }
        ui.onNode(hasText(ui.activity.getString(R.string.settings_cancel)) and hasAnyAncestor(isDialog())).performClick()
        assertEquals(before, ui.runOnIdle { vm.state.value.current })
        editor.assertTextEquals(draft)
    }

    @Test @Config(qualifiers = "en-rUS-w360dp-h584dp-night-xhdpi")
    fun profileTitleRestsAtTheTopAcrossVisitsIncludingAClosingKeyboard() {
        val page = tag("thread-profile")
        val dp = ui.density.density
        for (visit in 0..5) {
            if (visit == 3) {
                editor.performClick().performTextInputSelection(selection)
                keyboard(228, 24)
                editor.assertIsFocused()
            }
            tag("conversation-chip").performTouchInput { click() }
            if (visit >= 3) keyboard(0, 24)
            page.assertIsDisplayed()
            ui.mainClock.advanceTimeBy(800)
            assertEquals("Title entry $visit", 0f, drawn("profile-hero").top, 1f)
            assertEquals(96f, drawn("profile-portrait").width / dp, .5f)
            if (visit % 2 == 1) {
                tag("profile-connection").performScrollTo()
                tag("profile-pinned-title").assertIsDisplayed()
            }
            back()
            page.assertDoesNotExist()
            if (visit >= 3) {
                keyboard(228, 24)
                editor.assertIsFocused().assertTextEquals(draft)
                assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
            }
        }
        keyboard(0, 24)
        for ((from, to) in listOf("status-environment" to "profile-environment", "status-network" to "profile-connection")) {
            tag(from).performTouchInput { click() }
            ui.mainClock.advanceTimeBy(800)
            assertEquals(0f, drawn("profile-scroll").top, 1f)
            tag(to).performScrollTo()
            assertTrue(drawn(to).bottom <= bounds("thread-profile").bottom + 1f)
            assertTrue(drawn("profile-hero").top < 0f)
            back()
            page.assertDoesNotExist()
        }
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun profileNewTitleVisitDoesNotRestoreTheClosedVisitsOffset() {
        val restore = androidx.compose.ui.test.junit4.StateRestorationTester(ui)
        ui.runOnIdle { ui.activity.findViewById<android.view.ViewGroup>(android.R.id.content).removeAllViews() }
        restore.setContent {
            host = LocalView.current
            CompositionLocalProvider(LocalViewModelStoreOwner provides fixtureOwner,
                LocalSoftwareKeyboardController provides ime) { HydrionApp() }
        }
        tag("conversation-chip").performTouchInput { click() }
        tag("profile-permissions").performScrollTo()
        tag("profile-pinned-title").assertIsDisplayed()
        restore.emulateSavedInstanceStateRestore()
        tag("thread-profile").assertDoesNotExist()
        tag("conversation-chip").performTouchInput { click() }
        ui.mainClock.advanceTimeBy(800)
        assertEquals(0f, drawn("profile-hero").top, 1f)
        assertEquals(96f, drawn("profile-portrait").width / ui.density.density, .5f)
    }

    private fun chooseHeaderFinish(glass: Boolean) {
        // The fixture owns an isolated store. Use the activity's saved-state
        // factory when creating the settings screen's editor in that store.
        ui.runOnIdle {
            ViewModelProvider(fixtureOwner.viewModelStore, ui.activity.defaultViewModelProviderFactory,
                ui.activity.defaultViewModelCreationExtras)[StyleEditorState::class.java]
        }
        ui.onNodeWithContentDescription(ui.activity.getString(R.string.header_sidebar)).performClick()
        tag("drawer-settings").performClick()
        ui.onNodeWithText(ui.activity.getString(R.string.settings_style)).performScrollTo().performClick()
        val finish = if (glass) R.string.header_glass else R.string.header_gray
        // The separate bubble palette also has a Chinese “Solid” option.
        ui.onNode(hasText(ui.activity.getString(finish)) and SemanticsMatcher.expectValue(SemanticsProperties.Role, UiRole.Tab))
            .performScrollTo().performClick().assertIsSelected()
        repeat(2) { ui.onNodeWithContentDescription(ui.activity.getString(R.string.settings_back)).performClick() }
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun profileUsesTheSameFinishAcrossThreadsWithoutLocalOverrides() {
        val first = vm.state.value.current.id
        fun face(): Int {
            tag("conversation-chip").performTouchInput { click() }
            val pixel = backingPixel(bounds("profile-back"))
            tag("profile-back").performTouchInput { click() }
            tag("thread-profile").assertDoesNotExist()
            return pixel
        }
        chooseHeaderFinish(false)
        val solid = face()
        ui.runOnIdle { vm.newConversation(); vm.setDraft("Another draft") }
        assertNotEquals(first, vm.state.value.current.id)
        assertEquals(solid, face())
        chooseHeaderFinish(true)
        val glass = face()
        assertNotEquals(solid, glass)
        ui.runOnIdle { vm.openConversation(first) }
        assertEquals(first, vm.state.value.current.id)
        assertEquals(glass, face())
        editor.assertTextEquals(draft)
        tag("conversation-chip").performTouchInput { click() }
        tag("profile-more").performTouchInput { click() }
        fun option(id: Int) = ui.onNode(hasText(ui.activity.getString(id)) and hasAnyAncestor(isPopup()))
        option(R.string.header_rename_chat).assertIsDisplayed()
        option(R.string.assistant_detail).assertDoesNotExist()
        option(R.string.drawer_pin).assertIsEnabled()
        option(R.string.thread_export_current).assertIsEnabled()
        option(R.string.header_gray).assertDoesNotExist()
        option(R.string.header_glass).assertDoesNotExist()
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun profileShortcutsAndThreadIdStaySeparateInBothFinishes() {
        val store = MessageStyleStore.shared(ui.activity)
        val previous = store.style.value
        val dp = ui.density.density
        try {
            for (tone in MessageTone.entries) for (glass in listOf(false, true)) {
                ui.runOnIdle { store.update { it.copy(tone = tone, blueGlassHeader = glass) } }
                tag("conversation-chip").performTouchInput { click() }
                val colors = io.hydrion.hub.ui.conversationColors(tone)
                val fill = if (tone == MessageTone.Dark) 0xFF2B333C.toInt() else 0xFFE6E0E9.toInt()
                val ink = if (tone == MessageTone.Dark) 0xFFF1F4F7.toInt() else 0xFF202124.toInt()
                val actions = listOf("Prompt", "Memory", "Subagents").map { key ->
                    val id = "profile-action:$key"
                    tag(id).assertIsEnabled()
                    val label = ui.onNode(hasAnyAncestor(hasTestTag(id)) and
                        SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
                    assertEquals("$key label, $tone glass=$glass", ink, textColor(label))
                    bounds(id)
                }
                tag("thread-copy").assertHasClickAction()
                val idCard = bounds("thread-copy")
                val overview = bounds("profile-thread")
                val frame = windowFrame()
                fun pixel(x: Float, y: Float) = frame.getPixel(x.roundToInt(), y.roundToInt())
                fun corners(box: Rect, inset: Float, expected: Int) {
                    for (x in listOf(box.left + inset * dp, box.right - inset * dp)) {
                        for (y in listOf(box.top + inset * dp, box.bottom - inset * dp)) {
                            assertEquals("Corner $x,$y of $box, $tone glass=$glass", expected, pixel(x, y))
                        }
                    }
                }
                // A 16 dp radius crosses the diagonal at 4.69 dp, including the inner corners.
                for (action in actions) {
                    corners(action, 4f, colors.background.toArgb())
                    corners(action, 16f / 3f, fill)
                    assertEquals(fill, backingPixel(action, frame))
                }
                val surface = colors.surfaceContainer.toArgb()
                for (card in listOf(idCard, overview)) {
                    corners(card, 3f, colors.background.toArgb())
                    assertEquals(surface, backingPixel(card, frame))
                }
                // Probe the former circular badge above and below the copy glyph.
                for (side in listOf(-1, 1)) {
                    assertEquals(surface, pixel(idCard.right - 34 * dp, idCard.center.y + side * 13 * dp))
                }
                assertTrue("Keep the copy icon without a badge", (19..44).any { inset ->
                    ColorUtils.calculateContrast(pixel(idCard.right - inset * dp, idCard.center.y), surface) > 2.0
                })
                assertEquals(12f, (overview.top - idCard.bottom) / dp, .5f)
                actions.zipWithNext().forEach { (a, b) -> assertEquals(7f, (b.left - a.right) / dp, .5f) }
                back()
                tag("thread-profile").assertDoesNotExist()
            }
        } finally { ui.runOnIdle { store.update { previous } } }
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun profileNavigationTintsOnlyTheBlurredRowsBehindBothButtons() {
        ui.runOnIdle { profileInsets(false) }
        val dp = ui.density.density
        val page = tag("thread-profile")
        val buttons = listOf("profile-back", "profile-more")
        for (glass in listOf(false, true)) ui.withChatFinish(glass) {
            tag("conversation-chip").performTouchInput { click() }
            val places = buttons.map { bounds(it) }
            fun sample(top: Int): List<IntArray> {
                page.performTouchInput { down(Offset(177 * dp, 590 * dp)); moveBy(Offset(0f, -36 * dp), 120) }
                val delta = top * dp - drawn("thread-copy").top
                page.performTouchInput { moveBy(Offset(0f, delta), 180); advanceEventTime(220); up() }
                assertEquals(top * dp, drawn("thread-copy").top, 1f)
                assertEquals(places, buttons.map { bounds(it) })
                val image = windowFrame()
                capture("nav-$glass-$top", image, "OXIDANE_STATUS_PREVIEW_DIR")
                return places.map { box ->
                    val side = (30 * dp).roundToInt()
                    IntArray(side * side).also { pixels ->
                        image.getPixels(pixels, 0, side, (box.center.x - side / 2).roundToInt(),
                            (box.center.y - side / 2).roundToInt(), side, side)
                    }
                }
            }
            val clear = sample(119)
            val rows = sample(64)
            buttons.forEachIndexed { i, button ->
                val changed = clear[i].indices.count { clear[i][it] != rows[i][it] }
                if (glass) assertTrue("$button changed only $changed pixels", changed > rows[i].size / 4)
                else assertEquals(button, 0, changed)
                val ink = clear[i].indices.filter { Color.red(clear[i][it]) > 235 }
                assertTrue("$button lost its glyph", ink.isNotEmpty())
                assertTrue("$button glyph blurred", ink.all { Color.red(rows[i][it]) > 230 })
            }
            tag("profile-back").performTouchInput { click() }
            page.assertDoesNotExist()
        }
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun profileHeaderReopensAtRoundAvatarAfterManualCoverAndPin() {
        ui.runOnIdle {
            vm.rename(vm.state.value.current.id, "Hi")
            profileInsets(false)
        }
        val dp = ui.density.density
        val page = tag("thread-profile")
        fun drag(by: Int) = page.performTouchInput {
            down(Offset(196 * dp, 416 * dp))
            moveBy(Offset(0f, by * dp), 240)
            advanceEventTime(230)
            up()
        }
        fun blankTitle() = tag("conversation-chip").performTouchInput { click(Offset(width - 8 * dp, centerY)) }
        for (avatar in listOf(false, true)) {
            if (avatar) {
                tag("header-assistant-avatar").performTouchInput { click() }
                drag(-141)
            } else blankTitle()
            assertEquals(96f, drawn("profile-portrait").width / dp, 1f)
            if (avatar) drag(147) else tag("profile-portrait").performTouchInput { click() }
            assertEquals(400f, drawn("profile-portrait").width / dp, 1f)
            drag(-281)
            tag("profile-pinned-title").assertIsDisplayed()
            if (avatar) back() else tag("profile-back").performTouchInput { click() }
            page.assertDoesNotExist()
            blankTitle()
            ui.mainClock.advanceTimeBy(900)
            assertEquals(0f, drawn("profile-scroll").top, 1f)
            assertEquals(96f, drawn("profile-portrait").width / dp, 1f)
            back()
            page.assertDoesNotExist()
            for (link in listOf("status-network", "status-environment")) {
                tag(link).performTouchInput { click() }
                ui.mainClock.advanceTimeBy(900)
                assertEquals(link, 0f, drawn("profile-scroll").top, 1f)
                assertEquals(link, 96f, drawn("profile-portrait").width / dp, 1f)
                back()
                page.assertDoesNotExist()
            }
        }
        editor.assertTextEquals(draft)
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun profileHoldsAnIntermediatePortraitOnlyWhilePressed() {
        ui.runOnIdle { profileInsets(false) }
        val page = tag("thread-profile")
        val dp = ui.density.density
        tag("conversation-chip").performTouchInput { click() }
        val top = drawn("thread-copy").top
        fun distance() = (top - drawn("thread-copy").top) / dp
        val released = listOf(80, 89, 93, 70, 122, 135).map { drag ->
            val sign = if (distance() < drag) -1f else 1f
            page.performTouchInput { down(Offset(195 * dp, 480 * dp)); moveBy(Offset(0f, sign * 32 * dp), 110) }
            val rest = (distance() - drag) * dp
            page.performTouchInput { moveBy(Offset(0f, rest), 180) }
            ui.mainClock.advanceTimeBy(480)
            assertEquals("Held at $drag", drag.toFloat(), distance(), .6f)
            page.performTouchInput { advanceEventTime(240); up() }
            distance().roundToInt()
        }
        assertEquals(listOf(0, 0, 152, 0, 152, 152), released)
        back()
        editor.assertTextEquals(draft)
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun profileGlassReleasesTheRowsGraduallyAtThePinnedEdge() {
        val overlap = mutableStateOf(104)
        ui.runOnIdle {
            ui.activity.setContent {
                CompositionLocalProvider(LocalMessageStyle provides MessageStyle(blueGlassHeader = true)) {
                    val glass = checkNotNull(rememberChatBackdrop())
                    val dp = androidx.compose.ui.platform.LocalDensity.current.density
                    val frost = with(glass) {
                        Modifier.behindPinnedBar((104 * dp).roundToInt(), ComposeColor(0xFF14181D)) {
                            (overlap.value * dp).roundToInt()
                        }
                    }
                    androidx.compose.foundation.Canvas(Modifier.size(120.dp, 260.dp).testTag("pinned-rows").then(frost)) {
                        drawRect(ComposeColor.Black)
                        for (x in 0 until 120 step 4) {
                            drawRect(ComposeColor.White, Offset(x.dp.toPx(), 0f), Size(2.dp.toPx(), size.height))
                        }
                    }
                }
            }
        }
        val box = bounds("pinned-rows")
        val dp = ui.density.density
        for (edge in listOf(104, 205, 8)) {
            ui.runOnIdle { overlap.value = edge }
            ui.waitForIdle()
            val frame = windowFrame()
            fun contrast(dy: Int): Int {
                val y = (box.top + (edge + dy) * dp).roundToInt()
                val x = box.center.x.roundToInt()
                val pixels = (x - 12..x + 12).map { Color.red(frame.getPixel(it, y)) }
                return pixels.max() - pixels.min()
            }
            val ramp = (maxOf(-20, 1 - edge)..20).map(::contrast)
            if (edge >= 20) assertTrue("Fine detail stays blurred under the title", ramp.first() <= 4)
            assertTrue("The seam must be inside the blend", contrast(0) in 40..215)
            assertEquals("Rows below the fade stay sharp", 255, ramp.last())
            assertTrue("No hard cut or reverse step at $edge dp: $ramp",
                ramp.zipWithNext().all { (a, b) -> b - a in -2..36 })
        }
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun profilePinnedBarSamplesOnlyTheMovingRowsBehindItsTitle() {
        val styles = MessageStyleStore.shared(ui.activity)
        ui.runOnIdle { profileInsets(false) }
        val dp = ui.density.density
        for (glass in listOf(false, true)) {
            ui.runOnIdle { styles.update { it.copy(blueGlassHeader = glass) } }
            tag("conversation-chip").performTouchInput { click() }
            val page = tag("thread-profile")
            val first = drawn("thread-copy").top
            page.performTouchInput { down(Offset(205 * dp, 639 * dp)); moveBy(Offset(0f, -260 * dp), 180) }
            val y = drawn("thread-copy").top
            page.performTouchInput { moveBy(Offset(0f, -y), 140); advanceEventTime(240); up() }
            val pinned = bounds("profile-pinned-title")
            val button = bounds("profile-back")
            assertTrue(first > pinned.bottom)
            assertEquals(0f, drawn("thread-copy").top, 1f)
            fun band(): IntArray {
                val image = windowFrame()
                val w = (320 * dp).roundToInt()
                val h = (34 * dp).roundToInt()
                return IntArray(w * h).also { image.getPixels(it, 0, w, (40 * dp).roundToInt(), (8 * dp).roundToInt(), w, h) }
            }
            val a = band()
            profileCapture(if (glass) "bar-glass" else "bar-solid")
            page.performTouchInput { down(Offset(200 * dp, 500 * dp)); moveBy(Offset(0f, -42 * dp), 160); advanceEventTime(240); up() }
            val b = band()
            assertEquals(button, bounds("profile-back"))
            assertEquals(pinned, bounds("profile-pinned-title"))
            val moved = a.indices.count { a[it] != b[it] }
            if (glass) {
                assertTrue("Moving background pixels: $moved of ${a.size}", moved > a.size / 10)
                assertTrue("No legible glyphs in the background", a.maxOf { Color.red(it) } < 110)
            } else assertEquals(0, moved)
            back()
            page.assertDoesNotExist()
        }
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun profileFastReverseSnapsButAnOrdinaryListDragStaysWhereReleased() {
        val dp = ui.density.density
        val page = tag("thread-profile")
        tag("conversation-chip").performTouchInput { click() }
        val first = drawn("thread-copy")
        fun scroll() = (first.top - drawn("thread-copy").top) / dp
        fun flick(direction: Float) {
            page.performTouchInput {
                down(Offset(196 * dp, 475 * dp))
                repeat(5) { moveBy(Offset(0f, direction * 12 * dp), 14) }
                up()
            }
        }
        flick(-1f)
        assertEquals("Fast short upward fling", 152f, scroll(), .6f)
        flick(1f)
        assertEquals("Fast reverse", 0f, scroll(), .6f)
        page.performTouchInput { down(Offset(200 * dp, 546 * dp)); moveBy(Offset(0f, -315 * dp), 240) }
        val deep = scroll()
        assertTrue(deep > 265f)
        page.performTouchInput { advanceEventTime(240); up() }
        assertEquals(deep, scroll(), .6f)
        page.performTouchInput { down(Offset(195 * dp, 377 * dp)); moveBy(Offset(0f, 44 * dp), 140) }
        val partial = scroll()
        assertTrue(partial < deep && partial > 226f)
        page.performTouchInput { advanceEventTime(240); up() }
        assertEquals(partial, scroll(), .6f)
        back()
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun profileBackFreezesTheReboundAndTheNextVisitCanDragAgain() {
        val page = tag("thread-profile")
        val dp = ui.density.density
        tag("conversation-chip").performTouchInput { click() }
        val first = drawn("thread-copy")
        fun drag() = page.performTouchInput {
            down(Offset(195 * dp, 510 * dp))
            moveBy(Offset(0f, -82 * dp), 180)
            advanceEventTime(240)
        }
        drag()
        val held = drawn("thread-copy").top
        val clock = ui.mainClock
        clock.autoAdvance = false
        try {
            page.performTouchInput { up() }
            clock.advanceTimeBy(64)
            val moving = drawn("thread-copy").top
            assertTrue("Returning $held -> $moving", moving > held && moving < first.top)
            back()
            clock.advanceTimeBy(32)
            val closing = drawn("thread-copy")
            clock.advanceTimeBy(64)
            assertEquals(closing, drawn("thread-copy"))
        } finally {
            clock.autoAdvance = true
        }
        page.assertDoesNotExist()
        tag("conversation-chip").performTouchInput { click() }
        assertEquals(first, drawn("thread-copy"))
        drag()
        page.performTouchInput { cancel() }
        assertEquals(first, drawn("thread-copy"))
        back()
        editor.assertTextEquals(draft)
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun profileStatusTapsShareTheTitleEntranceAndLeaveBothCardsReachable() {
        ui.runOnIdle { profileInsets(false) }
        val dp = ui.density.density
        for ((entry, target) in listOf("header-identity" to null, "status-environment" to "profile-environment",
            "status-network" to "profile-connection", "conversation-chip" to null)) {
            tag(entry).performTouchInput { click() }
            tag("thread-profile").assertIsDisplayed()
            ui.mainClock.advanceTimeBy(600)
            val y = drawn("profile-hero").top / dp
            assertEquals(entry, 0f, y, .6f)
            assertEquals(entry, 96f, drawn("profile-portrait").width / dp, 1f)
            if (target != null) {
                tag(target).performScrollTo().assertIsDisplayed()
                assertTrue(drawn(target).bottom <= bounds("thread-profile").bottom + 1f)
            }
            back()
            tag("thread-profile").assertDoesNotExist()
        }
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun profileSettlesWhenListInertiaReturnsToThePortrait() {
        val page = tag("thread-profile")
        val dp = ui.density.density
        tag("conversation-chip").performTouchInput { click() }
        val first = drawn("thread-copy")
        fun scroll() = (first.top - drawn("thread-copy").top) / dp
        page.performTouchInput {
            down(Offset(185 * dp, 590 * dp))
            moveBy(Offset(0f, -314 * dp), 260)
            advanceEventTime(240)
            up()
        }
        page.performTouchInput { down(Offset(180 * dp, 210 * dp)); moveBy(Offset(0f, 68 * dp), 180) }
        val remaining = scroll() - 186
        page.performTouchInput {
            moveBy(Offset(0f, remaining * dp), 120)
            repeat(5) { moveBy(Offset(0f, 5 * dp), 15) }
        }
        // Release below the transition. Only the fling takes the list into it.
        assertEquals(161f, scroll(), .6f)
        page.performTouchInput { up() }
        assertEquals(152f, scroll(), .6f)
        tag("profile-action:Memory").assertIsDisplayed()
        back()
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h700dp-night-xxhdpi")
    fun profileShortCardListCanReachThePinnedTitle() = checkShortProfile(needsScroll = true)

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun profileFullyVisibleCardsDoNotGainAnEmptyScrollRange() = checkShortProfile(needsScroll = false)

    private fun checkShortProfile(needsScroll: Boolean) {
        ui.runOnIdle {
            profileInsets(false)
            vm.newConversation()
            vm.setDraft("")
        }
        tag("header-actions-capsule").performTouchInput { click() }
        ui.onNode(hasText(ui.activity.getString(R.string.header_image_mode)) and hasAnyAncestor(isPopup())).performClick()
        ui.runOnIdle { assertEquals(Mode.Image, vm.state.value.current.mode) }
        val dp = ui.density.density
        val page = tag("thread-profile")
        tag("conversation-chip").performTouchInput { click() }
        assertEquals(0f, drawn("profile-hero").top, 1f)
        val expected = if (needsScroll) -152f else 0f
        assertEquals(needsScroll, drawn("profile-connection").bottom > bounds("thread-profile").bottom)
        page.performTouchInput {
            down(Offset(210 * dp, 490 * dp))
            moveBy(Offset(0f, -260 * dp), 220)
            advanceEventTime(240)
            up()
        }
        assertEquals("Only an overflowing list needs pin travel", expected, drawn("profile-hero").top / dp, .6f)
        assertTrue(drawn("profile-connection").bottom <= bounds("thread-profile").bottom + 1f)
        back()
        tag("status-network").performTouchInput { click() }
        ui.mainClock.advanceTimeBy(600)
        assertEquals(0f, drawn("profile-hero").top, 1f)
        tag("profile-connection").performScrollTo()
        assertTrue(drawn("profile-connection").bottom <= bounds("thread-profile").bottom + 1f)
        back()
    }

    private fun profileInsets(camera: Boolean, x: Int = 600) {
        val top = 144 // 48 dp at 3x
        val insets = android.view.WindowInsets.Builder(checkNotNull(keyboardInsets(0, 24).toWindowInsets()))
            .setInsets(android.view.WindowInsets.Type.statusBars(), android.graphics.Insets.of(0, top, 0, 0))
            .setVisible(android.view.WindowInsets.Type.statusBars(), true)
        if (camera) {
            val cutout = android.view.DisplayCutout.Builder()
                .setBoundingRectTop(android.graphics.Rect(x - 24, 48, x + 24, 96))
                .setSafeInsets(android.graphics.Insets.of(0, 96, 0, 0))
                .setCutoutPath(android.graphics.Path().apply {
                    addCircle(x.toFloat(), 72f, 24f, android.graphics.Path.Direction.CW)
                }).build()
            insets.setDisplayCutout(cutout)
        }
        ViewCompat.dispatchApplyWindowInsets(host, WindowInsetsCompat.toWindowInsetsCompat(insets.build()))
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun profileShortcutsSnapToFullOrHiddenWithoutMovingThePinnedTitle() {
        ui.runOnIdle { profileInsets(false) }
        tag("conversation-chip").performTouchInput { click() }
        val page = tag("thread-profile")
        val dp = ui.density.density
        val first = drawn("thread-copy").top
        fun position() = (first - drawn("thread-copy").top) / dp
        // The pinned row starts at 152 dp. Half of the 54 dp button is still visible at 179.
        val settled = listOf(152, 164, 179, 180, 181, 196, 220, 173, 240).map { target ->
            val direction = if (position() < target) -1f else 1f
            page.performTouchInput { down(Offset(198 * dp, 500 * dp)); moveBy(Offset(0f, direction * 40 * dp), 135) }
            val dy = (position() - target) * dp
            page.performTouchInput { moveBy(Offset(0f, dy), 160); advanceEventTime(240) }
            ui.mainClock.advanceTimeBy(350)
            assertEquals("Held at $target", target.toFloat(), position(), .6f)
            val pinned = bounds("profile-pinned-title")
            if (target == 181) profileCapture("shortcuts-drag")
            page.performTouchInput { up() }
            assertEquals(pinned, bounds("profile-pinned-title"))
            if (target == 179 || target == 181) profileCapture("shortcuts-release-$target")
            position().roundToInt()
        }
        assertEquals(listOf(152, 152, 152, 226, 226, 226, 226, 152, 240), settled)
        back()
        editor.assertTextEquals(draft)
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun profileIconsFollowTheVisibleShortcutCentresWhenTheLabelsFade() {
        ui.runOnIdle { profileInsets(false) }
        tag("conversation-chip").performTouchInput { click() }
        val page = tag("thread-profile")
        val dp = ui.density.density
        val first = drawn("thread-copy").top
        fun hold(scroll: Int) {
            val dy = first - drawn("thread-copy").top - scroll * dp
            page.performTouchInput { moveBy(Offset(0f, dy), 170); advanceEventTime(220) }
        }
        page.performTouchInput { down(Offset(207 * dp, 560 * dp)); moveBy(Offset(0f, -138 * dp), 180) }
        hold(152)
        val actions = listOf("Prompt", "Memory", "Subagents").map { bounds("profile-action:$it") }
        val reach = (12 * dp).roundToInt()
        val offsets = listOf(14, 21, 29, 33, 17).flatMap { squeeze ->
            hold(152 + squeeze)
            ui.waitForIdle()
            val frame = windowFrame()
            actions.map { box ->
                val bottom = box.bottom - squeeze * dp
                val x = box.center.x.roundToInt()
                val rows = (box.top.roundToInt() until bottom.roundToInt()).filter { y ->
                    // Compare with the same fading shortcut just outside its 24 dp icon.
                    val background = Color.red(frame.getPixel(x - 2 * reach, y))
                    (x - reach..x + reach).any { Color.red(frame.getPixel(it, y)) > background + 18 }
                }
                assertTrue("Icon missing at $squeeze dp", rows.isNotEmpty())
                ((rows.first() + rows.last() + 1) - (box.top + bottom)) / (2 * dp)
            }
        }
        page.performTouchInput { up() }
        assertTrue("Vertical offsets in dp: $offsets", offsets.all { abs(it) <= 1f })
        back()
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h755dp-night-xxhdpi")
    fun profileConnectionEntryWaitsForADragBeforeFoldingShortcuts() {
        ui.runOnIdle { profileInsets(false) }
        tag("status-network").performTouchInput { click() }
        ui.mainClock.advanceTimeBy(800)
        val dp = ui.density.density
        assertEquals(0f, drawn("profile-scroll").top, 1f)
        tag("thread-profile").performTouchInput {
            down(Offset(202 * dp, 440 * dp))
            moveBy(Offset(0f, -204 * dp), 240)
            advanceEventTime(230)
            up()
        }
        assertEquals(-226 * dp, drawn("profile-scroll").top, 1f)
        tag("profile-connection").performScrollTo().assertIsDisplayed()
        back()
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun profileShortcutFlicksAndCancellationLandOnUsableEndpoints() {
        ui.runOnIdle { profileInsets(false) }
        tag("conversation-chip").performTouchInput { click() }
        val dp = ui.density.density
        val page = tag("thread-profile")
        val first = drawn("thread-copy").top
        fun distance() = (first - drawn("thread-copy").top) / dp
        fun dragTo(target: Int) {
            val direction = if (distance() < target) -1f else 1f
            page.performTouchInput { down(Offset(200 * dp, 475 * dp)); moveBy(Offset(0f, direction * 44 * dp), 150) }
            val dy = (distance() - target) * dp
            page.performTouchInput { moveBy(Offset(0f, dy), 150); advanceEventTime(240) }
            assertEquals(target.toFloat(), distance(), .6f)
        }
        dragTo(154)
        page.performTouchInput { repeat(5) { moveBy(Offset(0f, -4 * dp), 8) }; up() }
        assertEquals("Short fast fold", 226f, distance(), .6f)
        tag("profile-action:Subagents").assertDoesNotExist()
        dragTo(222)
        page.performTouchInput { repeat(5) { moveBy(Offset(0f, 4 * dp), 8) }; up() }
        assertEquals("Fast reverse", 152f, distance(), .6f)
        dragTo(172)
        page.performTouchInput { cancel() }
        assertEquals("Cancelled fold", 152f, distance(), .6f)
        tag("profile-action:Subagents").performTouchInput { click() }
        tag("profile-subagents").assertIsDisplayed()
        back()
        back()
        editor.assertTextEquals(draft)
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun profilePinsBeforeFoldingShortcutsAndReversesWithoutMovingTheButtons() {
        ui.runOnIdle { profileInsets(false) }
        val dp = ui.density.density
        val page = tag("thread-profile")
        tag("conversation-chip").performTouchInput { click() }
        val nav = bounds("profile-back")
        val first = bounds("thread-copy")
        val action = bounds("profile-action:Prompt")
        assertEquals(60 * dp, first.height, 1f)
        assertEquals(54 * dp, action.height, 1f)
        // The hero stops moving at the pin. The first card keeps the list's full displacement.
        fun scroll() = (first.top - bounds("thread-copy").top) / dp
        fun moveTo(distance: Int) {
            val shift = scroll() - distance
            page.performTouchInput { moveBy(Offset(0f, shift * dp), 90) }
            assertEquals(distance.toFloat(), scroll(), .6f)
            assertEquals(nav, bounds("profile-back"))
            assertEquals(first.height, bounds("thread-copy").height, 1f)
        }
        page.performTouchInput { down(Offset(195 * dp, 550 * dp)); moveBy(Offset(0f, -72 * dp), 90) }
        val middle = drawn("profile-portrait")
        assertEquals(200 * dp, middle.center.x, 1f)
        assertTrue(middle.width / dp in 43f..65f && middle.center.y / dp < 112f)
        moveTo(152)
        val pinned = bounds("profile-pinned-title")
        assertEquals(nav.center.y, pinned.center.y, 1f)
        assertTrue(nav.right < pinned.left && pinned.right < bounds("profile-more").left)
        assertEquals(action.height, bounds("profile-action:Prompt").height, 1f)
        moveTo(160)
        tag("profile-action:Prompt").assertIsEnabled()
        moveTo(174)
        tag("profile-action:Prompt").assertDoesNotExist()
        assertEquals(pinned, bounds("profile-pinned-title"))
        moveTo(226)
        // The bar ends 5 dp after the 46 dp button. The card keeps its 6 dp inset.
        assertEquals(nav.bottom + 11 * dp, bounds("thread-copy").top, 1f)
        moveTo(260)
        assertEquals(pinned, bounds("profile-pinned-title"))
        moveTo(152)
        tag("profile-action:Prompt").assertIsEnabled()
        assertEquals(pinned, bounds("profile-pinned-title"))
        moveTo(0)
        page.performTouchInput { advanceEventTime(240); up() }
        tag("profile-pinned-title").assertDoesNotExist()
        assertEquals(first, bounds("thread-copy"))
        assertEquals(action, bounds("profile-action:Prompt"))
        tag("profile-action:Subagents").performTouchInput { click() }
        tag("profile-subagents").assertIsDisplayed()
        back()
        back()
        editor.assertTextEquals(draft)
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun profileDrawsTheBridgeOnlyBelowACentredCutout() {
        // Black over the black M3 dark canvas is invisible. Light mode exposes both edges of the bridge.
        ui.runOnIdle {
            MessageStyleStore.shared(ui.activity).update { it.copy(tone = MessageTone.Light) }
            profileInsets(false)
        }
        tag("conversation-chip").performTouchInput { click() }
        val dp = ui.density.density
        val page = tag("thread-profile")
        val before = bounds("thread-copy").top
        page.performTouchInput { down(Offset(195 * dp, 550 * dp)); moveBy(Offset(0f, -62 * dp), 90) }
        val distance = before - bounds("thread-copy").top
        // Inspect the bridge while the finger is still holding this transition.
        page.performTouchInput { moveBy(Offset(0f, distance - 86 * dp), 90); advanceEventTime(250) }
        val pose = bounds("thread-copy")
        assertEquals(86f, (before - pose.top) / dp, .6f)
        fun sample(): List<Int> {
            ui.waitForIdle()
            val frame = windowFrame()
            return listOf(15, 109, 185).map { Color.red(frame.getPixel(600, it)) }
        }
        val plain = sample()
        ui.runOnIdle { profileInsets(true, 117) }
        assertEquals(plain, sample())
        ui.runOnIdle { profileInsets(true) }
        val linked = sample()
        assertEquals("Keep the strip above the real opening clean", plain.first(), linked.first())
        assertTrue("Bridge below the cutout and darker portrait: $plain -> $linked",
            linked[1] + 8 < plain[1] && linked[2] + 8 < plain[2])
        assertEquals(pose, bounds("thread-copy"))
        ui.runOnIdle { profileInsets(false) }
        assertEquals(plain, sample())
        page.performTouchInput { up() }
        assertEquals(before, bounds("thread-copy").top, 1f)
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun profileScrolledReturnKeepsTheListStillAndOnlyVisibleCardsCanBeTapped() {
        val name = "A headline long enough to need the second line and to clear both controls"
        ui.runOnIdle {
            profileInsets(false)
            vm.rename(vm.state.value.current.id, name)
        }
        val dp = ui.density.density
        val clipboard = ui.activity.getSystemService(android.content.ClipboardManager::class.java)
        val page = tag("thread-profile")
        val original = vm.state.value
        val origin = bounds("header-assistant-avatar")
        tag("conversation-chip").performTouchInput { click() }
        page.performTouchInput { down(Offset(210 * dp, 605 * dp)); moveBy(Offset(0f, -180 * dp), 160) }
        val shift = 76 * dp - bounds("thread-copy").top
        page.performTouchInput { moveBy(Offset(0f, shift), 160); advanceEventTime(250); up() }
        val card = bounds("thread-copy")
        assertEquals(76 * dp, card.top, 1f)
        val pinned = bounds("profile-pinned-title")
        assertTrue(pinned.left > bounds("profile-back").right && pinned.right < bounds("profile-more").left)
        tag("profile-pinned-title").assert(hasAnyDescendant(hasText(name)))
        tag("profile-action:Prompt").assertDoesNotExist()
        ui.runOnIdle { clipboard.clearPrimaryClip() }
        page.performTouchInput { click(Offset(110 * dp, 90 * dp)) }
        ui.runOnIdle { assertFalse(clipboard.hasPrimaryClip()) }
        page.performTouchInput { click(Offset(110 * dp, 120 * dp)) }
        ui.runOnIdle { assertEquals(original.current.id, clipboard.primaryClip!!.getItemAt(0).text.toString()) }
        val clock = ui.mainClock
        try {
            clock.autoAdvance = false
            back()
            clock.advanceTimeBy(80)
            assertEquals(card, bounds("thread-copy"))
            assertEquals(pinned, drawn("profile-pinned-title"))
            assertEquals(origin, bounds("header-assistant-avatar"))
        } finally {
            clock.autoAdvance = true
        }
        page.assertDoesNotExist()
        assertEquals(original, vm.state.value)
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun profileCoverStretchesSpringsBackAndKeepsTheFullWidthUntilItFolds() {
        ui.runOnIdle { profileInsets(false) }
        val dp = ui.density.density
        val page = tag("thread-profile")
        tag("header-assistant-avatar").performTouchInput { click() }
        val id = bounds("thread-copy")
        val back = bounds("profile-back")
        fun stretch() = page.performTouchInput {
            down(Offset(200 * dp, 220 * dp))
            moveBy(Offset(0f, 248 * dp), 200)
        }
        stretch()
        val travel = (bounds("thread-copy").top - id.top) / dp
        assertTrue("Resisted overpull $travel", travel in 48f..64f)
        assertTrue(drawn("profile-portrait").width > 448 * dp)
        assertEquals(back, bounds("profile-back"))
        page.performTouchInput { cancel() }
        assertEquals(id, bounds("thread-copy"))
        stretch()
        page.performTouchInput { moveBy(Offset(0f, -300 * dp), 210) }
        assertTrue(bounds("thread-copy").top < id.top - 40 * dp)
        assertEquals(400f * dp, drawn("profile-portrait").width, 1f)
        page.performTouchInput { advanceEventTime(250); up() }
        assertEquals(id, bounds("thread-copy"))
        back()
        editor.assertTextEquals(draft)
    }

    @Test @Config(qualifiers = "en-rUS-w360dp-h584dp-night-xhdpi")
    fun profilePullDrainsTheListFirstAndCancellationLeavesNoPartialPortrait() {
        val dp = ui.density.density
        val page = tag("thread-profile")
        fun y() = drawn("profile-hero").top / dp
        fun photo() = drawn("profile-portrait").width / dp
        val style = MessageStyleStore.shared(ui.activity)
        ui.runOnIdle { style.update { it.copy(blueGlassHeader = false) } }
        tag("conversation-chip").performTouchInput { click() }
        page.performTouchInput {
            down(Offset(155 * dp, 430 * dp))
            moveBy(Offset(0f, -132 * dp), 160)
            advanceEventTime(250)
            up()
        }
        val scrolled = y()
        assertEquals("The title has pinned", -152f, scrolled, .6f)
        page.performTouchInput {
            down(Offset(155 * dp, 156 * dp))
            moveBy(Offset(0f, (-scrolled - 55) * dp), 120)
        }
        assertTrue(y() > scrolled && y() < 0)
        assertTrue("The portrait is still on its way back", photo() in 25f..93f)
        val remaining = -y()
        page.performTouchInput { moveBy(Offset(0f, (remaining + 55) * dp), 120) }
        assertEquals(0f, y(), 1f)
        assertTrue("Only the leftover distance stretches the portrait", photo() in 112f..125f)
        page.performTouchInput { moveBy(Offset(0f, -25 * dp), 60) }
        assertTrue(photo() in 103f..111f)
        page.performTouchInput { cancel() }
        assertEquals(96f, photo(), .5f)
        tag("profile-portrait").performTouchInput { click() }
        assertEquals(360f, photo(), .5f)
        page.performTouchInput {
            down(Offset(155 * dp, 326 * dp))
            moveBy(Offset(0f, -226 * dp), 180)
            advanceEventTime(250)
        }
        assertTrue("The list takes the rest of the upward drag, top=${y()}", y() < -25f)
        assertTrue("The same drag has started to pin the profile", photo() < 85f)
        page.performTouchInput { up() }
        assertEquals(0f, y(), .6f)
        assertEquals(96f, photo(), .5f)
        tag("profile-back").performTouchInput { click() }
        page.assertDoesNotExist()
        editor.assertTextEquals(draft)
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun profilePullOpensFromRoundBeforeReleaseAndFoldsBackOnTheSamePage() {
        ui.runOnIdle {
            vm.rename(vm.state.value.current.id, "南极的日落")
            check(vm.updateAssistant(vm.state.value.assistants.single().id, "北辰", "", "", null))
            val bars = WindowInsetsCompat.Type.statusBars()
            ViewCompat.dispatchApplyWindowInsets(host, WindowInsetsCompat.Builder(keyboardInsets(0, 24))
                .setInsets(bars, Insets.of(0, 144, 0, 0)).setVisible(bars, true).build())
        }
        val original = vm.state.value
        val dp = ui.density.density
        val page = tag("thread-profile")
        fun diameter() = drawn("profile-portrait").width / dp
        fun height() = drawn("profile-hero").height / dp
        fun pull(dy: Float) = page.performTouchInput {
            down(Offset(196 * dp, 140 * dp))
            moveBy(Offset(0f, dy * dp), 120)
        }
        fun release() = page.performTouchInput { advanceEventTime(240); up() }
        tag("conversation-chip").performTouchInput { click() }
        assertEquals(96f, diameter(), .5f)
        assertEquals(330f, height(), 1f)
        pull(68f)
        assertTrue("Resisted pull stretches the circle, got ${diameter()} and ${height()}", diameter() in 107f..134f)
        assertTrue(height() in 350f..366f)
        release()
        assertEquals(96f, diameter(), .5f)
        assertEquals(330f, height(), 1f)
        // Account for the platform's own slop with the measured height. At 3x
        // the 144 dp expansion range crosses 33% between 46 and 49 dp.
        pull(68f)
        val to46 = 2 * (330f + 46f - height())
        page.performTouchInput { moveBy(Offset(0f, to46 * dp), 130) }
        assertEquals(376f, height(), 1f)
        assertTrue("Just below the threshold the image is still round", diameter() in 135f..138f)
        page.performTouchInput { moveBy(Offset(0f, 6f * dp), 90) }
        assertEquals("Cover finishes while the finger is still down", 400f, diameter(), 1f)
        assertEquals(474f, height(), 1f)
        release()
        assertEquals(474f, height(), 1f)
        page.performTouchInput {
            down(Offset(205 * dp, 320 * dp))
            moveBy(Offset(0f, -66f * dp), 120)
        }
        assertTrue("Photo follows an upward drag", height() in 405f..434f)
        val dragged = windowFrame()
        capture("profile-cover-drag", dragged, "OXIDANE_STATUS_PREVIEW_DIR")
        // The blue mark fades above the shortcuts. Sample the gaps above and below
        // their surfaces, away from glyphs and the title.
        val bottom = drawn("profile-hero").bottom
        fun blue(at: Int): Int {
            val color = dragged.getPixel((145 * dp).roundToInt(), (bottom - at * dp).roundToInt())
            return Color.blue(color) - Color.red(color)
        }
        assertTrue("No second blue mark under shortcuts: ${blue(70)} to ${blue(6)}", blue(6) <= blue(70) + 6)
        release()
        assertEquals(474f, height(), 1f)
        page.performTouchInput {
            down(Offset(205 * dp, 320 * dp))
            moveBy(Offset(0f, -123f * dp), 160)
        }
        release()
        assertEquals(330f, height(), 1f)
        assertEquals(96f, diameter(), .5f)
        tag("profile-portrait").performTouchInput { click() }
        assertEquals(400f, diameter(), 1f)
        back()
        page.assertDoesNotExist()
        assertEquals(original, vm.state.value)
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun profileShortcutsOpenOnlyThisThreadsAgentAndExposeNoDispatch() {
        val other = vm.state.value.assistants.single()
        ui.runOnIdle {
            check(vm.addAssistant("Garden"))
            vm.selectAssistant(vm.state.value.assistants.last().id)
        }
        ui.seedStoppedReply(vm, "A synthetic question", "A synthetic answer", search = "禁用", imageTool = "禁用")
        ui.runOnIdle { vm.setDraft(draft) }
        val current = vm.state.value.current
        val id = current.assistantId
        assertNotEquals(other.id, id)
        val dir = ui.activity.assistantFeatureDirectory()
        runBlocking {
            for ((key, note) in listOf(id to "Garden memory", other.id to "Other memory")) {
                memoryFile(dir, key).update { it.copy(enabled = true).save(null, note, NoteType.Workflow) }
            }
        }
        val owner = hasTestTag("assistant-detail-$id")
        fun label(res: Int) = ui.activity.getString(res)
        tag("conversation-chip").performTouchInput { click() }
        tag("profile-action:Prompt").assertIsEnabled().performTouchInput { click() }
        fun standalone(title: Int) {
            ui.onNode(owner).assertIsDisplayed()
            ui.onNode(hasAnyAncestor(owner) and hasText(label(title))).assertIsDisplayed()
            for (res in listOf(R.string.assistant_detail, R.string.assistant_basic, R.string.assistant_custom)) {
                ui.onNode(hasAnyAncestor(owner) and hasText(label(res))).assertDoesNotExist()
            }
            ui.onNode(hasAnyAncestor(owner) and SemanticsMatcher.expectValue(SemanticsProperties.Role, UiRole.Tab))
                .assertDoesNotExist()
        }
        standalone(R.string.assistant_prompts)
        val prompt = "Answer in two lines."
        ui.onNodeWithTag("assistant-system-prompt").assertIsDisplayed().performTextReplacement(prompt)
        ui.onNode(hasText(label(R.string.settings_save)) and hasAnyAncestor(owner)).performClick()
        tag("profile-action:Memory").assertIsDisplayed().performTouchInput { click() }
        standalone(R.string.settings_memory)
        ui.onNode(hasAnyAncestor(owner) and hasText(label(R.string.settings_save))).assertDoesNotExist()
        ui.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            ui.onAllNodesWithText("Garden memory").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("Garden memory").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Other memory").assertDoesNotExist()
        ui.onNode(hasContentDescription(label(R.string.settings_back)) and hasAnyAncestor(owner)).performClick()
        tag("profile-action:Subagents").performTouchInput { click() }
        tag("profile-subagents").assertIsDisplayed()
        for (res in listOf(R.string.panel_agent_messages, R.string.panel_agent_dispatch)) {
            ui.onNode(hasText(label(res)) and hasAnyAncestor(isDialog()))
                .assertIsDisplayed().assertTextContains(label(R.string.panel_not_available))
                .assert(!hasClickAction())
        }
        ui.onNode(hasText(label(R.string.settings_back)) and hasAnyAncestor(isDialog())).performClick()
        tag("profile-back").performTouchInput { click() }
        editor.assertTextEquals(draft)
        val after = vm.state.value
        assertEquals(prompt, after.assistants.single { it.id == id }.systemPrompt)
        assertEquals(other, after.assistants.single { it.id == other.id })
        assertEquals(current, after.current)
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun profileSharesTheHeaderPortraitAndHasBothEntrancePaths() {
        val store = MessageStyleStore.shared(ui.activity)
        val previous = store.style.value
        val clock = ui.mainClock
        val name = "南极的日落"
        val work = createWorkspace("Oxidane")
        ui.runOnIdle { vm.newConversation() }
        val reply = ui.seedStoppedReply(vm, "用两行诗写南极的日落吧。", "Oxidane", search = "禁用", imageTool = "禁用")
        ui.runOnIdle {
            check(vm.editMessage(reply, "夕阳搁在冰山的肩上，\n一只企鹅把晚霞踩成一串脚印。"))
            val assistant = vm.state.value.assistants.single()
            check(vm.updateAssistant(assistant.id, "北辰", "", "", null))
            vm.rename(vm.state.value.current.id, name)
            val model = ProviderModel("profile", "6.3 Astra")
            vm.providers.save(Provider("preview", Mode.Chat, "OpenAI", ChatProtocol.ResponsesWebSocket.label,
                "https://example.invalid/v1", listOf(model)), "", null)
            vm.providers.configure(Mode.Chat, RemoteModel("preview", "profile"), emptyMap())
            profileInsets(true)
            store.update { it.copy(blueGlassHeader = true) }
            vm.setDraft("再给我讲讲极夜吧。")
        }
        val id = vm.state.value.current.id
        bindWorkspace(id, work.id)
        waitForEnvironment(work.name)
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("workspace-status", true).fetchSemanticsNodes().isNotEmpty() }
        val original = vm.state.value
        val anchor = bounds("header-assistant-avatar")
        profileCapture("chat")
        try {
            for (cover in listOf(true, false)) {
                val mode = if (cover) "cover" else "center"
                clock.autoAdvance = false
                tag(if (cover) "header-assistant-avatar" else "conversation-chip").performTouchInput { click() }
                var mid: Rect? = null
                for (i in 1..17) {
                    clock.advanceTimeByFrame()
                    ui.waitForIdle()
                    if (i == 5) mid = drawn("profile-portrait")
                    if (cover && i in 5..12) {
                        val photo = drawn("profile-portrait")
                        assertTrue("Shortcuts stay inside the moving cover at frame $i",
                            drawn("profile-action:Prompt").left >= photo.left - 1f &&
                                drawn("profile-action:Subagents").right <= photo.right + 1f)
                    }
                    if (System.getenv("OXIDANE_PROFILE_FRAMES") != null) profileCapture("$mode-" + i.toString().padStart(2, '0'))
                }
                clock.autoAdvance = true
                ui.waitForIdle()
                val end = drawn("profile-portrait")
                val dp = ui.density.density
                assertTrue("Follows the real avatar $anchor, $mid, $end", mid!!.center.x > anchor.center.x &&
                    mid.center.x < end.center.x && mid.width > 36 * dp && mid.width < end.width)
                assertEquals(200f * dp, end.center.x, 2f)
                assertEquals(if (cover) 400f else 96f, end.width / dp, .5f)
                val top = bounds("profile-hero")
                val actions = listOf("Prompt", "Memory", "Subagents").map { bounds("profile-action:$it") }
                assertEquals(if (cover) 474f else 330f, top.height / dp, 1f)
                if (cover) {
                    val frame = windowFrame()
                    for (x in listOf(20, 380)) {
                        val wash = frame.getPixel((x * dp).roundToInt(), top.center.y.roundToInt())
                        assertTrue("Cool grey behind the default mark", Color.blue(wash) - Color.red(wash) in 4..30)
                    }
                }
                assertEquals(14f, actions.first().left / dp, .5f)
                assertEquals(54f, actions.first().height / dp, .5f)
                assertEquals(12f, (top.bottom - actions.last().bottom) / dp, .5f)
                actions.zipWithNext().forEach { (a, b) -> assertEquals(7f, (b.left - a.right) / dp, .5f) }
                val idCard = bounds("thread-copy")
                assertEquals(18f, (idCard.top - actions.last().bottom) / dp, .5f)
                assertEquals(12f, idCard.left / dp, .5f)
                assertEquals(60f, idCard.height / dp, .5f)
                tag("profile-action:Controls").assertDoesNotExist()
                val sections = listOf("thread-copy", "profile-thread", "profile-environment",
                    "profile-connection", "profile-permissions").map { tag(it).getUnclippedBoundsInRoot() }
                val gaps = listOf(12f, 12f, 2f, 12f)
                sections.zipWithNext().forEachIndexed { i, (a, b) ->
                    assertEquals("Only environment and connection are paired", gaps[i], (b.top - a.bottom).value, .5f)
                }
                assertTrue(drawn("thread-created").bottom <= drawn("thread-active").top)
                assertTrue(drawn("thread-active").bottom < drawn("thread-context-bar").top)
                tag("context-segments").assert(hasAnyAncestor(hasTestTag("profile-thread")))
                tag("profile-thread-id").assertTextEquals(id).assertIsDisplayed()
                tag("thread-copy").assert(hasAnyDescendant(hasText("Thread ID")))
                for (key in listOf("Settings", "Files", "Terminal")) {
                    tag("profile-action:$key").assert(hasAnyAncestor(hasTestTag("profile-environment")))
                }
                tag("profile-title").assertTextEquals(name).assertIsDisplayed()
                tag("profile-manage-context").assert(hasAnyAncestor(hasTestTag("profile-thread")))
                tag("profile-environment").assert(hasAnyAncestor(hasTestTag("profile-scroll")))
                tag("profile-connection").assert(hasAnyAncestor(hasTestTag("profile-scroll")))
                tag("profile-action:Files").assertIsEnabled()
                tag("profile-action:Terminal").assertIsEnabled()
                tag("profile-agent-context").assertDoesNotExist()
                tag("panel-action:InteractionContext").assertDoesNotExist()
                tag("panel-action:PersistentMemory").assertDoesNotExist()
                tag("chat-tools-section:shell").assert(hasAnyAncestor(hasTestTag("profile-permissions")))
                profileCapture(mode)
                if (!cover && System.getenv("OXIDANE_PROFILE_FRAMES") != null) captureProfilePull()
                clock.autoAdvance = false
                if (cover) tag("profile-back").performTouchInput { click() } else back()
                for (i in 1..17) {
                    clock.advanceTimeByFrame()
                    ui.waitForIdle()
                    if (i == 5) {
                        val returning = drawn("profile-portrait")
                        if (cover) assertEquals("The cover fades in place", end, returning)
                        else {
                            assertTrue(returning.center.x in anchor.center.x..end.center.x)
                            assertTrue(returning.width > 36 * dp && returning.width < end.width)
                        }
                    }
                    if (System.getenv("OXIDANE_PROFILE_FRAMES") != null) {
                        profileCapture("$mode-return-" + i.toString().padStart(2, '0'))
                    }
                }
                clock.autoAdvance = true
                tag("thread-profile").assertDoesNotExist()
                assertEquals(anchor, bounds("header-assistant-avatar"))
                assertEquals(original, vm.state.value)
            }
            if (System.getenv("OXIDANE_PROFILE_FRAMES") != null) {
                tag("conversation-chip").performTouchInput { click() }
                ui.waitForIdle()
                tag("profile-portrait").assertIsDisplayed()
                captureProfilePull(stopMidway = true)
                clock.autoAdvance = false
                back()
                repeat(17) { index ->
                    clock.advanceTimeByFrame()
                    ui.waitForIdle()
                    profileCapture("scroll-return-" + (index + 1).toString().padStart(2, '0'))
                }
                clock.autoAdvance = true
                tag("thread-profile").assertDoesNotExist()
                assertEquals(original, vm.state.value)
            }
            chooseHeaderFinish(glass = false)
            tag("status-environment").performTouchInput { click() }
            ui.waitForIdle()
            assertFalse(MessageStyleStore(ui.activity).style.value.blueGlassHeader)
            profileCapture("solid")
            tag("chat-tools-page").assertDoesNotExist()
            tag("panel-action:InteractionContext").assertDoesNotExist()
            tag("chat-tools-section:shell").performScrollTo().assertIsDisplayed()
            ui.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                ui.onAllNodesWithText(ui.activity.getString(R.string.panel_loading)).fetchSemanticsNodes().isEmpty()
            }
            profileCapture("controls")
            tag("profile-controls-back").assertDoesNotExist()
            tag("thread-profile").assertIsDisplayed()
            back()
            tag("thread-profile").assertDoesNotExist()
            profileCapture("solid-chat")
            tag("header-assistant-avatar").performTouchInput { click() }
            tag("profile-thread").assertIsDisplayed()
            profileCapture("solid-cover")
            back()
            chooseHeaderFinish(glass = true)
            tag("status-network").performTouchInput { click() }
            assertEquals(0f, drawn("profile-scroll").top, 1f)
            tag("profile-connection").performScrollTo().assertIsDisplayed()
            assertTrue(drawn("profile-connection").top > drawn("profile-environment").bottom)
            assertTrue(drawn("profile-connection").bottom <= bounds("thread-profile").bottom + 1f)
            ui.onNode(hasText("WebSocket") and hasAnyAncestor(hasTestTag("profile-connection")), true).assertIsDisplayed()
            assertTrue(ui.runOnIdle { MessageStyleStore(ui.activity).style.value.blueGlassHeader })
            profileCapture("connection")
            tag("chat-tools-group:agent-tools").performScrollTo().assertIsDisplayed()
            profileCapture("inline")
            tag("panel-switch:Time").performScrollTo().assertIsDisplayed()
            profileCapture("inline-tools")
            back()
            tag("status-environment").performTouchInput { click() }
            assertTrue(drawn("profile-environment").top > drawn("profile-thread").bottom)
            assertTrue(drawn("profile-connection").top > drawn("profile-environment").bottom)
            assertEquals(0f, drawn("profile-scroll").top, 1f)
            tag("profile-bind").performScrollTo().assertIsDisplayed()
            tag("profile-bind").performTouchInput { click() }
            ui.onNode(hasText("Oxidane") and hasAnyAncestor(isDialog())).assertIsDisplayed()
            ui.onNodeWithText(ui.activity.getString(R.string.panel_clear_binding)).performClick()
            ui.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                val chat = vm.state.value.current
                chat.id == id && chat.environmentId == null
            }
            tag("profile-action:Files").assertIsNotEnabled()
            tag("profile-action:Terminal").assertIsNotEnabled()
            tag("profile-action:Settings").assertIsEnabled()
            back()
            tag("thread-profile").assertDoesNotExist()
            assertEquals(original.draft, vm.state.value.draft)
            assertEquals(original.current.messages, vm.state.value.current.messages)
        } finally {
            clock.autoAdvance = true
            ui.runOnIdle { store.update { previous } }
        }
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h544dp-night-xhdpi")
    fun profileKeepsTheDraftAndItsSelectionAndScrollsInAShortWindow() {
        val longName = "Northern lights over the Antarctic coast at sunset"
        ui.runOnIdle {
            val assistant = vm.state.value.assistants.single()
            check(vm.updateAssistant(assistant.id, "Echo", "✨", "", null))
            vm.rename(vm.state.value.current.id, longName)
        }
        editor.performClick().performTextInputSelection(selection)
        keyboard(228, 24)
        editor.assertIsFocused()
        val saved = vm.state.value
        val before = shows
        tag("header-assistant-avatar").performTouchInput { click() }
        keyboard(0, 24)
        tag("profile-title").assertTextEquals(longName)
        tag("profile-action:Files").assertIsEnabled()
        profileCapture("narrow")
        tag("thread-copy").performScrollTo().assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        tag("profile-thread-id").assertTextEquals(saved.current.id)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val text = layouts.single()
        assertEquals(saved.current.id.length, text.getLineEnd(text.lineCount - 1, visibleEnd = true))
        assertFalse(text.hasVisualOverflow)
        pulses.clear()
        tag("thread-copy").performTouchInput { click() }
        haptics.expect(HapticFeedbackType.Confirm)
        val clipboard = ui.activity.getSystemService(android.content.ClipboardManager::class.java)
        assertEquals(saved.current.id, clipboard.primaryClip!!.getItemAt(0).text.toString())
        tag("thread-active").performScrollTo().assertIsDisplayed()
        tag("profile-back").performTouchInput { click() }
        tag("thread-profile").assertDoesNotExist()
        keyboard(228, 24)
        editor.assertIsFocused().assertTextEquals(draft)
        assertEquals(before + 1, shows)
        assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        assertEquals(saved, vm.state.value)
        keyboard(0, 24)
        editor.assertIsNotFocused()
        // Dismissing the IME explicitly may collapse the selection before any profile tap.
        val parkedSelection = editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange]
        tag("conversation-chip").performTouchInput { click() }
        tag("thread-profile").assertIsDisplayed()
        back()
        tag("thread-profile").assertDoesNotExist()
        editor.assertIsNotFocused()
        assertEquals(before + 1, shows)
        assertEquals(parkedSelection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        for ((link, card) in listOf("status-environment" to "profile-environment", "status-network" to "profile-connection")) {
            tag(link).performTouchInput { click() }
            assertEquals(0f, drawn("profile-scroll").top, 1f)
            tag(card).performScrollTo().assertIsDisplayed()
            assertTrue(drawn(card).bottom <= bounds("thread-profile").bottom + 1f)
            assertTrue(drawn(card).top > drawn("profile-thread").bottom)
            back()
            tag("thread-profile").assertDoesNotExist()
            editor.assertIsNotFocused().assertTextEquals(draft)
            assertEquals(parkedSelection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        }
        assertEquals(before + 1, shows)
        for (link in listOf("status-environment", "status-network")) {
            editor.performClick().performTextInputSelection(selection)
            keyboard(228, 24)
            editor.assertIsFocused()
            tag(link).performTouchInput { click() }
            keyboard(0, 24)
            tag("thread-profile").assertIsDisplayed()
            back()
            keyboard(228, 24)
            editor.assertIsFocused().assertTextEquals(draft)
            assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        }
    }

    @Test @Config(qualifiers = "ar-rEG-ldrtl-w393dp-h851dp-night-xhdpi")
    fun profileCentersFromTheMirroredHeaderAndPreservesTheLightPalette() {
        val store = MessageStyleStore.shared(ui.activity)
        val original = store.style.value
        val clock = ui.mainClock
        try {
            ui.runOnIdle { store.update { it.copy(tone = MessageTone.Light, blueGlassHeader = true) } }
            val start = bounds("header-assistant-avatar")
            assertTrue(start.center.x > bounds("header-identity").center.x)
            tag("conversation-chip").performTouchInput { click() }
            assertEquals(196.5f * ui.density.density, drawn("profile-portrait").center.x, 1f)
            assertTrue(bounds("profile-back").center.x > bounds("profile-more").center.x)
            assertTrue(bounds("profile-action:Prompt").left > bounds("profile-action:Subagents").right)
            assertTrue(bounds("profile-action:Settings").left > bounds("profile-action:Terminal").right)
            back()
            tag("thread-profile").assertDoesNotExist()
            chooseHeaderFinish(glass = false)
            tag("conversation-chip").performTouchInput { click() }
            assertEquals(96f, drawn("profile-portrait").width / ui.density.density, .5f)
            assertEquals(MessageTone.Light, store.style.value.tone)
            assertFalse(store.style.value.blueGlassHeader)
            clock.autoAdvance = false
            back()
            // Flush Android layout after each Compose frame during the mirrored return.
            repeat(5) {
                clock.advanceTimeByFrame()
                ui.waitForIdle()
            }
            val flying = drawn("profile-portrait")
            assertTrue("Return flies back into the mirrored chip",
                flying.center.x > 196.5f * ui.density.density && flying.center.x < start.center.x)
            assertTrue(flying.width < 96f * ui.density.density)
            clock.autoAdvance = true
            tag("thread-profile").assertDoesNotExist()
            assertEquals(start, bounds("header-assistant-avatar"))
            editor.assertTextEquals(draft)
        } finally {
            clock.autoAdvance = true
            ui.runOnIdle { store.update { original } }
        }
    }

    @Test @Config(qualifiers = "en-rUS-w393dp-h851dp-night-xxhdpi")
    fun profileAndQuickPanelOperateOnTheSamePermissionsAndRespectDenial() {
        // Returning from a destination reloads the catalog. Tap only once it has
        // confirmed the binding again, as a user would with the enabled icon.
        fun openBoundAction(action: String) {
            val key = "profile-action:$action"
            ui.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                ui.onAllNodes(hasTestTag(key) and isEnabled(), true).fetchSemanticsNodes().isNotEmpty()
            }
            tag(key).assertIsDisplayed().assertIsEnabled().performTouchInput { click() }
        }
        val workspace = createWorkspace("Ice")
        val threadId = vm.state.value.current.id
        bindWorkspace(threadId, workspace.id)
        tag("conversation-chip").performTouchInput { click() }
        tag("profile-action:Settings").performTouchInput { click() }
        ui.onNode(hasText(ui.activity.getString(R.string.settings_environments)) and hasAnyAncestor(isDialog()))
            .assertIsDisplayed()
        ui.runOnUiThread { requireNotNull(ShadowDialog.getLatestDialog()).onBackPressed() }
        openBoundAction("Files")
        tag("panel-directory-path").assertTextEquals("/workspace").assertIsDisplayed()
        ui.runOnUiThread { requireNotNull(ShadowDialog.getLatestDialog()).onBackPressed() }
        openBoundAction("Terminal")
        ui.onNodeWithText(ui.activity.getString(R.string.panel_terminal_unavailable)).assertIsDisplayed()
        ui.runOnUiThread { requireNotNull(ShadowDialog.getLatestDialog()).onBackPressed() }
        tag("profile-action:Controls").assertDoesNotExist()
        val time = ui.onNodeWithTag("panel-switch:Time")
        time.performScrollTo().assertIsOff().performTouchInput { click() }.assertIsOn()
        tag("thread-profile").assertIsDisplayed()
        back()
        tag("thread-profile").assertDoesNotExist()
        tag("header-more").performTouchInput { longClick() }
        time.performScrollTo().assertIsOn().performClick().assertIsOff()
        back()
        ui.runOnIdle { vm.setPanelActionsDenied(threadId, true) }
        tag("header-assistant-avatar").performTouchInput { click() }
        tag("profile-action:Files").assertIsNotEnabled()
        ui.onNodeWithText(ui.activity.getString(R.string.panel_restore_actions)).performScrollTo().assertIsDisplayed()
        tag("thread-profile").assertIsDisplayed()
        back()
        tag("thread-profile").assertDoesNotExist()
        assertTrue(vm.state.value.current.panelActionsDenied)
        assertEquals(workspace.id, vm.state.value.current.environmentId)
        editor.assertTextEquals(draft)
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun profileBlocksTheOldSendTargetDuringTravelAndAnInterruptedOpenCanReopen() {
        val before = vm.state.value
        val send = bounds("chat-composer-send").center
        val drawer = bounds("header-drawer-capsule").center
        val closedSheet = drawn("drawer-sheet")
        assertTrue(closedSheet.right <= 0f)
        val clock = ui.mainClock
        try {
            clock.autoAdvance = false
            tag("header-assistant-avatar").performTouchInput { click() }
            clock.advanceTimeBy(64)
            ui.onRoot().performTouchInput { click(send) }
            back()
            clock.autoAdvance = true
            tag("thread-profile").assertDoesNotExist()
            val title = bounds("conversation-chip")
            val plate = bounds("header-identity")
            // Padding at the right edge still belongs to the capsule.
            ui.onRoot().performTouchInput { click(Offset(plate.right - 5 * ui.density.density, title.center.y)) }
            tag("thread-profile").assertIsDisplayed()
            clock.autoAdvance = false
            back()
            clock.advanceTimeBy(80)
            ui.onRoot().performTouchInput { click(drawer) }
            clock.autoAdvance = true
            tag("thread-profile").assertDoesNotExist()
            // ModalNavigationDrawer keeps its closed sheet attached off-screen.
            assertEquals(closedSheet, drawn("drawer-sheet"))
            tag("drawer-sheet").assertIsNotDisplayed()
            assertEquals(before, vm.state.value)
            ui.onRoot().performTouchInput { click(drawer) }
            tag("drawer-sheet").assertIsDisplayed()
            back()
        } finally {
            clock.autoAdvance = true
        }
    }

    // Binding resumes on Main after database IO. Let Robolectric drain that queue while we wait.
    private fun bindWorkspace(threadId: String, environmentId: String) {
        val binding = ui.runOnIdle {
            vm.viewModelScope.launch { vm.bindEnvironment(threadId, environmentId) }
        }
        ui.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            val chat = vm.state.value.current
            binding.isCompleted && chat.id == threadId && chat.environmentId == environmentId
        }
        assertFalse(binding.isCancelled)
    }

    private fun createWorkspace(name: String) = runBlocking {
        val store = vm.environments
        // A simulated install can outlive a configuration. Use its one allowed container.
        if (store.catalog().containers.isEmpty()) store.saveContainer(null, "Test", null)
        store.createEnvironment(store.catalog().containers.single().id, name)
        store.catalog().environments.single { it.name == name }
    }

    private fun selectWorkspace(choiceLabel: String, expectedName: String = choiceLabel) {
        tag("status-environment").performSemanticsAction(SemanticsActions.OnLongClick)
        tag("panel-action:Environment").performClick()
        val choice = hasText(choiceLabel) and hasClickAction() and hasAnyAncestor(isDialog())
        ui.waitUntil(5_000) { ui.onAllNodes(choice).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(choice).performClick()
        waitForEnvironment(expectedName)
    }

    private fun waitForEnvironment(name: String) {
        val title = ui.activity.getString(R.string.panel_work)
        val strip = hasTestTag("status-environment") and hasContentDescription("$title, $name")
        ui.waitUntil(5_000) { ui.onAllNodes(strip, true).fetchSemanticsNodes().isNotEmpty() }
        checkHeaderStatus()
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h660dp-night-xhdpi")
    fun longWorkspacesStayOnOneLineInBothModesBeforeTheFirstSend() {
        val name = "Development workspace with a very long descriptive name"
        createWorkspace(name)
        ui.runOnIdle { vm.newConversation() }
        val size = checkHeaderStatus().size
        ui.runOnIdle { vm.setDraft("Test") }
        selectWorkspace(name)
        val bound = checkHeaderStatus()
        assertEquals("Binding preserves the status baseline", size.height, bound.height, 1f)
        assertTrue("A long environment can use the remaining room", bound.width >= size.width - 1f)
        capture("workspace-narrow")
        back()
        ui.runOnIdle { vm.setDraft("") }
        for (mode in listOf(Mode.Chat, Mode.Image, Mode.Chat)) {
            if (mode != vm.state.value.current.mode) {
                tag("header-actions-capsule").performTouchInput { click() }
                val option = if (mode == Mode.Image) R.string.header_image_mode else R.string.drawer_chat
                ui.onNode(hasText(ui.activity.getString(option)) and hasAnyAncestor(isPopup())).performClick()
                ui.runOnIdle { assertEquals(mode, vm.state.value.current.mode) }
            }
            waitForEnvironment(name)
            val strip = checkHeaderStatus()
            assertEquals("Mode and title changes must not move the status line", bound, strip)
            assertEquals(126 * ui.density.density, strip.width, 1f)
            assertTrue(bounds("header-drawer-capsule").right < bounds("header-identity").left)
            assertTrue(bounds("header-identity").right < bounds("header-actions-capsule").left)
            val layouts = mutableListOf<TextLayoutResult>()
            ui.onNode(hasText(name) and hasAnyAncestor(hasTestTag("header-status")), true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertEquals(1, layouts.single().lineCount)
            assertTrue(layouts.single().isLineEllipsized(0))
            val frame = windowFrame()
            assertGlassEditor(frame, shell.roundToIntRect(), mode.name)
            tag("header-assistant-avatar").assertIsDisplayed()
            assertEquals(shell.center.x, bounds("header-identity").center.x, 1f)
            assertTrue(bounds("workspace-label").right < bounds("connection-label").left)
            checkSendColors(false)
            capture("web-narrow-$mode")
            if (mode == Mode.Image) {
                tag("status-environment").performTouchInput { longClick() }
                tag("panel-action:Environment").assertIsDisplayed()
                ui.onNodeWithText(ui.activity.getString(R.string.panel_http_secrets), true).performScrollTo().assertIsDisplayed()
                back()
                assertEquals(strip, checkHeaderStatus())
                assertEquals(mode, vm.state.value.current.mode)
            }
        }
        // Clear through the same menu, including for a draft that has never been sent.
        ui.runOnIdle { vm.setDraft("Test") }
        val unbound = ui.activity.getString(R.string.panel_unbound)
        selectWorkspace(ui.activity.getString(R.string.panel_clear_binding), unbound)
        back()
        editor.assertTextEquals("Test")
        editor.performTextClearance()
        waitForEnvironment(unbound)
        assertNull(vm.state.value.current.environmentId)
    }

    @Test @Config(qualifiers = "zh-rCN-w393dp-h851dp-night-xxhdpi")
    fun environmentFollowsTheActiveThreadAndEveryComposerPage() {
        val label = "Oxidane"
        val environment = createWorkspace(label)
        val previous = vm.state.value.current.id
        val original = vm.state.value.let { state -> state.assistants.first { it.id == state.current.assistantId } }
        try {
            ui.runOnIdle { check(vm.renameAssistant(original.id, "Oxidane")) }
            verifyWorkspacePages(label, environment.id, previous)
        } finally {
            ui.runOnIdle { check(vm.renameAssistant(original.id, original.name)) }
        }
    }

    private fun verifyWorkspacePages(label: String, environmentId: String, previous: String) {
        ui.runOnIdle { vm.newConversation() }
        val replyId = ui.seedStoppedReply(vm, "今天从哪里开始？", "Oxidane", search = "禁用", imageTool = "禁用")
        ui.runOnIdle {
            check(vm.editMessage(replyId, "先把想法写下来。等落笔了，再一起慢慢打磨。"))
            vm.rename(vm.state.value.current.id, "设计笔记")
            vm.setDraft("")
        }
        fun expectLabel(value: String) {
            waitForEnvironment(value)
            tag("workspace-label").assertTextEquals(value)
            assertTrue(bounds("header-identity").contains(bounds("workspace-label").center))
        }
        fun hideKeyboard() {
            keyboard(0)
            ui.waitForIdle()
            if (editor.fetchSemanticsNode().config[SemanticsProperties.Focused]) back()
        }
        val local = ui.activity.getString(R.string.project_files_only)
        expectLabel(local)
        tag("workspace-status").assertDoesNotExist()
        val folded = checkHeaderStatus()
        checkSendColors(false)
        tag("chat-composer-attach").performTouchInput { click() }
        tag("chat-attachments-page").assertIsDisplayed()
        expectLabel(local)
        back()
        editor.performClick()
        keyboard(260)
        editor.assertIsFocused()
        checkSendColors(false)
        assertEquals("Header stays fixed during IME expansion", folded, checkHeaderStatus())
        val message = "试试这个配色吧。"
        editor.performTextInput(message)
        checkSendColors(true)
        hideKeyboard()
        selectWorkspace(label)
        expectLabel(label)
        val error = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,
            ui.activity.getString(R.string.workspace_error))
        // This installation has an environment binding but no packaged runtime.
        ui.waitUntil(5_000) { ui.onAllNodes(error, true).fetchSemanticsNodes().isNotEmpty() }
        tag("status-environment").assert(error)
        val dot = bounds("workspace-status").center
        assertEquals(0xFFFF7474.toInt(), windowFrame().getPixel(dot.x.roundToInt(), dot.y.roundToInt()))
        capture("workspace-bound")
        val page = bounds("workspace-page")
        assertEquals("Expanded workspace uses the M3 surface around the options",
            0xFF333840.toInt(), windowFrame().getPixel((page.left + 3 * ui.density.density).roundToInt(),
                page.center.y.roundToInt()))
        val terminal = bounds("panel-action:Terminal").center
        ui.onRoot().performTouchInput {
            down(terminal)
            advanceEventTime(240)
            moveTo(terminal - Offset(0f, 96 * ui.density.density), 140)
            advanceEventTime(200)
            up()
        }
        ui.onNode(isDialog()).assertDoesNotExist()
        tag("workspace-page").assertDoesNotExist()
        editor.assertTextEquals(message)
        checkSendColors(true)
        expectLabel(label)
        capture("web-draft")
        tag("chat-composer-attach").performClick()
        tag("chat-attachments-page").assertIsDisplayed()
        expectLabel(label)
        capture("web-attachments")
        back()
        for (page in listOf("tools", "model")) {
            openPanel(page)
            tag("chat-$page-grip").assertIsDisplayed()
            checkEnvironmentHidden()
            capture("web-$page")
            // The old strip area belongs to the backdrop while the panel is open.
            tapOutside(Offset(shell.center.x, shell.top - 16 * ui.density.density))
            tag("chat-$page-grip").assertDoesNotExist()
            tag("workspace-page").assertDoesNotExist()
            expectLabel(label)
            tag("status-environment").performTouchInput { longClick() }
            tag("panel-action:Environment").assertIsDisplayed()
            ui.onNodeWithText(ui.activity.getString(R.string.panel_http_secrets), true).performScrollTo().assertIsDisplayed()
            capture("workspace-after-$page")
            back()
            tag("workspace-page").assertDoesNotExist()
            editor.assertTextEquals(message)
        }
        editor.performTextClearance()
        hideKeyboard()
        expectLabel(label)
        checkSendColors(false)
        capture("web-folded")
        editor.performClick()
        keyboard(260)
        editor.assertIsFocused()
        expectLabel(label)
        checkSendColors(false)
        capture("web-expanded")
        hideKeyboard()
        runBlocking { vm.environments.renameEnvironment(environmentId, "Workshop") }
        expectLabel("Workshop")
        ui.runOnIdle { vm.openConversation(previous) }
        expectLabel(local)
        tag("workspace-status").assertDoesNotExist()
        editor.assertTextEquals(draft)
    }

    @Test fun chatComposerKeepsFlatSolidAndGlassEdgesAtXhdpi() = checkChatFinish("xhdpi")

    @Test @Config(qualifiers = "en-rUS-w393dp-h851dp-night-mdpi")
    fun chatComposerKeepsFlatSolidAndGlassEdgesAtMdpi() = checkChatFinish("mdpi")

    private fun checkChatFinish(density: String) = ui.withChatFinish(blue = true) {
        val hint = ui.activity.getString(R.string.chat_message_hint, vm.state.value.composerAssistantName)
        val styles = MessageStyleStore.shared(ui.activity)
        fun assertFlatFace(frame: Bitmap, bounds: Rect) {
            val x = bounds.center.x.roundToInt()
            val inset = (5 * ui.density.density).roundToInt()
            assertEquals("$density a blank backdrop must not paint a height gradient",
                frame.getPixel(x, bounds.top.roundToInt() + inset),
                frame.getPixel(x, bounds.bottom.roundToInt() - inset))
        }
        fun checkDock(name: String, empty: Boolean): Rect {
            val bounds = shell
            checkHeaderStatus()
            ui.runOnIdle { styles.update { it.copy(blueGlassHeader = false) } }
            assertEquals(bounds, shell)
            val solid = windowFrame()
            assertEquals("$density $name clear above editor", Color.BLACK,
                solid.getPixel(bounds.center.x.roundToInt(), bounds.top.roundToInt() - 6))
            // Inspect the entire former stroke and feather at both densities. The M3E
            // surface meets the canvas directly, with the same tone all the way in.
            val box = bounds.roundToIntRect()
            for (dy in 0..4) assertEquals("$density $name solid editor depth $dy", expressiveBacking,
                solid.getPixel(box.center.x, box.top + dy))
            assertEquals("$density $name solid editor face", expressiveBacking, backingPixel(bounds, solid))
            ui.runOnIdle { styles.update { it.copy(blueGlassHeader = true) } }
            assertEquals(bounds, shell)
            val frame = windowFrame()
            assertGlassEditor(frame, bounds.roundToIntRect(), "$density $name")
            if (name == "folded") {
                assertFlatFace(frame, bounds)
                assertFlatChatEdges(frame, box, "$density folded editor", density = ui.density.density)
                for (id in listOf("header-drawer-capsule", "header-actions-capsule")) {
                    val capsule = tag(id).fetchSemanticsNode().boundsInWindow.roundToIntRect()
                    val face = frame.getPixel(capsule.left + 3, capsule.center.y)
                    assertHeaderGlassTint(face, "$density $id")
                    assertFlatChatEdges(frame, capsule, "$density $id", density = ui.density.density)
                }
            }
            if (empty) {
                val label = ui.onNodeWithText(hint, useUnmergedTree = true).assertIsDisplayed()
                assertEquals("$name placeholder ink", 0xFFAFAFAF.toInt(), textColor(label))
                val text = label.fetchSemanticsNode().boundsInRoot
                if (name == "folded") assertEquals("Horizontal prompt centre", bounds.center.x, text.center.x, ui.density.density)
                else assertEquals("Expanded prompt starts at the text inset", bounds.left + 15f * ui.density.density, text.left, 1f)
            } else {
                ui.onNodeWithText(hint, useUnmergedTree = true).assertDoesNotExist()
                assertEquals("Typed draft ink", 0xFFEDEDED.toInt(), textColor(editor.assertTextEquals(draft)))
            }
            capture("composer-$density-$name", frame, "HYDRION_COMPOSER_OUTLINE_FRAMES")
            return bounds
        }

        ui.runOnIdle { vm.setDraft("") }
        val folded = checkDock("folded", empty = true)
        editor.performClick()
        keyboard(260)
        val raised = checkDock("ime", empty = true)
        editor.performTextReplacement(draft)
        keyboard(0)
        val parked = checkDock("parked-draft", empty = false)
        assertTrue("The IME widens the dock", raised.width > parked.width)
        assertTrue("Parking a draft keeps its toolbar", parked.height > folded.height)

        val original = styles.style.value
        try {
            ui.runOnIdle { styles.update { it.copy(tone = MessageTone.Light) } }
            val current = shell
            val frame = windowFrame()
            val x = current.center.x.roundToInt()
            val y = current.top.roundToInt()
            val face = frame.getPixel(x, y + (5 * ui.density.density).roundToInt())
            assertTrue("$density light glass follows the M3 container",
                ColorUtils.calculateContrast(face, lightMessageBacking) < 1.12 && Color.blue(face) > Color.red(face))
            assertFlatChatEdges(frame, current.roundToIntRect(), "$density light editor",
                light = true, density = ui.density.density)
            assertFlatFace(frame, current)
            checkSendColors(enabled = true, light = true)
            editor.performTextReplacement("")
            checkSendColors(enabled = false, light = true)
            assertEquals("Light chat uses onSurfaceVariant for the placeholder", 0xFF444E5F.toInt(),
                textColor(ui.onNodeWithText(hint, useUnmergedTree = true).assertIsDisplayed()))
        } finally { ui.runOnIdle { styles.update { original } } }
    }

    @Test fun toolsAndModelsSharePaintedCornersAndClearTheNavigationBar() {
        val dp = ui.density.density
        val navDp = 24
        val cornerInsets = mutableListOf<List<Float>>()
        for (panel in listOf("model", "tools")) {
            editor.performClick().performTextInputSelection(selection)
            keyboard(260, navDp)
            ui.waitForIdle()
            val invoking = shell
            assertGlassEditor(windowFrame(), invoking.roundToIntRect(), "Before $panel")
            if (panel == "model") {
                tag("chat-model-trigger").performClick()
                tag("chat-model-select").performClick()
            } else tag("header-more").performSemanticsAction(SemanticsActions.OnLongClick)
            keyboard(0, navDp)
            ui.mainClock.advanceTimeBy(400)
            ui.waitForIdle()

            val box = shell
            val frame = windowFrame()
            val gap = (frame.height - box.bottom) / dp - navDp
            assertEquals("$panel gap above the visible navigation bar", 8f, gap, .5f)
            val panelFill = expressiveBacking
            assertEquals("$panel keeps its own fill", panelFill, backingPixel(box, frame))
            if (panel == "model") {
                val hint = ui.onNodeWithText(ui.activity.getString(R.string.chat_panel_model_search_hint), useUnmergedTree = true)
                assertEquals("Model search uses the editor hint", editorHint, textColor(hint.assertIsDisplayed()))
            }
            val bottom = box.bottom.roundToInt() - 1
            val centerX = box.center.x.roundToInt()
            for (dy in 0..4) assertEquals("$panel fill reaches the edge", panelFill, frame.getPixel(centerX, bottom - dy))
            // Sample the painted edge with the same geometry for both tool surfaces.
            val depth = (3f * dp).roundToInt()
            val corners = listOf(box.top.roundToInt() + depth, bottom - depth).flatMap { y ->
                listOf(false, true).map { right ->
                    fun pixel(dx: Int): Int {
                        val x = if (right) box.right.roundToInt() - 1 - dx else box.left.roundToInt() + dx
                        return frame.getPixel(x, y)
                    }
                    (1 until (24f * dp).roundToInt()).first { dx ->
                        pixel(dx) == panelFill && pixel(dx + 1) == panelFill
                    } / dp
                }
            }
            for (inset in corners) assertEquals("$panel painted corner", 12.4f, inset, 1.5f)
            cornerInsets += corners
            println("$panel navigation gap=$gap dp, corner stroke insets=$corners dp")
            if (panel == "tools") {
                val list = tag("chat-tools-page")
                val range = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
                assertTrue(range.maxValue() > 0f)
                tag("panel-action:Browser").performScrollTo()
                list.performTouchInput { swipeUp() }
                assertEquals(range.maxValue(), range.value(), 1f)
                val viewport = bounds("chat-tools-page")
                val last = tag("panel-action:Browser")
                val hit = last.fetchSemanticsNode().boundsInRoot
                val full = last.getUnclippedBoundsInRoot()
                assertEquals("The entire final touch target is visible", (full.bottom - full.top).value * dp, hit.height, 1f)
                assertEquals("The list keeps its bottom padding below the touch target", 16f * dp, viewport.bottom - hit.bottom, 1f)
                tag("panel-action:Permissions").assertDoesNotExist()
            }
            checkEnvironmentHidden()
            back()
            keyboard(260, navDp)
            editor.assertTextEquals(draft).assertIsFocused()
            if (panel == "tools") {
                tag("status-environment").performSemanticsAction(SemanticsActions.OnLongClick)
                tag("panel-action:Environment").performTouchInput { click() }
                ui.onNode(hasText(ui.activity.getString(R.string.panel_choose)) and hasAnyAncestor(isDialog())).assertIsDisplayed()
                val dialogWindow = ui.runOnUiThread { requireNotNull(ShadowDialog.getLatestDialog()?.window) }
                val dialog = windowFrame(dialogWindow)
                assertEquals("Captured the dialog surface", 255, Color.alpha(dialog.getPixel(dialog.width / 2, dialog.height / 2)))
                assertFalse("Workspace chooser has no control panel outline",
                    (0 until dialog.width).any { dialog.getPixel(it, dialog.height / 2) == controlRim } ||
                        (0 until dialog.height).any { dialog.getPixel(dialog.width / 2, it) == controlRim })
                ui.onNode(hasText(ui.activity.getString(android.R.string.ok)) and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
                back()
                tag("workspace-page").assertDoesNotExist()
                editor.assertTextEquals(draft)
            }
        }
        for ((model, tools) in cornerInsets[0].zip(cornerInsets[1])) assertEquals("Same painted corners", model, tools, 1f / dp)
    }

    @Test fun toolsSameFrameSlowReleaseRestoresBodyAndDrag() = checkSameFrameToolsRelease(3f * ui.density.density) { up() }

    @Test fun toolsSameFrameCancelRestoresBodyAndDrag() = checkSameFrameToolsRelease(75f * ui.density.density) { cancel(0) }

    @Test fun toolsSameFrameSecondPointerRestoresBodyAndDrag() = checkSameFrameToolsRelease(75f * ui.density.density) {
        down(1, center)
        up(1)
        up(0)
    }

    @Test fun toolsSameFrameHalfHeightStillReopens() = checkSameFrameToolsRelease(null) { up() }

    private fun checkSameFrameToolsRelease(depthPx: Float?, finish: TouchInjectionScope.() -> Unit) {
        val parked = shell
        openPanel("tools")
        val open = shell
        val root = chatRoot
        val dp = ui.density.density
        val edge = Offset(open.left + open.width * .26f, open.top)
        val depth = depthPx ?: open.height * .5f
        val clock = ui.mainClock
        clock.autoAdvance = false
        try {
            // Cross touch slop above the panel. Contact and termination must then be
            // delivered together, with no Compose frame observing the held state.
            root.performTouchInput {
                down(edge - Offset(0f, 54f * dp))
                moveTo(edge - Offset(0f, 2f * dp), 160)
            }
            val before = clock.currentTime
            root.performTouchInput {
                moveTo(edge + Offset(0f, depth), 0)
                finish()
            }
            assertEquals("No intervening frame", before, clock.currentTime)
            clock.advanceTimeByFrame()
            ui.waitForIdle()
            assertEquals("The gesture actually moved the rim", edge.y + depth, shell.top, 1f)
            repeat(25) { clock.advanceTimeByFrame(); ui.waitForIdle() }
            assertEquals("The panel must finish reopening after same-frame release", open, shell)
        } finally { clock.autoAdvance = true }
        checkEnvironmentHidden()
        tag("chat-tools-page").assertIsDisplayed()
        val toggle = tag("panel-switch:Time").performScrollTo().assertIsOff()
        toggle.performTouchInput { click() }
        toggle.assertIsOn()
        // The same panel must accept a fresh drag without closing and reopening it first.
        root.performTouchInput {
            down(edge - Offset(0f, 54f * dp))
            moveTo(edge + Offset(0f, open.height * .5f + 1f), 800)
            up()
        }
        tag("chat-tools-page").assertDoesNotExist()
        assertEquals(parked, shell)
        checkHeaderStatus()
        editor.assertTextEquals(draft)
    }

    @Test fun toolsSameFrameShortFlingStillCloses() {
        val parked = shell
        openPanel("tools")
        val open = shell
        val dp = ui.density.density
        val root = chatRoot
        val clock = ui.mainClock
        clock.autoAdvance = false
        try {
            root.performTouchInput {
                down(Offset(open.center.x, open.top - 47f * dp))
                for (i in 1..5) moveTo(Offset(open.center.x, open.top + (i * 10 - 47) * dp), 8)
                up()
            }
            clock.advanceTimeByFrame()
            ui.waitForIdle()
            assertEquals("The last sample penetrated only 3 dp", open.top + 3 * dp, shell.top, 1f)
            repeat(25) { clock.advanceTimeByFrame(); ui.waitForIdle() }
            assertEquals(parked, shell)
            tag("chat-tools-page").assertDoesNotExist()
        } finally { clock.autoAdvance = true }
        checkHeaderStatus()
        editor.assertTextEquals(draft)
    }

    @Test fun toolsEdgeTracksOnlyContactAndUsesTheSameHalfHeightThreshold() {
        val parked = shell
        val before = vm.state.value.draft
        openPanel("tools")
        val open = shell
        val dp = ui.density.density
        val root = chatRoot
        val x = open.left + open.width * .23f
        fun at(depth: Float) = Offset(x, open.top + depth)
        assertTrue("Off the handle", x < bounds("chat-tools-handle").left)
        fun move(depth: Float) {
            root.performTouchInput { moveTo(at(depth), 96) }
            ui.waitForIdle()
            assertEquals("Rim follows from contact", open.top + depth.coerceAtLeast(0f), shell.top, 2f)
            checkEnvironmentHidden()
        }
        fun release() = root.performTouchInput { advanceEventTime(220); up() }
        for (extra in listOf(0f, 1f)) {
            root.performTouchInput { down(at(-64f * dp)) }
            move(-4f * dp)
            move(0f)
            move(2f * dp)
            move(open.height * .59f)
            move(open.height * .19f)
            move(open.height * .5f + extra)
            release()
            if (extra == 0f) assertEquals("Half opens, even after crossing and reversing", open, shell)
        }
        tag("chat-tools-grip").assertDoesNotExist()
        assertEquals(parked, shell)
        checkHeaderStatus()
        assertEquals(before, vm.state.value.draft)
        editor.assertIsNotFocused().assertTextEquals(draft)
    }

    @Test fun toolsEdgeRespectsApproachDirectionCancellationAndFling() {
        val dp = ui.density.density
        val root = chatRoot
        openPanel("tools")
        val open = shell
        fun at(y: Float, x: Float = open.center.x) = Offset(x, open.top + y * dp)
        fun assertOpen() {
            assertEquals(open, shell)
            tag("chat-tools-page").assertIsDisplayed()
            checkEnvironmentHidden()
        }
        // A stroke is not a backdrop tap, even when it misses the rim.
        root.performTouchInput { swipe(at(-72f), at(-4f), 160) }
        assertOpen()
        root.performTouchInput {
            down(at(-72f))
            moveTo(at(-70f, open.center.x - 60 * dp))
            moveTo(at(120f))
            up()
        }
        assertOpen()
        root.performTouchInput { swipe(at(-60f, 3 * dp), at(100f, 3 * dp), 100) }
        assertOpen()
        for (anotherFinger in listOf(false, true)) {
            root.performTouchInput {
                down(at(-50f))
                moveTo(at(0f), 70)
                moveTo(at(0f) + Offset(0f, open.height * .56f), 160)
            }
            assertEquals(open.top + open.height * .56f, shell.top, 2f)
            root.performTouchInput {
                if (anotherFinger) {
                    down(1, at(-24f))
                    up(1)
                    up(0)
                } else cancel()
            }
            assertOpen()
        }
        root.performTouchInput {
            down(at(-40f))
            for (i in -3..5) moveTo(at(i * 10f), 8)
            up()
        }
        tag("chat-tools-page").assertDoesNotExist()
        checkHeaderStatus()
        editor.assertTextEquals(draft)
        openPanel("tools")
        root.performTouchInput { click(at(-12f)) }
        tag("chat-tools-page").assertDoesNotExist()
        checkHeaderStatus()
    }

    @Test fun toolsEdgeDismissalRestoresTheKeyboardAndSelectionAfterAReversal() {
        editor.performClick().performTextInputSelection(selection)
        keyboard(260, 24)
        val strip = checkHeaderStatus()
        val editorBox = shell
        val clock = ui.mainClock
        val root = chatRoot
        clock.autoAdvance = false
        try {
            fun frame() { clock.advanceTimeByFrame(); ui.waitForIdle() }
            openPanel("tools")
            frame()
            for (height in listOf(210, 160, 80, 40, 0)) { keyboard(height); frame() }
            repeat(24) { frame() }
            val open = shell
            val requests = shows
            val start = Offset(open.center.x, open.top - 48f * ui.density.density)
            root.performTouchInput { down(start) }
            for (fraction in listOf(.52f, .12f, .55f)) {
                val contact = Offset(start.x, open.top + fraction * open.height)
                root.performTouchInput { moveTo(contact, 96) }
                frame()
                assertEquals("Rim follows the touch with the keyboard parked", contact.y, shell.top, 2f)
                assertEquals("No IME request during the drag", requests, shows)
                checkEnvironmentHidden()
            }
            root.performTouchInput { advanceEventTime(240); up() }
            var inset = 0
            repeat(40) {
                if (shows > requests && inset < 260) {
                    inset = (inset + 26).coerceAtMost(260)
                    keyboard(inset)
                }
                frame()
            }
            assertTrue("Restored the draft keyboard", shows > requests)
            assertEquals(260, inset)
        } finally { clock.autoAdvance = true }
        tag("chat-tools-page").assertDoesNotExist()
        assertEquals(strip, checkHeaderStatus())
        assertEquals(editorBox, shell)
        editor.assertIsFocused().assertTextEquals(draft)
        assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h720dp-night-xxhdpi")
    fun statusTargetsStayInTheHeaderAndLeaveSettingsClearOnANarrowScreen() {
        val dp = ui.density.density
        ui.runOnIdle { vm.setDraft("") }
        val compact = checkHeaderStatus()
        tag("workspace-grip").assertDoesNotExist()
        editor.performClick()
        keyboard(260)
        val full = checkHeaderStatus()
        assertEquals(compact, full)
        assertEquals(full.width, bounds("status-environment").width + bounds("status-network").width, 1f)
        keyboard(0)
        if (editor.fetchSemanticsNode().config[SemanticsProperties.Focused]) back()
        assertEquals(compact.width, checkHeaderStatus().width, 1f)
        tag("status-environment").performTouchInput { longClick() }
        tag("workspace-page").assertIsDisplayed()
        val settings = bounds("panel-action:Settings")
        assertEquals(30 * dp, settings.width, 1f)
        assertTrue(settings.top >= bounds("status-back").bottom)
        chatRoot.performTouchInput { click(settings.topLeft + Offset(dp, dp)) }
        ui.onNode(isDialog()).assertIsDisplayed()
        tag("workspace-page").assertIsDisplayed()
        ui.runOnUiThread { requireNotNull(ShadowDialog.getLatestDialog()).onBackPressed() }
        tag("status-back").performTouchInput { click() }
        tag("workspace-page").assertDoesNotExist()
        tag("chat-composer-attach").performClick()
        checkHeaderStatus()
        tag("status-network").assertIsDisplayed()
        assertEquals(40f * dp, drawn("chat-attachments-grip").width, 1f)
    }

    // Exercise real root touches during a running close. The 120 dp page moves 360 px
    // on this fixture, leaving about 17 dp after four animation ticks and 60 dp at half.
    private inner class StatusRegrab(private val page: String, imeOpen: Boolean = false) {
        private val root = chatRoot
        private val clock = ui.mainClock
        private val dp = ui.density.density
        private val editorBefore = shell
        private val editorOpen = if (imeOpen) editorBefore else
            editorBefore.copy(left = 16 * dp, right = 2 * editorBefore.center.x - 16 * dp)
        private val closed = 0f
        val revealed get() = ui.onAllNodesWithTag("workspace-page", true).fetchSemanticsNodes()
            .singleOrNull()?.boundsInRoot?.height ?: closed
        val open: Float

        init {
            tag("status-$page").performTouchInput { longClick() }
            checkHeaderStatus()
            open = revealed
            assertEquals(120f * dp, open - closed, 1f)
            assertEquals((if (imeOpen) 12f else 35f) * dp, editorBefore.left, 1f)
            assertEquals(editorOpen, shell)
        }

        fun frame(count: Int = 1) = repeat(count) { clock.advanceTimeByFrame(); ui.waitForIdle() }

        fun move(downDp: Float) {
            touch { moveBy(Offset(0f, downDp * dp), 16) }
        }

        fun touch(action: TouchInjectionScope.() -> Unit) { root.performTouchInput(action); frame() }

        private fun shot(name: String) = capture("regrab-$name", directory = "REGRAB_PREVIEW_DIR")

        private fun contact(body: Boolean, second: Boolean = false): Offset {
            val strip = bounds("status-heading")
            val content = bounds("workspace-page")
            val point = Offset(strip.center.x + if (second) 24 * dp else 0f,
                if (body) strip.bottom + 18 * dp else strip.center.y)
            assertEquals("Strip hit at $point", !body, strip.contains(point))
            assertEquals("Content hit at $point", body, content.contains(point))
            return point
        }

        fun secondFinger(downDp: Float, fromBody: Boolean, toBody: Boolean, beforeUp: StatusRegrab.() -> Unit = {}) {
            interrupt(body = fromBody, keepOpen = false) {
                move(downDp)
                assertEquals(open, revealed, 1f)
                val second = contact(toBody, second = true)
                // Release the new finger before the original one. No intermediate frame is required.
                touch { down(1, second); advanceEventTime(32); up(1) }
                beforeUp()
            }
            // A cancelled gesture must leave both the next tap and a normal close usable.
            tag("status-$page").performTouchInput { longClick() }
            assertEquals(open, revealed, 1f)
            tag("status-back").performTouchInput { click() }
            tag("workspace-page").assertDoesNotExist()
        }

        fun interrupt(early: Boolean = true, keepOpen: Boolean = true, cancel: Boolean = false,
            body: Boolean = false, trace: Boolean = false, pause: Long = 240, drag: StatusRegrab.(Float) -> Unit) {
            clock.autoAdvance = false
            try {
                if (trace) shot("01-open")
                tag("status-back").performTouchInput { click() }
                val target = open - if (early) 51f else 180f
                var count = 0
                while (revealed > target + 1f && count++ < 20) frame()
                val at = revealed
                assertEquals("Take over a closing panel", target, at, 1f)
                val point = contact(body)
                root.performTouchInput { down(point) }
                if (trace) shot("02-contact")
                drag(at)
                val held = revealed
                if (trace) shot("03-held")
                root.performTouchInput {
                    if (pause > 0) advanceEventTime(pause)
                    if (cancel) cancel(0) else up()
                }
                frame(24)
                if (trace) shot("04-released")
                println("regrab $page open=$open down=$at held=$held cancel=$cancel final=$revealed")
                assertEquals("Settle after re-grab at $at, held at $held", if (keepOpen) open else closed, revealed, 1f)
            } finally { clock.autoAdvance = true }
            if (keepOpen) {
                tag(if (page == "network") "connection-page" else "panel-action:Environment").assertIsDisplayed()
                tag("status-back").assertIsEnabled()
            } else tag("workspace-page").assertDoesNotExist()
            assertEquals(if (keepOpen) editorOpen else editorBefore, shell)
            editor.assertTextEquals(draft)
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabEarlyCloseReachingFullTravelStaysOpenTwice() {
        val panel = StatusRegrab("network")
        repeat(2) {
            panel.interrupt(trace = it == 0) {
                move(100f)
                assertEquals(open, revealed, 1f)
            }
        }
        tag("status-back").performTouchInput { click() }
        tag("workspace-page").assertDoesNotExist()
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabMidCloseStillOpens() = StatusRegrab("network").interrupt(early = false) {
        move(100f)
        assertEquals(open, revealed, 1f)
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabHoldsBeforeSlopThenFollowsBothDirections() = StatusRegrab("network").interrupt { at ->
        frame(3)
        move(2f)
        assertEquals("Down pins the visible edge before slop", at, revealed, 1f)
        move(100f)
        assertEquals(open, revealed, 1f)
        move(-12f)
        assertEquals("Reversing from the clamped edge is immediate", open - 36f, revealed, 1f)
        move(14f)
        assertEquals(open, revealed, 1f)
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabShortPullNotAtFullTravelContinuesClosing() =
        StatusRegrab("network").interrupt(early = false, keepOpen = false) { at ->
            frame()
            move(24f)
            assertEquals("A downward pull cannot lose ground to the close", at + 72f, revealed, 1f)
        }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabShortPullDoesNotMoveTheWrongWay() = StatusRegrab("network").interrupt(keepOpen = false) { at ->
        frame()
        move(12f)
        assertEquals("Below touch slop the panel must stay pinned", at, revealed, 1f)
        move(14f / 3f)
        assertEquals("One pixel short of full travel", open - 1f, revealed, 0f)
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabReversingAwayFromFullTravelDoesNotLatchIt() =
        StatusRegrab("network").interrupt(keepOpen = false) {
            move(100f)
            assertEquals(open, revealed, 1f)
            move(-12f)
            assertEquals(open - 36f, revealed, 1f)
        }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabPartialTravelStillAcceptsAShortFling() {
        val panel = StatusRegrab("network")
        panel.interrupt(early = false, pause = 0) { at ->
            touch { repeat(3) { moveBy(Offset(0f, 24f), 8) } }
            assertTrue(revealed in (at + 1f)..(open - 1f))
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabPartialTravelStillRequiresTheNormalThreshold() {
        val panel = StatusRegrab("network")
        panel.interrupt(early = false) { move(42f) }
        panel.interrupt(early = false, keepOpen = false) { move(41f) }
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabTapAloneResumesTheOriginalClose() = StatusRegrab("network").interrupt(keepOpen = false) { frame() }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabCancelEvenAtFullTravelResumesTheOriginalClose() =
        StatusRegrab("network").interrupt(keepOpen = false, cancel = true) {
            move(100f)
            assertEquals(open, revealed, 1f)
        }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabSecondPointerInterruptsThePull() = StatusRegrab("network").interrupt(keepOpen = false) {
        move(100f)
        val second = bounds("status-heading").center
        touch { down(1, second); up(1) }
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabPairNetworkStripToStrip18() =
        StatusRegrab("network").secondFinger(18f, fromBody = false, toBody = false)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabPairNetworkStripToStrip70() =
        StatusRegrab("network").secondFinger(70f, fromBody = false, toBody = false)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabPairNetworkStripToBody18() =
        StatusRegrab("network").secondFinger(18f, fromBody = false, toBody = true)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabPairNetworkStripToBody70() =
        StatusRegrab("network").secondFinger(70f, fromBody = false, toBody = true)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabPairNetworkBodyToStrip18() =
        StatusRegrab("network").secondFinger(18f, fromBody = true, toBody = false)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabPairNetworkBodyToStrip70() =
        StatusRegrab("network").secondFinger(70f, fromBody = true, toBody = false)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabPairNetworkBodyToBody18() =
        StatusRegrab("network").secondFinger(18f, fromBody = true, toBody = true)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabPairNetworkBodyToBody70() =
        StatusRegrab("network").secondFinger(70f, fromBody = true, toBody = true)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabPairEnvironmentStripToStrip18() =
        StatusRegrab("environment").secondFinger(18f, fromBody = false, toBody = false)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabPairEnvironmentStripToStrip70() =
        StatusRegrab("environment").secondFinger(70f, fromBody = false, toBody = false)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabPairEnvironmentStripToBody18() =
        StatusRegrab("environment").secondFinger(18f, fromBody = false, toBody = true)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabPairEnvironmentStripToBody70() =
        StatusRegrab("environment").secondFinger(70f, fromBody = false, toBody = true)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabPairEnvironmentBodyToStrip18() =
        StatusRegrab("environment").secondFinger(18f, fromBody = true, toBody = false)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabPairEnvironmentBodyToStrip70() =
        StatusRegrab("environment").secondFinger(70f, fromBody = true, toBody = false)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabPairEnvironmentBodyToBody18() =
        StatusRegrab("environment").secondFinger(18f, fromBody = true, toBody = true)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabPairEnvironmentBodyToBody70() =
        StatusRegrab("environment").secondFinger(70f, fromBody = true, toBody = true)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabPairLatePrimaryMotionKeepsTheEditorAndOutsideClick() {
        editor.performClick().performTextInputSelection(selection)
        keyboard(260)
        checkHeaderStatus()
        StatusRegrab("network", imeOpen = true).secondFinger(18f, fromBody = true, toBody = false) {
            frame(24)
            assertEquals("Cancellation settles without waiting for the first up", 0f, revealed, 1f)
            move(70f)
            assertEquals("The original finger no longer owns the panel", 0f, revealed, 1f)
        }
        editor.assertIsFocused().assertTextEquals(draft)
        assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        tag("status-network").performTouchInput { longClick() }
        tag("chat-model-trigger").performTouchInput { click() }
        tag("connection-page").assertDoesNotExist()
        tag("chat-model-card").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "zh-rCN-w360dp-h560dp-night-xxhdpi")
    fun statusContentScrollAndPagingStayIndependentInAShortWindow() {
        editor.performClick().performTextInputSelection(selection)
        keyboard(285)
        tag("status-environment").performTouchInput { longClick() }
        val rows = tag("chat-tools-section:workspace")
        val range = rows.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue(ui.runOnIdle { range.maxValue() } > 0f)
        val strip = bounds("status-heading")
        rows.performTouchInput { swipeUp() }
        assertTrue(ui.runOnIdle { range.value() } > 0f)
        assertEquals(strip, bounds("status-heading"))
        tag("workspace-page").performTouchInput { swipeLeft() }
        tag("connection-page").assertIsDisplayed()
        tag("status-back").performTouchInput { click() }
        editor.assertIsFocused().assertTextEquals(draft)
        assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun regrabEnvironmentFromItsBodyAlsoKeepsTheEndpoint() =
        StatusRegrab("environment").interrupt(body = true) {
            move(100f)
            assertEquals(open, revealed, 1f)
        }

    @Composable
    private fun DarkSample(glass: Boolean = true, content: @Composable () -> Unit) {
        CompositionLocalProvider(LocalMessageStyle provides MessageStyle(tone = MessageTone.Dark, blueGlassHeader = glass)) {
            androidx.compose.material3.MaterialTheme(
                colorScheme = io.hydrion.hub.ui.conversationColors(MessageTone.Dark), content = content)
        }
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xhdpi")
    fun glassOutlineMatchesOnAllSidesAndFadesAsThePanelOpens() {
        val tone = mutableStateOf(MessageTone.Dark)
        val progress = mutableFloatStateOf(0f)
        ui.runOnIdle {
            ui.activity.setContent {
                val colors = io.hydrion.hub.ui.conversationColors(tone.value)
                CompositionLocalProvider(LocalMessageStyle provides MessageStyle(tone = tone.value, blueGlassHeader = true)) {
                    androidx.compose.material3.MaterialTheme(colorScheme = colors) {
                        val glass = checkNotNull(rememberChatBackdrop())
                        Box(Modifier.size(340.dp, 180.dp)) {
                            androidx.compose.foundation.Canvas(Modifier.matchParentSize().then(glass.source)) {
                                drawRect(colors.background)
                            }
                            HeaderSurface(Modifier.size(300.dp, 52.dp).align(Alignment.TopCenter).offset(y = 20.dp)
                                .testTag("outline-title").then(glass.bounds), glass, identity = true) {}
                            MorphingComposerSurface(Modifier.width(300.dp).align(Alignment.BottomCenter).offset(y = (-20).dp),
                                Modifier, 0.dp, androidx.compose.foundation.shape.RoundedCornerShape(20.dp),
                                glass, progress.floatValue, 0f, false, false, {}) { Box(Modifier.size(52.dp)) }
                        }
                    }
                }
            }
        }
        for (current in MessageTone.entries) {
            val dark = current == MessageTone.Dark
            val outline = if (dark) darkGlassOutline else lightGlassOutline
            val fill = if (dark) expressiveBacking else lightMessageBacking
            val outside = if (dark) Color.BLACK else 0xFFF6F7F9.toInt()
            for (amount in listOf(0f, .25f, .5f, .75f, 1f, .5f, 0f)) {
                ui.runOnIdle {
                    tone.value = current
                    progress.floatValue = amount
                }
                ui.waitForIdle()
                val frame = windowFrame()
                fun checkEdges(area: Rect, cover: Float, name: String) {
                    val b = area.roundToIntRect()
                    val x = b.center.x
                    val y = b.center.y
                    val face = frame.getPixel(x, y)
                    fun samples(i: Int) = listOf(frame.getPixel(x, b.top + i), frame.getPixel(x, b.bottom - 1 - i),
                        frame.getPixel(b.left + i, y), frame.getPixel(b.right - 1 - i, y))
                    val label = "$current $name at panel progress $amount"
                    val edges = samples(0)
                    assertEquals("$label uniform stroke", 1, edges.distinct().size)
                    val expected = ColorUtils.compositeColors(ColorUtils.setAlphaComponent(fill, (255 * cover).roundToInt()), outline)
                    if (cover == 0f || cover == 1f) {
                        assertEquals("$label endpoint", expected, edges.first())
                    } else {
                        // A fractional cover can round each premultiplied channel by one.
                        for (shift in listOf(16, 8, 0)) {
                            assertEquals("$label fading stroke", ((expected ushr shift) and 255).toFloat(),
                                ((edges.first() ushr shift) and 255).toFloat(), 1f)
                        }
                    }
                    // At 2× the 0.5dp line is exactly one pixel. Inspect both sides of it.
                    for (i in 1..(9 * ui.density.density).roundToInt()) {
                        assertTrue("$label outer halo at $i", samples(-i).all { it == outside })
                        assertTrue("$label inner highlight at $i", samples(i).all { it == face })
                    }
                    if (cover == 1f) assertEquals("$label solid face", fill, face)
                }
                checkEdges(bounds("outline-title"), 0f, "title")
                checkEdges(shell, amount, "editor")
            }
        }
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun darkChatGlassSharesTheTonalContainerAndSoftensTextSizedBands() {
        ui.runOnIdle {
            ui.activity.setContent {
                DarkSample {
                    val glass = checkNotNull(rememberChatBackdrop())
                    Box(Modifier.size(320.dp, 224.dp)) {
                        androidx.compose.foundation.Canvas(Modifier.matchParentSize().then(glass.source)) {
                            drawRect(ComposeColor.Black)
                            // 12 dp stems are wide enough to survive the previous fine-line blur.
                            for (x in 88 until 232 step 24) {
                                drawRect(ComposeColor.White, Offset(x.dp.toPx(), 0f), Size(12.dp.toPx(), size.height))
                            }
                            drawRect(ComposeColor.White, Offset(240.dp.toPx(), 0f), Size(80.dp.toPx(), size.height))
                        }
                        HeaderSurface(Modifier.size(320.dp, 46.dp).offset(y = 20.dp)
                            .testTag("glass-header").then(glass.bounds), glass, identity = true) {}
                        MorphingComposerSurface(Modifier.align(Alignment.BottomCenter).offset(y = (-20).dp),
                            Modifier, 0.dp, androidx.compose.foundation.shape.CircleShape,
                            glass, 0f, 0f, false, false, {}) { Box(Modifier.size(52.dp)) }
                    }
                }
            }
        }
        ui.waitForIdle()
        val frame = windowFrame()
        capture("chat-glass-bands", frame)
        val samples = listOf(bounds("glass-header"), shell).map { area ->
            fun pixel(x: Int) = frame.getPixel((area.left + x * ui.density.density).roundToInt(), area.center.y.roundToInt())
            val black = pixel(40)
            val white = pixel(280)
            // The unpainted 40dp column is clear of rounded corners, bars and text.
            // Check every row, including the 0.5dp stroke rounded up to 2px at 3×.
            val x = (area.left + 40 * ui.density.density).roundToInt()
            val box = area.roundToIntRect()
            val margin = (9 * ui.density.density).roundToInt()
            val stroke = ceil(.5f * ui.density.density).toInt()
            for (y in box.top - margin until box.bottom + margin) {
                val depth = minOf(y - box.top, box.bottom - 1 - y)
                val expected = when {
                    depth < 0 -> Color.BLACK
                    depth < stroke -> darkGlassOutline
                    else -> black
                }
                assertEquals("Flat glass at $box row $y", expected, frame.getPixel(x, y))
            }
            val bars = (112..208).map { Color.red(pixel(it)) }
            println("Chat glass ${black.toUInt().toString(16)}..${white.toUInt().toString(16)}, 12dp bands ${bars.min()}..${bars.max()}")
            Triple(black, white, bars.max() - bars.min())
        }
        for ((black, white, range) in samples) {
            for (extract in listOf<(Int) -> Int>(Color::red, Color::green, Color::blue)) {
                assertEquals("M3 surfaceContainerHigh over black", extract(expressiveBacking).toFloat(),
                    extract(black).toFloat(), 1f)
            }
            assertTrue("Broad light still shows through", Color.red(white) - Color.red(black) in 47..55)
            assertTrue("Text-sized bands diffuse", range <= 16)
        }
        assertEquals("Header and editor share the same finish", samples.first().first, samples.last().first)
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun glassPassesBubbleAndPhotoColorsButSoftensFineStrokes() {
        ui.runOnIdle {
            ui.activity.setContent {
                DarkSample {
                    val glass = checkNotNull(rememberChatBackdrop())
                    Box(Modifier.size(320.dp, 224.dp)) {
                        androidx.compose.foundation.Canvas(Modifier.matchParentSize().then(glass.source)) {
                            drawRect(ComposeColor.Black)
                            val width = 40.dp.toPx()
                            listOf(0xFF303030, 0xFFEB5466, 0xFF2FC8E7, 0xFF808080, 0xFFFFFFFF).forEachIndexed { i, rgb ->
                                drawRect(ComposeColor(rgb), Offset(width * (i + 1), 0f), Size(width, size.height))
                            }
                            for (x in 240 until 280 step 4) {
                                drawRect(ComposeColor.White, Offset(x.dp.toPx(), 0f), Size(2.dp.toPx(), size.height))
                            }
                        }
                        HeaderSurface(Modifier.size(320.dp, 46.dp).offset(y = 20.dp)
                            .testTag("material-sample").then(glass.bounds), glass, identity = true) {}
                        MorphingComposerSurface(Modifier.align(Alignment.BottomCenter).offset(y = (-20).dp),
                            Modifier, 0.dp, androidx.compose.foundation.shape.CircleShape,
                            glass, 0f, 0f, false, false, {}) { Box(Modifier.size(52.dp)) }
                    }
                }
            }
        }
        ui.waitForIdle()
        val frame = windowFrame()
        val editor = shell
        for (area in listOf(bounds("material-sample"), editor)) {
            fun pixel(x: Int) = frame.getPixel((area.left + x * ui.density.density).roundToInt(), area.center.y.roundToInt())
            val base = pixel(20)
            val black = Color.red(base)
            if (area == editor) assertComposerGlassTint(base, "Composer over black")
            else assertHeaderGlassTint(base, "Title over black")
            val bubble = Color.red(pixel(60))
            val warm = pixel(100)
            val cool = pixel(140)
            val gray = Color.red(pixel(180))
            val white = pixel(220)
            val strokes = (252..268).map { Color.red(pixel(it)) }
            println("Glass ramp $black $bubble $gray ${Color.red(white)}, warm ${warm.toUInt().toString(16)}, " +
                "cool ${cool.toUInt().toString(16)}, strokes ${strokes.min()}..${strokes.max()}")
            assertTrue("Dark bubble remains visible", bubble - black >= 15)
            val bias = Color.blue(base) - Color.red(base)
            assertTrue("Warm sample relative to the neutral face", Color.red(warm) - Color.blue(warm) + bias >= 56)
            assertTrue("Cool sample relative to the neutral face", Color.blue(cool) - Color.red(cool) - bias >= 44)
            assertTrue("Highlights roll off", gray - black > Color.red(white) - gray)
            assertTrue("Foreground contrast", ColorUtils.calculateContrast(0xFFEDEDED.toInt(), white) >= 4.5)
            assertTrue("Fine strokes are diffuse", strokes.max() - strokes.min() <= 4)
        }
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun glassBlursTheMovingPageAndTheOpaqueFallbacksDoNotLeakText() {
        val reverse = mutableStateOf(false)
        val blue = mutableStateOf(true)
        val sample = mutableStateOf(true)
        ui.runOnIdle {
            ui.activity.setContent {
                DarkSample(blue.value) {
                    val glass = if (sample.value) rememberChatBackdrop() else null
                    Box(Modifier.size(300.dp, 180.dp), contentAlignment = Alignment.Center) {
                        androidx.compose.foundation.Canvas(Modifier.matchParentSize().then(glass?.source ?: Modifier)) {
                            drawRect(if (reverse.value) ComposeColor.White else ComposeColor.Black)
                            drawRect(if (reverse.value) ComposeColor.Black else ComposeColor.White,
                                topLeft = Offset(size.width / 2f, 0f))
                        }
                        HeaderSurface(Modifier.size(260.dp, 46.dp).testTag("material-sample")
                            .then(glass?.bounds ?: Modifier), glass) {}
                    }
                }
            }
        }
        fun sampleRed(): List<Int> {
            ui.waitForIdle()
            val center = bounds("material-sample").center
            val bitmap = windowFrame()
            return listOf(-90, -1, 1, 90).map { dp ->
                Color.red(bitmap.getPixel((center.x + dp * ui.density.density).roundToInt(), center.y.roundToInt()))
            }
        }
        // A tint alone would leave a harsh discontinuity at the middle of the window.
        val normal = sampleRed()
        ui.runOnIdle { reverse.value = true }
        val reversed = sampleRed()
        println("Header black/white ramp $normal, reversed $reversed")
        assertGlassTransition(normal)
        assertGlassTransition(reversed.reversed())
        ui.runOnIdle { sample.value = false }
        assertEquals("Glass fallback", 1, sampleRed().distinct().size)
        ui.runOnIdle { blue.value = false; sample.value = true }
        assertEquals("Solid", 1, sampleRed().distinct().size)
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun composerBlursOnlyItsOwnBandWhileItRisesAndFalls() {
        val raised = mutableStateOf(false)
        val invert = mutableStateOf(false)
        val sample = mutableStateOf(true)
        val solid = mutableStateOf(0f)
        ui.runOnIdle {
            ui.activity.setContent {
                DarkSample {
                    val glass = if (sample.value) rememberChatBackdrop() else null
                    Box(Modifier.size(300.dp, 660.dp)) {
                        // Opposite black/white ramps under the raised and parked positions.
                        androidx.compose.foundation.Canvas(Modifier.matchParentSize().then(glass?.source ?: Modifier)) {
                            val a = if (invert.value) ComposeColor.White else ComposeColor.Black
                            val b = if (invert.value) ComposeColor.Black else ComposeColor.White
                            drawRect(a)
                            drawRect(b, topLeft = Offset(size.width / 2, 0f))
                            drawRect(b, topLeft = Offset(0f, size.height * .6f))
                            drawRect(a, topLeft = Offset(size.width / 2, size.height * .6f))
                        }
                        MorphingComposerSurface(Modifier.align(Alignment.BottomCenter)
                            .offset(y = if (raised.value) (-360).dp else (-20).dp),
                            Modifier, 0.dp, androidx.compose.foundation.shape.CircleShape,
                            glass, solid.value, 0f, false, false, {}) {
                            Box(Modifier.size(52.dp))
                        }
                    }
                }
            }
        }
        fun row(): List<Int> {
            ui.waitForIdle()
            val center = shell.center
            val frame = windowFrame()
            return listOf(-90, -1, 1, 90).map {
                Color.red(frame.getPixel((center.x + it * ui.density.density).roundToInt(), center.y.roundToInt()))
            }
        }
        val parked = row()
        ui.runOnIdle { raised.value = true }
        val lifted = row()
        ui.runOnIdle { invert.value = true }
        val scrolled = row()
        println("Composer red ramp parked=$parked raised=$lifted scrolled=$scrolled")
        ui.runOnIdle { invert.value = false; raised.value = false }
        assertEquals("Back at the same coordinates", parked, row())
        assertGlassTransition(parked.reversed())
        assertGlassTransition(lifted)
        assertGlassTransition(scrolled.reversed())
        ui.runOnIdle { solid.value = 1f }
        assertEquals(listOf(Color.red(expressiveBacking)), row().distinct())
        ui.runOnIdle { solid.value = 0f; sample.value = false }
        assertEquals("Solid fallback", 1, row().distinct().size)
    }

    private fun assertGlassTransition(pixels: List<Int>) {
        // Compare the change across the middle 2 dp to the whole black-to-white step.
        val range = pixels.last() - pixels.first()
        // The 40% backdrop contribution rolls off to 20% over white.
        assertTrue("Bounded light through the glass, $pixels", range in 47..55)
        assertTrue("The hard edge is blurred, $pixels", abs(pixels[1] - pixels[2]) < range / 4)
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-night-xhdpi")
    fun narrowHeaderPrioritizesTheConnectionStateOverProtocolAndLongNames() {
        val link = mutableStateOf(LinkState.Idle)
        val title = mutableStateOf("QA")
        ui.runOnIdle {
            ui.activity.setContent {
                // The 12dp outer margins leave just 122dp for both status targets.
                Box(Modifier.width(316.dp)) {
                    Header(mode = Mode.Chat, locked = true, title = title.value, pinned = false,
                        contextUsage = ContextUsage(null, null), contextWindow = remember { ContextWindowState() },
                        status = { room ->
                            HeaderStatus("Long workspace name", true,
                                ConnectionInfo("WebSocket", "Offline fixture", "Responses", link.value),
                                rememberWorkspacePanel("preview"), room) {}
                        },
                        onMode = {}, onDrawer = {}, onNew = {}, onRename = {}, onPin = {}, onFind = {}, onDelete = {})
                }
            }
        }
        val fixed = listOf("header-identity", "header-assistant-avatar", "conversation-chip", "header-status")
        val before = fixed.associateWith(::bounds)
        assertEquals(122f * ui.density.density, bounds("header-status").width, 1f)
        for (value in LinkState.entries) {
            ui.runOnIdle { link.value = value }
            assertEquals(before, fixed.associateWith(::bounds))
            tag("status-network").assert(hasStateDescription(ui.activity.getString(value.label)))
            val result = textLayout(tag("connection-label"))
            assertFalse("Show the whole status for $value", result.isLineEllipsized(0))
            assertTrue("The protocol belongs in details", "WebSocket" !in result.layoutInput.text.text)
            assertTrue(bounds("status-network").left >= bounds("status-environment").right)
        }
        ui.runOnIdle { title.value = "A title longer than the available space" }
        ui.onNodeWithTag("conversation-chip").assertTextContains(title.value)
        assertEquals(before, fixed.associateWith(::bounds))
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun headerFinishesKeepTheSameScrolledTranscriptAndStatusTargets() {
        val styles = MessageStyleStore.shared(ui.activity)
        val original = styles.style.value
        val preview = "OXIDANE_STATUS_PREVIEW_DIR"
        ui.runOnIdle {
            val assistant = vm.state.value.assistants.single()
            check(vm.updateAssistant(assistant.id, "北辰", "", "", null))
            vm.newConversation()
            val top = WindowInsetsCompat.Type.statusBars()
            val insets = WindowInsetsCompat.Builder(keyboardInsets(0, 24))
                .setInsets(top, Insets.of(0, 144, 0, 0)).setVisible(top, true).build()
            ViewCompat.dispatchApplyWindowInsets(host, insets)
        }
        fun reply(prompt: String, answer: String) {
            val id = ui.seedStoppedReply(vm, prompt, "Oxidane", search = "禁用", imageTool = "禁用")
            ui.runOnIdle { check(vm.editMessage(id, answer)) }
        }
        reply("给我一张从南极寄来的明信片。", "昨天傍晚，我把椅子搬到窗边，等太阳落下去。\n\n今天早上醒来，它还在那里。")
        reply("信封上写什么？", "写上收件人的名字，地址那一栏留给风。要是担心它迷路，就在信封背面画一座亮着灯的房子。")
        reply("想让它更像一封真的信。", "那就写件只有你们俩知道的小事。\n\n比如，站里最后一罐橘子今天开了。我把糖水倒进蓝杯子，才发现你当年磕掉的那一小块还在。")
        reply("帮我想个落款吧。", "写信的时候是傍晚，贴邮票的时候也是。\n\n想你的北辰")
        ui.runOnIdle {
            vm.rename(vm.state.value.current.id, "来自南极的明信片")
            vm.setDraft("")
        }
        createWorkspace("Oxidane")
        selectWorkspace("Oxidane")
        tag("status-back").performTouchInput { click() }
        val list = tag("message-timeline")
        list.performScrollToIndex(0)
        // Place the first question under the glass, with its reply clear of the controls.
        list.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, 64f * ui.density.density)) }
        val first = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        val offset = ui.runOnIdle { first.value() }
        assertTrue(offset > 0f)
        val areas = listOf("header-identity", "status-network", "status-environment", "composer-capsule")
        val positions = areas.associateWith(::bounds)
        try {
            for (blue in listOf(false, true)) {
                ui.runOnIdle { styles.update { it.copy(blueGlassHeader = blue) } }
                ui.waitForIdle()
                assertEquals(positions, areas.associateWith(::bounds))
                val dp = ui.density.density
                val gap = bounds("connection-icon").left - bounds("workspace-label").right
                assertEquals("Compact spacing before the connection icon", 4.5f * dp, gap, 1f)
                val environment = bounds("status-environment")
                val network = bounds("status-network")
                assertEquals("No gap between tap areas", environment.right, network.left, .1f)
                assertTrue(environment.width >= 44f * dp && network.width >= 44f * dp)
                assertEquals(offset, ui.runOnIdle { first.value() }, .01f)
                capture(if (blue) "scroll-blue" else "scroll-gray", directory = preview)
                tag("status-network").performTouchInput { longClick() }
                tag("connection-page").assertIsDisplayed()
                tag("status-environment").performTouchInput { longClick() }
                tag("panel-action:Environment").assertIsDisplayed()
                tag("status-back").performTouchInput { click() }
                assertEquals(offset, ui.runOnIdle { first.value() }, .01f)
            }
            val letter = "那就把这句写在明信片背面吧。"
            ui.runOnIdle { vm.setDraft(letter) }
            val draftBox = shell
            val parked = ui.runOnIdle { first.value() }
            for (blue in listOf(false, true)) {
                ui.runOnIdle { styles.update { it.copy(blueGlassHeader = blue) } }
                editor.assertTextEquals(letter)
                assertEquals(draftBox, shell)
                assertEquals(parked, ui.runOnIdle { first.value() }, .01f)
                capture(if (blue) "letter-blue" else "letter-gray", directory = preview)
            }
        } finally { ui.runOnIdle { styles.update { original } } }
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun statusPanelOpensEitherHalfAndPagesIndependentlyOfTheThread() {
        fun preview(name: String) = capture(name, directory = "OXIDANE_STATUS_PREVIEW_DIR")
        fun frame(ime: Int) = ui.runOnUiThread {
            val height = (ime * host.resources.displayMetrics.density).roundToInt()
            val top = WindowInsetsCompat.Type.statusBars()
            val insets = WindowInsetsCompat.Builder(keyboardInsets(height, 24))
                .setInsets(top, Insets.of(0, 144, 0, 0)).setVisible(top, true).build()
            ViewCompat.dispatchApplyWindowInsets(host, insets)
        }
        ui.runOnIdle {
            val assistant = vm.state.value.assistants.single()
            check(vm.updateAssistant(assistant.id, "北辰", "", "", null))
            vm.newConversation()
        }
        val id = ui.seedStoppedReply(vm, "为什么南极的日落这么长？", "Oxidane", search = "禁用", imageTool = "禁用")
        ui.runOnIdle {
            check(vm.editMessage(id, "在南极点，太阳每天几乎沿着地平线绕一圈。它的高度随季节缓慢变化，所以一次日落可以持续好几天。"))
            vm.rename(vm.state.value.current.id, "南极的日落")
            val model = ProviderModel("status", "6.2 Astra", listOf(Capability("effort", "Effort", listOf("Low", "High", "Max"))))
            vm.providers.save(Provider("status", Mode.Chat, "OpenAI", ChatProtocol.ResponsesWebSocket.label,
                "https://api.openai.com/v1", listOf(model)), "", null)
            vm.providers.configure(Mode.Chat, RemoteModel("status", "status"), mapOf("effort" to "High"))
            vm.setDraft("")
        }
        frame(0)
        createWorkspace("Oxidane")
        selectWorkspace("Oxidane")
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("workspace-status", true).fetchSemanticsNodes().isNotEmpty() }
        tag("status-back").performTouchInput { click() }
        tag("header-assistant-avatar").assertContentDescriptionEquals("北辰")
        ui.onNodeWithTag("conversation-chip").assertTextContains("南极的日落")
        val dock = checkHeaderStatus()
        val original = shell
        val dp = ui.density.density
        fun checkInset(margin: Float) {
            val root = ui.onRoot().fetchSemanticsNode().boundsInRoot
            assertEquals("Composer start", root.left + margin * dp, shell.left, 1f)
            assertEquals("Composer end", root.right - margin * dp, shell.right, 1f)
            if (margin == 12f) {
                assertEquals(shell.left, bounds("header-drawer-capsule").left, 1f)
                assertEquals(shell.right, bounds("header-actions-capsule").right, 1f)
            }
            checkHeaderStatus()
        }
        checkInset(34f)
        val avatar = bounds("header-assistant-avatar")
        val title = bounds("conversation-chip")
        val identity = bounds("header-identity")
        assertEquals(64 * dp, identity.left, 1f)
        assertEquals(identity.center.y, avatar.center.y, 1f)
        assertEquals(42f * dp, avatar.width, 1f)
        assertEquals(avatar.width, avatar.height, 1f)
        assertEquals(bounds("header-actions-capsule").center.y, avatar.center.y, 1f)
        assertTrue(avatar.right < title.left)
        assertEquals(title.left, dock.left, 1f)
        assertEquals(title.bottom, dock.top, 1f)
        tag("status-network").assert(hasContentDescription("网络连接, WebSocket")).assert(hasStateDescription("空闲"))
        tag("connection-label").assertTextEquals("空闲")
        val heading = textLayout(ui.onNode(hasText("南极的日落") and hasAnyAncestor(hasTestTag("conversation-chip")), true))
        assertEquals(15.sp, heading.layoutInput.style.fontSize)
        assertEquals(FontWeight.Medium, heading.layoutInput.style.fontWeight)
        for (id in listOf("workspace-label", "connection-label")) {
            val detail = textLayout(tag(id))
            assertEquals(11.5.sp, detail.layoutInput.style.fontSize)
            assertFalse(detail.isLineEllipsized(0))
        }
        // The white launcher mask shrinks, while taps still use the original 42dp circle.
        val launcher = windowFrame()
        val mask = (avatar.left.roundToInt() until avatar.right.roundToInt()).filter {
            launcher.getPixel(it, avatar.center.y.roundToInt()) == Color.WHITE
        }
        assertEquals(36f * dp, (mask.last() - mask.first() + 1).toFloat(), 2f)
        assertGlassEditor(launcher, shell.roundToIntRect(), "Folded")
        val originalFill = backingPixel(shell, launcher)
        assertEquals(12f, bounds("connection-icon").width / ui.density.density, .2f)
        val footer = bounds("thread-indicator")
        val hint = ui.onNodeWithText("问问北辰", useUnmergedTree = true)
        assertEquals(shell.center.x, hint.fetchSemanticsNode().boundsInRoot.center.x, 1f)
        // All three surfaces have independent hit areas.
        assertEquals(138f, bounds("header-actions-capsule").width, 1f)
        val leading = identity.left - bounds("header-drawer-capsule").right
        val trailing = bounds("header-actions-capsule").left - identity.right
        assertEquals(6f * dp, leading, 1f)
        assertTrue("Short titles release space at the end", trailing > leading)
        assertEquals("Status sets the minimum width", dock.width + 66f * dp, identity.width, 1f)
        assertEquals(46f * dp, identity.height, 1f)
        val styles = MessageStyleStore.shared(ui.activity)
        fun glass(enabled: Boolean) {
            ui.runOnIdle { styles.update { it.copy(blueGlassHeader = enabled) } }
            ui.waitForIdle()
            assertEquals(identity, bounds("header-identity"))
            assertEquals(original, shell)
        }
        // Sample unscaled rows of the same Android window, with no design-time mock data.
        val top = bounds("floating-header").roundToIntRect()
        val pad = (10 * dp).roundToInt()
        val region = android.graphics.Rect(top.left, top.top - pad, top.right, top.bottom + pad)
        val comparison = System.getenv("OXIDANE_STATUS_PREVIEW_DIR")?.let {
            println("Header preview hardware accelerated: " + ui.runOnIdle { host.isHardwareAccelerated })
            Bitmap.createBitmap(region.width(), region.height() * 2, Bitmap.Config.ARGB_8888)
        }
        fun snapshot(name: String, row: Int) {
            if (comparison == null) return
            val frame = windowFrame()
            capture(name, frame, "OXIDANE_STATUS_PREVIEW_DIR")
            val target = android.graphics.Rect(region).apply { offsetTo(0, height() * row) }
            Canvas(comparison).drawBitmap(frame, region, target, null)
        }
        glass(false)
        snapshot("01-gray", 0)
        val solid = windowFrame()
        assertEquals("Solid editor", expressiveBacking, backingPixel(shell, solid))
        assertEquals("Solid title", expressiveBacking, backingPixel(bounds("header-identity"), solid))
        for (id in listOf("header-drawer-capsule", "header-actions-capsule")) {
            assertEquals("Solid $id", expressiveBacking, backingPixel(bounds(id), solid))
        }
        glass(true)
        snapshot("01-chat", 1)
        val foldedFill = backingPixel(shell)
        assertEquals("Toggling the finish restores the editor", originalFill, foldedFill)
        comparison?.let {
            capture("header-comparison", it, "OXIDANE_STATUS_PREVIEW_DIR")
            it.recycle()
        }
        val glassPixel = backingPixel(bounds("header-actions-capsule"))
        assertHeaderGlassTint(glassPixel, "Header actions")

        tag("status-environment").performTouchInput { longClick() }
        tag("status-title").assertTextEquals("Oxidane")
        tag("connection-label").assertIsDisplayed()
        tag("workspace-grip").assertDoesNotExist()
        val first = checkHeaderStatus()
        val travel = bounds("workspace-page").height
        checkInset(16f)
        val widened = shell
        assertEquals(original.top, widened.top, 1f)
        assertEquals(original.bottom, widened.bottom, 1f)
        assertEquals("Opening environment leaves the editor fill untouched", foldedFill, backingPixel(shell))
        tag("composer-panel-dismiss").assertDoesNotExist()
        assertEquals(footer, bounds("thread-indicator"))
        preview("02-environment")
        tag("workspace-page").performTouchInput { swipeLeft() }
        tag("connection-page").assertIsDisplayed()
        tag("thread-timeline").assertDoesNotExist()
        tag("workspace-label").assertIsDisplayed()
        tag("status-title").assertTextEquals("WebSocket")
        assertEquals(first, checkHeaderStatus())
        assertEquals(widened, shell)
        for (value in listOf("空闲", "Responses", "OpenAI")) {
            ui.onNode(hasText(value) and hasAnyAncestor(hasTestTag("connection-page")), true).assertIsDisplayed()
        }
        assertEquals("Opening connection leaves the editor fill untouched", foldedFill, backingPixel(shell))
        preview("03-connection")
        tag("status-heading").performTouchInput { swipeRight() }
        tag("panel-action:Environment").assertIsDisplayed()
        tag("status-indicator").performTouchInput { click() }
        tag("connection-page").assertIsDisplayed()
        tag("status-back").performTouchInput { click() }
        assertEquals(dock, checkHeaderStatus())
        assertEquals(original, shell)
        tag("status-network").performTouchInput { longClick() }
        tag("connection-page").assertIsDisplayed()
        assertEquals(widened, shell)
        back()
        assertEquals(original, shell)
        // The header remains fixed while the page follows a downward pull.
        val contact = bounds("status-network").center
        chatRoot.performTouchInput {
            down(contact)
            advanceEventTime(640)
            moveBy(Offset(0f, 24f * dp), 80)
        }
        for (percent in listOf(25, 50, 75)) {
            val height = travel * percent / 100
            val delta = height - bounds("workspace-page").height
            chatRoot.performTouchInput { moveBy(Offset(0f, delta), 96) }
            assertEquals(height, bounds("workspace-page").height, 1f)
            assertEquals(dock, checkHeaderStatus())
            assertEquals(original.width + (widened.width - original.width) * percent / 100, shell.width, 2f)
            assertEquals(original.center, shell.center)
            assertEquals(original.height, shell.height, 1f)
            assertEquals(shell.center.x, hint.fetchSemanticsNode().boundsInRoot.center.x, 1f)
            assertEquals(footer, bounds("thread-indicator"))
            preview("network-pull-$percent")
        }
        chatRoot.performTouchInput { advanceEventTime(240); up() }
        tag("connection-page").assertIsDisplayed()
        assertEquals(widened, shell)
        tag("workspace-page").performTouchInput { swipeRight() }
        tag("panel-action:Environment").assertIsDisplayed()
        tag("status-back").performTouchInput { click() }
        editor.performClick()
        frame(260)
        editor.assertIsFocused()
        assertTrue(shell.top < original.top && shell.width > original.width)
        tag("thread-indicator").assertDoesNotExist()
        assertEquals(shell.left + ui.density.density * 15f, hint.fetchSemanticsNode().boundsInRoot.left, 1f)
        checkInset(12f)
        preview("04-keyboard")
        tag("status-network").performTouchInput { longClick() }
        checkInset(12f)
        tag("connection-page").assertIsDisplayed()
        val beforeTuning = hides
        tag("chat-model-trigger").performTouchInput { click() }
        ui.waitForIdle()
        assertEquals(beforeTuning + 1, hides)
        frame(0)
        tag("connection-page").assertDoesNotExist()
        tag("composer-environment").assertDoesNotExist()
        assertEquals(footer, bounds("thread-indicator"))
        tag("chat-model-card").assertIsDisplayed()
        tag("chat-model-select").assertIsDisplayed().assert(hasStateDescription("6.2 Astra 高"))
        assertEquals(original.center.x, shell.center.x, 1f)
        assertTrue(shell.width < original.width)
        preview("effort-keyboard")
        val beforeReturn = shows
        tag("effort-dismiss").performTouchInput { click(center) }
        tag("chat-picker-bubble").assertDoesNotExist()
        assertEquals(beforeReturn + 1, shows)
        frame(260)
        editor.assertIsFocused()
        editor.performTextReplacement("那北极呢？")
        frame(0)
        if (editor.fetchSemanticsNode().config[SemanticsProperties.Focused]) back()
        assertEquals(footer, bounds("thread-indicator"))
        checkInset(35f)
        preview("05-draft")
        tag("status-network").performTouchInput { longClick() }
        tag("connection-page").assertIsDisplayed()
        checkInset(16f)
        preview("effort-status")
        val statusShell = shell
        val handoff = ui.mainClock
        handoff.autoAdvance = false
        try {
            tag("chat-model-trigger").performTouchInput { click() }
            repeat(40) { step ->
                handoff.advanceTimeByFrame()
                ui.waitForIdle()
                assertEquals(statusShell.center.x, shell.center.x, 1f)
                preview("effort-open-$step")
            }
        } finally { handoff.autoAdvance = true }
        tag("workspace-page").assertDoesNotExist()
        tag("chat-model-card").assertIsDisplayed()
        assertEquals(footer, bounds("thread-indicator"))
        preview("07-floating")
        val rail = tag("chat-model-effort")
        val chipBounds = shell
        fun level(name: String, expected: String) {
            tag("chat-model-effort-title").assertTextEquals(expected)
            tag("chat-model-select").assert(hasStateDescription("6.2 Astra $expected"))
            assertEquals(chipBounds.center.x, shell.center.x, 1f)
            assertEquals(chipBounds.bottom, shell.bottom, 1f)
            assertEquals("那北极呢？", vm.state.value.draft.text)
            preview(name)
        }
        rail.performTouchInput { click(Offset(centerX, bottom - 4f)) }
        level("effort-low", "低")
        val railBox = bounds("chat-model-effort")
        val edge = 27f * dp
        val viewport = bounds("chat-picker-viewport")
        val titleBottom = bounds("header-identity").bottom
        assertEquals("Give the title a separate breathing space", titleBottom + 24 * dp, railBox.top, 1f)
        assertTrue(railBox.top > bounds("floating-header").bottom)
        assertEquals("Rail clears only the bottom model label", shell.top - 11.5f * dp, railBox.bottom, 1f)
        assertTrue("Full window rail: $railBox in $viewport", railBox.height > viewport.height * .70f)
        val railTravel = railBox.height - 2f * edge
        rail.performTouchInput { down(Offset(centerX, height - edge)) }
        for (step in 0..16) {
            val y = railBox.height - edge - railTravel * step / 16f
            rail.performTouchInput { moveTo(Offset(centerX, y), 36) }
            if (step % 2 == 0) {
                assertEquals("Low", vm.providers.selection(Mode.Chat).parameters["effort"])
                assertEquals(railBox, bounds("chat-model-effort"))
                val bitmap = windowFrame()
                val knob = bitmap.getPixel(railBox.center.x.roundToInt(), (railBox.top + y).roundToInt())
                assertTrue("Thumb follows the finger between stops at $step", Color.red(knob) > 240 && Color.green(knob) > 240)
            }
            preview("effort-drag-$step")
        }
        rail.performTouchInput { up() }
        level("effort-max", "最高")
        assertTrue("Longer label widens the chipBounds", shell.width > chipBounds.width)
        rail.performTouchInput { click(center) }
        level("effort-high", "高")
        assertEquals(chipBounds, shell)
        tag("chat-model-select").performTouchInput { click() }
        tag("chat-model-search-field").assertIsNotFocused()
        preview("effort-models")
        back()
        tag("chat-picker-bubble").assertDoesNotExist()
        tag("thread-indicator").performTouchInput { click() }
        tag("thread-timeline").assertIsDisplayed()
        assertEquals(footer, bounds("thread-indicator"))
        preview("06-timeline")
        tag("thread-indicator").performTouchInput { click() }
        editor.assertTextEquals("那北极呢？")
        tag("header-actions-capsule").performTouchInput { click() }
        ui.onNodeWithText(ui.activity.getString(R.string.conversation_timeline)).performClick()
        tag("thread-timeline").assertIsDisplayed()
        ui.returnFromTimeline()
        editor.assertTextEquals("那北极呢？")
        ui.runOnIdle { vm.rename(vm.state.value.current.id, "极昼") }
        val compactTitle = bounds("conversation-chip")
        assertEquals(title, compactTitle)
        assertEquals(avatar, bounds("header-assistant-avatar"))
        preview("08-title")
        ui.runOnIdle { vm.setDraft("") }
        checkInset(34f)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h720dp-night-xxhdpi")
    fun floatingModelKeepsTheRealDraftAndButtonsAcrossAnOutsideTapAndSelection() {
        val dp = ui.density.density
        val text = "$draft\nA second line\nA third line\nLast line"
        val file = Attachment("notes", "Field notes.zip", mimeType = "application/zip")
        ui.runOnIdle { vm.setDraft(text); vm.addAttachment(file) }
        editor.performClick().performTextInputSelection(selection)
        keyboard(260)
        val start = vm.state.value.draft
        val rows = bounds("composer-editable-text")
        val dock = checkHeaderStatus()
        val trigger = tag("chat-model-trigger")
        fun positions() = listOf("chat-composer-attach", "chat-model-trigger", "chat-composer-dictate", "chat-composer-send", "composer-action-row").associateWith(::bounds)
        val buttons = positions()
        fun assertPreserved() {
            editor.assertIsFocused().assertTextEquals(text)
            assertEquals(start, vm.state.value.draft)
            assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
            stickerButton.assertIsDisplayed()
            assertEquals(buttons, positions())
        }
        assertTrue(rows.height > 60f * dp)
        capture("effort-attachment-before", directory = "OXIDANE_STATUS_PREVIEW_DIR")
        trigger.performTouchInput { click() }
        keyboard(0)
        tag("chat-model-select").assertIsDisplayed()
        assertEquals("Even a multiline draft becomes one model row", 48f * dp, shell.height, 1f)
        editor.assertIsNotDisplayed()
        tag("draft-attachments").assertIsNotDisplayed()
        tag("chat-composer-send").assertIsNotDisplayed()
        assertEquals(start, vm.state.value.draft)
        assertTrue(bounds("chat-picker-bubble").bottom < shell.top)
        capture("effort-attachment", directory = "OXIDANE_STATUS_PREVIEW_DIR")
        val before = shows
        // Tapping the dimmed More button dismisses only the HUD.
        val more = bounds("header-actions-capsule").center
        chatRoot.performTouchInput { click(more) }
        tag("chat-picker-bubble").assertDoesNotExist()
        ui.onNodeWithText(ui.activity.getString(R.string.conversation_timeline)).assertDoesNotExist()
        assertEquals(before + 1, shows)
        keyboard(260)
        tag("draft-attachments").assertIsDisplayed()
        assertEquals(rows, bounds("composer-editable-text"))
        assertEquals(dock, checkHeaderStatus())
        assertPreserved()
        trigger.performTouchInput { click() }
        keyboard(0)
        tag("chat-model-select").performTouchInput { click() }
        tag("chat-model-search-field").assertIsNotFocused()
        val row = "chat-model-option:a/model-0"
        tag("chat-model-results").performScrollToNode(hasTestTag(row))
        tag(row).performTouchInput { click() }
        tag("chat-model-select").assertIsDisplayed()
        assertEquals(before + 1, shows)
        assertEquals(start, vm.state.value.draft)
        tag("effort-dismiss").performTouchInput { click(center) }
        tag("chat-picker-bubble").assertDoesNotExist()
        assertEquals(before + 2, shows)
        keyboard(260)
        assertPreserved()
        tag("status-environment").performTouchInput { longClick() }
        tag("workspace-page").assertIsDisplayed()
        tag("chat-composer-attach").performTouchInput { click() }
        tag("workspace-page").assertDoesNotExist()
        tag("chat-attachments-page").assertIsDisplayed()
        back()
        tag("status-network").performTouchInput { longClick() }
        tag("header-actions-capsule").performTouchInput { click() }
        tag("workspace-page").assertDoesNotExist()
        ui.onNodeWithText(ui.activity.getString(R.string.conversation_timeline)).assertIsDisplayed()
        assertEquals(start, vm.state.value.draft)
    }

    @Test fun hidingTheImeKeepsTheModelDockAndRestoresTheStationaryIndicator() {
        ui.runOnIdle { vm.setDraft("") }
        keyboard(0, 24)
        val footer = bounds("thread-indicator")
        val folded = shell
        editor.performClick()
        keyboard(260, 24)
        val raised = shell
        val hideBefore = hides
        val showBefore = shows
        tag("chat-model-trigger").performTouchInput { click() }
        tag("thread-indicator").assertDoesNotExist()
        assertEquals(hideBefore + 1, hides)
        for (inset in listOf(225, 145, 66, 32)) {
            keyboard(inset, 24)
            tag("thread-indicator").assertDoesNotExist()
        }
        keyboard(0, 24)
        assertEquals(footer, bounds("thread-indicator"))
        tag("chat-model-card").assertIsDisplayed()
        tag("chat-composer-attach").assertIsNotDisplayed()
        tag("chat-composer-dictate").assertIsNotDisplayed()
        stickerButton.assertIsNotDisplayed()
        tag("chat-composer-send").assertIsNotDisplayed()
        assertEquals(folded.center.x, shell.center.x, 1f)
        assertTrue(shell.width < folded.width)
        tag("thread-indicator").performTouchInput { click() }
        tag("chat-picker-bubble").assertDoesNotExist()
        tag("thread-timeline").assertDoesNotExist()
        editor.assertIsFocused()
        assertEquals(showBefore + 1, shows)
        keyboard(260, 24)
        assertEquals(raised, shell)
        back()
        keyboard(0, 24)
        assertEquals(footer, bounds("thread-indicator"))
        assertEquals(folded, shell)
    }

    @Test @Config(shadows = [InteractiveKeyboard::class])
    fun directComposerPullOpensTheKeyboardAndDragsDownFromThePointOfContact() {
        val dp = ui.density.density
        ui.runOnIdle { vm.setDraft("") }
        val start = shell.center
        val before = shows
        chatRoot.performTouchInput {
            down(start); advanceEventTime(280)
            moveBy(Offset(0f, -12 * dp), 150)
            cancel()
        }
        assertEquals(before, shows)
        chatRoot.performTouchInput {
            down(start); advanceEventTime(640)
            moveBy(Offset(0f, -60 * dp), 180)
        }
        editor.assertIsFocused()
        assertEquals(before + 1, shows)
        chatRoot.performTouchInput { up() }
        tag("workspace-page").assertDoesNotExist()
        val system = interactiveKeyboard()
        val open = shell
        val contact = open.center
        chatRoot.performTouchInput { down(contact); advanceEventTime(270); moveBy(Offset(0f, 80 * dp), 160) }
        assertEquals(open.top + 80 * dp, shell.top, 1f)
        chatRoot.performTouchInput { moveTo(contact + Offset(0f, 125 * dp), 200) }
        assertEquals(open.top + 125 * dp, shell.top, 1f)
        chatRoot.performTouchInput { advanceEventTime(240); up() }
        assertEquals(open, shell)
        editor.assertIsFocused()
        chatRoot.performTouchInput { down(contact); moveBy(Offset(0f, 175 * dp), 240); cancel() }
        assertEquals(open, shell)
        chatRoot.performTouchInput {
            down(contact); moveBy(Offset(0f, 175 * dp), 240); advanceEventTime(200); up()
        }
        editor.assertIsNotFocused()
        assertEquals("", editor.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        assertEquals(listOf(true, true, false), system.finishes)
        tag("workspace-page").assertDoesNotExist()
    }

    @Test fun handleTracksTheFingerAndDecidesOnReleaseInBothPanels() = checkPanelDrag(blue = false)
    @Test fun glassBlendsToSolidToolsAndModelsDuringReversibleDrags() = checkPanelDrag(blue = true)

    private fun checkPanelDrag(blue: Boolean) = ui.withChatFinish(blue) {
        val root = ui.onRoot()
        val dp = ui.density.density
        for ((panel, raised) in listOf("tools" to false, "model" to true)) {
            if (raised) {
                editor.performClick().performTextInputSelection(selection)
                keyboard(260)
                ui.waitForIdle()
            }
            fun open() {
                if (panel == "model") {
                    tag("chat-model-trigger").performClick()
                    tag("chat-model-select").performClick()
                } else tag("header-more").performSemanticsAction(SemanticsActions.OnLongClick)
                if (raised) keyboard(0)
                ui.waitForIdle()
                ui.mainClock.advanceTimeBy(400)
                ui.waitForIdle()
            }
            open()
            val expanded = shell
            val grip = bounds("chat-$panel-grip").center
            val hit = bounds("chat-$panel-handle")
            val firstContent = bounds(if (panel == "model") "chat-model-search-box" else "chat-tools-heading")
            val near = Offset(grip.x, firstContent.top + 3f * dp)
            assertTrue(hit.contains(near) && firstContent.contains(near) && !bounds("chat-$panel-grip").contains(near))

            fun start(at: Offset = grip) = root.performTouchInput { down(at) }
            fun move(at: Offset, dy: Float, millis: Long = 100) {
                root.performTouchInput { moveTo(at + Offset(0f, dy), millis) }
                ui.waitForIdle()
            }
            fun slowRelease() = root.performTouchInput { advanceEventTime(200); up() }

            root.performTouchInput { click(grip); swipe(grip, grip + Offset(40f * dp, 0f), 200) }
            assertEquals("Taps and horizontal gestures keep the panel open", expanded, shell)
            start()
            capture("grip-$panel-00")
            for (i in 1..16) {
                val fraction = (if (i <= 8) i else 16 - i) * .075f
                val dy = expanded.height * fraction
                move(grip, dy)
                assertEquals("$panel shell follows the held finger at $fraction", expanded.top + dy, shell.top, 2f)
                assertEquals("$panel grip stays under the held finger", grip.y + dy, bounds("chat-$panel-grip").center.y, 2f)
                val sampled = if (i == 8) windowFrame() else null
                if (sampled != null) {
                    val face = backingPixel(shell, sampled)
                    if (blue) {
                        val fill = Color.green(face)
                        val target = Color.green(expressiveBacking)
                        assertTrue("Glass transitions to $panel without a flash ($fill)", fill in target - 2..target + 6)
                    } else assertEquals("Solid $panel keeps the editor tone during a held drag", expressiveBacking, face)
                }
                capture("grip-$panel-" + i.toString().padStart(2, '0'), sampled)
            }
            assertEquals("Crossing the threshold while held does not dismiss", expanded, shell)
            slowRelease()
            assertEquals(expanded, shell)
            start(near)
            move(near, expanded.height * .55f)
            root.performTouchInput { cancel() }
            ui.mainClock.advanceTimeBy(400)
            assertEquals("Android pointer cancellation restores the open panel", expanded, shell)

            for (portion in listOf(.49f, .5f, .51f)) {
                start(near)
                // Cross touch slop while moving, before a stationary long press could select the search field.
                move(near, 20f * dp, 40)
                move(near, expanded.height * portion, 650)
                val release = shell
                assertEquals("$panel held at $portion ($expanded -> $release)", expanded.top + expanded.height * portion,
                    release.top, 2f * dp)
                val before = shows
                val clock = ui.mainClock
                clock.autoAdvance = false
                try {
                    slowRelease()
                    clock.advanceTimeByFrame()
                    ui.waitForIdle()
                    assertEquals("Release continues from the held pose", release.top, shell.top, 3f * dp)
                    var inset = 0
                    repeat(40) {
                        if (raised && shows > before && inset < 260) {
                            inset = (inset + 28).coerceAtMost(260)
                            keyboard(inset)
                        }
                        clock.advanceTimeByFrame()
                        ui.waitForIdle()
                    }
                } finally { clock.autoAdvance = true }
                if (portion > .5f && raised) assertTrue("No draft IME request after release: shell=$shell grip=" +
                    ui.onAllNodesWithTag("chat-model-grip", true).fetchSemanticsNodes().size, shows > before)
                if (portion <= .5f) assertEquals("$panel slow release at $portion", expanded, shell)
            }
            tag("chat-$panel-grip").assertDoesNotExist()
            if (raised) {
                keyboard(260)
                editor.assertIsFocused()
                assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
            } else editor.assertIsNotFocused()
            editor.assertTextEquals(draft)

            open()
            val again = bounds("chat-$panel-grip").center
            // The same short distance which springs back slowly dismisses on a downward fling.
            start(again)
            move(again, 56f * dp, 360)
            slowRelease()
            assertEquals(expanded.height, shell.height, 2f)
            root.performTouchInput {
                down(again)
                for (i in 1..5) moveTo(again + Offset(0f, i * 11.2f * dp), 8)
                up()
            }
            tag("chat-$panel-grip").assertDoesNotExist()
            if (raised) { keyboard(260); editor.assertIsFocused() } else editor.assertIsNotFocused()
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w393dp-h851dp-night-xhdpi")
    fun bothPanelsOpenFromActualParkedDraftAndReverseToIt() = ui.withChatFinish(blue = false) {
        // The solid M3E editor and both panels share one opaque tonal surface.
        editor.performClick().performTextInputSelection(selection)
        keyboard(260)
        val wide = shell
        keyboard(0)
        val parked = shell
        val parkedFrame = windowFrame()
        assertEquals("Parked chat fill", expressiveBacking, backingPixel(parked, parkedFrame))
        val edgeSpan = (8f * ui.density.density).roundToInt()
        val parkedCenter = parked.center.x.roundToInt()
        for (x in parkedCenter - edgeSpan..parkedCenter + edgeSpan) {
            assertEquals("Clear space below the parked draft at $x", Color.BLACK,
                parkedFrame.getPixel(x, ceil(parked.bottom).toInt()))
        }
        assertTrue(parked.width < wide.width)
        val titleChip = bounds("conversation-chip")
        val restingActions = drawn("composer-action-row")
        val parkedSelection = editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange]
        println("Selection before invoking either panel, after parking IME: $parkedSelection")
        val noNewKeyboard = shows
        val clock = ui.mainClock
        fun firstProviderInk(): Int {
            val text = ui.onAllNodes(hasAnyAncestor(hasTestTag("chat-model-providers")) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true).fetchSemanticsNodes().first().boundsInRoot
            val frame = windowFrame()
            return (text.top.roundToInt() until text.bottom.roundToInt()).maxOf { y ->
                (text.left.roundToInt() until text.right.roundToInt()).maxOf { x -> Color.red(frame.getPixel(x, y)) }
            }
        }
        fun frames(name: String, start: Rect, opening: Boolean): List<Rect> {
            val path = mutableListOf(start)
            var previousRailScale: Float? = null
            // The browser leaves a narrow model label and returns to the full draft.
            // Measure the long vertical trip independently of the shorter width animation.
            val foldedHeight = if (opening) start.height else parked.height
            var fullHeight = if (opening) 0f else start.height
            var middleInk: Int? = null
            var fullInk: Int? = null
            repeat(26) { i ->
                clock.advanceTimeByFrame()
                ui.waitForIdle()
                val sampled = windowFrame()
                capture("$name-" + (i + 1).toString().padStart(2, '0'), sampled)
                val current = shell
                if (i == 25 && !opening) checkHeaderStatus()
                if (current.top < parked.top - ui.density.density) checkEnvironmentHidden()
                if (current.width > parked.width) {
                    val grip = drawn(if (name.contains("model")) "chat-model-grip" else "chat-tools-grip")
                    assertEquals("Grip follows the shell", 40f * ui.density.density * current.width / wide.width, grip.width, 1f)
                    assertEquals(current.center.x, grip.center.x, 1f)
                }
                if (fullHeight == 0f && current.height > foldedHeight) {
                    val grip = tag(if ("model" in name) "chat-model-list" else "chat-tools-grip").fetchSemanticsNode().layoutInfo
                    fullHeight = ui.runOnUiThread {
                        if ("model" in name) grip.coordinates.size.height.toFloat()
                        else generateSequence(grip.coordinates) { it.parentLayoutCoordinates }
                            .first { it.size.height > foldedHeight }.size.height.toFloat()
                    }
                }
                val fraction = if (fullHeight == 0f) 0f else (current.height - foldedHeight) / (fullHeight - foldedHeight)
                if ("model" in name && opening) {
                    assertTrue("The model label expands within the panel edges", current.left in (wide.left - 1f)..(start.left + 1f))
                    if (fraction > .6f) assertTrue("List text clears the rim", current.left <= parked.left + 1f)
                } else if ("tools" in name) {
                    assertEquals("Shell edges follow panel travel", parked.left + (wide.left - parked.left) * fraction, current.left, 1f)
                }
                fun checkPaint(label: String, actual: Int) {
                    if (i == 25) {
                        assertEquals("$name settled $label", expressiveBacking, actual)
                    } else {
                        // Pixel rounding of the shell can shift a channel by one.
                        for (shift in listOf(16, 8, 0)) {
                            assertEquals("$name $label at frame $i", ((expressiveBacking ushr shift) and 255).toFloat(),
                                ((actual ushr shift) and 255).toFloat(), 1f)
                        }
                    }
                }
                // With no rim, the provider strip and toolbar paint across the lower edge in
                // transit. The upper edge stays exposed. Check both sides of the lower clip
                // across its straight center, skipping a partially covered row at fractional y.
                val center = current.center.x.roundToInt()
                checkPaint("top edge", sampled.getPixel(center, ceil(current.top).toInt()))
                val inside = current.bottom.toInt() - 1
                val outside = ceil(current.bottom).toInt()
                for (x in center - edgeSpan..center + edgeSpan) {
                    assertNotEquals("$name frame $i missing bottom pixel at $x", Color.BLACK, sampled.getPixel(x, inside))
                    assertEquals("$name frame $i painted past the shell at $x", Color.BLACK, sampled.getPixel(x, outside))
                }
                if (fraction <= 0f || fraction >= 1f || i == 25) {
                    checkPaint("bottom edge", sampled.getPixel(center, current.bottom.roundToInt() - 1))
                }
                if (i == 8 || i == 25) {
                    checkPaint("backing", backingPixel(current, sampled))
                    capture("$name-" + if (i == 8) "moving" else "settled", sampled, "HYDRION_COMPOSER_OUTLINE_FRAMES")
                }
                val prev = path.last()
                assertEquals("$name frame $i bottom", parked.bottom, current.bottom, 1f)
                assertEquals("$name frame $i center", parked.center.x, current.center.x, 1f)
                assertTrue("$name frame $i: $prev → $current", if (opening)
                    current.width >= prev.width - 1f && current.top <= prev.top + 1f
                    else current.width <= prev.width + 1f && current.top >= prev.top - 1f)
                if ("tools" in name && fraction > .02f && fraction < .95f) {
                    val actions = drawn("composer-action-row")
                    val scale = actions.width / (restingActions.width + current.width - parked.width)
                    assertTrue("Toolbar shrinks towards its center", scale < 1f)
                    assertEquals(parked.center.x + (restingActions.center.x - parked.center.x) * scale, actions.center.x, 2f)
                    assertEquals("Toolbar has one planar scale", 1f - .36f * fraction, scale, .02f)
                    val natural = actions.height / scale
                    assertEquals("Toolbar descends", current.bottom + natural * (fraction - .5f), actions.center.y, 4f)
                }
                if (name.contains("model") && fraction > .01f) {
                    val rail = drawn("chat-model-providers")
                    val size = tag("chat-model-providers").fetchSemanticsNode().layoutInfo.coordinates.size
                    val scale = rail.width / size.width
                    assertEquals("Uniform provider scale", scale, rail.height / size.height, .005f)
                    assertEquals("Strip stays centered", current.center.x, rail.center.x, 1f)
                    if (fraction in 0.05f..0.85f) assertTrue("Partly expanded strip still scales: $scale", scale in 0.55f..0.99f)
                    if (fraction >= .999f) assertEquals(1f, scale, .005f)
                    previousRailScale?.let { previous ->
                        assertTrue("Scale follows the direction of travel", if (opening) scale >= previous - .001f else scale <= previous + .001f)
                    }
                    previousRailScale = scale
                    val inset = 6f * host.resources.displayMetrics.density
                    assertEquals("Provider strip crosses the live lower edge on the shell clock",
                        (size.height + inset) * fraction, current.bottom - rail.top, 3f)
                    assertTrue("Provider hit bounds stay clipped", bounds("chat-model-providers").bottom <= current.bottom + 1f)
                    if (opening && middleInk == null && fraction in 0.60f..0.75f) middleInk = firstProviderInk()
                    if (opening && fullInk == null && fraction >= .999f) fullInk = firstProviderInk()
                }
                path += current
            }
            if (opening) assertEquals("$name fills the measured sheet", fullHeight, path.last().height, 1f)
            assertTrue("$name shows intermediate widths", path.map { it.width }.distinct().size > 4)
            if (name == "parked-model") {
                assertTrue("Painted provider label fades in: $middleInk to $fullInk", checkNotNull(fullInk) - checkNotNull(middleInk) > 15)
            }
            return path
        }
        for (id in listOf("model", "tools")) {
            if (id == "model") {
                tag("chat-model-trigger").performClick()
                tag("chat-model-select").assertIsDisplayed()
                assertEquals("The model dock keeps the solid editor edge until the shell moves", expressiveBacking,
                    windowFrame().getPixel(parked.center.x.roundToInt(), parked.bottom.roundToInt() - 1))
            }
            ui.waitForIdle()
            clock.autoAdvance = false
            try {
                capture("parked-$id-00")
                val source = shell
                if (id == "model") {
                    assertTrue(source.height < parked.height && source.width < parked.width)
                    assertEquals(parked.bottom, source.bottom, 1f)
                } else assertEquals(parked, source)
                if (id == "model") tag("chat-model-select").performClick()
                else tag("header-more").performSemanticsAction(SemanticsActions.OnLongClick)
                assertEquals("First layout starts at the actual dock", source, shell)
                val path = frames("parked-$id", source, true)
                assertEquals(wide.width, path.last().width, 1f)
                assertEquals(wide.left, path.last().left, 1f)
                println("$id parked entry px: start=$parked middle=${path[8]} end=${path.last()}, fully edited=$wide")
            } finally { clock.autoAdvance = true }

            if (id == "tools") {
                val expanded = shell
                assertTrue(scrollMax("chat-tools-page") > 0f)
                tag("panel-switch:Time").performScrollTo().performClick().assertIsOn()
                assertEquals("Toggling a tool leaves the panel in place", expanded, shell)
                capture("tools-open")
                tag("chat-tools-page").performTouchInput { swipeDown() }
                tag("chat-tools-page").assertIsDisplayed()
            } else {
                ui.onNodeWithText("搜索模型或服务商", useUnmergedTree = true).assertIsDisplayed()
                tag("chat-model-search-field").assertIsNotFocused()
            }
            val beforeClose = shell
            clock.autoAdvance = false
            try {
                if (id == "model") tapOutside(titleChip.center) else back()
                val path = frames("parked-$id-close", beforeClose, false)
                assertEquals(parked, path.last())
            } finally { clock.autoAdvance = true }
            editor.assertTextEquals(draft).assertIsNotFocused()
            assertEquals(parkedSelection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
            tag("context-window").assertDoesNotExist()
            assertEquals(noNewKeyboard, shows)
        }
    }


    @Test @Config(qualifiers = "zh-rCN-w320dp-h568dp-night-xhdpi")
    fun stickerGestureAreaIsVisualOnly() {
        stickerButton.assertIsDisplayed()
        keyboard(0, 48)
        stickerButton.performClick()
        val window = chatRoot.fetchSemanticsNode().boundsInRoot
        val key = ui.onAllNodesWithTag("emoji-😂", true).onFirst()
        val x = key.fetchSemanticsNode().boundsInRoot.center.x
        val point = Offset(x, window.bottom - 24 * ui.density.density)
        chatRoot.performTouchInput { click(point - window.topLeft) }
        editor.assertTextEquals(draft)
        tag("sticker-tab-Emoji").assertIsSelected()
        key.performTouchInput { click() }
        assertTrue(vm.state.value.draft.text.contains("😂"))
    }

    @Test @Config(qualifiers = "en-rUS-w407dp-h904dp-night-xxhdpi")
    fun stickerPagesPaintThroughTheGestureInsetButKeepTheFooterAboveIt() {
        val density = ui.density.density
        stickerButton.assertIsDisplayed()
        keyboard(0, 20)
        stickerButton.performClick()
        val top = bounds("sticker-panel").top
        for (tab in listOf("Emoji", "Stickers", "Chat")) {
            tag("sticker-tab-$tab").performClick().assertIsSelected()
            val pages = bounds("sticker-pages")
            val frame = windowFrame()
            capture("sticker-inset-$tab", frame)
            assertEquals(top, pages.top, 1f)
            val safeEdge = frame.height - 20 * density
            for (key in listOf("sticker-tab-$tab", "sticker-corner")) {
                assertEquals(safeEdge, bounds(key).bottom, 1f)
                assertEquals(48 * density, bounds(key).height, 1f)
            }
            assertEquals("$tab should fill the window", frame.height.toFloat(), pages.bottom, 1f)
            // The outer margin is free of keys, including on the emoji page.
            val pixel = frame.getPixel((3 * density).roundToInt(), frame.height - (4 * density).roundToInt())
            assertTrue("$tab exposed the black chat background", Color.blue(pixel) > 12)
        }
        back()
        tag("sticker-panel").assertDoesNotExist()
        editor.assertTextEquals(draft)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h568dp-night-xhdpi")
    fun stickerNavigationInsetIsCountedOnceWhenItChanges() = ui.withChatFinish(blue = false) {
        val density = ui.density.density
        keyboard(0, 0)
        stickerButton.performClick()
        val full = bounds("sticker-panel")
        val editorTop = shell.top
        for (nav in listOf(24, 48, 0)) {
            keyboard(0, nav)
            val panel = bounds("sticker-panel")
            assertEquals(full.bottom, panel.bottom, 1f)
            assertEquals(full.top - nav * density, panel.top, 1f)
            assertEquals(editorTop - nav * density, shell.top, 1f)
            assertEquals(full.bottom - nav * density, bounds("sticker-corner").bottom, 1f)
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w393dp-h851dp-night-xxhdpi")
    fun emojiReplacesSelectionWhileImeHandsTheSameSpaceToTheDock() {
        val selection = TextRange(6, 11)
        val messages = vm.state.value.current.messages
        editor.performClick().performTextInputSelection(selection)
        keyboard(345, 24)
        val top = shell.top
        val hidesBefore = hides
        stickerButton.performTouchInput { click(center) }
        tag("sticker-panel").assertIsDisplayed()
        assertTrue(hides > hidesBefore)
        assertEquals(top, shell.top, 2f)
        for (ime in listOf(295, 122, 0)) {
            keyboard(ime, 24)
            assertEquals(top, shell.top, 2f)
        }
        tag("thread-indicator").assertDoesNotExist()
        ui.onAllNodesWithTag("emoji-😂", true).onFirst().performClick()
        editor.assertTextEquals(draft.replaceRange(6, 11, "😂"))
        assertEquals(TextRange(8), editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        tag("sticker-corner").performClick()
        editor.assertTextEquals(draft.removeRange(6, 11))
        ui.onAllNodesWithTag("emoji-❤️", true).onFirst().performClick()
        val showsBefore = shows
        val clock = ui.mainClock
        clock.autoAdvance = false
        try {
            tag("chat-sticker-button").performClick()
            for (ime in listOf(0, 52, 112, 201, 298, 345)) {
                keyboard(ime, 24)
                clock.advanceTimeBy(48L)
                ui.waitForIdle()
                assertEquals("Keep the editor parked during IME return at $ime dp", top, shell.top, 2f)
            }
        } finally { clock.autoAdvance = true }
        tag("sticker-panel").assertDoesNotExist()
        editor.assertTextEquals(draft.replaceRange(6, 11, "❤️")).assertIsFocused()
        assertTrue(shows > showsBefore)
        assertEquals(top, shell.top, 2f)
        assertEquals(messages, vm.state.value.current.messages)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h568dp-night-xhdpi")
    fun narrowStickerKeyboardTabsAndLocalOnlyProviderPreserveTheDraft() {
        val before = vm.state.value
        stickerButton.performClick()
        tag("sticker-panel").assertIsDisplayed()
        capture("stickers-320-emoji")
        tag("sticker-tab-GIFs").assertDoesNotExist()
        tag("sticker-tab-Stickers").performClick()
        openStickerSettings()
        tag("sticker-origin-1").assertIsSelected()
        tag("sticker-import").assertIsDisplayed().assertIsEnabled()
        tag("sticker-origin-0").performClick()
        tag("sticker-import").assertDoesNotExist()
        tag("sticker-apply").performScrollTo().performClick()
        tag("sticker-sheet-close").assertDoesNotExist()
        back()
        tag("sticker-panel").assertDoesNotExist()
        stickerButton.performClick()
        tag("sticker-tab-Stickers").performClick()
        openStickerSettings()
        tag("sticker-origin-0").assertIsSelected()
        tag("sticker-import").assertDoesNotExist()
        tag("sticker-origin-1").performClick()
        tag("sticker-import").assertIsNotEnabled()
        tag("sticker-apply").performScrollTo().performClick()
        openStickerSettings()
        tag("sticker-origin-1").assertIsSelected()
        tag("sticker-import").assertIsDisplayed().assertIsEnabled().performClick()
        tag("sticker-apply").assertDoesNotExist()
        tag("sticker-link").performTextInput("https://t.me.invalid/addstickers/Bad")
        tag("sticker-fetch").performClick()
        ui.onNodeWithText(ui.activity.getString(R.string.sticker_invalid)).assertIsDisplayed()
        tag("sticker-sheet-close").performClick()
        back()
        assertEquals(before, vm.state.value)
    }

    @Test fun stickerSearchVariantsAndGraphemeBackspaceStayInDraft() {
        val before = vm.state.value.current.messages
        stickerButton.performClick()
        tag("emoji-search").performClick()
        tag("emoji-query").performTextInput("panda")
        ui.onAllNodesWithTag("emoji-🐼", true).onLast().performClick()
        assertTrue(vm.state.value.draft.text.contains("🐼"))
        assertEquals(1, keyboardTaps)
        tag("sticker-corner").performClick()
        editor.assertTextEquals(draft)
        ui.onAllNodesWithTag("emoji-👍", true).onFirst().performTouchInput { longClick(center) }
        assertEquals(2, keyboardTaps)
        ui.onNodeWithText("👍🏽").performClick()
        assertTrue(vm.state.value.draft.text.contains("👍🏽"))
        assertEquals(3, keyboardTaps)
        tag("sticker-corner").performClick()
        editor.assertTextEquals(draft)
        tag("emoji-group-3").performClick()
        ui.onAllNodesWithTag("emoji-🐶", true).onFirst().assertIsDisplayed()
        assertEquals(4, keyboardTaps)
        back()
        assertEquals(before, vm.state.value.current.messages)
    }

    @Test fun emojiKeyboardTapsOncePerEditAndStopsAtTheStartOfTheDraft() {
        val prefix = "A👍🏽"
        val text = prefix + "end"
        editor.performClick().performTextReplacement(text)
        editor.performTextInputSelection(TextRange(prefix.length, text.length))
        stickerButton.performClick()
        val key = tag("sticker-corner")
        key.performTouchInput { down(center); cancel() }
        assertEquals(0, keyboardTaps)
        key.performTouchInput { click() }
        editor.assertTextEquals(prefix)
        assertEquals(1, keyboardTaps)
        ui.mainClock.autoAdvance = false
        try {
            key.performTouchInput { down(center) }
            ui.mainClock.advanceTimeBy(1_100)
            key.performTouchInput { up() }
        } finally {
            ui.mainClock.autoAdvance = true
        }
        assertEquals("", editor.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        key.performClick()
        assertEquals("", vm.state.value.draft.text)
        assertEquals(3, keyboardTaps)
        ui.onAllNodesWithTag("emoji-😂", true).onFirst().performTouchInput { click() }
        editor.assertTextEquals("😂")
        assertEquals(4, keyboardTaps)
    }

    private fun openStickerSettings() {
        tag("sticker-tab-Stickers").assertIsSelected()
        tag("sticker-add").assertDoesNotExist()
        tag("sticker-import").assertDoesNotExist()
        tag("sticker-corner").assertIsDisplayed().performTouchInput { click() }
        tag("sticker-add").assertIsDisplayed().assertIsEnabled()
    }

    private fun startStickerPicker() {
        openStickerSettings()
        tag("sticker-add").performClick()
        tag("sticker-sheet-close").assertDoesNotExist()
    }

    private fun pickStickerImage(sample: String? = null): ByteArray {
        val request = requireNotNull(shadowOf(ui.activity).nextStartedActivityForResult).intent
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, request.action)
        assertTrue(request.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
        val image = Bitmap.createBitmap(121, 118, Bitmap.Config.ARGB_8888).apply {
            if (sample == null) eraseColor(Color.BLUE)
            else android.graphics.Canvas(this).drawText(sample, 60f, 98f, android.graphics.Paint().apply {
                textSize = 97f
                textAlign = android.graphics.Paint.Align.CENTER
                isAntiAlias = true
            })
        }
        val original = java.io.ByteArrayOutputStream().apply {
            assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, this))
        }.toByteArray()
        val uri = Uri.parse("content://sticker-fixture/document/selected")
        ui.runOnIdle {
            shadowOf(ui.activity.contentResolver).registerInputStreamSupplier(uri) { original.inputStream() }
            shadowOf(ui.activity).receiveResult(request, Activity.RESULT_OK, Intent().setData(uri))
        }
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("sticker-saved-0", true).fetchSemanticsNodes().isNotEmpty() }
        return original
    }

    @Test @Config(application = io.hydrion.hub.stickers.StickerDocuments::class)
    fun stickerSystemPickerAndExportSurviveRestoringTheSameConversation() {
        val restore = androidx.compose.ui.test.junit4.StateRestorationTester(ui)
        ui.runOnIdle { ui.activity.findViewById<android.view.ViewGroup>(android.R.id.content).removeAllViews() }
        restore.setContent {
            host = LocalView.current
            CompositionLocalProvider(LocalViewModelStoreOwner provides fixtureOwner,
                LocalSoftwareKeyboardController provides ime) { HydrionApp() }
        }
        val before = vm.state.value.draft
        stickerButton.performClick()
        tag("sticker-tab-Stickers").performClick()
        startStickerPicker()
        restore.emulateSavedInstanceStateRestore()
        tag("sticker-tab-Stickers").assertIsSelected()
        tag("sticker-corner").assertIsDisplayed()
        tag("sticker-add").assertDoesNotExist()
        val original = pickStickerImage()
        tag("sticker-saved-0").performSemanticsAction(SemanticsActions.OnLongClick)
        tag("sticker-peek-export").performScrollTo().performClick()
        tag("sticker-detail").assertDoesNotExist()
        val save = requireNotNull(shadowOf(ui.activity).nextStartedActivityForResult).intent
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, save.action)
        restore.emulateSavedInstanceStateRestore()
        val uri = Uri.parse("content://sticker-fixture/document/output")
        val out = java.io.ByteArrayOutputStream()
        ui.runOnIdle {
            shadowOf(ui.activity.contentResolver).registerOutputStream(uri, out)
            shadowOf(ui.activity).receiveResult(save, Activity.RESULT_OK, Intent().setData(uri))
        }
        ui.waitUntil(10_000) { out.size() == original.size }
        assertArrayEquals(original, out.toByteArray())
        assertEquals(before, vm.state.value.draft)
        ui.runOnIdle { vm.newConversation() }
        tag("sticker-panel").assertDoesNotExist()
        assertTrue(vm.state.value.draft.attachments.isEmpty())
    }

    @Test @Config(application = io.hydrion.hub.stickers.StickerDocuments::class)
    fun stickerPickerExportsTheOriginalAndQueuesForOnlyThisChatWithoutSubmitting() {
        startAttachmentProvider()
        val before = vm.state.value
        editor.performClick().performTextInputSelection(selection)
        stickerButton.performClick()
        tag("sticker-tab-Stickers").performClick()
        startStickerPicker()
        val canceled = requireNotNull(shadowOf(ui.activity).nextStartedActivityForResult).intent
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, canceled.action)
        ui.runOnIdle { shadowOf(ui.activity).receiveResult(canceled, Activity.RESULT_CANCELED, Intent()) }
        tag("sticker-tab-Stickers").assertIsSelected()
        tag("sticker-saved-0").assertDoesNotExist()
        editor.assertTextEquals(draft)
        assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        assertEquals(before, vm.state.value)
        startStickerPicker()
        val original = pickStickerImage()
        tag("sticker-saved-0").performSemanticsAction(SemanticsActions.OnLongClick)
        tag("sticker-peek-export").performScrollTo().performClick()
        tag("sticker-detail").assertDoesNotExist()
        val save = requireNotNull(shadowOf(ui.activity).nextStartedActivityForResult).intent
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, save.action)
        assertEquals("image/png", save.type)
        val uri = Uri.parse("content://sticker-fixture/document/output")
        val out = java.io.ByteArrayOutputStream()
        ui.runOnIdle {
            shadowOf(ui.activity.contentResolver).registerOutputStream(uri, out)
            shadowOf(ui.activity).receiveResult(save, Activity.RESULT_OK, Intent().setData(uri))
        }
        ui.waitUntil(10_000) { out.size() > 0 }
        assertArrayEquals(original, out.toByteArray())
        tag("sticker-saved-0").performSemanticsAction(SemanticsActions.OnLongClick)
        tag("sticker-peek-stage").performScrollTo().performClick()
        ui.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            ui.onAllNodesWithTag("queued-sticker-saved-0", true).fetchSemanticsNodes().isNotEmpty()
        }
        tag("sticker-tab-Chat").performClick()
        tag("sticker-chat-total").assertTextEquals("1")
        tag("sticker-chat-multi").assertIsDisplayed()
        tag("sticker-candidate-0").assertIsDisplayed().assertHasClickAction().assert(!isToggleable())
        tag("sticker-selection-count").assertDoesNotExist()
        tag("sticker-unqueue").assertDoesNotExist()
        tag("sticker-preview-atlas").assertDoesNotExist()
        assertEquals(before.current.messages, vm.state.value.current.messages)
        assertEquals(before.draft, vm.state.value.draft)
        val book = io.hydrion.hub.stickers.ChatStickerStore(ui.activity)
        val key = book.list(before.current.id).single().key
        val shelf = io.hydrion.hub.stickers.StickerStore(ui.activity)
        assertEquals(shelf.load().single().key, key)
        ui.runOnIdle { vm.newConversation(); vm.setDraft("Another chat") }
        tag("sticker-panel").assertDoesNotExist()
        stickerButton.performClick()
        tag("sticker-tab-Chat").performClick()
        tag("sticker-candidate-0").assertDoesNotExist()
        assertTrue(book.list(vm.state.value.current.id).isEmpty())
        assertEquals(1, book.list(before.current.id).size)
        editor.assertTextEquals("Another chat")
    }

    @Test @Config(application = io.hydrion.hub.stickers.StickerDocuments::class)
    @OptIn(ExperimentalTestApi::class)
    fun enabledStickerSendsWithoutFileNamesAndRestoresTheComposerAfterRemovingTheChip() {
        startAttachmentProvider()
        val before = vm.state.value.current
        fun waitFor(id: String) = ui.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            ui.onAllNodesWithTag(id, true).fetchSemanticsNodes().isNotEmpty()
        }
        stickerButton.performClick()
        assertEquals(1, ticks)
        tag("sticker-tab-Stickers").performClick()
        startStickerPicker()
        pickStickerImage("🦊")
        tag("sticker-saved-0").performTouchInput { click() }
        waitFor("queued-sticker-saved-0")
        tag("sticker-tab-Chat").performClick()
        tag("sticker-chat-multi").performClick()
        tag("sticker-selection-count").assertTextEquals("0/1")
        tag("sticker-candidate-0").performClick().assertIsOn()
        tag("sticker-selection-count").assertTextEquals("1/1")
        tag("sticker-preview-atlas").performClick()
        waitFor("sticker-atlas")
        assertTrue(vm.chatStickers.listEnabled(before.id).isEmpty())
        assertTrue(vm.state.value.draft.stickers.isEmpty())
        assertEquals(before.messages, vm.state.value.current.messages)
        tag("sticker-enable").assertIsEnabled().performClick()
        waitFor("sticker-manage-0")
        tag("sticker-chat-total").assertTextEquals("1")
        tag("sticker-selection-count").assertDoesNotExist()
        assertTrue(vm.state.value.draft.stickers.isEmpty())
        assertEquals(before.messages, vm.state.value.current.messages)
        val code = vm.chatStickers.listEnabled(before.id).single().code
        tag("sticker-candidate-0").performTouchInput { click() }
        waitFor("draft-sticker-$code")
        tag("draft-sticker-$code").assertIsDisplayed()
        editor.assertTextEquals(draft)
        assertTrue(vm.state.value.draft.attachments.isEmpty())
        ui.waitForIdle()
        assertEquals(1, keyboardTaps)
        capture("sticker-enabled-chip")
        tag("remove-draft-sticker-$code").performClick()
        tag("draft-sticker-$code").assertDoesNotExist()
        editor.assertTextEquals(draft)
        assertTrue(vm.state.value.draft.stickers.isEmpty())
        assertEquals(2, keyboardTaps)
        ui.runOnIdle { vm.setDraft("") }
        tag("sticker-candidate-0").performTouchInput { click() }
        waitFor("draft-sticker-$code")
        assertEquals(3, keyboardTaps)
        val selected = vm.state.value.draft.stickers.single()
        pulses.clear()
        tag("chat-composer-send").assertIsEnabled().performClick()
        ui.waitUntil("The send is accepted", 12_000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.state.value.current.messages.size >= before.messages.size + 2 || vm.errors.value.isNotEmpty()
        }
        assertEquals(emptyMap<String, String>(), vm.errors.value)
        assertEquals(before.messages.size + 2, vm.state.value.current.messages.size)
        // The offline demo generates on Android's main looper using delayed chunks.
        ui.waitUntil("All simulated reply chunks have been delivered", 12_000) {
            shadowOf(Looper.getMainLooper()).idleFor(64, java.util.concurrent.TimeUnit.MILLISECONDS)
            !vm.state.value.isGenerating
        }
        assertEquals(listOf(HapticFeedbackType.VirtualKey), pulses)
        val live = vm.state.value
        val pair = live.current.messages.takeLast(2)
        assertEquals(before.id, live.current.id)
        assertNotNull(selected.draftRegistration)
        assertEquals(listOf(selected.snapshot()), pair.first().stickers)
        assertNull(pair.last().stickers.single().draftRegistration)
        assertTrue(pair.first().text.isEmpty())
        assertEquals("[sticker:$code]", pair.last().text)
        assertEquals(code, pair.last().stickers.single().code)
        assertTrue(pair.all { it.attachments.isEmpty() })
        assertTrue(live.draft.stickers.isEmpty())
        tag("sticker-panel").assertDoesNotExist()
        tag("draft-sticker-$code").assertDoesNotExist()
        ui.onAllNodesWithTag("message-sticker-$code", true).assertCountEquals(2)
        ui.onAllNodesWithText("sticker-", substring = true).assertCountEquals(0)
        capture("sticker-turn")
    }

    @Test @Config(application = io.hydrion.hub.stickers.StickerDocuments::class)
    fun existingStickerAttachmentCopyStillSurvivesLibraryRemoval() {
        startAttachmentProvider()
        stickerButton.performClick()
        tag("sticker-tab-Stickers").performClick()
        startStickerPicker()
        val original = pickStickerImage()
        val shelf = io.hydrion.hub.stickers.StickerStore(ui.activity)
        val item = shelf.load().single()
        // A copy retained by an older draft is independent of the current panel.
        var photo: Attachment? = null
        ui.runOnIdle {
            ui.activity.lifecycleScope.launch { shelf.attach(item) { photo = it; true } }
        }
        ui.waitUntil(10_000) { shadowOf(Looper.getMainLooper()).idle(); photo != null }
        shelf.remove(item)
        val copy = ui.activity.contentResolver.openInputStream(Uri.parse(checkNotNull(photo).uri))!!.use { it.readBytes() }
        assertArrayEquals(original, copy)
    }

    @Test @Config(application = io.hydrion.hub.stickers.StickerDocuments::class)
    fun lateStickerAndEmojiClicksCannotWriteToANewDraft() {
        startAttachmentProvider()
        val source = vm.state.value.current.id
        stickerButton.performClick()
        val staleEmoji = ui.onAllNodesWithTag("emoji-😂", true).onFirst()
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        // Dispatch in the frame where the conversation changed, before the old node detaches.
        ui.runOnUiThread {
            vm.newConversation()
            vm.setDraft("Next")
            staleEmoji()
        }
        assertEquals(0, keyboardTaps)
        tag("sticker-panel").assertDoesNotExist()
        assertEquals("Next", vm.state.value.draft.text)
        ui.runOnIdle { vm.openConversation(source) }
        editor.assertTextEquals(draft)
        stickerButton.performClick()
        tag("sticker-tab-Stickers").performClick()
        startStickerPicker()
        pickStickerImage()
        val pending = tag("sticker-saved-0").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        pulses.clear()
        ui.runOnUiThread {
            pending()
            vm.newConversation()
            vm.setDraft("Other")
        }
        tag("sticker-panel").assertDoesNotExist()
        ui.waitForIdle()
        assertTrue(pulses.isEmpty())
        assertNotEquals(source, vm.state.value.current.id)
        assertEquals("Other", vm.state.value.draft.text)
        assertTrue(vm.state.value.draft.attachments.isEmpty())
        ui.runOnIdle { vm.openConversation(source) }
        editor.assertTextEquals(draft)
        assertTrue(vm.state.value.draft.attachments.isEmpty())
    }

    @Test fun drawerAndComposerRespectTheLiveFeedbackSwitch() {
        val root = ui.onRoot()
        val switch = ui.onNodeWithText(ui.activity.getString(R.string.settings_haptic_feedback))
        fun openSettings() {
            ui.onNodeWithContentDescription(ui.activity.getString(R.string.header_sidebar)).performClick()
            tag("drawer-settings").performClick()
            switch.performScrollTo().assertIsDisplayed()
        }
        fun leave() = ui.onNodeWithContentDescription(ui.activity.getString(R.string.settings_back)).performClick()

        root.performTouchInput { swipe(percentOffset(.07f, .5f), percentOffset(.19f, .5f), 480) }
        assertTrue(drawn("drawer-sheet").right <= 0f)
        assertTrue(pulses.isEmpty())
        root.performTouchInput { swipe(percentOffset(.07f, .5f), percentOffset(.92f, .5f), 350) }
        tag("drawer-settings").assertIsDisplayed()
        root.performTouchInput { click(percentOffset(.95f, .5f)) }
        assertTrue(drawn("drawer-sheet").right <= 0f)
        assertEquals(listOf(HapticFeedbackType.GestureEnd), pulses)
        pulses.clear()
        openSettings()
        capture("touch-on", directory = "OXIDANE_TOUCH_PREVIEW_DIR")
        switch.assertIsOn().performClick().assertIsOff()
        capture("touch-off", directory = "OXIDANE_TOUCH_PREVIEW_DIR")
        leave()
        assertEquals(listOf(HapticFeedbackType.GestureEnd), pulses)
        pulses.clear()
        stickerButton.performClick()
        ui.onAllNodesWithTag("emoji-😂", true).onFirst().performClick()
        tag("sticker-tab-Stickers").performClick().assertIsSelected()
        back()
        tag("sticker-panel").assertDoesNotExist()
        openSettings()
        switch.assertIsOff()
        assertTrue(pulses.isEmpty())
        switch.performClick().assertIsOn()
        leave()
        stickerButton.performClick()
        assertEquals(listOf(HapticFeedbackType.ToggleOn, HapticFeedbackType.SegmentTick), pulses)
    }

    @Test fun changingTheDraftDuringValidationGivesNoFalseSendFeedback() {
        val submitted = vm.state.value
        val providers = vm.providers
        val catalog = providers.catalog.value
        ui.runOnIdle {
            vm.setDraft("A different draft")
            val issue = runBlocking {
                io.hydrion.hub.ui.sendDraft(vm, providers, submitted, catalog, fromDictation = false) {
                    fail("A stale draft cannot be acknowledged")
                }
            }
            assertNull(issue)
            assertFalse(vm.awaitingSend(submitted.current.id))
            assertEquals(submitted.current.messages, vm.state.value.current.messages)
        }
    }

    @Test fun sendAndStopOnlyAcknowledgeNewManualActions() {
        val send = tag("chat-composer-send")
        ui.runOnIdle { vm.setDraft("") }
        send.assertIsNotEnabled().performTouchInput { click() }
        assertTrue(pulses.isEmpty())
        repeat(4) { round ->
            ui.runOnIdle { vm.setDraft("Offline double tap $round") }
            send.assertIsEnabled().assertContentDescriptionEquals("发送消息")
            val before = vm.state.value.current
            val submit = send.fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
            ui.mainClock.autoAdvance = false
            try {
                ui.runOnUiThread { assertTrue(submit()); assertTrue(submit()) }
                ui.waitUntil(12_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    vm.state.value.isGenerating && !vm.awaitingSend(before.id)
                }
                ui.mainClock.advanceTimeBy(64)
                assertEquals(before.messages.size + 2, vm.state.value.current.messages.size)
                haptics.expect(HapticFeedbackType.VirtualKey)
                val stop = send.assertContentDescriptionEquals("停止生成")
                    .fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
                ui.runOnUiThread { assertTrue(stop()); assertTrue(stop()) }
                assertFalse(vm.state.value.isGenerating)
                haptics.expect(HapticFeedbackType.ToggleOff)
            } finally {
                ui.mainClock.autoAdvance = true
            }
        }
    }

    @Test fun stickerPanelClosesForAttachmentsAndModelControlsWithoutLosingTheEditor() {
        val original = vm.state.value
        stickerButton.performClick()
        tag("sticker-panel").assertIsDisplayed()
        tag("chat-composer-attach").performTouchInput { click(center) }
        tag("sticker-panel").assertDoesNotExist()
        tag("chat-attachments-page").assertIsDisplayed()
        back()
        editor.assertTextEquals(draft)
        stickerButton.performClick()
        tag("chat-model-trigger").performTouchInput { click(center) }
        tag("sticker-panel").assertDoesNotExist()
        tag("chat-effort-readout").assertIsDisplayed()
        back()
        assertEquals(original, vm.state.value)
    }

    @Test @Config(qualifiers = "zh-rCN-w393dp-h851dp-night-xxhdpi")
    fun attachmentAndStickerSlotHaveSeparateTouchTargets() = checkLeadingTouchTargets(rtl = false)

    @Test @Config(qualifiers = "ar-rEG-ldrtl-w393dp-h851dp-night-xhdpi")
    fun attachmentAndStickerSlotHaveSeparateTouchTargetsInRtl() = checkLeadingTouchTargets(rtl = true)

    private fun checkLeadingTouchTargets(rtl: Boolean) {
        val attach = tag("chat-composer-attach").assertIsEnabled().assertHasClickAction()
        val tools = stickerButton.assertIsEnabled().assertHasClickAction()
        val density = ui.density.density
        val add = attach.fetchSemanticsNode()
        val a = add.boundsInRoot
        val b = tools.fetchSemanticsNode().boundsInRoot
        val sign = if (rtl) -1 else 1
        val slotEdge = if (rtl) a.left else a.right
        val touchEdge = if (rtl) add.touchBoundsInRoot.left else add.touchBoundsInRoot.right
        assertEquals("The layout slots still meet", slotEdge, if (rtl) b.right else b.left, 1f)
        assertEquals("The shared touch fringe is three dp", 3f * density, (touchEdge - slotEdge) * sign, 1f)
        fun tap(x: Float) = ui.onRoot().performTouchInput { click(Offset(x, a.center.y)) }
        for (offset in listOf(1f, 2f)) {
            tap(slotEdge + sign * offset * density)
            tag("sticker-panel").assertIsDisplayed()
            back()
            tag("sticker-panel").assertDoesNotExist()
            tag("chat-attachments-page").assertDoesNotExist()
            tag("chat-tools-page").assertDoesNotExist()
        }
        tap(slotEdge - sign * density)
        tag("chat-attachments-page").assertIsDisplayed()
        tag("chat-tools-page").assertDoesNotExist()
        back()
        tap(touchEdge + sign * density)
        tag("sticker-panel").assertIsDisplayed()
        back()
        tag("chat-tools-page").assertDoesNotExist()
        tag("chat-attachments-page").assertDoesNotExist()
        val outerEdge = if (rtl) a.right else a.left
        tap(outerEdge - sign * density)
        tag("chat-attachments-page").assertIsDisplayed()
        back()
        tag("header-more").performSemanticsAction(SemanticsActions.OnLongClick)
        tag("chat-tools-page").assertIsDisplayed()
        back()
        attach.performSemanticsAction(SemanticsActions.OnClick)
        tag("chat-attachments-page").assertIsDisplayed()
        back()
        editor.assertTextEquals(draft)

        val root = ui.onRoot()
        val gap = Offset(slotEdge + sign * density, a.center.y)
        val travel = sign * root.fetchSemanticsNode().size.width * .60f
        // The drawer owns drags starting on the toolbar; a chat-to-Timeline drag can also end here.
        root.performTouchInput { swipe(gap, gap + Offset(travel, 0f), 320) }
        tag("drawer-sheet").assertIsDisplayed()
        back()
        editor.assertTextEquals(draft)
        val fromBody = Offset(gap.x + travel, shell.top - 8f * density)
        root.performTouchInput { swipe(fromBody, gap, 320) }
        tag("thread-timeline").assertIsDisplayed()
        back()
        editor.assertTextEquals(draft)
    }

    @Test @Config(qualifiers = "zh-rCN-w393dp-h851dp-night-xxhdpi")
    fun stickerSlotOpensKeyboardAndTheHeaderRetainsTheControlShortcut() {
        val tools = stickerButton.assertIsEnabled().assertHasClickAction()
        val area = tools.fetchSemanticsNode().boundsInRoot
        val density = ui.density.density
        assertEquals(42f * density, area.width, 1f)
        assertEquals(48f * density, area.height, 1f)
        assertTrue(bounds("chat-composer-attach").right <= area.left + 1f)

        val frame = windowFrame()
        val drawable = ui.activity.getDrawable(R.drawable.ic_chat_stickers)!!
        assertEquals((22f * density).roundToInt(), drawable.intrinsicWidth)
        assertEquals((22f * density).roundToInt(), drawable.intrinsicHeight)
        val unit = drawable.intrinsicWidth / 24f
        val left = area.center.x - 3f * density - 12f * unit
        val top = area.center.y - 12f * unit
        fun pixel(x: Float, y: Float) = frame.getPixel((left + x * unit).toInt(), (top + y * unit).toInt())
        val ink = Color.WHITE
        // The fill varies behind the icon. Compare at the same height and allow
        // one quantization step across the blurred background, never on the ink.
        fun checkClear(label: String, x: Float, y: Float) {
            val reference = pixel(-1f, y)
            val actual = pixel(x, y)
            for (shift in listOf(16, 8, 0)) {
                assertEquals(label, ((reference ushr shift) and 255).toFloat(),
                    ((actual ushr shift) and 255).toFloat(), 1f)
            }
        }
        for (x in listOf(8.3f, 14.4f)) assertEquals("Eyes", ink, pixel(x, 9.25f))
        assertEquals("Fold", ink, pixel(14.3f, 19f))
        assertEquals("Outline", ink, pixel(2.5f, 12f))
        checkClear("Clear face", 12f, 12f)
        checkClear("Transparent corners", 2f, 2f)

        // Measure visible strokes, not just the outer touch boxes. Rounded caps can
        // shift the first solid pixel by one px at the edges.
        fun strokeCentreY(centre: Offset, color: Int = ink): Float {
            val extent = (13f * density).roundToInt()
            val rows = (-extent..extent).filter { dy ->
                (-extent..extent).any { dx ->
                    frame.getPixel(centre.x.roundToInt() + dx, centre.y.roundToInt() + dy) == color
                }
            }
            assertTrue("Every action has visible toolbar strokes", rows.isNotEmpty())
            return centre.y.roundToInt() + (rows.first() + rows.last() + 1) / 2f
        }
        val stickerY = strokeCentreY(area.center - Offset(3f * density, 0f))
        assertEquals(strokeCentreY(bounds("chat-composer-attach").center, ink), stickerY, 1f)
        assertEquals(strokeCentreY(bounds("chat-composer-dictate").center), stickerY, 1f)
        capture("composer-stickers", frame)
        val original = vm.state.value
        tools.performTouchInput { click(center) }
        tag("sticker-panel").assertIsDisplayed()
        capture("stickers-emoji")
        back()
        tools.performTouchInput { longClick(center) }
        tag("sticker-panel").assertIsDisplayed()
        back()
        tag("chat-tools-page").assertDoesNotExist()
        tag("chat-attachments-page").assertDoesNotExist()
        assertEquals(original, vm.state.value)
        tag("header-more").performTouchInput { longClick(center) }
        tag("chat-tools-page").assertIsDisplayed()
        back()
        tools.assertIsDisplayed()
        editor.assertTextEquals(draft)
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun astraLabelAndHintInTheExpandedComposer() = checkAstraComposer(raised = true)

    @Test @Config(qualifiers = "en-rUS-w320dp-h800dp-night-xxhdpi")
    fun astraLabelWithAParkedDraftOnNarrowScreens() = checkAstraComposer(raised = false)

    @Test @Config(qualifiers = "en-rUS-w393dp-h851dp-night-xxhdpi")
    fun astraLabelWithASingleCharacterParkedDraft() = checkAstraComposer(raised = false, message = "好")

    @Test @Config(qualifiers = "en-rUS-w375dp-h812dp-night-xxhdpi")
    fun astraLabelFitsOnAStandardParkedComposer() = checkAstraComposer(raised = false, message = "1")

    @Test @Config(qualifiers = "en-rUS-w360dp-h800dp-night-xxhdpi")
    fun astraLabelOnASmallerParkedComposer() = checkAstraComposer(raised = false, message = "好")

    private fun checkAstraComposer(raised: Boolean, message: String = draft) {
        val name = "6.2 Astra"
        val level = "Medium"
        val model = ProviderModel("astra", name, listOf(Capability("effort", "Effort", listOf("Low", level, "High"))))
        val provider = deepSeekProvider.copy(id = "composer-sample", models = listOf(model))
        ui.runOnIdle {
            vm.providers.save(provider, "", null)
            vm.providers.configure(Mode.Chat, RemoteModel(provider.id, model.id), mapOf("effort" to level))
            vm.setDraft("")
        }
        val empty = editor.assertIsNotFocused().fetchSemanticsNode().config
        assertEquals("", empty[SemanticsProperties.EditableText].text)
        ui.onNodeWithText(ui.activity.getString(R.string.chat_message_hint, "HydrionHub"), useUnmergedTree = true).assertIsDisplayed()
        tag("chat-model-trigger").assertDoesNotExist()
        if (raised) {
            editor.performClick()
            keyboard(260)
            editor.assertIsFocused()
        } else {
            ui.runOnIdle { vm.setDraft(message) }
            editor.assertIsNotFocused().assertTextEquals(message)
        }
        fun layout(node: SemanticsNodeInteraction): TextLayoutResult {
            val result = mutableListOf<TextLayoutResult>()
            node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(result) }
            return result.single()
        }
        val field = if (raised) ui.onNodeWithText(ui.activity.getString(R.string.chat_message_hint, "HydrionHub"), useUnmergedTree = true) else editor
        val fieldLayout = layout(field.assertIsDisplayed())
        assertChatTextStyle(fieldLayout.layoutInput.style, weight = if (raised) 400 else 380)
        assertEquals(1, fieldLayout.lineCount)
        assertFalse(fieldLayout.isLineEllipsized(0))
        assertFalse(fieldLayout.didOverflowHeight)
        assertEquals(fieldLayout.layoutInput.text.length, fieldLayout.getLineEnd(0, true))
        assertTrue("The field must fit to pixel rounding", fieldLayout.getLineRight(0) <= fieldLayout.size.width + 1f)

        fun source(text: String) = ui.onNode(hasText(text) and hasAnyAncestor(hasTestTag("chat-model-source-label")),
            useUnmergedTree = true).assertIsDisplayed()
        val title = source(name)
        val effort = source(level)
        val titleLayout = layout(title)
        val effortLayout = layout(effort)
        assertEquals("Model and effort share the toolbar white", Color.WHITE, titleLayout.layoutInput.style.color.toArgb())
        assertEquals(Color.WHITE, effortLayout.layoutInput.style.color.toArgb())
        assertEquals(14.sp, titleLayout.layoutInput.style.fontSize)
        assertEquals(FontWeight.Medium, titleLayout.layoutInput.style.fontWeight)
        assertEquals(14.sp, effortLayout.layoutInput.style.fontSize)
        assertEquals(FontWeight.Medium, effortLayout.layoutInput.style.fontWeight)
        val screenWidth = ui.activity.resources.configuration.screenWidthDp
        val density = ui.density.density
        val root = ui.onRoot().fetchSemanticsNode().boundsInRoot
        val inset = (if (raised) 12f else 35f) * density
        assertEquals(root.left + inset, shell.left, 1f)
        assertEquals(root.right - inset, shell.right, 1f)
        val trigger = bounds("chat-model-trigger")
        val gear = stickerButton.fetchSemanticsNode().boundsInRoot
        val titleBounds = title.fetchSemanticsNode().boundsInRoot
        val effortBounds = effort.fetchSemanticsNode().boundsInRoot
        val mic = bounds("chat-composer-dictate")
        val send = bounds("chat-composer-send")
        val baseGap = 6f * density
        val labelWidth = bounds("chat-model-source-label").width
        val availableShift = (trigger.width - baseGap - labelWidth).coerceIn(0f, baseGap)
        val micGap = mic.left - effortBounds.right
        assertEquals("Use up to 6dp of spare space before truncating the label", baseGap + availableShift, micGap, 1f)
        if (raised) assertEquals("Full shift on the expanded composer", 12f * density, micGap, 1f)
        assertEquals(48f * density, mic.width, 1f)
        assertEquals(48f * density, send.width, 1f)
        assertTrue(mic.right <= send.left)
        assertEquals(1, titleLayout.lineCount)
        assertEquals(1, effortLayout.lineCount)
        assertTrue(gear.right <= trigger.left && trigger.right <= bounds("chat-composer-dictate").left)
        assertTrue(trigger.left <= titleBounds.left && titleBounds.right <= effortBounds.left && effortBounds.right <= trigger.right)
        val state = if (raised) "expanded" else "parked"
        println("Astra $state: shell=$shell gear=$gear name=$titleBounds effort=$effortBounds trigger=$trigger fieldBox=${field.fetchSemanticsNode().boundsInRoot} " +
            "fieldWidthOverflow=${fieldLayout.didOverflowWidth} fieldHeightOverflow=${fieldLayout.didOverflowHeight} fieldEllipsis=${fieldLayout.isLineEllipsized(0)} fieldEnd=${fieldLayout.getLineEnd(0, true)} " +
            "nameEnd=${titleLayout.getLineEnd(0, true)} effortEnd=${effortLayout.getLineEnd(0, true)} " +
            "nameEllipsis=${titleLayout.isLineEllipsized(0)} effortEllipsis=${effortLayout.isLineEllipsized(0)}")
        assertEquals("$name $level", tag("chat-model-trigger").fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        if (raised || screenWidth >= 375) assertFalse("Model at ${screenWidth}dp", titleLayout.isLineEllipsized(0))
        if (raised || screenWidth >= 360) assertFalse("Effort at ${screenWidth}dp", effortLayout.isLineEllipsized(0))
        assertTrue(titleLayout.getLineEnd(0, true) > 0 && effortLayout.getLineEnd(0, true) > 0)
        capture(if (raised || screenWidth == 320) "astra-$state" else "astra-$state-$screenWidth")
        if (raised) {
            editor.performTextInput("草稿 Draft")
            assertChatTextStyle(layout(editor.assertIsFocused().assertTextEquals("草稿 Draft")).layoutInput.style, weight = 380)
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w393dp-h851dp-night-xhdpi")
    fun orderedGroupsAndTracksUseOnlyTheExistingDraftModes() {
        ui.runOnIdle {
            vm.setSearch("模型内置搜索")
            vm.setImageTool(CUSTOM_IMAGE_TOOL)
        }
        val original = vm.state.value.draft
        tag("header-more").performSemanticsAction(SemanticsActions.OnLongClick)
        ui.onNodeWithText("智能体上下文").assertIsDisplayed()
        ui.onNodeWithText("智能体权限").assertIsDisplayed()
        tag("chat-tools-group:workspace").assertDoesNotExist()
        checkEnvironmentHidden()
        back()
        tag("status-environment").performSemanticsAction(SemanticsActions.OnLongClick)
        tag("chat-tools-group:workspace").assertDoesNotExist()
        ui.onNode(hasText("网络访问") and hasAnyAncestor(hasTestTag("chat-tools-section:workspace")), true).assertIsDisplayed()
        tag("panel-action:Settings").assertIsDisplayed()
        ui.onNodeWithTag("chat-tools-group:shell").assertDoesNotExist()
        ui.onNode(hasTestTag("chat-tools-group:shell") and hasAnyAncestor(hasTestTag("workspace-page")), true)
            .assertDoesNotExist()
        back()
        tag("header-more").performSemanticsAction(SemanticsActions.OnLongClick)
        val order = listOf("shell" to "Oxidane Shell", "agent-tools" to "智能体工具", "web" to "联网搜索", "image" to "图像生成")
        fun group(id: String) = tag("chat-tools-group:$id")
        for ((id, title) in order) {
            group(id).performScrollTo()
            ui.onNode(hasText(title) and hasAnyAncestor(hasTestTag("chat-tools-group:$id")), useUnmergedTree = true).assertIsDisplayed()
        }
        val ys = order.map { drawn("chat-tools-group:" + it.first).top }
        assertTrue("Panel order: $ys", ys.zipWithNext().all { (a, b) -> a < b })

        val rail = tag("chat-tools-track:web").performScrollTo()
        fun verify(mode: String) {
            tag("chat-tools-option:web:$mode").assertIsSelected()
            assertEquals(original.copy(search = mode), ui.runOnIdle { vm.state.value.draft })
        }
        verify("模型内置搜索")
        rail.performTouchInput { click(Offset(4f, centerY)) }
        verify("禁用")
        val trackBounds = bounds("chat-tools-track-fill:web")
        val sampleX = (trackBounds.left + trackBounds.width * .4f).roundToInt()
        val sampleY = (trackBounds.top + 7f * ui.density.density).roundToInt()
        val unselected = windowFrame().getPixel(sampleX, sampleY)
        rail.performTouchInput { down(Offset(width / 6f, centerY)); moveTo(Offset(width / 3f, centerY), 80) }
        try {
            verify("禁用")
            assertNotEquals("Thumb moves behind the labels before commit", unselected, windowFrame().getPixel(sampleX, sampleY))
        } finally {
            rail.performTouchInput { moveTo(center, 100); up() }
        }
        verify("自定义搜索")
        rail.performTouchInput { down(center); moveTo(Offset(right - 6f, centerY)); cancel() }
        verify("自定义搜索")
        tag("chat-tools-option:web:模型内置搜索").performClick()
        verify("模型内置搜索")
        rail.performSemanticsAction(SemanticsActions.SetProgress) { it(1f) }
        verify("自定义搜索")
        val afterSearch = ui.runOnIdle { vm.state.value.draft }
        val imageTrack = tag("chat-tools-track:image").performScrollTo()
        for (id in listOf("web", "image")) {
            val heading = drawn("chat-tools-group:$id")
            val fill = drawn("chat-tools-track-fill:$id")
            assertEquals(heading.left, fill.left, 1f)
            assertEquals(heading.right, fill.right, 1f)
            assertEquals(32f * ui.density.density, fill.height, 1f)
            assertTrue(drawn("chat-tools-track:$id").height >= 48f * ui.density.density)
        }
        capture("compact-tracks")
        tag("chat-tools-option:image:$CUSTOM_IMAGE_TOOL").assertIsSelected()
        imageTrack.performTouchInput { swipe(Offset(right - 3, centerY), Offset(3f, centerY), 220) }
        tag("chat-tools-option:image:禁用").assertIsSelected()
        assertEquals(afterSearch.copy(imageTool = "禁用"), ui.runOnIdle { vm.state.value.draft })
        imageTrack.performSemanticsAction(SemanticsActions.SetProgress) { it(1f) }
        assertEquals(afterSearch, ui.runOnIdle { vm.state.value.draft })
        ui.onAllNodes(hasAnyAncestor(hasTestTag("chat-tools-section:image")) and isSelectable()).assertCountEquals(2)
        rail.performScrollTo()
        val list = tag("chat-tools-page")
        fun scrollY() = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        val oldY = scrollY()
        rail.performTouchInput { swipe(center, center - Offset(0f, height * 2f), 240) }
        assertTrue("Vertical gesture over a rail scrolls the tool list", scrollY() > oldY + 8f)
        assertEquals(afterSearch, ui.runOnIdle { vm.state.value.draft })
        group("web").performScrollTo()
        capture("tools-search-modes")
        back()
        tag("header-more").performSemanticsAction(SemanticsActions.OnLongClick)
        verify("自定义搜索")
        ui.runOnIdle { vm.setSearch("future-preference") }
        for (mode in listOf("禁用", "自定义搜索", "模型内置搜索")) tag("chat-tools-option:web:$mode").assertIsNotSelected()
        tag("chat-tools-track:web").performScrollTo().performTouchInput { click(Offset(5f, centerY)) }
        verify("禁用")
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h740dp-night-xhdpi", fontScale = 1.5f)
    fun longModeLabelsShareOnePaintedTrackAndMoveItsSelection() {
        tag("header-more").performSemanticsAction(SemanticsActions.OnLongClick)
        val rail = tag("chat-tools-track:image").performScrollTo()
        val area = bounds("chat-tools-track-fill:image")
        capture("modes-en-large-start")
        val webHeight = drawn("chat-tools-track-fill:web").height
        assertEquals("Both painted rails accommodate the longest label", webHeight, drawn("chat-tools-track-fill:image").height, 1f)
        val selections = listOf("禁用" to "Off", CUSTOM_IMAGE_TOOL to "Custom image generation")
        val cells = selections.map { (key, label) ->
            val id = "chat-tools-option:image:$key"
            val text = ui.onNode(hasText(label) and hasAnyAncestor(hasTestTag(id)), useUnmergedTree = true)
            val layouts = mutableListOf<TextLayoutResult>()
            text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            val cell = bounds(id)
            val glyphs = text.fetchSemanticsNode().boundsInRoot
            assertTrue("$label text=$glyphs cell=$cell",
                glyphs.left >= cell.left - 1 && glyphs.right <= cell.right + 1 && glyphs.top >= cell.top - 1 &&
                    glyphs.bottom <= cell.bottom + 1)
            assertEquals(label.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
            val frame = windowFrame()
            val ink = layout.layoutInput.style.color.toArgb()
            for (line in 0 until layout.lineCount) {
                assertFalse("Full label on line $line", layout.isLineEllipsized(line))
                val left = (glyphs.left + layout.getLineLeft(line)).roundToInt()
                val right = (glyphs.left + layout.getLineRight(line)).roundToInt()
                val top = (glyphs.top + layout.getLineTop(line)).roundToInt()
                val bottom = (glyphs.top + layout.getLineBottom(line)).roundToInt()
                assertTrue("Line inside its slot", left >= cell.left - 1 && right <= cell.right + 1 && top >= cell.top - 1 && bottom <= cell.bottom + 1)
                assertTrue("Line paints ink in the actual track", (top until bottom).any { y ->
                    (left until right).any { x -> ColorUtils.calculateContrast(ink, frame.getPixel(x, y)) < 1.2 }
                })
            }
            assertEquals(area.top, cell.top, 1f)
            assertEquals(area.bottom, cell.bottom, 1f)
            if (key == CUSTOM_IMAGE_TOOL) assertTrue("Long label wraps at larger font scale", layout.lineCount > 1)
            cell to text
        }
        assertEquals(area.left, cells.first().first.left, 1f)
        assertEquals(cells.first().first.right, cells.last().first.left, 1f)
        assertEquals(area.right, cells.last().first.right, 1f)
        fun fills(): List<Int> {
            ui.waitForIdle()
            val currentArea = bounds("chat-tools-track-fill:image")
            val image = windowFrame()
            val y = (currentArea.top + 3 * ui.density.density).roundToInt()
            val outside = image.getPixel(currentArea.left.roundToInt() - 2, currentArea.center.y.roundToInt())
            val seam = cells.first().first.right.roundToInt()
            for (x in seam - 2..seam + 2) assertNotEquals("No gap through to the panel", outside, image.getPixel(x, currentArea.center.y.roundToInt()))
            return cells.map { (cell, text) ->
                val layouts = mutableListOf<TextLayoutResult>()
                text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val ink = layouts.single().layoutInput.style.color.toArgb()
                val fill = image.getPixel(cell.center.x.roundToInt(), y)
                assertTrue("Label contrast on its painted background", ColorUtils.calculateContrast(ink, fill) >= 4.5)
                fill
            }
        }
        tag("chat-tools-option:image:禁用").assertIsSelected()
        val before = fills()
        assertNotEquals(before.first(), before.last())
        rail.performTouchInput { click(Offset(width * .78f, centerY)) }
        tag("chat-tools-option:image:$CUSTOM_IMAGE_TOOL").assertIsSelected()
        assertEquals(before.reversed(), fills())
        assertEquals(CUSTOM_IMAGE_TOOL, ui.runOnIdle { vm.state.value.draft.imageTool })
        capture("modes-en-large")
        val styles = MessageStyleStore.shared(ui.activity)
        val original = styles.style.value
        try {
            ui.runOnIdle { styles.update { it.copy(tone = MessageTone.Light) } }
            val light = fills()
            assertNotEquals(light.first(), light.last())
            assertNotEquals(before.reversed(), light)
            ui.runOnIdle {
                vm.providers.save(deepSeekProvider, "", null)
                vm.providers.configure(Mode.Chat, deepSeekProvider.models.first().id, emptyMap())
            }
            rail.performScrollTo().assertIsNotEnabled()
            assertNotEquals("Disabled palette stays legible", light, fills())
            ui.runOnIdle { styles.update { original } }
            rail.performScrollTo().assertIsNotEnabled()
            assertNotEquals(before.reversed(), fills())
        } finally {
            ui.runOnIdle { styles.update { original } }
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w393dp-h851dp-night-xhdpi")
    fun searchProviderSettingsRemainReachableWithTheSharedCardCorners() {
        capture("corner-chat")
        ui.onNodeWithContentDescription(ui.activity.getString(R.string.header_sidebar)).performClick()
        tag("drawer-settings").performClick()
        tag("settings-back-circle").assertIsDisplayed()
        capture("corner-settings")
        val label = ui.activity.getString(R.string.settings_web_search)
        val target = hasText(label) and hasClickAction()
        if (ui.onAllNodes(target).fetchSemanticsNodes().isEmpty()) {
            ui.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and hasScrollAction())
                .performScrollToNode(target)
        }
        ui.onNode(target).performScrollTo().performClick()
        val control = ui.onNode(hasText(ui.activity.getString(R.string.search_local_demo)) and isToggleable())
            .assertIsDisplayed()
        val box = control.fetchSemanticsNode().boundsInRoot
        val bitmap = windowFrame()
        val density = host.resources.displayMetrics.density
        val x = box.left.roundToInt()
        val y = (box.top + 3f * density).roundToInt()
        val outside = bitmap.getPixel(x - 3, y)
        val fill = bitmap.getPixel(x + (34 * density).roundToInt(), y)
        assertNotEquals(outside, fill)
        val entrance = (0..(34 * density).roundToInt()).first { bitmap.getPixel(x + it, y) != outside } / density
        // At 3 dp below the top, a 24 dp arc begins at 12.4 dp from the side.
        assertEquals("Painted outer card corner", 12.4f, entrance, 1.8f)
        capture("corner-providers")
        back()
        tag("settings-back-circle").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "en-rUS-w1080dp-h720dp-night-mdpi")
    fun tapOutsideTheCenteredTabletColumnDismissesOnlyThePanel() {
        tag("header-more").performSemanticsAction(SemanticsActions.OnLongClick)
        tag("chat-tools-page").assertIsDisplayed()
        val root = ui.onRoot().fetchSemanticsNode().boundsInRoot
        val farLeft = Offset(root.left + 3f, root.center.y)
        assertTrue(farLeft.x < shell.left)
        tapOutside(farLeft)
        tag("chat-tools-page").assertDoesNotExist()
        editor.assertTextEquals(draft).assertIsNotFocused()
    }
}
