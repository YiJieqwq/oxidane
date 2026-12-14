package io.hydrion.hub

import android.graphics.Color
import android.graphics.Rect
import android.util.Log
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Rect as ComposeRect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.sp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.ui.HydrionApp
import io.hydrion.hub.ui.messages.CardMaterial
import io.hydrion.hub.ui.messages.MessageCardStyle
import io.hydrion.hub.ui.messages.MessageStyleStore
import io.hydrion.hub.ui.messages.MessageTone
import kotlin.math.abs
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FloatingChatChromeTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()

    private val density get() = screen.activity.resources.displayMetrics.density
    private fun bounds(tag: String) = screen.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
    private fun assertDp(label: String, expected: Float, pixels: Float) {
        assertEquals(label, expected, pixels / density, 1.5f)
    }

    private fun checkHintLayout(shell: ComposeRect, baselineDp: Float, folded: Boolean = false) {
        val hint = screen.onNode(hasAnyAncestor(hasTestTag("composer-capsule")) and hasText(screen.activity.getString(R.string.chat_message_hint, ""), substring = true), useUnmergedTree = true)
        val layouts = mutableListOf<TextLayoutResult>()
        hint.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertEquals("Placeholder retains its original letter spacing", 0.5.sp, layout.layoutInput.style.letterSpacing)
        val box = hint.fetchSemanticsNode().boundsInRoot
        val baseline = box.top - shell.top + layout.firstBaseline
        if (folded) assertDp("placeholder center", 0f, box.center.x - shell.center.x)
        else assertDp("placeholder start", 15f, box.left - shell.left)
        if (screen.activity.resources.configuration.fontScale == 1f) {
            assertDp("placeholder first baseline", baselineDp, baseline)
        }
        Log.i("HydrionUiTest", "hint start=${box.left - shell.left} baseline=$baseline " +
            "lineBox=${box.height} font=${layout.layoutInput.style.fontSize} lineHeight=${layout.layoutInput.style.lineHeight}")
    }

    @Test fun capsuleTracksWindowAndKeyboardInDeviceDp() {
        val root = screen.onRoot().fetchSemanticsNode().boundsInRoot
        val panel = bounds("floating-header")
        val compact = bounds("composer-capsule")
        assertDp("compact height", 49.25f, compact.height)
        checkHintLayout(compact, 30.5f, folded = true)
        assertDp("compact left margin", 34f, compact.left - panel.left)
        assertDp("compact right margin", 34f, panel.right - compact.right)
        val nav = screen.runOnIdle {
            ViewCompat.getRootWindowInsets(screen.activity.window.decorView)!!
                .getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
        }
        assertDp("compact bottom clearance", maxOf(40f, nav / density + 28f), root.bottom - compact.bottom)

        screen.onNode(hasContentDescription("消息输入框") and hasSetTextAction()).performClick()
        // Measure the keyboard edge independently of the composable. Wait for Android's IME resize to settle.
        var keyboardTop = 0
        screen.waitUntil(20_000) {
            val view = screen.activity.window.decorView
            val frame = Rect()
            screen.runOnUiThread {
                view.getWindowVisibleDisplayFrame(frame)
                val ime = ViewCompat.getRootWindowInsets(view)?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
                keyboardTop = if (ime > 80 * density) view.height - ime else frame.bottom
            }
            val shell = screen.onNodeWithTag("composer-capsule", true).fetchSemanticsNode().boundsInWindow
            keyboardTop > 0 && view.height - keyboardTop > 80 * density &&
                abs(shell.height / density - 94.25f) < 1.5f && abs((keyboardTop - shell.bottom) / density - 12.25f) < 1.5f
        }
        val expanded = bounds("composer-capsule")
        assertDp("expanded height", 94.25f, expanded.height)
        checkHintLayout(expanded, 35f)
        assertDp("expanded left margin", 12f, expanded.left - panel.left)
        assertDp("expanded right margin", 12f, panel.right - expanded.right)
        val shellBottom = screen.onNodeWithTag("composer-capsule", true).fetchSemanticsNode().boundsInWindow.bottom
        assertDp("space above IME", 12.25f, keyboardTop - shellBottom)
        screen.onNodeWithTag("thread-indicator").assertDoesNotExist()
    }

    @Test fun visibleImeKeepsEmptyComposerExpandedAcrossWindowFocusLoss() {
        val overlay = mutableStateOf(false)
        screen.runOnUiThread {
            screen.activity.setContent {
                val actual = LocalWindowInfo.current
                val window = remember(actual) {
                    object : WindowInfo by actual {
                        override val isWindowFocused: Boolean
                            get() = !overlay.value && actual.isWindowFocused
                    }
                }
                CompositionLocalProvider(LocalWindowInfo provides window) { HydrionApp() }
            }
        }
        val input = screen.onNode(hasContentDescription("消息输入框") and hasSetTextAction())
        val view = screen.activity.window.decorView
        fun imeHeight() = screen.runOnUiThread {
            ViewCompat.getRootWindowInsets(view)?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
        }
        input.performClick()
        screen.waitUntil(20_000) {
            imeHeight() > 80 * density && abs(bounds("composer-capsule").height / density - 94.25f) < 1.5f
        }
        screen.waitForIdle()
        val expanded = bounds("composer-capsule")
        val keyboard = imeHeight()
        for (covered in listOf(true, false)) {
            screen.runOnUiThread { overlay.value = covered }
            screen.mainClock.advanceTimeBy(160)
            screen.waitForIdle()
            input.assertIsFocused()
            assertEquals(keyboard, imeHeight())
            assertEquals(expanded, bounds("composer-capsule"))
            screen.onNodeWithContentDescription(screen.activity.getString(R.string.panel_open_toolbox)).assertIsDisplayed()
        }
    }

    @Test fun emptyComposerIsCompactOnTheFirstFrameAfterTheImeIsGone() {
        val view = screen.activity.window.decorView
        val imeType = WindowInsetsCompat.Type.ime()
        fun keyboardHeight() = screen.runOnUiThread {
            ViewCompat.getRootWindowInsets(view)?.getInsets(imeType)?.bottom ?: 0
        }
        val compact = bounds("composer-capsule")
        screen.onNode(hasContentDescription("消息输入框") and hasSetTextAction()).performClick()
        screen.waitUntil(20_000) {
            keyboardHeight() > 80 * density && abs(bounds("composer-capsule").height / density - 94.25f) < 1.5f
        }
        screen.mainClock.autoAdvance = false
        try {
            screen.runOnUiThread { WindowCompat.getInsetsController(screen.activity.window, view).hide(imeType) }
            screen.waitUntil(20_000) { keyboardHeight() == 0 }
            val frames = List(6) {
                screen.mainClock.advanceTimeByFrame()
                screen.waitForIdle()
                bounds("composer-capsule")
            }
            // The shape can finish before the host moves to the bottom of the window.
            assertEquals("first shape after dismissal", compact.size, frames.first().size)
            val firstAtBottom = frames.firstOrNull { it.bottom >= compact.bottom - density }
            assertEquals("first frame at the screen bottom: $frames", compact, firstAtBottom)
            assertEquals(compact, frames.last())
        } finally {
            screen.mainClock.autoAdvance = true
        }
    }

    @Test fun composerRendersAnIntermediateToolbarFrameOnTheComposeClock() {
        val vm = screen.runOnIdle { ViewModelProvider(screen.activity)[HubViewModel::class.java] }
        val clock = screen.mainClock
        val start = bounds("composer-capsule")
        clock.autoAdvance = false
        try {
            // A draft opens the same toolbar without the OS keyboard. Advance real Compose layout/draw one frame at a time.
            screen.runOnUiThread { vm.setDraft("x") }
            val frames = List(6) {
                clock.advanceTimeByFrame()
                screen.waitForIdle()
                sampleToolFrame()
            }
            Log.i("HydrionUiTest", "Compose-clock toolbar frames $frames")
            val end = frames.last()
            val middle = frames.firstOrNull { frame ->
                val travel = (frame.bounds.height - start.height) / (end.bounds.height - start.height)
                travel in 0.25f..0.75f
            }
            assertTrue("The toolbar must have a rendered intermediate height: $frames", middle != null)
            requireNotNull(middle)
            assertTrue("Entering a draft widens the editor around its centre",
                start.width < middle.bounds.width && middle.bounds.width < end.bounds.width &&
                    frames.all { abs(it.bounds.center.x - start.center.x) <= 1f })
            assertTrue("The moving tool stroke must fade in: $frames", middle.ink in 50 until end.ink - 2)
            assertTrue("The tool must translate within the changing capsule: $frames", middle.glyphX + density < end.glyphX)
            screen.onNodeWithContentDescription(screen.activity.getString(R.string.panel_open_toolbox)).assertIsDisplayed()
            val peak = Color.red(ExpectedChatToolInk)
            assertTrue("Final tool ink is $peak after its reveal", abs(end.ink - peak) <= 2)
        } finally {
            clock.autoAdvance = true
            screen.runOnIdle { vm.setDraft("") }
        }
    }

    private data class ToolFrame(val bounds: ComposeRect, val ink: Int, val glyphX: Float)

    private fun sampleToolFrame(): ToolFrame {
        val shell = screen.onNodeWithTag("composer-capsule", true)
        val bounds = shell.fetchSemanticsNode().boundsInRoot
        val image = shell.captureToImage().asAndroidBitmap()
        // The tool has no semantics in early reveal frames. Anchor its second-slot drawing region
        // to the persistent attachment, including the glyph radius and its full 8dp translation.
        val add = screen.onNodeWithContentDescription("添加附件").fetchSemanticsNode().boundsInRoot
        val rtl = screen.activity.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val settledX = add.center.x - bounds.left + (if (rtl) -39f else 39f) * density
        val xs = (settledX - 18f * density).roundToInt()..(settledX + 10f * density).roundToInt()
        val ys = image.height - (32f * density).roundToInt()..image.height - (15f * density).roundToInt()
        val ink = ys.maxOf { y -> xs.maxOf { x -> Color.red(image.getPixel(x, y)) } }
        val strokeColumns = xs.filter { x -> ys.any { y -> Color.red(image.getPixel(x, y)) >= ink - 2 } }
        val center = (strokeColumns.first() + strokeColumns.last()) / 2f
        return ToolFrame(bounds, ink, center)
    }

    @Test fun scrollingFadesChatBehindTheControlsAndKeepsRestingMessagesClear() {
        val vm = screen.runOnIdle { ViewModelProvider(screen.activity)[HubViewModel::class.java] }
        val styles = MessageStyleStore.shared(screen.activity)
        val previousStyle = styles.style.value
        // A uniform, colored reply makes each sampled pixel independent of glyphs and font scale.
        val fill = "#C42C82"
        val card = MessageCardStyle(fill, fill, fill)
        screen.runOnIdle {
            check(vm.state.value.current.messages.isEmpty() && vm.state.value.draft.text.isEmpty())
            styles.update { style ->
                style.copy(tone = MessageTone.Dark, material = CardMaterial.Solid, assistantBubble = true,
                    dark = style.dark.copy(assistant = card), light = style.light.copy(assistant = card))
            }
        }
        val firstReply = screen.seedStoppedReply(vm, "开始")
        screen.runOnIdle {
            val longAnswer = (1..64).joinToString("\n") { "第 $it 行。向上或向下滚动这段离线示例，可以检查浮动按钮旁的消息底色。" }
            vm.editMessage(firstReply, longAnswer)
        }
        val lastReply = screen.seedStoppedReply(vm, "最后一轮")
        val conversationId = screen.runOnIdle {
            vm.editMessage(lastReply, "结束")
            vm.state.value.current.id
        }
        try {
            val messages = vm.state.value.current.messages
            val timeline = screen.onNodeWithTag("message-timeline", true)
            screen.waitForIdle()
            val header = bounds("floating-header")
            val safeTop = screen.runOnIdle {
                ViewCompat.getRootWindowInsets(screen.activity.window.decorView)!!
                    .getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()).top
            }
            val headerInWindow = screen.onNodeWithTag("floating-header", true).fetchSemanticsNode().boundsInWindow
            assertDp("system inset consumed once", 0f, headerInWindow.top - safeTop)
            val left = bounds("header-drawer-capsule")
            val right = bounds("header-actions-capsule")
            val title = bounds("conversation-chip")
            assertDp("header top clearance", 12f, minOf(left.top, right.top, title.top) - header.top)
            assertDp("header bottom clearance", 6f, header.bottom - maxOf(left.bottom, right.bottom, title.bottom))
            assertDp("both header capsule tops align", 0f, left.top - right.top)
            assertDp("both header capsule bottoms align", 0f, left.bottom - right.bottom)
            val capsule = bounds("composer-capsule")
            val last = bounds("message-turn-${messages.last().id}")
            assertTrue("Last turn must be fully above composer ($last, $capsule)", last.height > 0 && last.bottom <= capsule.top)
            timeline.performScrollToIndex(0)
            val first = bounds("message-turn-${messages.first().id}")
            assertTrue("First turn must be fully below header ($first, $header)", first.height > 0 && first.top >= header.bottom)
            assertDp("first message gap below header", 12f, first.top - header.bottom)

            // Position the middle of the tall purple reply behind both overlays.
            timeline.performScrollToIndex(1)
            timeline.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, header.height + 180f * density) }
            screen.waitForIdle()
            val ink = Color.parseColor(fill)
            val timelineBounds = timeline.fetchSemanticsNode().boundsInRoot
            assertTrue("Transcript viewport reaches header and lower clearance", timelineBounds.top < header.bottom && timelineBounds.bottom > capsule.bottom)
            val gapX = if (left.center.x < title.center.x) (left.right + title.left) / 2
                else (left.left + title.right) / 2
            for (tone in listOf(MessageTone.Dark, MessageTone.Light)) {
                screen.runOnIdle { styles.update { it.copy(tone = tone) } }
                val bitmap = screen.onRoot().captureToImage().asAndroidBitmap()
                fun pixel(x: Float, y: Float) = bitmap.getPixel(x.roundToInt(), y.roundToInt())
                val bg = if (tone == MessageTone.Dark) Color.BLACK else Color.parseColor("#FAFAFB")
                fun assertGradient(name: String, outer: Int, inner: Int) {
                    // The red-green difference shrinks as the reply blends into either neutral background.
                    fun chroma(color: Int) = Color.red(color) - Color.green(color)
                    assertTrue("$tone $name retains some scrolling message at the outer sample", chroma(outer) > 0)
                    assertTrue("$tone $name fades progressively toward the edge",
                        chroma(outer) < chroma(inner) && chroma(inner) < chroma(ink))
                    assertTrue("$tone $name fades toward the timeline theme",
                        abs(Color.red(outer) - Color.red(bg)) < abs(Color.red(inner) - Color.red(bg)))
                }
                assertEquals("$tone middle of transcript", ink, pixel(timelineBounds.center.x, timelineBounds.center.y))
                assertGradient("header gap", pixel(gapX, left.center.y), pixel(gapX, left.bottom))
                fun assertShade(name: String, color: Int, expected: Float, tolerance: Float) {
                    val chroma = Color.red(color) - Color.green(color)
                    val shade = 1f - chroma.toFloat() / (Color.red(ink) - Color.green(ink))
                    assertEquals("$tone $name", expected, shade, tolerance)
                }
                assertShade("below header", pixel(gapX, header.bottom + 12f * density), .39f, .08f)
                assertEquals("$tone clears below header", ink, pixel(gapX, header.bottom + 58f * density))
                val strip = bounds("composer-environment")
                for (x in listOf(capsule.left - 5f * density, capsule.right + 5f * density)) {
                    assertEquals("$tone clear above status", ink, pixel(x, strip.top - 30f * density))
                    assertShade("behind transparent status", pixel(x, strip.top), .82f, .05f)
                    assertShade("at composer bottom", pixel(x, capsule.bottom), .88f, .05f)
                    assertGradient("beside the composer", pixel(x, capsule.bottom + 3f * density), pixel(x, capsule.center.y))
                }
                val chrome = Color.parseColor("#303030")
                assertEquals("$tone has no button plate", pixel(gapX, left.top + 7f * density),
                    pixel(left.center.x, left.top + 7f * density))
                assertEquals("$tone composer remains above the fade", chrome, pixel(capsule.center.x, capsule.bottom - 6f * density))
            }
            screen.runOnIdle {
                vm.editMessage(messages[1].id, "短回复")
                vm.deleteMessage(messages[2].id)
            }
            val body = screen.onNodeWithTag("message-assistant-body", useUnmergedTree = true)
                .performScrollTo().assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val resting = screen.onRoot().captureToImage().asAndroidBitmap()
            assertEquals("resting short reply keeps its original fill", ink,
                resting.getPixel(body.center.x.roundToInt(), body.center.y.roundToInt()))
        } finally {
            screen.runOnIdle {
                styles.update { previousStyle }
                vm.deleteConversation(conversationId)
            }
        }
    }
}
