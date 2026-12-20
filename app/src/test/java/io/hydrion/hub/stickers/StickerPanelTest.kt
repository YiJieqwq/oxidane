package io.hydrion.hub.stickers

import android.graphics.Bitmap
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import io.hydrion.hub.MainActivity
import io.hydrion.hub.ui.TouchRecorder
import io.hydrion.hub.R
import io.hydrion.hub.model.ChatSession
import io.hydrion.hub.model.SessionRequest
import io.hydrion.hub.timeline.digest
import io.hydrion.hub.ui.chrome.rememberChatBackdrop
import io.hydrion.hub.ui.conversationColors
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.MessageStyle
import io.hydrion.hub.ui.messages.MessageTone
import io.hydrion.hub.ui.stickers.*
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
class StickerPanelTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val edits = mutableListOf<String>()
    private val haptics = TouchRecorder()
    private val ticks get() = haptics.pulses.count { it == HapticFeedbackType.SegmentTick }
    private val dock = StickerDock()
    private val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }

    @After fun close() = ui.runOnUiThread { owner.viewModelStore.clear() }

    private fun tag(id: String) = ui.onNodeWithTag(id, true)
    private fun bounds(id: String) = tag(id).fetchSemanticsNode().boundsInRoot
    private fun open(rtl: Boolean = false, fontScale: Float = 1f, session: ChatSession? = null): StickerViewModel {
        val thread = session?.state?.value?.current?.id ?: "test"
        val vm = ui.runOnIdle {
            val factory = ViewModelProvider.AndroidViewModelFactory(ui.activity.application)
            ViewModelProvider(owner, factory)[StickerViewModel::class.java]
        }
        ui.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.emoji.isNotEmpty() && !vm.loadingLibrary
        }
        ui.runOnIdle {
            dock.open(0.dp)
            ui.activity.setContent {
                CompositionLocalProvider(
                    LocalViewModelStoreOwner provides owner,
                    LocalHapticFeedback provides haptics,
                    LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                    LocalDensity provides Density(LocalDensity.current.density, fontScale),
                ) {
                    StickerPreviewWindow {
                        StickerPanel(dock, null, Modifier.fillMaxWidth().height(344.dp),
                            edit = { edits.add(it) }, thread = thread,
                            insertSticker = {
                                if (session == null) fail("Unexpected sticker in draft") else session.addSticker(it)
                            }, isCurrent = { true })
                    }
                }
            }
        }
        tag("sticker-panel").assertIsDisplayed()
        return vm
    }

    @Test fun glassSamplesTheTranscriptUnderTheGridAndSolidKeepsItsOwnColour() {
        val glass = mutableStateOf(true)
        val sourceAvailable = mutableStateOf(true)
        val tone = mutableStateOf(MessageTone.Dark)
        val colour = mutableStateOf(Color.Black)
        val striped = mutableStateOf(false)
        ui.runOnIdle {
            dock.open(0.dp)
            ui.activity.setContent {
                CompositionLocalProvider(LocalViewModelStoreOwner provides owner,
                    LocalMessageStyle provides MessageStyle(blueGlassHeader = glass.value, tone = tone.value)) {
                    val backdrop = rememberChatBackdrop().takeIf { sourceAvailable.value }
                    Box(Modifier.fillMaxWidth().height(344.dp)) {
                        Canvas(Modifier.matchParentSize().then(backdrop?.source ?: Modifier)) {
                            drawRect(colour.value)
                            if (striped.value) for (y in 0 until 344 step 4) {
                                drawRect(Color.White, Offset(0f, y.dp.toPx()), Size(size.width, 2.dp.toPx()))
                            }
                        }
                        StickerPanel(dock, backdrop, Modifier.matchParentSize(),
                            edit = {}, thread = "test", isCurrent = { true })
                    }
                }
            }
        }
        fun sample(background: Color, stripes: Boolean = false): List<Color> {
            ui.runOnIdle {
                colour.value = background
                striped.value = stripes
            }
            val image = tag("sticker-panel").captureToImage().toPixelMap()
            val density = ui.density.density
            if (!stripes) {
                val y = (150 * density).roundToInt()
                val palette = conversationColors(tone.value)
                val edge = if (glass.value && sourceAvailable.value) palette.outlineVariant else palette.surfaceContainerLow
                assertEquals("Left edge over $background", edge, image[0, y])
                assertEquals("Right edge over $background", edge, image[image.width - 1, y])
                assertEquals(image[(3 * density).roundToInt(), y], image[(1 * density).roundToInt(), y])
            }
            if (glass.value && !stripes) {
                // Sample the placeholder away from the magnifier, then the empty end of the field.
                val field = bounds("emoji-search").translate(-bounds("sticker-panel").topLeft)
                val y = field.center.y.roundToInt()
                val empty = image[(field.right - 24 * density).roundToInt(), y].luminance()
                val left = (field.left + 42 * density).roundToInt()
                val right = (field.left + 172 * density).roundToInt()
                val radius = (8 * density).roundToInt()
                var legible = 0
                for (x in left until right) for (row in y - radius..y + radius) {
                    val ink = image[x, row].luminance()
                    if ((maxOf(ink, empty) + .05f) / (minOf(ink, empty) + .05f) >= 4.5f) legible++
                }
                assertTrue("Search hint over $background has only $legible strong pixels", legible >= 100)
            }
            // Sample the grid margin, away from the keys, toolbar, and bottom controls.
            return (132..196).map { image[(3 * density).roundToInt(), (it * density).roundToInt()] }
        }

        val dark = sample(Color.Black).first()
        val warm = sample(Color(0xFFEB5466)).first()
        val cool = sample(Color(0xFF2FC8E7)).first()
        val white = sample(Color.White).first()
        val fine = sample(Color.Black, stripes = true).map { it.red }
        // The base is M3 surfaceContainerLow. Measure the transmitted colour independently of that tint.
        val base = conversationColors(MessageTone.Dark).surfaceContainerLow
        assertEquals(base.red * 255, dark.red * 255, 1f)
        assertEquals(base.green * 255, dark.green * 255, 1f)
        assertEquals(base.blue * 255, dark.blue * 255, 1f)
        val bias = dark.blue - dark.red
        assertTrue(warm.red - warm.blue + bias >= .207f)
        assertTrue(cool.blue - cool.red - bias >= .184f)
        assertTrue((white.red - dark.red) * 255 in 47f..55f)
        assertTrue(fine.max() - fine.min() < .02f)
        assertTrue(fine.min() > dark.red && fine.max() < white.red)
        for (mode in MessageTone.entries) {
            ui.runOnIdle { tone.value = mode; glass.value = true; sourceAvailable.value = true }
            if (mode == MessageTone.Light) sample(Color.White)
            ui.runOnIdle { glass.value = false }
            val solid = sample(Color.Black)
            assertEquals(solid, sample(Color.White))
            ui.runOnIdle { glass.value = true; sourceAvailable.value = false }
            assertEquals(solid, sample(Color.Black))
            assertEquals(solid, sample(Color.White))
        }
    }


    @Test fun chatStickerHintAndCodesStayLegibleOverBrightGlass() {
        fillChat(2)
        val entries = ChatStickerStore(ui.activity).list("test")
        val source = mutableStateOf(Color.White)
        ui.runOnIdle {
            dock.open(0.dp)
            dock.tab = StickerTab.Chat
            ui.activity.setContent {
                CompositionLocalProvider(LocalViewModelStoreOwner provides owner,
                    LocalMessageStyle provides MessageStyle(blueGlassHeader = true, tone = MessageTone.Dark)) {
                    val backdrop = rememberChatBackdrop()
                    Box(Modifier.fillMaxWidth().height(344.dp)) {
                        Canvas(Modifier.matchParentSize().then(backdrop?.source ?: Modifier)) { drawRect(source.value) }
                        StickerPanel(dock, backdrop, Modifier.matchParentSize(),
                            edit = { edits.add(it) }, thread = "test", isCurrent = { true })
                    }
                }
            }
        }
        waitForTag("sticker-candidate-0")
        tag("sticker-candidate-0").performClick().assertIsSelected()
        tag("sticker-candidate-1").assertIsNotSelected()
        val labels = listOf(
            tag("sticker-chat-hint"),
            tag("sticker-selection-count"),
            ui.onNodeWithText(ui.activity.getString(R.string.sticker_select_pack), useUnmergedTree = true),
            ui.onNodeWithText(ui.activity.getString(R.string.sticker_deselect_pack), useUnmergedTree = true),
        ) + entries.map { ui.onNodeWithText(it.code, useUnmergedTree = true) }
        for (background in listOf(Color.White, Color(0xFF2FC8E7), Color(0xFFFFF000), Color(0xFFEDEB00))) {
            ui.runOnIdle { source.value = background }
            ui.mainClock.advanceTimeBy(350)
            val frame = tag("sticker-panel").captureToImage().toPixelMap()
            val origin = bounds("sticker-panel").topLeft
            for (label in labels) {
                val box = label.fetchSemanticsNode().boundsInRoot.translate(-origin)
                // The selected tile has a blue overlay. Read each background beside its own text.
                val paper = frame[box.left.roundToInt() - 3, box.center.y.roundToInt()].luminance()
                var strong = 0
                for (x in box.left.roundToInt() until box.right.roundToInt()) {
                    for (y in box.top.roundToInt() until box.bottom.roundToInt()) {
                        if ((frame[x, y].luminance() + .05f) / (paper + .05f) >= 4.5f) strong++
                    }
                }
                assertTrue("Too few legible pixels ($strong) at $box over $background", strong >= 100)
            }
        }
    }

    @Test fun squareKeysWholeCategoriesAndFullSizeFooterTargets() {
        open()
        assertBackspaceCentered()
        val density = ui.density.density
        val first = ui.onAllNodesWithTag("emoji-😂", true).onFirst().fetchSemanticsNode().boundsInRoot
        assertEquals(first.width, first.height, 1f)
        assertEquals(390f * density / 8, first.width, 1f)
        assertEquals(36f * density, bounds("emoji-search").height, 1f)
        val width = bounds("emoji-group-0").width
        for (index in 0..9) assertEquals(width, bounds("emoji-group-$index").width, 1f)
        for (id in listOf("sticker-tab-Emoji", "sticker-tab-Stickers", "sticker-tab-Chat", "sticker-corner")) {
            assertEquals(48f * density, bounds(id).height, 1f)
        }
        tag("sticker-tab-GIFs").assertDoesNotExist()
    }

    @Test fun footerHasOneContinuousPillWithAnInsetSelectionAndRoundActionInBothFinishes() {
        data class Footer(val tab: StickerTab, val glass: Boolean = true, val source: Boolean = true)
        val cases = listOf(Footer(StickerTab.Emoji, glass = false), Footer(StickerTab.Emoji, source = false)) +
            StickerTab.entries.map { Footer(it) }
        val state = mutableStateOf(MessageTone.Dark to cases.first())
        val gray = Color(0xFF808080)
        ui.runOnIdle {
            ui.activity.setContent {
                val (tone, footer) = state.value
                key(state.value) {
                    val style = MessageStyle(tone = tone, blueGlassHeader = footer.glass)
                    CompositionLocalProvider(LocalMessageStyle provides style) {
                        val backdrop = rememberChatBackdrop().takeIf { footer.source }
                        val pager = rememberPagerState(initialPage = footer.tab.ordinal) { StickerTab.entries.size }
                        MaterialTheme(colorScheme = conversationColors(tone)) {
                            Box(Modifier.fillMaxWidth()) {
                                Canvas(Modifier.matchParentSize().then(backdrop?.source ?: Modifier)) { drawRect(gray) }
                                PanelFooter(pager, backdrop, remember { PanelScroll() }, false, {}, {}, Modifier)
                            }
                        }
                    }
                }
            }
        }
        fun px(dp: Int) = (dp * ui.density.density).roundToInt()
        for (tone in MessageTone.entries) for (footer in cases) {
            ui.runOnIdle { state.value = tone to footer }
            val sampled = footer.glass && footer.source
            val palette = conversationColors(tone)
            val base = if (tone == MessageTone.Dark) palette.surfaceContainerHigh else palette.surface
            val edge = if (sampled) palette.outlineVariant else base
            val middle = tag("sticker-tab-Stickers").captureToImage().toPixelMap()
            val face = middle[middle.width / 2, px(10)]
            // The backing spans both seams. The outline belongs to the group, never to each tab.
            assertEquals(face, middle[px(1), px(24)])
            assertEquals(face, middle[middle.width - px(1), px(24)])
            if (!sampled) assertEquals(base, face)
            else assertTrue(if (tone == MessageTone.Dark) face.red > base.red else face.red < base.red)
            for (item in StickerTab.entries) {
                val cell = if (item == StickerTab.Stickers) middle else tag("sticker-tab-$item").captureToImage().toPixelMap()
                val x = cell.width / 2
                assertEquals(gray, cell[x, px(7)])
                assertEquals(edge, cell[x, px(8)])
                assertEquals(edge, cell[x, px(40) - 1])
                assertEquals(face, cell[x, px(10)])
                assertEquals(face, cell[x, px(38)])
                assertEquals(gray, cell[x, px(41)])
                val lift = (cell[x, px(13)].red - face.red) * 255
                val selected = (palette.onSurface.red - face.red) * .09f * 255
                assertEquals(if (item == footer.tab) selected else 0f, lift, 2f)
            }
            val circle = tag("sticker-corner").captureToImage().toPixelMap()
            // At 3x the 0.5 dp stroke rounds up to two pixels. Stay inside the antialiased outer arc.
            assertEquals(edge, circle[px(6) + 1, px(24)])
            assertEquals(edge, circle[px(42) - 2, px(24)])
            assertEquals(gray, circle[px(24), px(5)])
            assertEquals(face, circle[px(24), px(8)])
            assertEquals(gray, circle[px(10), px(10)])
            assertEquals(face, circle[px(13), px(13)])
        }
    }

    // Measure the visible strokes inside the circle, excluding the grid.
    private fun assertBackspaceCentered() {
        val pixels = tag("sticker-corner").captureToImage().toPixelMap()
        val density = ui.density.density
        val background = pixels[pixels.width / 2, (12 * density).roundToInt()].red
        var ink = 0f
        var moment = Offset.Zero
        for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
            val dp = Offset(x + .5f - pixels.width / 2f, y + .5f - pixels.height / 2f) / density
            if (dp.getDistanceSquared() > 15f * 15f) continue
            val weight = kotlin.math.abs(pixels[x, y].red - background)
            moment += dp * weight
            ink += weight
        }
        assertTrue(ink > 0f)
        assertEquals("Backspace horizontal offset in dp", 0f, moment.x / ink, .35f)
        assertEquals("Backspace vertical offset in dp", 0f, moment.y / ink, .35f)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h568dp-night-xhdpi")
    fun narrowCategoryStripScrollsIndependentlyOfPages() {
        open()
        val width = bounds("emoji-group-0").width
        for (index in 0..7) assertEquals(width, bounds("emoji-group-$index").width, 1f)
        tag("emoji-group-8").assertIsNotDisplayed()
        tag("emoji-group-strip").performTouchInput { swipeLeft() }
        assertEquals(0, ticks)
        tag("emoji-group-9").assertIsDisplayed().performClick().assertIsSelected()
        assertEquals(1, ticks)
        assertEquals(StickerTab.Emoji, dock.tab)
        tag("emoji-group-strip").performTouchInput { swipeRight() }
        tag("emoji-group-0").performClick()
        tag("emoji-search").assertIsDisplayed()
        assertEquals(2, ticks)
        assertTrue(edits.isEmpty())
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h568dp-night-xhdpi")
    fun narrowRtlSwipeKeepsTheThreeTabsAndBackspaceSeparateAtLargeType() {
        fillChat(2)
        open(rtl = true, fontScale = 1.4f)
        assertBackspaceCentered()
        assertTrue(bounds("sticker-corner").right <= bounds("sticker-tab-Chat").left)
        assertTrue(bounds("sticker-tab-Stickers").right <= bounds("sticker-tab-Emoji").left)
        tag("emoji-grid").performTouchInput { swipeRight() }
        tag("sticker-tab-Stickers").assertIsSelected()
        tag("sticker-grid").performTouchInput { swipeRight() }
        tag("sticker-tab-Chat").assertIsSelected()
        waitForTag("sticker-candidate-0")
        assertStagingIdle(2)
        tag("sticker-chat-multi").assert(hasAnyDescendant(hasText("Multi-select"))).performTouchInput { click() }
        tag("sticker-selection-count").assertTextEquals("0/2")
        tag("sticker-candidate-0").performTouchInput { click() }.assertIsOn()
        tag("sticker-preview-atlas").assert(hasAnyDescendant(hasText("Enable"))).performTouchInput { click() }
        waitForTag("sticker-atlas")
        tag("sticker-export-atlas").assertIsDisplayed().assertIsEnabled()
        tag("sticker-enable").assertIsDisplayed().assertIsEnabled()
        ui.onNodeWithText("Export atlas", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("Register", useUnmergedTree = true).assertIsDisplayed()
        tag("sticker-preview-status").assertTextEquals(ui.activity.getString(R.string.sticker_atlas_actions))
        tag("sticker-sheet-close").performClick()
        assertTrue(ChatStickerStore(ui.activity).list("test").all { it.sheet == null && !it.enabled })
        tag("sticker-chat-cancel").performClick()
        tag("sticker-tab-Emoji").performTouchInput { click() }.assertIsSelected()
        assertTrue(edits.isEmpty())
    }

    @Test fun immediatePackActionsRemainReachableOverTheExportNotice() {
        fillChat(1)
        val vm = open()
        tag("sticker-tab-Stickers").performClick()
        ui.runOnIdle { vm.alert(R.string.sticker_saved) }
        ui.onNodeWithText(ui.activity.getString(R.string.sticker_saved)).assertIsDisplayed()
        ui.onNodeWithContentDescription(ui.activity.getString(R.string.sticker_manage))
            .performTouchInput { click(center) }
        ui.onNodeWithText(ui.activity.getString(R.string.sticker_zip)).assertIsDisplayed()
        assertTrue(edits.isEmpty())
    }

    @Test fun sidewaysDragChangesPagesWithoutTypingAndEachPageKeepsItsPosition() {
        open()
        tag("emoji-group-3").performClick().assertIsSelected()
        assertEquals(1, ticks)
        tag("emoji-grid").performTouchInput { swipeLeft() }
        tag("sticker-tab-Stickers").assertIsSelected()
        tag("sticker-add").assertDoesNotExist()
        tag("sticker-import").assertDoesNotExist()
        tag("sticker-pack-0").assertIsDisplayed()
            .assert(hasAnyDescendant(hasContentDescription(ui.activity.getString(R.string.sticker_local))))
        tag("sticker-pack-1").assertIsDisplayed()
            .assert(hasAnyDescendant(hasContentDescription(ui.activity.getString(R.string.sticker_library_favorites))))
        tag("sticker-corner").assertIsDisplayed()
        assertEquals(StickerTab.Stickers, dock.tab)
        assertEquals(2, ticks)
        tag("sticker-pages").performTouchInput { swipeRight() }
        tag("emoji-group-3").assertIsSelected()
        tag("sticker-tab-Emoji").assertIsSelected()
        assertEquals(StickerTab.Emoji, dock.tab)
        assertEquals(3, ticks)
        assertTrue(edits.isEmpty())
    }

    @Test fun tabFeedbackIgnoresReselectionAbortedSwipesAndProgrammaticJumps() {
        open()
        tag("sticker-tab-Emoji").performTouchInput { click() }.assertIsSelected()
        tag("emoji-group-0").performClick().assertIsSelected()
        tag("sticker-pages").performTouchInput {
            swipe(center, center - Offset(width * .08f, 0f), 500)
        }
        tag("sticker-tab-Emoji").assertIsSelected()
        assertEquals(0, ticks)
        ui.mainClock.autoAdvance = false
        try {
            tag("sticker-tab-Chat").performTouchInput { click() }
            ui.mainClock.advanceTimeBy(32)
            ui.waitForIdle()
            assertEquals("Tap feedback must precede the page animation settling", 1, ticks)
        } finally {
            ui.mainClock.autoAdvance = true
        }
        tag("sticker-tab-Chat").assertIsSelected()
        assertEquals(1, ticks)
        tag("sticker-tab-Chat").performClick().assertIsSelected()
        waitForTag("sticker-chat-browse")
        tag("sticker-chat-browse").performClick()
        tag("sticker-tab-Stickers").assertIsSelected()
        assertEquals(1, ticks)
        tag("sticker-pack-1").performClick().assertIsSelected()
        assertEquals(2, ticks)
        tag("sticker-pack-1").performClick().assertIsSelected()
        assertEquals(2, ticks)
        tag("sticker-pack-2").performClick().assertIsSelected()
        tag("sticker-pack-1").assertIsNotSelected()
        assertEquals(3, ticks)
        assertTrue(edits.isEmpty())
    }

    @Test fun verticalBrowsingHidesTheFloatingControlsAndReversingRestoresThem() {
        open()
        tag("emoji-grid").performTouchInput {
            swipe(Offset(centerX, height * .7f), Offset(centerX, height * .14f), 350)
        }
        tag("sticker-tab-Emoji").assertDoesNotExist()
        tag("sticker-corner").assertDoesNotExist()
        tag("emoji-group-strip").assertIsNotDisplayed()
        tag("emoji-grid").performTouchInput {
            swipe(Offset(centerX, height * .15f), Offset(centerX, height * .85f), 350)
        }
        tag("sticker-tab-Emoji").assertIsDisplayed()
        tag("sticker-corner").assertIsDisplayed()
        tag("emoji-group-strip").assertIsDisplayed()
        assertTrue(edits.isEmpty())
    }

    @Test fun holdRepeatsBackspaceButReleaseCancelAndLeavingTheKeyStopIt() {
        open()
        val key = tag("sticker-corner")
        key.performTouchInput { click() }
        assertEquals(listOf(""), edits)
        ui.mainClock.autoAdvance = false
        try {
            key.performTouchInput { down(center) }
            ui.mainClock.advanceTimeBy(280)
            assertEquals(1, edits.size)
            ui.mainClock.advanceTimeBy(130)
            assertEquals(2, edits.size)
            ui.mainClock.advanceTimeBy(490)
            val afterHold = edits.size
            assertTrue("Only $afterHold erase events", afterHold >= 5)
            key.performTouchInput { up() }
            ui.mainClock.advanceTimeBy(500)
            assertEquals(afterHold, edits.size)
            key.performTouchInput { down(center); cancel() }
            key.performTouchInput { down(center); moveTo(Offset(-width.toFloat(), centerY)) }
            ui.mainClock.advanceTimeBy(750)
            key.performTouchInput { up() }
            assertEquals(afterHold, edits.size)
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    @Test fun secondFingerOnTheGridCancelsAHeldBackspaceEvenAfterItLifts() {
        open()
        val panel = tag("sticker-panel")
        val corner = bounds("sticker-corner").center - bounds("sticker-panel").topLeft
        ui.mainClock.autoAdvance = false
        try {
            panel.performTouchInput {
                down(0, corner)
                down(1, Offset(centerX, height * .54f))
                up(1)
            }
            ui.mainClock.advanceTimeBy(720)
            panel.performTouchInput { up(0) }
            assertFalse(edits.contains(""))
        } finally {
            ui.mainClock.autoAdvance = true
        }
        tag("sticker-corner").performClick()
        assertEquals(1, edits.count { it.isEmpty() })
    }

    @Test fun searchClearAndBackNeverEditTheMessage() {
        open()
        tag("emoji-search").performClick()
        tag("emoji-query").performTextInput("xyzxyz-no-match")
        ui.onNodeWithText(ui.activity.getString(R.string.sticker_empty_search)).assertIsDisplayed()
        tag("emoji-clear").performClick()
        tag("emoji-clear").assertDoesNotExist()
        tag("emoji-query").assertIsFocused().performTextInput("熊猫")
        ui.onNode(hasTestTag("emoji-🐼") and hasAnyAncestor(hasTestTag("emoji-results")), true).assertIsDisplayed()
        tag("emoji-search-back").performClick()
        tag("emoji-query").assertDoesNotExist()
        assertTrue(edits.isEmpty())
    }

    @Test fun shelfScrollUpdatesTheSelectedPackAndShortLastPackCanAlign() {
        val store = StickerStore(ui.activity)
        val data = ByteArrayOutputStream().apply {
            Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, this)
        }.toByteArray()
        repeat(2) { pack ->
            repeat(6) { i ->
                store.install(Sticker(digest("$pack-$i".toByteArray()), digest("$pack".toByteArray()), "Pack $pack",
                    i + 1, "", StickerFormat.Png, 32, 32, data.size), data, null)
            }
        }
        open()
        tag("sticker-tab-Stickers").performClick()
        tag("sticker-pack-3").assertIsSelected()
        assertEquals(1, ticks)
        val grid = tag("sticker-grid")
        val top = bounds("sticker-saved-0").top
        assertEquals(ui.density.density * 82f, bounds("sticker-saved-5").top - top, 1f)
        grid.performTouchInput { swipe(Offset(centerX, height * .8f), Offset(centerX, height * .05f), 220) }
        tag("sticker-pack-4").assertIsSelected()
        assertEquals(top, bounds("sticker-saved-0").top, 1f)
        tag("sticker-pack-4").performClick().assertIsSelected()
        assertEquals(1, ticks)
        tag("sticker-pack-3").performClick().assertIsSelected()
        assertEquals(2, ticks)
        tag("sticker-tab-Emoji").assertIsDisplayed()
        assertEquals(top, bounds("sticker-saved-0").top, 1f)
        assertTrue(edits.isEmpty())
    }

    private fun startLibraryBatch(
        count: Int = 10, queued: Int? = null, rtl: Boolean = false, recent: List<Int> = emptyList(),
    ): List<Sticker> {
        val store = StickerStore(ui.activity)
        val items = List(count) { i ->
            val bitmap = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.rgb(36 + i, 96, 152))
            val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
            bitmap.recycle()
            val item = Sticker(digest(bytes), "batch", "Tiles", i + 1, if (i % 2 == 0) "🦊" else "🐱",
                StickerFormat.Png, 24, 24, bytes.size)
            store.install(item, bytes, null)
        }
        if (recent.isNotEmpty()) {
            ui.activity.getSharedPreferences("sticker-keyboard", 0).edit()
                .putString("stickers", recent.joinToString(" ") { items[it].key }).apply()
        }
        if (queued != null) ChatStickerStore(ui.activity).add("test", items[queued])
        open(rtl = rtl)
        tag("sticker-tab-Stickers").performClick()
        waitForTag(if (queued == null) "sticker-saved-0" else "queued-sticker-saved-$queued")
        tag("sticker-library-multi").performTouchInput { click() }
        tag("sticker-batch-apply").assertIsNotEnabled()
        return items
    }

    private fun cellPoint(index: Int) = bounds("sticker-saved-$index").center - bounds("sticker-grid").topLeft

    private fun holdInBatch(index: Int, action: SemanticsNodeInteraction.() -> Unit) {
        val start = cellPoint(index)
        val grid = tag("sticker-grid")
        ui.mainClock.autoAdvance = false
        try {
            grid.performTouchInput { down(start) }
            ui.mainClock.advanceTimeBy(620)
            tag("sticker-peek").assertDoesNotExist()
            grid.action()
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    private fun SemanticsNodeInteraction.moveOver(index: Int) {
        val target = cellPoint(index)
        performTouchInput { moveTo(target) }
        ui.mainClock.advanceTimeBy(32)
        ui.waitForIdle()
        ui.mainClock.advanceTimeByFrame()
    }

    private fun assertBatch(vararg selected: Int) {
        tag("sticker-peek").assertDoesNotExist()
        assertSelectionLocked(StickerTab.Stickers)
        repeat(10) { i ->
            val cell = tag("sticker-saved-$i")
            if (i in selected) cell.assertIsOn() else cell.assertIsOff()
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h568dp-night-xhdpi")
    fun batchPillKeepsAirAboveAndBelowSingleAndDoubleDigitCounts() {
        startLibraryBatch()
        val first = bounds("sticker-saved-0")
        val density = ui.density.density
        fun checkPill() {
            val button = bounds("sticker-batch-apply")
            val panel = bounds("sticker-panel")
            val pixels = tag("sticker-panel").captureToImage().toPixelMap()
            assertEquals(36f * density, button.height, 1f)
            assertEquals(bounds("sticker-batch-cancel").center.y, button.center.y, 1f)
            assertEquals(first, bounds("sticker-saved-0"))
            val left = (button.left - panel.left).roundToInt()
            val center = (button.center.x - panel.left).roundToInt()
            for (edge in listOf(button.top + 1.5f * density, button.bottom - 1.5f * density)) {
                val y = (edge - panel.top).roundToInt()
                assertEquals("Panel background must show at both edges", pixels[left, y], pixels[center, y])
            }
            val inside = (button.top - panel.top + 5 * density).roundToInt()
            assertNotEquals(pixels[left, inside], pixels[center, inside])
        }
        checkPill()
        tag("sticker-saved-0").performClick()
        checkPill()
        for (i in 1..9) tag("sticker-saved-$i").performClick()
        tag("sticker-batch-apply").assertIsEnabled()
        checkPill()
    }

    @Test fun batchPillUpperInsetAcceptsATap() = tapBatchEdge(top = true)
    @Test fun batchPillLowerInsetAcceptsATapInRtl() = tapBatchEdge(top = false)

    private fun tapBatchEdge(top: Boolean) {
        val items = startLibraryBatch(rtl = !top)
        tag("sticker-saved-2").performTouchInput { click() }
        tag("sticker-batch-apply").assertIsEnabled()
        val button = bounds("sticker-batch-apply")
        val y = if (top) button.top + ui.density.density else button.bottom - ui.density.density
        ui.onRoot().performTouchInput { click(Offset(button.center.x, y)) }
        waitForTag("sticker-candidate-0")
        assertEquals(listOf(items[2].key), ChatStickerStore(ui.activity).list("test").map { it.key })
    }

    @Test fun libraryDragFillsSkippedCellsAndRetracesFromTheOriginalSelection() {
        val items = startLibraryBatch(queued = 4)
        val book = ChatStickerStore(ui.activity)
        tag("sticker-saved-4").assertIsEnabled()
        tag("sticker-saved-8").performTouchInput { click() }.assertIsOn()
        tag("sticker-saved-4").assertIsNotEnabled()
        holdInBatch(1) {
            // One move crosses a line break and a sticker already in this chat.
            moveOver(9)
            assertBatch(1, 2, 3, 5, 6, 7, 8, 9)
            moveOver(5)
            assertBatch(1, 2, 3, 5, 8)
            performTouchInput { up() }
        }
        assertBatch(1, 2, 3, 5, 8)
        // Starting on a check removes only that range. Retracing restores earlier checks.
        holdInBatch(3) {
            moveOver(8)
            assertBatch(1, 2)
            moveOver(5)
            performTouchInput { up() }
        }
        assertBatch(1, 2, 8)
        assertEquals(listOf(items[4].key), book.list("test").map { it.key })
        tag("sticker-batch-apply").performTouchInput { click() }
        waitForTag("sticker-candidate-3")
        tag("sticker-selection-count").assertTextEquals("3/4")
        val staged = book.list("test")
        assertEquals(listOf(4, 8, 1, 2).map { items[it].key }, staged.map { it.key })
        assertTrue(staged.none { it.enabled || it.sheet != null })
        assertTrue(edits.isEmpty())
    }

    @Test fun libraryDragCancellationAndASecondFingerOnApplyCannotStageAnything() {
        val items = startLibraryBatch()
        tag("sticker-saved-2").performTouchInput { click() }
        holdInBatch(0) {
            moveOver(3)
            assertBatch(0, 1, 2, 3)
            performTouchInput { cancel() }
        }
        assertBatch(2)
        holdInBatch(0) {
            moveOver(3)
            val apply = bounds("sticker-batch-apply").center - bounds("sticker-grid").topLeft
            val next = cellPoint(6)
            performTouchInput {
                down(1, apply)
                up(1)
                moveTo(next)
                up(0)
            }
        }
        assertBatch(2)
        tag("sticker-batch-cancel").performTouchInput { click() }
        // Exiting the batch restores the usual hold-and-slide preview.
        val root = ui.onRoot()
        val origin = root.fetchSemanticsNode().boundsInRoot.topLeft
        val first = bounds("sticker-saved-0").center - origin
        val second = bounds("sticker-saved-1").center - origin
        ui.mainClock.autoAdvance = false
        try {
            root.performTouchInput { down(first) }
            ui.mainClock.advanceTimeBy(620)
            tag("sticker-peek-emoji").assertTextEquals(items[0].emoji)
            root.performTouchInput { moveTo(second) }
            ui.mainClock.advanceTimeBy(32)
            ui.waitForIdle()
            ui.mainClock.advanceTimeBy(96)
            tag("sticker-peek-emoji").assertTextEquals(items[1].emoji)
            root.performTouchInput { up() }
        } finally {
            ui.mainClock.autoAdvance = true
        }
        tag("sticker-peek").assertDoesNotExist()
        assertTrue(ChatStickerStore(ui.activity).list("test").isEmpty())
        assertTrue(edits.isEmpty())
    }

    @Test fun libraryDragAcrossTheRecentAndOriginalRowsAddsEachStickerOnlyOnce() {
        val items = startLibraryBatch(recent = listOf(1, 0))
        val target = bounds("sticker-saved-3-2").center - bounds("sticker-grid").topLeft
        holdInBatch(0) { performTouchInput { moveTo(target); up() } }
        for (index in 0..1) {
            tag("sticker-saved-$index").assertIsOn()
            tag("sticker-saved-3-$index").assertIsOn()
        }
        tag("sticker-saved-3-2").assertIsOn()
        tag("sticker-saved-3-3").assertIsOff()
        tag("sticker-batch-apply").performClick()
        waitForTag("sticker-candidate-2")
        assertEquals(listOf(1, 0, 2).map { items[it].key }, ChatStickerStore(ui.activity).list("test").map { it.key })
        assertTrue(edits.isEmpty())
    }

    @Test fun libraryDragCanEndBeyondAShortLastRowButCannotStartInTheGap() {
        startLibraryBatch(count = 7)
        val gap = Offset(cellPoint(4).x, cellPoint(6).y)
        val grid = tag("sticker-grid")
        grid.performTouchInput { down(gap); advanceEventTime(620); up() }
        tag("sticker-batch-apply").assertIsNotEnabled()
        holdInBatch(0) { performTouchInput { moveTo(gap); up() } }
        repeat(7) { tag("sticker-saved-$it").assertIsOn() }
        assertTrue(ChatStickerStore(ui.activity).list("test").isEmpty())
    }

    @Test fun libraryDragInterruptedByPauseCannotBecomeAClickOnReturn() {
        startLibraryBatch()
        tag("sticker-saved-7").performTouchInput { click() }
        fun interrupt() {
            ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        }
        holdInBatch(1) {
            assertBatch(1, 7)
            interrupt()
            performTouchInput { up() }
        }
        assertBatch(7)
        // Losing the window between down and recognition should cancel the tap too.
        val start = cellPoint(0)
        val grid = tag("sticker-grid")
        grid.performTouchInput { down(start) }
        interrupt()
        grid.performTouchInput { up() }
        assertBatch(7)
        tag("sticker-saved-1").performTouchInput { click() }
        assertBatch(1, 7)
        assertTrue(ChatStickerStore(ui.activity).list("test").isEmpty())
    }

    @Test fun libraryDragBackwardsInRtlStartsAtThePhysicalTileAndKeepsPickOrder() {
        val items = startLibraryBatch(rtl = true)
        assertTrue(cellPoint(0).x > cellPoint(4).x)
        holdInBatch(6) {
            assertBatch(6)
            moveOver(1)
            assertBatch(1, 2, 3, 4, 5, 6)
            moveOver(4)
            performTouchInput { up() }
        }
        assertBatch(4, 5, 6)
        tag("sticker-batch-apply").performTouchInput { click() }
        waitForTag("sticker-candidate-2")
        assertEquals(listOf(6, 5, 4).map { items[it].key }, ChatStickerStore(ui.activity).list("test").map { it.key })
        assertTrue(edits.isEmpty())
    }

    private fun assertSelectionLocked(tab: StickerTab) {
        tag("sticker-tab-Chat").assertDoesNotExist()
        tag("sticker-tab-Stickers").assertDoesNotExist()
        tag("sticker-tab-Emoji").assertDoesNotExist()
        tag("sticker-corner").assertDoesNotExist()
        assertEquals(tab, dock.tab)
    }

    @Test fun libraryMultiSelectLocksBeforeTheFirstPickAndRestoresPagingAfterExit() {
        startLibraryBatch(count = 30)
        val grid = tag("sticker-grid")
        assertSelectionLocked(StickerTab.Stickers)
        val start = cellPoint(9)
        grid.performTouchInput { swipe(start, Offset(start.x, 0f), 140) }
        assertSelectionLocked(StickerTab.Stickers)
        tag("sticker-saved-0").assertIsNotDisplayed()
        tag("sticker-batch-apply").assertIsNotEnabled()
        grid.performScrollToIndex(0)
        val right = cellPoint(4)
        val left = cellPoint(0)
        grid.performTouchInput { swipe(right, left, 160) }
        assertSelectionLocked(StickerTab.Stickers)
        grid.performTouchInput { swipe(left, right, 160) }
        assertSelectionLocked(StickerTab.Stickers)
        tag("sticker-batch-apply").assertIsNotEnabled()
        holdInBatch(2) { performTouchInput { up() } }
        assertBatch(2)
        assertSelectionLocked(StickerTab.Stickers)
        tag("sticker-batch-cancel").performClick()
        tag("sticker-tab-Stickers").assertIsDisplayed().assertIsSelected()
        grid.performTouchInput { swipe(right, left, 160) }
        tag("sticker-tab-Chat").assertIsSelected()
        assertTrue(ChatStickerStore(ui.activity).list("test").isEmpty())
        assertTrue(edits.isEmpty())
    }

    @Test fun libraryDragScrollsWhileStationaryAtEitherEdgeAndKeepsTheAnchor() {
        startLibraryBatch(count = 30)
        val first = cellPoint(0)
        val inset = 8 * ui.density.density
        holdInBatch(0) {
            performTouchInput { moveTo(Offset(first.x, height - inset)) }
            ui.mainClock.advanceTimeBy(2_500)
            tag("sticker-saved-25").assertIsDisplayed().assertIsOn()
            tag("sticker-tab-Stickers").assertDoesNotExist()
            performTouchInput { moveTo(Offset(first.x, inset)) }
            ui.mainClock.advanceTimeBy(2_500)
            assertEquals(first.y, cellPoint(0).y, 1f)
            performTouchInput { moveTo(first); up() }
        }
        assertBatch(0)
        assertSelectionLocked(StickerTab.Stickers)
        tag("sticker-batch-cancel").performTouchInput { click() }
        tag("sticker-tab-Stickers").assertIsDisplayed()
        assertTrue(ChatStickerStore(ui.activity).list("test").isEmpty())
    }

    private fun fillChat(count: Int, thread: String = "test") {
        val store = StickerStore(ui.activity)
        val book = ChatStickerStore(ui.activity)
        repeat(count) { i ->
            val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.rgb(50 + i, 82, 169))
            val data = ByteArrayOutputStream().apply { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, this)) }.toByteArray()
            val item = store.install(Sticker(digest(data), "pack-${i % 2}", "Sample", i + 1, "", StickerFormat.Png,
                32, 32, data.size), data, null)
            book.add(thread, item)
        }
    }

    private fun waitForTag(id: String) {
        ui.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            ui.onAllNodesWithTag(id, true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun stagingKeepsFooterHiddenThroughBothScrollDirectionsAndDeselectingLastItem() {
        fillChat(32)
        open()
        tag("sticker-tab-Chat").performClick()
        waitForTag("sticker-candidate-0")
        tag("sticker-chat-multi").performClick()
        assertSelectionLocked(StickerTab.Chat)
        val grid = tag("sticker-chat-grid")
        grid.performTouchInput { swipeRight(durationMillis = 150) }
        assertSelectionLocked(StickerTab.Chat)
        tag("sticker-selection-count").assertTextEquals("0/32")
        tag("sticker-candidate-0").performClick().assertIsOn()
        grid.performTouchInput { swipeUp(durationMillis = 175) }
        tag("sticker-candidate-0").assertIsNotDisplayed()
        assertSelectionLocked(StickerTab.Chat)
        grid.performTouchInput { swipeDown(durationMillis = 175) }
        assertSelectionLocked(StickerTab.Chat)
        grid.performScrollToIndex(0)
        tag("sticker-candidate-0").assertIsOn().performClick().assertIsOff()
        tag("sticker-selection-count").assertTextEquals("0/32")
        assertSelectionLocked(StickerTab.Chat)
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        assertStagingIdle(32)
        tag("sticker-tab-Chat").assertIsDisplayed().assertIsSelected()
        grid.performTouchInput { swipeRight(durationMillis = 150) }
        tag("sticker-tab-Stickers").assertIsSelected()
    }

    private fun assertStagingIdle(total: Int) {
        tag("sticker-chat-total").assertIsDisplayed().assertTextEquals(total.toString())
        tag("sticker-chat-multi").assertIsDisplayed().assertHasClickAction()
        tag("sticker-selection-count").assertDoesNotExist()
        tag("sticker-unqueue").assertDoesNotExist()
        tag("sticker-preview-atlas").assertDoesNotExist()
    }

    @Test @Config(qualifiers = "zh-rCN-w360dp-h720dp-night-xxhdpi")
    fun libraryAndConversationKeepFiveColumnsAtThePhoneBreakpoint() {
        fillChat(10)
        open()
        tag("sticker-tab-Stickers").performClick()
        waitForTag("sticker-saved-4")
        val centres = List(5) { bounds("sticker-saved-$it").center.x }
        tag("sticker-tab-Chat").performClick()
        waitForTag("sticker-candidate-4")
        assertStagingIdle(10)
        // The fixture alternates two packs that share their display name.
        // Each gets its own five-column row without changing the stickers' identities.
        tag("sticker-chat-pack-0").assertIsSelected()
        tag("sticker-chat-pack-1").assertIsNotSelected()
        centres.forEachIndexed { index, centre ->
            assertEquals(centre, bounds("sticker-candidate-${2 * index}").center.x, 1f)
            assertEquals(centre, bounds("sticker-candidate-${2 * index + 1}").center.x, 1f)
        }
        assertTrue(bounds("sticker-candidate-8").bottom < bounds("sticker-candidate-1").top)
        tag("sticker-chat-pack-1").performClick().assertIsSelected()
        tag("sticker-candidate-1").assertIsDisplayed().assert(!isToggleable())
        tag("sticker-chat-pack-0").performClick().assertIsSelected()
        tag("sticker-candidate-0").assertIsDisplayed().assert(!isToggleable())
        assertTrue(edits.isEmpty())
    }

    @Test fun stagingSortsWithinEachPackAndPackSelectionAppendsInVisualOrderAfterManualPicks() {
        val store = StickerStore(ui.activity)
        val book = ChatStickerStore(ui.activity)
        val order = listOf("Z" to 32, "A" to 5, "Z" to 5, "A" to 32, "Z" to 1, "A" to 1)
        val items = order.mapIndexed { index, (pack, slot) ->
            val bitmap = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.rgb(50 + index, 82, 169))
            val bytes = ByteArrayOutputStream().apply { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, this)) }
                .toByteArray()
            bitmap.recycle()
            store.install(Sticker(digest(bytes), pack, "Pack $pack", slot, "", StickerFormat.Png, 24, 24,
                bytes.size), bytes, null)
        }
        assertEquals(6, book.addAll("test", items))
        val codes = listOf("01-032", "02-005", "01-005", "02-032", "01-001", "02-001")
        assertEquals(codes, book.list("test").map { it.code })
        open()
        tag("sticker-tab-Chat").performClick()
        waitForTag("sticker-candidate-0")
        tag("sticker-chat-multi").performClick()
        // The tags still refer to the original shelf rows. Only the visual order changes.
        fun row(vararg indices: Int) = indices.map { i ->
            val id = "sticker-candidate-$i"
            tag(id).assertIsDisplayed().assert(hasAnyDescendant(hasText(codes[i])))
            bounds(id)
        }.also { cells ->
            cells.zipWithNext().forEach { (left, right) ->
                assertEquals(left.top, right.top, 1f)
                assertTrue(left.right <= right.left)
            }
        }
        val first = row(4, 2, 0)
        val second = row(5, 1, 3)
        assertTrue(first.first().bottom < second.first().top)

        tag("sticker-candidate-3").performTouchInput { click() }
        tag("sticker-candidate-2").performTouchInput { click() }
        tag("sticker-chat-group-0").performClick()
        tag("sticker-selection-count").assertTextEquals("4/6")
        tag("sticker-chat-group-1").performClick()
        tag("sticker-selection-count").assertTextEquals("6/6")
        val picks = listOf(3, 2, 4, 0, 5, 1)
        picks.forEachIndexed { rank, index ->
            tag("sticker-candidate-$index").assertIsOn().assert(hasAnyDescendant(hasText((rank + 1).toString())))
        }
        tag("sticker-preview-atlas").performClick()
        waitForTag("sticker-atlas")
        tag("sticker-enable").performClick()
        waitForTag("sticker-chat-multi")
        val sheet = book.enabledPages("test", MAX_ATLAS_BYTES).single()
        assertEquals(picks.map { codes[it] }, sheet.atlas.labels.map { it.code })
        assertEquals(items.map { it.key }, book.list("test").map { it.key })
        // Registration began in the second pack. Neither tab should move as a result.
        waitForTag("sticker-manage-0")
        assertTrue(row(4, 2, 0).first().bottom < row(5, 1, 3).first().top)
        assertTrue(edits.isEmpty())
    }

    @Test fun stagingDragCrossesPackHeadersAndRestoresPriorPicksWhenReversedOrCancelled() {
        fillChat(8)
        val book = ChatStickerStore(ui.activity)
        val initial = book.list("test")
        open()
        tag("sticker-tab-Chat").performClick()
        waitForTag("sticker-candidate-0")
        assertStagingIdle(8)
        tag("sticker-chat-multi").performTouchInput { click() }
        tag("sticker-candidate-6").performTouchInput { click() }.assertIsOn()
        val grid = tag("sticker-chat-grid")
        fun point(index: Int) = bounds("sticker-candidate-$index").center - bounds("sticker-chat-grid").topLeft
        fun move(index: Int) {
            val target = point(index)
            grid.performTouchInput { moveTo(target) }
            ui.mainClock.advanceTimeBy(32)
            ui.waitForIdle()
            ui.mainClock.advanceTimeByFrame()
        }
        fun assertPicks(vararg order: Int) {
            tag("sticker-selection-count").assertTextEquals("${order.size}/8")
            tag("sticker-peek").assertDoesNotExist()
            repeat(8) { i ->
                val cell = tag("sticker-candidate-$i")
                if (i !in order) cell.assertIsOff()
                else cell.assertIsOn().assert(hasAnyDescendant(hasText((order.indexOf(i) + 1).toString())))
            }
        }
        // Screen order is 0,2,4,6 then a heading and 1,3,5,7.
        val start = point(2)
        ui.mainClock.autoAdvance = false
        try {
            grid.performTouchInput { down(start) }
            ui.mainClock.advanceTimeBy(620)
            move(5)
            assertPicks(6, 2, 4, 1, 3, 5)
            move(1)
            assertPicks(6, 2, 4, 1)
            grid.performTouchInput { up() }
        } finally {
            ui.mainClock.autoAdvance = true
        }
        assertPicks(6, 2, 4, 1)
        ui.mainClock.autoAdvance = false
        try {
            grid.performTouchInput { down(start) }
            ui.mainClock.advanceTimeBy(620)
            move(6)
            assertPicks(1)
            grid.performTouchInput { cancel() }
        } finally {
            ui.mainClock.autoAdvance = true
        }
        assertPicks(6, 2, 4, 1)
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        tag("sticker-tab-Chat").assertIsSelected()
        assertStagingIdle(8)
        tag("sticker-chat-multi").performClick()
        assertPicks()
        tag("sticker-chat-cancel").performTouchInput { click() }
        assertStagingIdle(8)
        assertEquals(initial, book.list("test"))
        assertTrue(edits.isEmpty())
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h568dp-night-xhdpi")
    fun holdingTheTopOfASavedTileCannotMoveAnotherRowUnderTheFinger() {
        fillChat(12)
        val book = ChatStickerStore(ui.activity)
        val store = StickerStore(ui.activity)
        val entry = book.list("test")[8] // The first sticker on the second row of the first pack.
        val sticker = requireNotNull(store.find(entry.key))
        val labels = atlasLabels(listOf(entry), mapOf(sticker.key to sticker))
        book.append("test", listOf(entry), LocalAtlas(store.original(sticker).readBytes(), labels))
        open()
        tag("sticker-tab-Chat").performClick()
        waitForTag("sticker-candidate-8")
        tag("sticker-chat-multi").performClick()
        val grid = tag("sticker-chat-grid")
        val cell = bounds("sticker-candidate-8")
        val position = Offset(cell.center.x, cell.top + 6 * ui.density.density) - bounds("sticker-chat-grid").topLeft
        ui.mainClock.autoAdvance = false
        try {
            grid.performTouchInput { down(position) }
            ui.mainClock.advanceTimeBy(680)
            tag("sticker-candidate-8").assertIsOn()
            assertEquals(cell, bounds("sticker-candidate-8"))
            grid.performTouchInput { up() }
        } finally {
            ui.mainClock.autoAdvance = true
        }
        tag("sticker-selection-count").assertTextEquals("1/12")
        tag("sticker-candidate-8").assertIsOn()
        tag("sticker-preview-atlas").assertIsNotEnabled()
        tag("sticker-unqueue").assertIsEnabled()
        assertTrue(edits.isEmpty())
    }

    @Test fun selectPackAndSelectAllKeepPreviousOrderAndOnlyRemoveTheRequestedPack() {
        fillChat(32)
        val book = ChatStickerStore(ui.activity)
        val entries = book.list("test")
        open()
        tag("sticker-tab-Chat").performClick()
        waitForTag("sticker-candidate-0")
        tag("sticker-chat-multi").performClick()
        tag("sticker-candidate-4").performTouchInput { click() }
        tag("sticker-chat-group-0").performTouchInput { click() }
        tag("sticker-selection-count").assertTextEquals("16/32")
        tag("sticker-candidate-4").assertIsOn().assert(hasAnyDescendant(hasText("1")))
        tag("sticker-candidate-0").assertIsOn().assert(hasAnyDescendant(hasText("2")))
        tag("sticker-chat-all").performTouchInput { click() }
        tag("sticker-selection-count").assertTextEquals("32/32")
        tag("sticker-chat-all").performTouchInput { click() }
        tag("sticker-selection-count").assertTextEquals("0/32")
        tag("sticker-unqueue").assertIsNotEnabled()
        tag("sticker-chat-all").performTouchInput { click() }
        tag("sticker-chat-pack-1").performTouchInput { click() }.assertIsSelected()
        tag("sticker-chat-group-1").performTouchInput { click() }
        tag("sticker-candidate-1").assertIsOff()
        tag("sticker-selection-count").assertTextEquals("16/32")
        assertEquals(entries, book.list("test"))
        tag("sticker-unqueue").performTouchInput { click() }
        waitForTag("sticker-chat-multi")
        ui.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            ui.onAllNodes(hasTestTag("sticker-chat-total") and hasText("16"), true).fetchSemanticsNodes().isNotEmpty()
        }
        assertStagingIdle(16)
        assertEquals(entries.filterIndexed { i, _ -> i % 2 == 1 }, book.list("test"))
        assertTrue(entries.all { StickerStore(ui.activity).find(it.key) != null })
        assertTrue(edits.isEmpty())
    }

    @Test fun selectingEveryPackKeepsExistingPagesAndOnlyRegistersNewEntries() {
        fillChat(34)
        val book = ChatStickerStore(ui.activity)
        val store = StickerStore(ui.activity)
        val rows = book.list("test")
        val head = rows.take(2)
        val library = head.associate { it.key to requireNotNull(store.find(it.key)) }
        val bytes = store.original(library.getValue(head.first().key)).readBytes()
        val page = book.append("test", head, LocalAtlas(bytes, atlasLabels(head, library)))
        book.setEnabled("test", page, true)
        val before = book.page("test", page)
        open()
        tag("sticker-tab-Chat").performClick()
        waitForTag("sticker-manage-0")
        tag("sticker-chat-multi").performClick()
        tag("sticker-chat-all").performClick()
        tag("sticker-selection-count").assertTextEquals("34/34")
        tag("sticker-chat-hint").assertTextEquals(
            ui.activity.resources.getQuantityString(R.plurals.sticker_staging_mixed, 32, 32))
        tag("sticker-preview-atlas").performClick()
        waitForTag("sticker-atlas")
        tag("atlas-page").assertTextEquals("1 / 2")
        assertEquals(head.map { it.id }, book.listEnabled("test").map { it.id })
        tag("sticker-enable").performClick()
        waitForTag("sticker-chat-multi")
        val enabled = book.listEnabled("test")
        assertEquals(listOf(2, 16, 16), enabled.groupBy { it.sheet }.values.map { it.size })
        assertEquals(rows.map { it.id }.toSet(), enabled.map { it.id }.toSet())
        val stillThere = book.page("test", page)
        assertArrayEquals(before.artwork, stillThere.artwork)
        assertEquals(before.nameTable(), stillThere.nameTable())
        tag("sticker-chat-multi").performClick()
        tag("sticker-chat-all").performClick()
        tag("sticker-preview-atlas").assertIsNotEnabled()
        tag("sticker-unqueue").performClick()
        ui.onNodeWithText(ui.activity.resources.getQuantityString(R.plurals.sticker_unstage_sheets, 34, 34, 3))
            .assertIsDisplayed()
        ui.onNode(hasText(ui.activity.getString(R.string.sticker_cancel)) and hasAnyAncestor(isDialog())).performClick()
        tag("sticker-selection-count").assertTextEquals("34/34")
        assertEquals(enabled, book.listEnabled("test"))
        assertTrue(edits.isEmpty())
    }

    private fun startSheet(count: Int) {
        fillChat(count)
        open()
        tag("sticker-tab-Chat").performClick()
        waitForTag("sticker-candidate-0")
        tag("sticker-chat-multi").performClick()
        val grid = tag("sticker-chat-grid")
        ChatStickerStore(ui.activity).list("test").forEachIndexed { i, entry ->
            grid.performScrollToKey(entry.id)
            tag("sticker-candidate-$i").performClick().assertIsSelected()
        }
        tag("sticker-selection-count").assertTextEquals("$count/$count")
        tag("sticker-preview-atlas").performClick()
        waitForTag("sticker-atlas")
    }

    // Unregistering keeps a local copy of each sheet. Exporting never creates such a copy.
    private fun registerThenUnregister(expectedPages: Int) {
        val book = ChatStickerStore(ui.activity)
        tag("sticker-export-atlas").assertIsDisplayed().assertIsEnabled()
        haptics.pulses.clear()
        tag("sticker-enable").assertIsDisplayed().assertIsEnabled().performTouchInput { click() }
        waitForTag("sticker-chat-multi")
        haptics.expect(HapticFeedbackType.Confirm)
        val pages = book.list("test").withIndex()
            .filter { it.value.enabled }.distinctBy { it.value.sheet }
        assertEquals(expectedPages, pages.size)
        val grid = tag("sticker-chat-grid")
        for ((index, entry) in pages) {
            val id = requireNotNull(entry.sheet)
            val before = book.page("test", id)
            grid.performScrollToKey(entry.id)
            tag("sticker-manage-$index").performClick()
            waitForTag("sticker-atlas")
            tag("sticker-disable").performClick()
            waitForTag("sticker-local-$index")
            haptics.expect(HapticFeedbackType.ToggleOff)
            val retained = book.page("test", id)
            assertArrayEquals(before.artwork, retained.artwork)
            assertEquals(before.nameTable(), retained.nameTable())
        }
        assertTrue(book.listEnabled("test").isEmpty())
        grid.performScrollToIndex(0)
    }

    @Test @Config(qualifiers = "zh-rCN-w393dp-h851dp-night-xxhdpi")
    fun seventeenStickersOfferFourPlusOneAndCanBeEditedBeforeSavingBoth() {
        startSheet(17)
        val book = ChatStickerStore(ui.activity)
        val original = book.list("test")
        val controls = bounds("atlas-grid-4")
        tag("atlas-grid-0").assertIsSelected()
        tag("atlas-page").assertTextContains("1 / 2", substring = true)
        tag("atlas-grid-hint").assertTextContains("4×4 · 推荐 · 16 张")
        haptics.pulses.clear()
        tag("atlas-next").performTouchInput { click() }
        tag("atlas-grid-hint").assertTextContains("1×1", substring = true)
        tag("atlas-grid-hint").assertTextContains("浪费空间", substring = true)
        haptics.expect(HapticFeedbackType.SegmentTick)
        tag("atlas-grid-2").performClick().assertIsSelected()
        tag("atlas-grid-hint").assertTextContains("2×2", substring = true)
        haptics.expect(HapticFeedbackType.SegmentTick)
        tag("atlas-grid-2").performTouchInput { click() }.assertIsSelected()
        haptics.expect()
        tag("atlas-prev").performClick()
        tag("atlas-grid-0").assertIsSelected()
        haptics.expect(HapticFeedbackType.SegmentTick)
        tag("atlas-grid-hint").assertTextContains("4×4", substring = true)
        tag("atlas-grid-4").performClick().assertIsSelected()
        tag("atlas-grid-0").performClick().assertIsSelected()
        tag("atlas-next").performClick()
        tag("atlas-grid-2").assertIsSelected()
        tag("atlas-prev").performClick()
        tag("atlas-grid-5").performClick().assertIsSelected()
        tag("atlas-next").assertDoesNotExist()
        assertEquals(controls, bounds("atlas-grid-4"))
        tag("atlas-grid-hint").assertTextContains("小字可能看不清", substring = true)
        tag("atlas-grid-3").performClick()
        tag("atlas-next").performClick()
        tag("atlas-grid-hint").assertTextContains("8 张", substring = true)
        tag("atlas-grid-0").assertIsSelected()
        tag("atlas-grid-hint").assertTextContains("3×3", substring = true)
        tag("atlas-prev").performClick()
        tag("atlas-grid-0").performClick()
        tag("atlas-next").performClick()
        tag("atlas-grid-hint").assertTextContains("1×1", substring = true)
        waitForTag("sticker-atlas")
        assertEquals(original, book.list("test"))
        tag("sticker-enable").assertIsDisplayed().assertIsEnabled()
        ui.onNodeWithText("登记全部 2 页", useUnmergedTree = true).assertIsDisplayed()
        registerThenUnregister(expectedPages = 2)
        val after = ChatStickerStore(ui.activity).list("test")
        assertTrue(after.none { it.enabled })
        assertTrue(book.listEnabled("test").isEmpty())
        val ids = after.map { requireNotNull(it.sheet) }.distinct()
        assertEquals(2, ids.size)
        assertEquals(listOf(16, 1), ids.map { book.page("test", it).labels.size })
        assertEquals(original.map { it.code }, ids.flatMap { book.page("test", it).labels }.map { it.code })
        tag("sticker-candidate-0").performClick()
        waitForTag("sticker-atlas")
        tag("atlas-grid-5").assertDoesNotExist()
        tag("sticker-export-atlas").assertDoesNotExist()
        assertTrue(edits.isEmpty())
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h568dp-night-xhdpi")
    fun narrowSheetCanSwitchAllFiveSizesAndSaveTheDenseGrid() {
        startSheet(4)
        for (size in 1..5) {
            tag("atlas-grid-$size").assertIsDisplayed().performTouchInput { click() }.assertIsSelected()
            tag("atlas-grid-hint").assertTextContains("$size×$size", substring = true)
            tag("atlas-grid-hint").assertTextContains(if (size == 1) "1 sticker ·" else "4 stickers", substring = true)
        }
        tag("atlas-grid-hint").assertTextContains("Small text", substring = true)
        waitForTag("sticker-atlas")
        val atlas = bounds("sticker-atlas")
        assertEquals(atlas.width, atlas.height, 1f)
        assertTrue(atlas.bottom <= bounds("sticker-preview-status").top)
        registerThenUnregister(expectedPages = 1)
        val book = ChatStickerStore(ui.activity)
        val id = requireNotNull(book.list("test").first().sheet)
        val saved = book.page("test", id)
        assertEquals(4, saved.labels.size)
        val bitmap = stickerBitmap(saved.artwork, MAX_ATLAS_SIDE)
        assertEquals(1280, bitmap.width)
        bitmap.recycle()
        assertTrue(edits.isEmpty())
    }

    @Test @Config(qualifiers = "en-rUS-w568dp-h320dp-land-night-xhdpi")
    fun shortLandscapeSheetShowsTheWholeGridBesideItsControls() {
        startSheet(18)
        tag("atlas-next").performTouchInput { click() }
        waitForTag("sticker-atlas")
        tag("atlas-grid-hint").assertTextContains("2×2", substring = true)
        val art = bounds("sticker-atlas")
        assertEquals(art.width, art.height, 1f)
        assertTrue(art.width >= 176 * ui.density.density)
        assertTrue(art.right < bounds("atlas-grid-0").left)
        tag("atlas-grid-3").performTouchInput { click() }.assertIsSelected()
        waitForTag("sticker-atlas")
        registerThenUnregister(expectedPages = 2)
        assertEquals(2, ChatStickerStore(ui.activity).list("test").mapNotNull { it.sheet }.distinct().size)
        assertTrue(edits.isEmpty())
    }

    @Test fun thirtyTwoStickersFromTwoPacksCanFillTwoAutomaticSheetsWithoutEditingTheDraft() {
        fillChat(32)
        val book = ChatStickerStore(ui.activity)
        val original = book.list("test")
        open()
        tag("sticker-tab-Chat").performClick()
        waitForTag("sticker-candidate-0")
        assertStagingIdle(32)
        tag("sticker-chat-multi").performClick()
        tag("sticker-selection-count").assertTextEquals("0/32")
        tag("sticker-preview-atlas").assertIsNotEnabled()
        tag("sticker-unqueue").assertIsNotEnabled()
        val grid = tag("sticker-chat-grid")
        haptics.pulses.clear()
        // Select across both packs in insertion order, independent of grouping.
        original.forEachIndexed { i, entry ->
            grid.performScrollToKey(entry.id)
            tag("sticker-candidate-$i").assertIsEnabled().performClick().assertIsSelected()
            haptics.expect(HapticFeedbackType.SegmentTick)
            if (i == 25) tag("sticker-selection-count").assertTextEquals("26/32")
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Selected 26 of 32"))
        }
        tag("sticker-selection-count").assertTextEquals("32/32")
        tag("sticker-candidate-31").performClick().assertIsNotSelected()
        haptics.expect(HapticFeedbackType.SegmentTick)
        tag("sticker-selection-count").assertTextEquals("31/32")
        tag("sticker-candidate-31").performClick().assertIsSelected()
        haptics.expect(HapticFeedbackType.SegmentTick)
        tag("sticker-preview-atlas").performClick()
        waitForTag("sticker-atlas")
        tag("sticker-atlas").assertIsDisplayed()
        haptics.expect()
        fun assertPage(number: Int, columns: Int, count: Int) {
            tag("atlas-page").assertTextContains("$number / 2", substring = true)
            tag("atlas-grid-hint").assertTextContains("$columns×$columns", substring = true)
                .assertTextContains("$count stickers", substring = true)
        }
        assertPage(1, 4, 16)
        tag("atlas-grid-5").performClick()
        assertPage(1, 5, 25)
        tag("atlas-next").performClick()
        assertPage(2, 3, 7)
        haptics.expect(listOf(HapticFeedbackType.SegmentTick, HapticFeedbackType.SegmentTick))
        tag("sticker-sheet-close").performClick()
        assertSelectionLocked(StickerTab.Chat)
        tag("sticker-selection-count").assertTextEquals("32/32")
        assertEquals(original, book.list("test"))
        assertTrue(book.listEnabled("test").isEmpty())
        assertTrue(edits.isEmpty())
        haptics.expect()

        tag("sticker-preview-atlas").performClick()
        waitForTag("sticker-atlas")
        assertPage(1, 4, 16)
        tag("atlas-next").performClick()
        waitForTag("sticker-atlas")
        assertPage(2, 4, 16)
        haptics.expect(HapticFeedbackType.SegmentTick)
        tag("sticker-enable").assertIsEnabled().performClick()
        waitForTag("sticker-manage-0")
        haptics.expect(HapticFeedbackType.Confirm)
        val enabled = book.listEnabled("test")
        assertEquals(listOf(16, 16), enabled.groupBy { it.sheet }.values.map { it.size })
        assertEquals(original.map { it.id }, enabled.map { it.id })
        assertTrue(edits.isEmpty())
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun onlySavedPreviewsPersistAndRemovalRestoresPendingStickers() {
        fillChat(3)
        val book = ChatStickerStore(ui.activity)
        open()
        tag("sticker-tab-Chat").performClick()
        waitForTag("sticker-candidate-0")
        assertStagingIdle(3)
        tag("sticker-chat-hint").assertIsDisplayed().assert(!hasText("25", substring = true))
        tag("sticker-candidate-2").performTouchInput { click() }
        tag("sticker-candidate-0").performTouchInput { click() }
        tag("sticker-selection-count").assertTextEquals("2/3")
        tag("sticker-preview-atlas").assert(hasAnyDescendant(hasText("启用"))).performClick()
        waitForTag("sticker-atlas")
        tag("sticker-sheet-close").performClick()
        assertTrue(book.list("test").all { it.sheet == null })
        tag("sticker-preview-atlas").performClick()
        waitForTag("sticker-atlas")
        tag("sticker-preview-status").assertTextEquals(ui.activity.getString(R.string.sticker_atlas_actions))
        ui.onNodeWithText("导出图册", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("登记", useUnmergedTree = true).assertIsDisplayed()
        registerThenUnregister(expectedPages = 1)
        assertStagingIdle(3)
        tag("sticker-local-2").assertIsDisplayed()
        tag("sticker-local-0").assertIsDisplayed()
        tag("sticker-local-1").assertDoesNotExist()
        val saved = book.list("test")
        assertTrue(saved.none { it.enabled })
        assertTrue(book.listEnabled("test").isEmpty())
        val first = requireNotNull(saved[0].sheet)
        assertEquals(listOf(saved[2].code, saved[0].code), book.page("test", first).labels.map { it.code })
        // The printed page follows the reversed picks. Returning to Staging must
        // keep the original row identities and ascending numbers inside each pack.
        saved.forEachIndexed { index, entry ->
            tag("sticker-candidate-$index").assertIsDisplayed().assert(hasAnyDescendant(hasText(entry.code)))
        }
        assertTrue(bounds("sticker-candidate-0").right <= bounds("sticker-candidate-2").left + 1f)
        tag("sticker-candidate-1").performClick()
        tag("sticker-preview-atlas").performClick()
        waitForTag("sticker-atlas")
        registerThenUnregister(expectedPages = 1)
        tag("sticker-local-1").assertIsDisplayed()
        assertNotEquals(first, book.list("test")[1].sheet)
        tag("sticker-candidate-2").performClick()
        waitForTag("sticker-atlas")
        tag("sticker-export-atlas").assertDoesNotExist()
        tag("sticker-preview-status").assertTextEquals(ui.activity.getString(R.string.sticker_atlas_local))
        tag("sticker-enable").assertIsDisplayed().assertIsEnabled()
        assertTrue(book.listEnabled("test").isEmpty())
        haptics.pulses.clear()
        tag("sticker-remove-preview").performClick()
        haptics.expect()
        val button = ui.activity.getString(R.string.sticker_remove_preview)
        ui.onAllNodesWithText(button).onLast().performClick()
        ui.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            ui.onAllNodesWithTag("sticker-local-0", true).fetchSemanticsNodes().isEmpty()
        }
        tag("sticker-local-1").assertIsDisplayed()
        tag("sticker-local-2").assertDoesNotExist()
        assertEquals(2, book.list("test").count { it.sheet == null })
        haptics.expect(HapticFeedbackType.ToggleOff)
        assertTrue(edits.isEmpty())
    }

    @Test fun enablingOneSheetOnlyInsertsTheTappedStickerAndDisablingKeepsTheDraft() {
        val session = ui.runOnIdle {
            object : ChatSession(ui.activity.lifecycleScope, {}) {
                override fun prepareTurn(request: SessionRequest): Nothing = error("Inserting must not send")
            }.apply { setDraft("Keep this text") }
        }
        val thread = session.state.value.current.id
        val before = session.state.value.draft
        val book = ChatStickerStore(ui.activity)
        fillChat(2, thread)
        open(session = session)
        tag("sticker-tab-Chat").performClick()
        waitForTag("sticker-candidate-0")
        tag("sticker-candidate-0").performTouchInput { click() }.assertIsOn()
        tag("sticker-preview-atlas").performTouchInput { click() }
        waitForTag("sticker-atlas")
        tag("atlas-next").assertDoesNotExist()
        tag("sticker-export-atlas").assertIsDisplayed()
        haptics.pulses.clear()
        tag("sticker-enable").assertIsEnabled().performTouchInput { click() }
        waitForTag("sticker-manage-0")
        haptics.expect(HapticFeedbackType.Confirm)
        val enabled = book.listEnabled(thread).single()
        val sheet = requireNotNull(enabled.sheet)
        assertEquals(enabled, book.list(thread).first())
        assertNull(book.list(thread).last().sheet)
        assertEquals(before, session.state.value.draft)
        assertStagingIdle(2)
        tag("sticker-candidate-1").assertHasClickAction().assert(!isToggleable())
        tag("sticker-candidate-0").performTouchInput { click() }
        ui.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            session.state.value.draft.stickers.isNotEmpty()
        }
        val inserted = session.state.value.draft.stickers.single()
        assertEquals(enabled.id, inserted.stickerId)
        assertEquals(enabled.code, inserted.code)
        val expected = before.copy(stickers = listOf(inserted))
        assertEquals(expected, session.state.value.draft)
        tag("sticker-manage-0").performTouchInput { click() }
        waitForTag("sticker-atlas")
        tag("sticker-preview-status").assertTextEquals(ui.activity.getString(R.string.sticker_atlas_enabled))
        tag("sticker-disable").assert(hasAnyDescendant(hasText("Unregister")))
        haptics.pulses.clear()
        tag("sticker-disable").performTouchInput { click() }
        waitForTag("sticker-local-0")
        haptics.expect(HapticFeedbackType.ToggleOff)
        assertTrue(book.listEnabled(thread).isEmpty())
        assertEquals(sheet, book.list(thread).first().sheet)
        tag("sticker-candidate-0").performTouchInput { click() }
        waitForTag("sticker-atlas")
        tag("sticker-enable").assertIsDisplayed().assertIsEnabled()
        assertEquals(expected, session.state.value.draft)
        assertTrue(session.state.value.current.messages.isEmpty())
        assertTrue(edits.isEmpty())
        ui.runOnIdle { session.close() }
    }

    @Test fun recentPicksDoNotDisplaceTheOpenPackAndCannotBypassTheChatPage() {
        // The former 5 dp dot occupied this corner of the inactive tab.
        fun stagingCorner(): List<Color> {
            val tab = tag("sticker-tab-Chat").assertIsNotSelected().captureToImage().toPixelMap()
            val dp = ui.density.density
            return buildList {
                for (y in 11..18) for (x in 7..14) {
                    add(tab[tab.width - (x * dp).roundToInt(), (y * dp).roundToInt()])
                }
            }
        }
        fillChat(4)
        val book = ChatStickerStore(ui.activity)
        book.remove("test", book.list("test").mapTo(hashSetOf()) { it.id })
        open()
        tag("sticker-tab-Stickers").performClick()
        tag("sticker-pack-4").performClick().assertIsSelected()
        val origin = bounds("sticker-saved-0")
        val emptyCorner = stagingCorner()
        tag("sticker-saved-0").performTouchInput { click() }
        waitForTag("queued-sticker-saved-0")
        tag("sticker-saved-1").performTouchInput { click() }
        waitForTag("queued-sticker-saved-1")
        assertEquals(origin, bounds("sticker-saved-0"))
        assertEquals(emptyCorner, stagingCorner())
        tag("sticker-tab-Chat").performClick()
        tag("sticker-candidate-0").performClick()
        tag("sticker-unqueue").performClick()
        ui.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            ui.onAllNodesWithTag("sticker-candidate-1", true).fetchSemanticsNodes().isEmpty()
        }
        tag("sticker-tab-Stickers").performClick()
        tag("sticker-pack-4").assertIsSelected()
        assertEquals(origin, bounds("sticker-saved-0"))
        tag("sticker-pack-2").performClick().assertIsSelected()
        tag("queued-sticker-saved-0").assertIsDisplayed()
        tag("sticker-saved-1").performTouchInput { click() }
        waitForTag("queued-sticker-saved-1")
        val staged = book.list("test")
        assertEquals(2, staged.size)
        tag("sticker-saved-1").performTouchInput { click() }
        ui.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            ui.onAllNodesWithTag("queued-sticker-saved-1", true).fetchSemanticsNodes().isEmpty()
        }
        tag("sticker-detail").assertDoesNotExist()
        tag("queued-sticker-saved-0").assertIsDisplayed()
        assertEquals(staged.take(1), book.list("test"))
        tag("sticker-saved-1").performTouchInput { click() }
        waitForTag("queued-sticker-saved-1")
        assertEquals(staged, book.list("test"))
        tag("sticker-saved-1").performSemanticsAction(SemanticsActions.OnLongClick)
        tag("sticker-peek-stage").assertDoesNotExist()
        tag("sticker-peek-export").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        val details = tag("sticker-saved-1").fetchSemanticsNode().config[SemanticsActions.CustomActions]
            .single { it.label == ui.activity.getString(R.string.sticker_peek_details) }
        ui.runOnIdle { assertTrue(details.action()) }
        tag("sticker-detail").assertIsDisplayed()
        tag("sticker-export").assertExists()
        tag("sticker-queue").assertIsNotEnabled()
        tag("sticker-sheet-close").performClick()
        assertEquals(2, book.list("test").size)
        assertEquals(staged, book.list("test"))
        assertTrue(edits.isEmpty())
    }

    @Test fun removingFromThisChatDoesNotDeleteTheOriginalOrASecondChatsChoice() {
        fillChat(1)
        val book = ChatStickerStore(ui.activity)
        val store = StickerStore(ui.activity)
        val sticker = store.load().single()
        book.add("other", sticker)
        open()
        tag("sticker-tab-Chat").performClick()
        waitForTag("sticker-candidate-0")
        tag("sticker-candidate-0").performClick()
        tag("sticker-unqueue").performClick()
        waitForTag("sticker-chat-browse")
        assertTrue(book.list("test").isEmpty())
        assertEquals(sticker.key, book.list("other").single().key)
        assertEquals(sticker, store.load().single())
        tag("sticker-chat-browse").performClick()
        tag("sticker-saved-0").performClick()
        waitForTag("queued-sticker-saved-0")
        assertEquals(book.list("other"), book.list("test"))
        assertTrue(edits.isEmpty())
    }
}
