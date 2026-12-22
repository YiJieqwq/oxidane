package io.hydrion.hub.ui.chrome

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.roundToIntRect
import androidx.core.graphics.ColorUtils
import io.hydrion.hub.MainActivity
import io.hydrion.hub.model.Mode
import io.hydrion.hub.ui.ConversationSurface
import io.hydrion.hub.ui.composer.ConnectionInfo
import io.hydrion.hub.ui.composer.HeaderStatus
import io.hydrion.hub.ui.composer.IsolatedMessageStyles
import io.hydrion.hub.ui.composer.LinkState
import io.hydrion.hub.ui.composer.rememberWorkspacePanel
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.MessageStyle
import io.hydrion.hub.ui.messages.MessageTone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h640dp-night-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HeaderFinishTest {
    private val ui = createAndroidComposeRule<MainActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(IsolatedMessageStyles()).around(ui)

    @Test fun threeCapsulesShareTheFinishAndNeitherStatusDotHasARing() {
        val style = mutableStateOf(MessageStyle())
        val page = mutableStateOf(Color.Black)
        val sampling = mutableStateOf(true)
        ui.runOnIdle {
            ui.activity.setContent {
                CompositionLocalProvider(LocalMessageStyle provides style.value) {
                    ConversationSurface(Modifier.fillMaxSize(), Alignment.TopCenter) {
                        val glass = if (sampling.value) rememberChatBackdrop() else null
                        Box(Modifier.matchParentSize().then(glass?.source ?: Modifier).background(page.value))
                        Header(mode = Mode.Chat, locked = true, title = "Garden", pinned = false, backdrop = glass,
                            contextUsage = ContextUsage(null, null), contextWindow = remember { ContextWindowState() },
                            status = { room ->
                                HeaderStatus("Work", true, ConnectionInfo("HTTP", "Fixture", "Responses", LinkState.Closed),
                                    rememberWorkspacePanel("header"), room) {}
                            },
                            onMode = {}, onDrawer = {}, onNew = {}, onRename = {}, onPin = {}, onFind = {}, onDelete = {})
                    }
                }
            }
        }
        fun tag(name: String) = ui.onNodeWithTag(name, useUnmergedTree = true)
        fun bounds(name: String) = tag(name).fetchSemanticsNode().boundsInWindow.roundToIntRect()
        for (tone in MessageTone.entries) {
            val dark = tone == MessageTone.Dark
            fun sample(color: Color, glass: Boolean = true, available: Boolean = true): Int {
                ui.runOnIdle {
                    page.value = color
                    style.value = MessageStyle(tone = tone, blueGlassHeader = glass)
                    sampling.value = available
                }
                ui.waitForIdle()
                val origin = bounds("floating-header").topLeft
                val frame = tag("floating-header").captureToImage().asAndroidBitmap()
                fun pixel(x: Int, y: Int) = frame.getPixel(x - origin.x, y - origin.y)
                // Five dp into the trailing padding, away from the controls and their strokes.
                fun face(name: String) = bounds(name).let { pixel(it.right - 15, it.center.y) }
                val title = face("header-identity")
                val label = "$tone glass=$glass available=$available page=$color"
                fun matchesTitle(name: String, actual: Int) {
                    // The sampled layer may dither by one level on a flat field.
                    val tolerance = if (glass && available) 1.0 else 0.0
                    for (shift in listOf(0, 8, 16)) {
                        fun channel(argb: Int) = ((argb ushr shift) and 255).toDouble()
                        assertEquals("$label $name", channel(title), channel(actual), tolerance)
                    }
                }
                for (button in listOf("header-drawer-capsule", "header-actions-capsule")) {
                    matchesTitle(button, face(button))
                }
                for (status in listOf("workspace", "connection")) {
                    val dot = bounds("$status-status")
                    assertEquals(12, dot.width)
                    val ink = if (status == "workspace") {
                        if (dark) 0xFF73C878 else 0xFF23652D
                    } else if (dark) 0xFFFF7474 else 0xFFBA1A1A
                    assertEquals("$label $status dot", ink.toInt(), pixel(dot.center.x, dot.center.y))
                    // At 3× this pixel lies midway through the former 1dp ring.
                    matchesTitle("$status surround", pixel(dot.right + 1, dot.center.y))
                    val text = mutableListOf<TextLayoutResult>()
                    tag("$status-label").performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(text) }
                    val contrast = ColorUtils.calculateContrast(text.single().layoutInput.style.color.toArgb(), title)
                    assertTrue("$label $status contrast $contrast", contrast >= 4.5)
                }
                frame.recycle()
                return title
            }
            val black = sample(Color.Black)
            val cyan = sample(Color.Cyan)
            assertTrue("$tone glass still samples the page", (cyan and 255) - (black and 255) > 10)
            sample(Color.White)
            sample(Color.Yellow)
            val solid = sample(Color.Cyan, glass = false)
            assertEquals(if (dark) 0xFF282C31.toInt() else 0xFFE9ECEF.toInt(), solid)
            assertEquals("Missing backdrop", solid, sample(Color.Yellow, available = false))
        }
    }
}
